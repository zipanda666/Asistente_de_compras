package pe.utp.asistente

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

/** Umbral mínimo de confianza para aceptar una lectura (HU05 de la tesis: 85 %). */
const val UMBRAL_CONFIANZA = 0.85f

/**
 * OCR de precios con ML Kit (modelo incluido en la app: funciona sin internet).
 * Se aplica solo sobre la región de interés (ROI) que se le entrega.
 * Primero lee la imagen original; si no logra una lectura confiable, repite con la imagen binarizada (Otsu).
 */
class Ocr {
    data class Lectura(val precio: Double, val confianza: Float, val texto: String, val nombre: String? = null, val conCentavos: Boolean = true) {
        val confiable: Boolean get() = confianza >= UMBRAL_CONFIANZA
    }

    private data class Candidato(val precio: Double, val conf: Float, val simbolo: Boolean, val alto: Int, val texto: String)

    private val reconocedor = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    private class Pasada(val lectura: Lectura?, val diag: String, val nombre: String? = null, val altoNombre: Int = 0,
                         val decimal: String? = null, val decConf: Float = 0f)

    /**
     * [listo] se llama en el hilo principal. Recibe la lectura (null si no se encontró ningún precio)
     * y un texto de diagnóstico con todo lo que el OCR leyó (línea y confianza).
     */
    fun leer(roi: Bitmap, listo: (Lectura?, String) -> Unit) {
        val amarillo = recortarAmarillo(roi)
        val pasadas = ArrayList<Pair<String, () -> Bitmap>>()
        if (amarillo != null) {
            pasadas.add("recuadro amarillo" to { amarillo })
            pasadas.add("amarillo con contraste" to { binarizar(amarillo, true) })
        }
        pasadas.add("original" to { roi })
        pasadas.add("binarizada" to { binarizar(roi, false) })
        ejecutar(pasadas, 0, null, StringBuilder(), listo, roi, amarillo)
    }

    private var nombreAlto = 0
    private var nombreMejor: String? = null

    private fun ejecutar(p: List<Pair<String, () -> Bitmap>>, i: Int, mejorL: Lectura?, diag: StringBuilder,
                         listo: (Lectura?, String) -> Unit, roi: Bitmap? = null, amarillo: Bitmap? = null) {
        if (i == 0) { nombreAlto = 0; nombreMejor = null }
        val fin2 = { l: Lectura? ->
            val d = diag.toString().trim()
            if (l == null) listo(null, d)
            else if (nombreMejor != null || roi == null) listo(l.copy(nombre = nombreMejor), d)
            else procesar(roi) { r ->                      // el recuadro amarillo no incluye el nombre: se lee la imagen completa
                listo(l.copy(nombre = r.nombre), d + "\nnombre (imagen completa): ${r.nombre ?: "no hay texto"}")
            }
        }
        val fin = { l: Lectura? ->
            if (l != null && !l.conCentavos && amarillo != null) {
                // Faltan los centavos: se lee solo el extremo derecho del recuadro amarillo (donde van, en letra pequeña)
                val der = derecha(amarillo)
                procesar(der) { r1 ->
                    diag.append("centavos:\n").append(r1.diag).append("\n")
                    if (r1.decimal != null) fin2(conDecimal(l, r1.decimal, r1.decConf))
                    else procesar(binarizar(der, true)) { r2 ->
                        diag.append("centavos con contraste:\n").append(r2.diag).append("\n")
                        fin2(if (r2.decimal != null) conDecimal(l, r2.decimal, r2.decConf) else l)
                    }
                }
            } else fin2(l)
        }
        if (i >= p.size) { fin(mejorL); return }
        procesar(p[i].second()) { r ->
            diag.append(p[i].first).append(":\n").append(r.diag).append("\n")
            if (r.nombre != null && r.altoNombre > nombreAlto) { nombreAlto = r.altoNombre; nombreMejor = r.nombre }
            val m = mejor(mejorL, r.lectura)
            if (m != null && m.confiable && m.conCentavos) fin(m) else ejecutar(p, i + 1, m, diag, listo, roi, amarillo)
        }
    }

    private fun conDecimal(l: Lectura, d: String, c: Float): Lectura {
        val cent = if (d.length == 1) d.toInt() * 10 else d.toInt()
        return l.copy(precio = l.precio + cent / 100.0, confianza = minOf(l.confianza, c), conCentavos = true)
    }

    private fun derecha(src: Bitmap): Bitmap {
        val x = (src.width * 0.72f).toInt()
        return Bitmap.createBitmap(src, x, 0, src.width - x, src.height)
    }

    private fun limpiar(t: String): String =
        t.trim().replace(Regex("^[S5$]\\s*/\\.?"), "").trim { !it.isDigit() && it != '.' && it != ',' }.trimEnd('.', ',')

    /** Número pequeño más a la derecha (centavos) en un recorte del extremo derecho del precio. */
    private fun decimalDerecha(t: Text): Pair<String, Float>? {
        var mejor: Triple<String, Float, Int>? = null
        for (b in t.textBlocks) for (l in b.lines) for (e in l.elements) {
            val x = limpiar(e.text).trimStart('.', ',')
            val box = e.boundingBox ?: continue
            if (!Regex("^\\d{1,2}$").matches(x)) continue
            if (mejor == null || box.right > mejor.third) mejor = Triple(x, e.confidence, box.right)
        }
        return mejor?.let { it.first to it.second }
    }

    /** Texto más grande que parezca un nombre (≥3 letras, mayormente letras), sin importar la confianza. */
    private fun mayorTexto(t: Text): Pair<String, Int>? {
        var mejor: Pair<String, Int>? = null
        for (b in t.textBlocks) for (l in b.lines) {
            val txt = l.text.trim()
            val letras = txt.count { it.isLetter() }
            if (letras < 3 || letras < txt.count { !it.isWhitespace() } * 0.6) continue
            val alto = l.boundingBox?.height() ?: 0
            if (mejor == null || alto > mejor.second) mejor = txt to alto
        }
        return mejor?.let { (n, a) -> n.lowercase().replaceFirstChar { it.uppercase() }.take(60) to a }
    }

    fun cerrar() = reconocedor.close()

    private fun puntos(l: Lectura) = (if (l.confiable) 2 else 0) + (if (l.conCentavos) 1 else 0)

    private fun mejor(a: Lectura?, b: Lectura?): Lectura? = when {
        a == null -> b
        b == null -> a
        puntos(a) != puntos(b) -> if (puntos(a) > puntos(b)) a else b
        else -> if (b.confianza > a.confianza) b else a
    }

    private fun procesar(bmp: Bitmap, listo: (Pasada) -> Unit) {
        reconocedor.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { t ->
                val n = mayorTexto(t)
                val dec = decimalDerecha(t)
                listo(Pasada(extraerPrecio(t), describir(t), n?.first, n?.second ?: 0, dec?.first, dec?.second ?: 0f))
            }
            .addOnFailureListener { e -> listo(Pasada(null, "error del OCR: ${e.message}")) }
    }

    private fun describir(t: Text): String {
        val lineas = t.textBlocks.flatMap { it.lines }
        if (lineas.isEmpty()) return "(no leyó ningún texto)"
        return lineas.joinToString("\n") { "${it.text} (${(it.confidence * 100).toInt()}%, alto ${it.boundingBox?.height() ?: 0})" }
    }

    private class Tok(val txt: String, val box: Rect, val conf: Float)

    private fun extraerPrecio(t: Text): Lectura? = porTamano(t) ?: porTexto(t)

    /**
     * El precio es el número de MAYOR altura (parte entera). Los centavos son el número más pequeño
     * que está a su derecha (con o sin punto): "24" + ".30" = 24.30. También acepta "24.30" en un solo bloque.
     */
    private fun porTamano(t: Text): Lectura? {
        val toks = ArrayList<Tok>()
        for (b in t.textBlocks) for (l in b.lines) for (e in l.elements) {
            val box = e.boundingBox ?: continue
            val x = limpiar(e.text)
            if (NUMERO.matches(x)) toks.add(Tok(x, box, e.confidence))
        }
        val big = toks.filter { it.txt[0].isDigit() }.maxByOrNull { it.box.height() } ?: return null
        val junto = ENTERO_DEC.matchEntire(big.txt)
        var entero: Int; var cent = 0; var conf = big.conf; var hayDec = false
        if (junto != null) {
            entero = junto.groupValues[1].toInt()
            val d = junto.groupValues[2]; cent = if (d.length == 1) d.toInt() * 10 else d.toInt()
        } else {
            entero = big.txt.toIntOrNull() ?: return null
            val h = big.box.height()
            val dec = toks.filter { it !== big }.filter {
                val cy = it.box.centerY()
                it.box.left >= big.box.right - big.box.width() * 0.3 &&
                    it.box.left - big.box.right < big.box.width() * 2.0 &&
                    cy >= big.box.top - h * 0.4 && cy <= big.box.bottom + h * 0.4 &&
                    DECIMALES.matches(it.txt)
            }.minByOrNull { it.box.left }
            if (dec != null) {
                hayDec = true
                val d = dec.txt.trimStart('.', ',')
                cent = if (d.length == 1) d.toInt() * 10 else d.toInt()
                conf = minOf(conf, dec.conf)
            }
        }
        val v = entero + cent / 100.0
        if (v !in 0.10..9999.0) return null
        return Lectura(v, conf, "tamaño: ${big.txt}", conCentavos = junto != null || cent != 0 || hayDec)
    }

    private fun porTexto(t: Text): Lectura? {
        val cands = ArrayList<Candidato>()
        for (b in t.textBlocks) for (l in b.lines) {
            val alto = l.boundingBox?.height() ?: 0
            for ((precio, simbolo) in parsear(l.text)) cands.add(Candidato(precio, l.confidence, simbolo, alto, l.text))
        }
        // Se prefiere el que lleva "S/" y, luego, el de letra más grande (el precio suele ser lo más grande de la etiqueta)
        val m = cands.sortedWith(
            compareByDescending<Candidato> { it.simbolo }.thenByDescending { it.alto }.thenByDescending { it.conf }
        ).firstOrNull() ?: return null
        return Lectura(m.precio, m.conf, m.texto, conCentavos = (Math.round(m.precio * 100) % 100L) != 0L)
    }

    /** Busca el recuadro amarillo del precio y lo recorta (y amplía) para leerlo aparte. */
    private fun recortarAmarillo(src: Bitmap): Bitmap? {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val filas = IntArray(h); val cols = IntArray(w); var total = 0
        val hsv = FloatArray(3)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                Color.colorToHSV(px[y * w + x], hsv)
                if (hsv[0] in 38f..70f && hsv[1] > 0.45f && hsv[2] > 0.5f) { filas[y]++; cols[x]++; total++ }
                x += 2
            }
            y += 2
        }
        if (total < (w / 2) * (h / 2) * 0.015) return null
        val minF = (w / 2) * 0.05; val minC = (h / 2) * 0.05
        val y0 = (0 until h).firstOrNull { filas[it] >= minF } ?: return null
        val y1 = (h - 1 downTo 0).first { filas[it] >= minF }
        val x0 = (0 until w).firstOrNull { cols[it] >= minC } ?: return null
        val x1 = (w - 1 downTo 0).first { cols[it] >= minC }
        val mx = ((x1 - x0) * 0.05).toInt(); val my = ((y1 - y0) * 0.05).toInt()
        val l = maxOf(0, x0 - mx); val t = maxOf(0, y0 - my)
        val r = minOf(w, x1 + mx); val b = minOf(h, y1 + my)
        if (r - l < 40 || b - t < 30) return null
        val rec = Bitmap.createBitmap(src, l, t, r - l, b - t)
        val f = (900f / rec.width).coerceIn(1f, 3f)
        return if (f > 1.05f) Bitmap.createScaledBitmap(rec, (rec.width * f).toInt(), (rec.height * f).toInt(), true) else rec
    }

    /** Binarización de Otsu para mejorar el contraste del texto. */
    private fun binarizar(src: Bitmap, canalRojo: Boolean): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val gris = IntArray(w * h); val hist = IntArray(256)
        for (i in px.indices) {
            val p = px[i]
            val g = if (canalRojo) (p shr 16) and 0xFF else (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
            gris[i] = g; hist[g]++
        }
        val total = w * h
        var suma = 0L
        for (i in 0..255) suma += i.toLong() * hist[i]
        var sumaB = 0L; var wB = 0; var maxVar = -1.0; var corte = 127
        for (t in 0..255) {
            wB += hist[t]; if (wB == 0) continue
            val wF = total - wB; if (wF == 0) break
            sumaB += t.toLong() * hist[t]
            val mB = sumaB.toDouble() / wB; val mF = (suma - sumaB).toDouble() / wF
            val v = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (v > maxVar) { maxVar = v; corte = t }
        }
        for (i in px.indices) px[i] = if (gris[i] > corte) Color.WHITE else Color.BLACK
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    companion object {
        private val NUMERO = Regex("""^[.,]?\d{1,4}(?:[.,]\d{1,2})?$""")
        private val ENTERO_DEC = Regex("""^(\d{1,4})[.,](\d{1,2})$""")
        private val DECIMALES = Regex("""^[.,]?\d{1,2}$""")
        private val CON_CENTIMOS = Regex("""([S5$]\s*/\s*\.?\s*)?(\d{1,4})\s*[.,]\s*(\d{2})(?!\d)""", RegexOption.IGNORE_CASE)
        private val CON_ESPACIO = Regex("""[S5$]\s*/\s*\.?\s*(\d{1,4})\s+(\d{2})(?!\d)""", RegexOption.IGNORE_CASE)
        private val UN_DECIMAL = Regex("""S\s*/\s*\.?\s*(\d{1,4})[.,](\d)(?!\d)""", RegexOption.IGNORE_CASE)
        private val SOLO_SOLES = Regex("""S\s*/\s*\.?\s*(\d{1,4})(?![\d.,])""", RegexOption.IGNORE_CASE)

        /** Busca precios en un texto: "S/ 4.50", "S/.12,90", "4,50", "S/ 5". Devuelve (precio, llevaSímbolo). */
        fun parsear(texto: String): List<Pair<Double, Boolean>> {
            val r = ArrayList<Pair<Double, Boolean>>()
            for (m in CON_CENTIMOS.findAll(texto)) {
                val v = m.groupValues[2].toDouble() + m.groupValues[3].toDouble() / 100.0
                if (v in 0.10..9999.0) r.add(v to m.groupValues[1].isNotEmpty())
            }
            if (r.isEmpty()) {
                for (m in CON_ESPACIO.findAll(texto)) {          // "S/ 4 50" = 4.50
                    val v = m.groupValues[1].toDouble() + m.groupValues[2].toDouble() / 100.0
                    if (v in 0.10..9999.0) r.add(v to true)
                }
            }
            if (r.isEmpty()) {
                for (m in UN_DECIMAL.findAll(texto)) {          // "S/ 4.5" = 4.50
                    val v = m.groupValues[1].toDouble() + m.groupValues[2].toDouble() / 10.0
                    if (v in 0.10..9999.0) r.add(v to true)
                }
            }
            if (r.isEmpty()) {
                for (m in SOLO_SOLES.findAll(texto)) {
                    val v = m.groupValues[1].toDouble()
                    if (v in 0.10..9999.0) r.add(v to true)
                }
            }
            return r
        }
    }
}
