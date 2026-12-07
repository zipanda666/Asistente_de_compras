package pe.utp.asistente

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Size
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var vista: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var estado: TextView
    private lateinit var bAuto: Button
    private lateinit var catalogo: Catalogo
    private var detector: Detector? = null
    private lateinit var ocr: Ocr
    private lateinit var db: BaseDatos

    // Flujo de confirmación por voz: leer precio -> (nombre) -> confirmar -> guardar en SQLite
    private enum class Fase { LIBRE, NOMBRE, CONFIRMAR }
    @Volatile private var fase = Fase.LIBRE
    private var pendNombre: String? = null
    private var pendPrecio: Double? = null
    private var reintentos = 0
    @Volatile private var ultimoBmp: Bitmap? = null
    @Volatile private var ultimasDets: List<Deteccion> = emptyList()

    private var tts: TextToSpeech? = null
    private var ttsListo = false
    private var pendiente: String? = null
    private var reconocedor: SpeechRecognizer? = null

    private val hiloCamara = Executors.newSingleThreadExecutor()
    private val hiloFoto = Executors.newSingleThreadExecutor()
    private var captura: ImageCapture? = null     // foto de alta resolución para el OCR
    @Volatile private var auto = false
    @Volatile private var pedirUna = false
    @Volatile private var buscando: String? = null
    @Volatile private var ultimoTexto = ""
    private val ultimoAnuncio = HashMap<String, Long>()

    private val permisos = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r[Manifest.permission.CAMERA] == true) iniciarCamara()
        else hablar("Necesito el permiso de la cámara para funcionar. Actívelo en los ajustes de la aplicación.")
    }

    private val permisoMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) escuchar()
        else hablar("Sin el permiso del micrófono no puedo escuchar. Actívelo en Ajustes, Aplicaciones, Asistente, Permisos.")
    }

    // Plan B: ventana de dictado de Google, cuando el reconocimiento "en segundo plano" no está disponible
    private val dictado = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val l = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        if (r.resultCode == RESULT_OK && !l.isNullOrEmpty()) interpretar(l[0])
        else hablar("No escuché nada. Intente de nuevo.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        vista = findViewById(R.id.vista); overlay = findViewById(R.id.overlay); estado = findViewById(R.id.estado)
        bAuto = findViewById(R.id.bAuto)
        findViewById<Button>(R.id.bVer).setOnClickListener { pedirUna = true }
        bAuto.setOnClickListener { alternarAuto() }
        findViewById<Button>(R.id.bHablar).setOnClickListener { escuchar() }
        findViewById<Button>(R.id.bAyuda).setOnClickListener { ayuda() }
        findViewById<Button>(R.id.bPrecio).setOnClickListener { leerPrecio() }
        findViewById<Button>(R.id.bLista).setOnClickListener { leerLista() }

        tts = TextToSpeech(this, this)
        catalogo = Catalogo(this)
        ocr = Ocr()
        db = BaseDatos(this)
        try {
            detector = Detector(this, catalogo.claves() + ETIQUETA_PRECIO)
        } catch (e: Exception) {
            mostrar("No se pudo cargar el modelo: ${e.message}")
            return
        }
        permisos.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }

    // ---------- Voz de salida ----------
    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) { mostrar("No hay voz de síntesis disponible."); return }
        val t = tts ?: return
        for (loc in listOf(Locale("es", "PE"), Locale("es", "MX"), Locale("es", "ES"), Locale("es"))) {
            val r = t.setLanguage(loc)
            if (r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED) break
        }
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { if (id == "esc") runOnUiThread { escuchar() } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) {}
        })
        ttsListo = true
        hablar(pendiente ?: "Listo. Presione el botón Hablar, o la tecla de bajar volumen, y diga qué hay. Diga ayuda para escuchar las opciones.")
        pendiente = null
    }

    private fun mostrar(t: String) { runOnUiThread { estado.text = t } }

    /** Si [escucharDespues] es true, al terminar de hablar se activa solo el micrófono (para responder sí/no). */
    private fun hablar(texto: String, interrumpir: Boolean = true, escucharDespues: Boolean = false) {
        ultimoTexto = texto; mostrar(texto)
        if (!ttsListo) { pendiente = texto; return }
        tts?.speak(texto, if (interrumpir) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null,
            if (escucharDespues) "esc" else "msg")
    }

    // ---------- Cámara + detección ----------
    private fun iniciarCamara() {
        val futuro = ProcessCameraProvider.getInstance(this)
        futuro.addListener({
            val proveedor = futuro.get()
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(vista.surfaceProvider) }
            val analisis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            analisis.setAnalyzer(hiloCamara) { img ->
                try {
                    val det = detector
                    if (det != null) {
                        var bmp = img.toBitmap()
                        val rot = img.imageInfo.rotationDegrees
                        if (rot != 0) {
                            val m = Matrix().apply { postRotate(rot.toFloat()) }
                            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                        }
                        val dets = det.detectar(bmp)
                        for (d in dets) d.etiqueta = catalogo.item(d.clase)?.nombre ?: d.clase
                        ultimoBmp = bmp; ultimasDets = dets
                        runOnUiThread { overlay.actualizar(dets, bmp.width, bmp.height) }
                        procesar(dets)
                    }
                } catch (e: Exception) {
                    mostrar("Error al analizar la imagen: ${e.message}")
                } finally {
                    img.close()
                }
            }
            // Foto de ~1600x1200 (4:3, igual que el análisis) para que el OCR lea mejor el texto pequeño
            val selector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy(Size(1600, 1200), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                .build()
            val foto = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(selector)
                .build()
            proveedor.unbindAll()
            try {
                proveedor.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analisis, foto)
                captura = foto
            } catch (e: Exception) {            // algunos teléfonos no admiten los 3 usos a la vez
                proveedor.unbindAll()
                proveedor.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analisis)
                captura = null
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun posicion(d: Deteccion): String {
        val cx = (d.x1 + d.x2) / 2
        return if (cx < 0.33f) "a la izquierda" else if (cx > 0.66f) "a la derecha" else "al frente"
    }

    private fun cercania(d: Deteccion): String {
        val area = (d.x2 - d.x1) * (d.y2 - d.y1)
        return if (area > 0.35f) "muy cerca" else if (area > 0.10f) "cerca" else "lejos"
    }

    private fun frase(d: Deteccion): String {
        val p = catalogo.item(d.clase)?.precioKg
        val precio = if (p != null) ", aproximadamente ${Catalogo.precioHablado(p)} el kilo" else ""
        return "${d.etiqueta} ${posicion(d)}, ${cercania(d)}$precio"
    }

    private fun procesar(dets: List<Deteccion>) {
        if (fase != Fase.LIBRE) return          // mientras se espera una respuesta, no se interrumpe con avisos
        val grandes = dets.filterNot { esEtiqueta(it) }.sortedByDescending { (it.x2 - it.x1) * (it.y2 - it.y1) }
        if (pedirUna) {
            pedirUna = false
            if (grandes.isEmpty()) hablar("No veo ningún producto. Mueva despacio la cámara.")
            else hablar((if (grandes.size > 1) "Veo ${grandes.size} productos. " else "") +
                    grandes.take(3).joinToString(". ") { frase(it) } + ".")
            return
        }
        if (!auto || (tts?.isSpeaking == true)) return
        val objetivo = buscando
        val lista = if (objetivo != null) grandes.filter { norm(it.etiqueta).contains(objetivo) } else grandes
        val ahora = System.currentTimeMillis()
        val nuevos = lista.filter { ahora - (ultimoAnuncio[it.clase + posicion(it)] ?: 0L) > 8000 }.take(2)
        if (nuevos.isNotEmpty()) {
            nuevos.forEach { ultimoAnuncio[it.clase + posicion(it)] = ahora }
            hablar(nuevos.joinToString(". ") { frase(it) } + ".", false)
            if (objetivo != null) buscando = null
        }
    }

    private fun alternarAuto() {
        auto = !auto; if (!auto) buscando = null
        ultimoAnuncio.clear()
        runOnUiThread { bAuto.text = if (auto) "Detener automático" else "Modo automático" }
        hablar(if (auto) "Modo automático activado." else "Modo automático detenido.")
    }

    private fun ayuda() = hablar(
        "Puede decir: qué hay, para describir lo que ve la cámara. Busca y el nombre de un producto, " +
                "por ejemplo busca plátano. Automático, para avisar mientras mueve la cámara. " +
                "Leer precio, para leer la etiqueta y guardar el producto después de que usted lo confirme. " +
                "Lista, para escuchar lo guardado. Detener. Repetir. Y ayuda. " +
                "También puede usar la tecla de bajar volumen para hablar.")

    // ---------- OCR de precio, confirmación y guardado ----------
    private fun esEtiqueta(d: Deteccion) = d.clase.equals(ETIQUETA_PRECIO, ignoreCase = true)

    /** ROI para el OCR: la caja de Etiqueta_Precio si el modelo la detecta; si no, la zona central de la imagen. */
    private fun recortarRoi(bmp: Bitmap, dets: List<Deteccion>): Bitmap {
        val et = dets.filter { esEtiqueta(it) }.maxByOrNull { it.confianza }
        val x1: Float; val y1: Float; val x2: Float; val y2: Float
        if (et != null) {
            val mx = (et.x2 - et.x1) * 0.08f; val my = (et.y2 - et.y1) * 0.08f
            x1 = et.x1 - mx; y1 = et.y1 - my; x2 = et.x2 + mx; y2 = et.y2 + my
        } else { x1 = 0.10f; y1 = 0.20f; x2 = 0.90f; y2 = 0.80f }
        val w = bmp.width; val h = bmp.height
        val ax = (x1 * w).toInt().coerceIn(0, w - 1); val ay = (y1 * h).toInt().coerceIn(0, h - 1)
        val aw = ((x2 - x1) * w).toInt().coerceIn(1, w - ax); val ah = ((y2 - y1) * h).toInt().coerceIn(1, h - ay)
        return Bitmap.createBitmap(bmp, ax, ay, aw, ah)
    }

    private fun leerPrecio() {
        val ultimo = ultimoBmp
        if (ultimo == null) { hablar("Todavía no hay imagen de la cámara. Espere un momento."); return }
        fase = Fase.LIBRE; reintentos = 0                // cancela cualquier confirmación pendiente
        val dets = ultimasDets
        val producto = dets.filterNot { esEtiqueta(it) }
            .maxByOrNull { (it.x2 - it.x1) * (it.y2 - it.y1) }?.etiqueta
        hablar("Leyendo la etiqueta. Mantenga quieto el teléfono.")
        val cap = captura
        if (cap == null) { alFoto(ultimo, dets, producto); return }
        cap.takePicture(hiloFoto, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                var b: Bitmap? = null
                try {
                    var bmp = image.toBitmap()
                    val rot = image.imageInfo.rotationDegrees
                    if (rot != 0) {
                        val mx = Matrix().apply { postRotate(rot.toFloat()) }
                        bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, mx, true)
                    }
                    b = bmp
                } catch (e: Exception) { b = null } finally { image.close() }
                runOnUiThread { alFoto(b ?: ultimo, dets, producto) }
            }
            override fun onError(exception: ImageCaptureException) {
                runOnUiThread { alFoto(ultimo, dets, producto) }      // plan B: el cuadro pequeño
            }
        })
    }

    private fun alFoto(bmp: Bitmap, dets: List<Deteccion>, producto: String?) {
        val roi = recortarRoi(bmp, dets)
        findViewById<ImageView>(R.id.miniRoi).setImageBitmap(roi)
        ocr.leer(roi) { l, diag ->
            runOnUiThread {
                findViewById<TextView>(R.id.diag).text = "OCR sobre ${roi.width}x${roi.height} px:\n$diag"
                alLeer(l, producto)
            }
        }
    }

    private fun alLeer(l: Ocr.Lectura?, producto: String?) {
        when {
            l == null -> hablar("No encontré ningún precio. Acerque la cámara a la etiqueta, enfoque bien y diga leer precio.")
            !l.confiable -> hablar("No pude leer el precio con seguridad. Acerque la cámara, enfoque la etiqueta y diga leer precio de nuevo.")
            else -> {
                pendPrecio = l.precio; reintentos = 0
                val nombre = producto ?: l.nombre      // 1.º objeto reconocido; 2.º el texto más grande de la etiqueta
                if (nombre == null) {
                    fase = Fase.NOMBRE
                    hablar("Leí un precio de ${Catalogo.precioHablado(l.precio)}, pero no identifiqué el producto. ¿Cómo se llama el producto?",
                        escucharDespues = true)
                } else { pendNombre = nombre; preguntarConfirmacion() }
            }
        }
    }

    private fun preguntarConfirmacion() {
        fase = Fase.CONFIRMAR
        hablar("Producto: $pendNombre. Precio: ${Catalogo.precioHablado(pendPrecio ?: 0.0)}. ¿Desea guardarlo? Diga sí o no.",
            escucharDespues = true)
    }

    private fun cancelarFlujo(mensaje: String) {
        fase = Fase.LIBRE; pendNombre = null; pendPrecio = null; reintentos = 0
        hablar(mensaje)
    }

    private fun responderConfirmacion(t: String) {
        when {
            Regex("cambia|cambiar|corregir|otro nombre|se llama").containsMatchIn(t) -> {
                fase = Fase.NOMBRE; hablar("¿Cómo se llama el producto?", escucharDespues = true)
            }
            Regex("\\bno\\b|cancel|descart|incorrecto|\\bmal\\b").containsMatchIn(t) ->
                cancelarFlujo("Cancelado. No se guardó nada.")
            Regex("\\bsi\\b|confirm|guard|correcto|dale|\\bok\\b|claro|acepto|listo|esta bien").containsMatchIn(t) -> guardar()
            else -> repreguntar()
        }
    }

    private fun recibirNombre(original: String, t: String) {
        if (Regex("cancel|descart|olvidalo").containsMatchIn(t)) { cancelarFlujo("Cancelado. No se guardó nada."); return }
        val nombre = original.trim().take(60)
        if (nombre.isEmpty()) { repreguntar(); return }
        pendNombre = nombre.replaceFirstChar { it.uppercase() }; reintentos = 0
        preguntarConfirmacion()
    }

    /** Si no se entendió la respuesta (o no hubo respuesta), se vuelve a preguntar; tras 3 intentos se cancela. */
    private fun repreguntar() {
        reintentos++
        if (reintentos > 2) { cancelarFlujo("No recibí respuesta. Cancelé la operación; no se guardó nada."); return }
        if (fase == Fase.CONFIRMAR) hablar("No entendí. Diga sí para guardar, o no para cancelar.", escucharDespues = true)
        else hablar("No entendí. ¿Cómo se llama el producto?", escucharDespues = true)
    }

    private fun guardar() {
        val n = pendNombre; val p = pendPrecio
        fase = Fase.LIBRE; pendNombre = null; pendPrecio = null; reintentos = 0
        if (n == null || p == null) { hablar("No hay nada pendiente para guardar."); return }
        val id = db.insertar(n, p)
        if (id < 0) hablar("No pude guardar el producto. Intente de nuevo.")
        else hablar("Guardado. Producto número $id: $n, ${Catalogo.precioHablado(p)}.")
    }

    private fun leerLista() {
        val l = db.listar()
        if (l.isEmpty()) { hablar("Todavía no hay productos guardados."); return }
        hablar((if (l.size == 1) "Hay 1 producto guardado. " else "Hay ${l.size} productos guardados. ") +
                l.joinToString(". ") { "Número ${it.id}, ${it.nombre}, ${Catalogo.precioHablado(it.precio)}" } +
                ". Total, ${Catalogo.precioHablado(db.total())}.")
    }

    // ---------- Comandos de voz ----------
    private fun norm(s: String) = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()

    private fun interpretar(texto: String) {
        val t = norm(texto)
        if (fase == Fase.CONFIRMAR) { responderConfirmacion(t); return }
        if (fase == Fase.NOMBRE) { recibirNombre(texto, t); return }
        val busca = Regex("(?:busca|buscar|encuentra|donde esta)\\s+(?:el |la |los |las |un |una )?(.+)").find(t)
        when {
            Regex("\\b(lee|leer|lea)\\b.*\\b(precio|etiqueta)\\b|\\bprecio\\b|\\betiqueta\\b|cuanto (cuesta|vale|sale)").containsMatchIn(t) -> leerPrecio()
            Regex("\\blista\\b|que (he )?guardado|que llevo|productos guardados|\\btotal\\b").containsMatchIn(t) -> leerLista()
            Regex("que hay|que ves|que veo|que tengo|describe|mira").containsMatchIn(t) -> pedirUna = true
            busca != null -> { buscando = busca.groupValues[1].trim(); auto = true
                runOnUiThread { bAuto.text = "Detener automático" }
                hablar("Buscando ${busca.groupValues[1].trim()}. Mueva despacio la cámara.") }
            Regex("automatico|continuo|activa").containsMatchIn(t) -> if (!auto) alternarAuto()
            Regex("detener|deten|parar|para|basta|silencio").containsMatchIn(t) -> { tts?.stop(); if (auto) alternarAuto() }
            Regex("repite|repetir|otra vez").containsMatchIn(t) -> hablar(ultimoTexto)
            Regex("ayuda|opciones|comandos").containsMatchIn(t) -> ayuda()
            else -> hablar("No entendí $texto. Diga ayuda para escuchar las opciones.")
        }
    }

    private fun intentoVoz() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-PE")
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Diga un comando")

    private fun escucharConDialogo() {
        try { dictado.launch(intentoVoz()) }
        catch (e: ActivityNotFoundException) {
            hablar("Este teléfono no tiene servicio de reconocimiento de voz. Instale o active la aplicación de Google y vuelva a intentar.")
        }
    }

    private fun escuchar() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permisoMic.launch(Manifest.permission.RECORD_AUDIO); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { escucharConDialogo(); return }
        tts?.stop()
        reconocedor?.destroy()
        reconocedor = SpeechRecognizer.createSpeechRecognizer(this).also { rec ->
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onResults(r: android.os.Bundle?) {
                    val l = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    if (!l.isNullOrEmpty()) interpretar(l[0])
                    else if (fase != Fase.LIBRE) repreguntar() else hablar("No escuché nada. Intente de nuevo.")
                }
                override fun onError(error: Int) {
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            if (fase != Fase.LIBRE) repreguntar() else hablar("No escuché nada. Intente de nuevo.")
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> permisoMic.launch(Manifest.permission.RECORD_AUDIO)
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                            hablar("No hay internet para reconocer la voz. Conéctese e intente de nuevo.")
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> hablar("El reconocimiento está ocupado. Intente de nuevo.")
                        else -> {   // 5 cliente, 3 audio, 12/13 idioma no disponible, etc.: se prueba con la ventana de Google
                            mostrar("Error de voz código $error")
                            escucharConDialogo()
                        }
                    }
                }
                override fun onReadyForSpeech(p: android.os.Bundle?) { mostrar("Escuchando…") }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(p: android.os.Bundle?) {}
                override fun onEvent(t: Int, p: android.os.Bundle?) {}
            })
            rec.startListening(intentoVoz())
        }
    }

    // Tecla de bajar volumen = hablar (útil sin ver la pantalla)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { escuchar(); return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        super.onDestroy()
        reconocedor?.destroy(); tts?.shutdown(); detector?.cerrar(); ocr.cerrar(); db.close(); hiloCamara.shutdown(); hiloFoto.shutdown()
    }

    companion object {
        /** Nombre de la clase del modelo propio que marca la etiqueta de precio (cuando se entrene con el dataset local). */
        const val ETIQUETA_PRECIO = "Etiqueta_Precio"
    }
}
