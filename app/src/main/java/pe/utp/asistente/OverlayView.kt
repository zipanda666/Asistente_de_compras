package pe.utp.asistente

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/** Dibuja las cajas sobre la vista previa (PreviewView en modo FILL_CENTER = "cover"). */
class OverlayView(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {
    private var dets: List<Deteccion> = emptyList()
    private var imgW = 1; private var imgH = 1
    private val caja = Paint().apply { color = Color.rgb(255, 212, 0); style = Paint.Style.STROKE; strokeWidth = 6f }
    private val fondo = Paint().apply { color = Color.rgb(255, 212, 0); style = Paint.Style.FILL }
    private val texto = Paint().apply { color = Color.BLACK; textSize = 40f; isFakeBoldText = true; isAntiAlias = true }

    fun actualizar(d: List<Deteccion>, w: Int, h: Int) { dets = d; imgW = w; imgH = h; invalidate() }

    override fun onDraw(c: Canvas) {
        val s = max(width / imgW.toFloat(), height / imgH.toFloat())
        val ox = (width - imgW * s) / 2f; val oy = (height - imgH * s) / 2f
        for (d in dets) {
            val x1 = d.x1 * imgW * s + ox; val y1 = d.y1 * imgH * s + oy
            val x2 = d.x2 * imgW * s + ox; val y2 = d.y2 * imgH * s + oy
            c.drawRect(x1, y1, x2, y2, caja)
            val ancho = texto.measureText(d.etiqueta) + 20f
            c.drawRect(x1, y1 - 50f, x1 + ancho, y1, fondo)
            c.drawText(d.etiqueta, x1 + 10f, y1 - 12f, texto)
        }
    }
}
