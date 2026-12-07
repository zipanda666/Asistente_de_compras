package pe.utp.asistente

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/** Caja detectada, con coordenadas normalizadas (0..1) respecto de la imagen original. */
data class Deteccion(
    val clase: String, val confianza: Float,
    val x1: Float, val y1: Float, val x2: Float, val y2: Float,
    var etiqueta: String = clase
)

/**
 * Ejecuta YOLOv8 en TensorFlow Lite (assets/modelo.tflite, entrada float32 RGB 0..1).
 * Soporta salidas [1,4+nClases,N] y [1,N,4+nClases], con cajas en píxeles o normalizadas.
 * Solo devuelve las clases de [permitidas] (nombres COCO en inglés).
 */
class Detector(
    context: Context,
    private val permitidas: Set<String>,
    private val umbral: Float = 0.40f,
    private val iouNms: Float = 0.5f
) {
    private val interprete: Interpreter
    private val tam: Int
    private val nchw: Boolean          // true si la entrada es [1,3,H,W] (modelos exportados desde PyTorch)
    private val forma: IntArray
    private val entrada: ByteBuffer
    private val pixeles: IntArray
    private val lienzo: Bitmap
    private val canvas: Canvas
    private val pincel = Paint(Paint.FILTER_BITMAP_FLAG)
    private val nombres: List<String>
    private val salida: Array<Array<FloatArray>>

    init {
        val fd = context.assets.openFd("modelo.tflite")
        val modelo = FileInputStream(fd.fileDescriptor).channel
            .map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        interprete = Interpreter(modelo, Interpreter.Options().setNumThreads(4))
        val ent = interprete.getInputTensor(0)
        require(ent.dataType() == DataType.FLOAT32) {
            "El modelo debe tener entrada float32. Exporte en FP32 o FP16 (no INT8)."
        }
        val fe = ent.shape()
        nchw = fe[1] == 3
        tam = if (nchw) fe[2] else fe[1]
        forma = interprete.getOutputTensor(0).shape()
        entrada = ByteBuffer.allocateDirect(4 * tam * tam * 3).order(ByteOrder.nativeOrder())
        pixeles = IntArray(tam * tam)
        lienzo = Bitmap.createBitmap(tam, tam, Bitmap.Config.ARGB_8888)
        canvas = Canvas(lienzo)
        nombres = COCO
        salida = Array(1) { Array(forma[1]) { FloatArray(forma[2]) } }   // se reutiliza en cada cuadro
    }

    @Synchronized
    fun detectar(bmp: Bitmap): List<Deteccion> {
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        val escala = min(tam / w, tam / h)
        val nw = w * escala; val nh = h * escala
        val padX = (tam - nw) / 2f; val padY = (tam - nh) / 2f

        // "letterbox": se mantiene la proporción y se rellena con gris
        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(bmp, null, RectF(padX, padY, padX + nw, padY + nh), pincel)
        lienzo.getPixels(pixeles, 0, tam, 0, 0, tam, tam)
        entrada.rewind()
        if (nchw) {            // planar: primero todo el rojo, luego el verde, luego el azul
            for (p in pixeles) entrada.putFloat(((p shr 16) and 0xFF) / 255f)
            for (p in pixeles) entrada.putFloat(((p shr 8) and 0xFF) / 255f)
            for (p in pixeles) entrada.putFloat((p and 0xFF) / 255f)
        } else {               // intercalado RGBRGB...
            for (p in pixeles) {
                entrada.putFloat(((p shr 16) and 0xFF) / 255f)
                entrada.putFloat(((p shr 8) and 0xFF) / 255f)
                entrada.putFloat((p and 0xFF) / 255f)
            }
        }
        entrada.rewind()

        interprete.run(entrada, salida)
        val s = salida[0]

        val canalesPrimero = forma[1] < forma[2]            // [84, 8400] vs [8400, 84]
        val nAnclas = if (canalesPrimero) forma[2] else forma[1]
        val nClases = (if (canalesPrimero) forma[1] else forma[2]) - 4
        fun v(i: Int, c: Int) = if (canalesPrimero) s[c][i] else s[i][c]

        val candidatas = ArrayList<Deteccion>()
        for (i in 0 until nAnclas) {
            var mejor = -1; var puntaje = 0f
            for (c in 0 until nClases) {
                val sc = v(i, 4 + c)
                if (sc > puntaje) { puntaje = sc; mejor = c }
            }
            if (mejor < 0 || puntaje < umbral || mejor >= nombres.size) continue
            val clase = nombres[mejor]
            if (clase !in permitidas) continue

            var cx = v(i, 0); var cy = v(i, 1); var bw = v(i, 2); var bh = v(i, 3)
            if (cx <= 1.5f && cy <= 1.5f && bw <= 1.5f && bh <= 1.5f) {   // venían normalizadas
                cx *= tam; cy *= tam; bw *= tam; bh *= tam
            }
            val x1 = ((cx - bw / 2 - padX) / escala / w).coerceIn(0f, 1f)
            val y1 = ((cy - bh / 2 - padY) / escala / h).coerceIn(0f, 1f)
            val x2 = ((cx + bw / 2 - padX) / escala / w).coerceIn(0f, 1f)
            val y2 = ((cy + bh / 2 - padY) / escala / h).coerceIn(0f, 1f)
            if (x2 - x1 < 0.02f || y2 - y1 < 0.02f) continue
            candidatas.add(Deteccion(clase, puntaje, x1, y1, x2, y2))
        }
        return nms(candidatas)
    }

    private fun nms(dets: List<Deteccion>): List<Deteccion> {
        val orden = dets.sortedByDescending { it.confianza }
        val elegidas = ArrayList<Deteccion>()
        for (d in orden) {
            if (elegidas.none { it.clase == d.clase && iou(it, d) > iouNms }) elegidas.add(d)
        }
        return elegidas
    }

    private fun iou(a: Deteccion, b: Deteccion): Float {
        val ix = max(0f, min(a.x2, b.x2) - max(a.x1, b.x1))
        val iy = max(0f, min(a.y2, b.y2) - max(a.y1, b.y1))
        val inter = ix * iy
        val union = (a.x2 - a.x1) * (a.y2 - a.y1) + (b.x2 - b.x1) * (b.y2 - b.y1) - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun cerrar() = interprete.close()

    companion object {
        val COCO = listOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
            "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
            "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
            "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard",
            "tennis racket", "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
            "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
            "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard", "cell phone",
            "microwave", "oven", "toaster", "sink", "refrigerator", "book", "clock", "vase", "scissors", "teddy bear",
            "hair drier", "toothbrush"
        )
    }
}
