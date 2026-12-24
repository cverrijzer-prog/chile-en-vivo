package cl.srplex.music

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.Gravity
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject

/**
 * Sr. Plex Music para Android TV.
 * Muestra la página de Music del servidor (PC de Plex) en modo TV y le agrega lo que solo
 * la app tiene: el sonido nativo (sigue con la pantalla apagada), los botones del control,
 * el micrófono del control, la dirección automática (casa / Tailscale / internet) y la actualización.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val prefs by lazy { getSharedPreferences("music", MODE_PRIVATE) }
    private val principal = Handler(Looper.getMainLooper())
    private var reconocedor: SpeechRecognizer? = null
    private var cargaFallida = false
    private var cargaLista = false
    private lateinit var portada: LinearLayout
    private lateinit var portadaTexto: TextView
    private val tiempoLimite = Runnable {
        if (!cargaLista && !cargaFallida) {
            cargaFallida = true
            web.stopLoading()
            mostrarError("El servidor no respondió en 15 segundos.")
        }
    }

    /** Dirección fija elegida a mano (vacía = automática). */
    private val servidor: String get() = prefs.getString("servidor", "").orEmpty()
    /** Dirección en uso. */
    private var base = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0f1620"))
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.setSupportMultipleWindows(false)
            settings.userAgentString = settings.userAgentString + " SrPlexMusicTV/" + BuildConfig.VERSION_NAME
            addJavascriptInterface(Puente(), "SrPlex")
            webChromeClient = WebChromeClient() // muestra los confirm() de la página como diálogos nativos
            webViewClient = Cliente()
        }
        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
        portadaTexto = TextView(this).apply {
            setTextColor(Color.parseColor("#93a1b2"))
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, 30, 0, 0)
        }
        portada = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#0f1620"))
            addView(ImageView(this@MainActivity).apply { setImageResource(R.mipmap.ic_srplex_music) },
                LinearLayout.LayoutParams(220, 220))
            addView(portadaTexto)
        }
        val raiz = FrameLayout(this)
        raiz.addView(web, FrameLayout.LayoutParams(-1, -1))
        raiz.addView(portada, FrameLayout.LayoutParams(-1, -1))
        setContentView(raiz)
        Motor.aviso = { j -> js2("srplexNativo", j.toString()) }
        Motor.alSiguiente = { principal.post { web.evaluateJavascript("window.siguiente && siguiente(true)", null) } }
        Motor.alAnterior = { principal.post { web.evaluateJavascript("window.anterior && anterior()", null) } }
        elegirDireccion()
        principal.postDelayed({ revisarActualizacion(avisarSiNoHay = false) }, 4000)
    }

    /** Prueba la casa, luego Tailscale y luego internet (Funnel); usa la primera que responda. */
    private fun elegirDireccion() {
        val fija = servidor
        portadaTexto.text = "Buscando el servidor…"
        Thread {
            val candidatas = (if (fija.isNotBlank()) listOf(fija) else emptyList()) + DIRECCIONES
            val buena = candidatas.distinct().firstOrNull { responde(it) }
            principal.post {
                if (buena == null) { base = candidatas.first(); mostrarError("Ninguna dirección respondió (casa, Tailscale ni internet).") }
                else { base = buena; cargar() }
            }
        }.start()
    }

    private fun responde(u: String): Boolean = runCatching {
        val c = java.net.URL("$u/api/usuarios/nombres").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 2500; c.readTimeout = 3500
        try { c.responseCode == 200 } finally { c.disconnect() }
    }.getOrDefault(false)

    private fun cargar() {
        cargaFallida = false
        cargaLista = false
        portadaTexto.text = "Conectando…\n${base.substringAfter("://")}"
        portada.visibility = View.VISIBLE
        principal.removeCallbacks(tiempoLimite)
        principal.postDelayed(tiempoLimite, 15_000)
        web.loadUrl("$base/music?tv=1")
        web.requestFocus()
    }

    // ───────────────────────── Servidor ─────────────────────────
    /**
     * IP (192.168.1.10 o 100.x.y.z) → http://IP:8090
     * Nombre (plex.tail203bf.ts.net) → https://nombre, sin puerto (dirección de Funnel)
     */
    private fun normalizar(texto: String): String {
        var t = texto.trim().trimEnd('/').replace(" ", "")
        if (t.isEmpty()) return ""
        if (t.startsWith("http://") || t.startsWith("https://")) return t
        val host = t.substringBefore(":").substringBefore("/")
        val esIp = Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(host)
        return if (esIp) { if (t.contains(":")) "http://$t" else "http://$t:8090" } else "https://$t"
    }

    private fun pedirServidor(primeraVez: Boolean) {
        val campo = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(servidor.removePrefix("http://").removePrefix("https://").removeSuffix(":8090"))
            hint = "Vacío = automática (casa, Tailscale o internet)"
            setSingleLine()
        }
        val ayuda = TextView(this).apply {
            text = "Déjalo vacío para que la app elija sola (casa → Tailscale → internet), " +
                "o escribe una dirección fija (IP del PC de Plex o plex.….ts.net)."
            setPadding(0, 0, 0, 20)
        }
        val caja = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(60, 30, 60, 10)
            addView(ayuda)
            addView(campo)
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Dirección del servidor")
            .setView(caja)
            .setPositiveButton("Guardar") { _, _ ->
                prefs.edit().putString("servidor", normalizar(campo.text.toString())).apply()
                elegirDireccion()
            }
            .setNegativeButton(if (primeraVez) "Salir" else "Cancelar") { _, _ -> if (primeraVez) finish() }
            .setCancelable(!primeraVez)
            .create()
        d.show()
        campo.requestFocus()
    }

    private fun mostrarError(detalle: String) {
        if (isFinishing) return
        principal.removeCallbacks(tiempoLimite)
        portadaTexto.text = "Sin conexión con el servidor"
        AlertDialog.Builder(this)
            .setTitle("No pude conectar con el servidor")
            .setMessage("Servidor: $base\n\n$detalle\n\nRevisa que el PC de Plex esté encendido y que el servidor de Sr. Plex esté corriendo.")
            .setPositiveButton("Reintentar") { _, _ -> elegirDireccion() }
            .setNeutralButton("Cambiar servidor") { _, _ -> pedirServidor(primeraVez = false) }
            .setNegativeButton("Salir") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private inner class Cliente : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url
            val propio = Uri.parse(base)
            val esServidor = url.host == propio.host && (url.port == propio.port || url.port == -1 && propio.port == -1)
            if (esServidor) return false
            // Enlaces a tiendas: se abren afuera (navegador o app de la tienda) si la TV tiene alguno
            try {
                startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: ActivityNotFoundException) {
                aviso("Esta TV no tiene navegador para abrir ese enlace.")
            }
            return true
        }

        override fun onPageFinished(view: WebView, url: String) {
            if (cargaFallida || url.startsWith("about:")) return
            cargaLista = true
            principal.removeCallbacks(tiempoLimite)
            portada.visibility = View.GONE
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame && !cargaFallida) {
                cargaFallida = true
                mostrarError(if (Build.VERSION.SDK_INT >= 23) error.description.toString() else "Error de conexión")
            }
        }
    }

    // ───────────────────────── Puente con la página ─────────────────────────
    private inner class Puente {
        @JavascriptInterface fun dictar() { principal.post { escuchar() } }
        @JavascriptInterface fun version(): String = BuildConfig.VERSION_NAME
        @JavascriptInterface fun cambiarServidor() { principal.post { pedirServidor(primeraVez = false) } }
        @JavascriptInterface fun buscarActualizacion() { principal.post { revisarActualizacion(avisarSiNoHay = true) } }
        @JavascriptInterface fun direccion(): String = base
        @JavascriptInterface fun salir() { principal.post { cerrar() } }
        // sonido nativo
        @JavascriptInterface fun tocar(url: String, titulo: String, artista: String, imagen: String, desde: Double) {
            principal.post {
                val abs = absoluta(url)
                val cookie = android.webkit.CookieManager.getInstance().getCookie(base).orEmpty()
                Motor.tocar(this@MainActivity, abs, if (abs.startsWith(base)) cookie else "", titulo, artista,
                    if (imagen.isBlank()) "" else absoluta(imagen), desde)
            }
        }
        @JavascriptInterface fun pausar() { principal.post { Motor.pausar() } }
        @JavascriptInterface fun seguir() { principal.post { Motor.seguir() } }
        @JavascriptInterface fun irA(seg: Double) { principal.post { Motor.irA(seg) } }
        @JavascriptInterface fun detener() { principal.post { Motor.detener() } }
        @JavascriptInterface fun volumen(v: Double) { principal.post { Motor.volumen(v) } }
        @JavascriptInterface fun sonido(json: String) { principal.post { Motor.aplicarSonido(json) } }
        @JavascriptInterface fun pantallaEncendida(si: Boolean) {
            principal.post { if (si) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                             else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        }
        // Spotify suena por su app oficial en esta TV
        @JavascriptInterface fun equipo(): String = (android.provider.Settings.Global.getString(contentResolver, "device_name")
            ?: Build.MODEL).orEmpty()
        @JavascriptInterface fun abrirSpotify(): Boolean {
            val pkg = listOf("com.spotify.tv.android", "com.spotify.music").firstOrNull {
                runCatching { packageManager.getPackageInfo(it, 0) }.isSuccess } ?: return false
            principal.post {
                runCatching { startActivity(packageManager.getLaunchIntentForPackage(pkg)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                principal.postDelayed({   // vuelve a Sr. Plex: Spotify queda abierto atrás, listo para sonar
                    startActivity(Intent(this@MainActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                }, 3500)
            }
            return true
        }
    }

    private fun absoluta(u: String): String = if (u.startsWith("http://") || u.startsWith("https://")) u else base + (if (u.startsWith("/")) u else "/$u")

    private fun js2(funcion: String, json: String) {
        web.evaluateJavascript("window.$funcion && window.$funcion($json)", null)
    }

    private fun js(funcion: String, texto: String) {
        web.evaluateJavascript("window.$funcion && window.$funcion(${JSONObject.quote(texto)})", null)
    }

    private fun aviso(texto: String) = Toast.makeText(this, texto, Toast.LENGTH_LONG).show()

    // ───────────────────────── Micrófono del control ─────────────────────────
    private fun escuchar() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { dictadoGoogle(); return }
        if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), PEDIR_MICROFONO)
            return
        }
        runCatching { reconocedor?.destroy() }
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        reconocedor = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onPartialResults(p: Bundle?) {
                p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { js("dictadoParcial", it) }
            }
            override fun onResults(p: Bundle?) {
                val frase = p?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                runCatching { r.destroy() }; reconocedor = null
                js("dictado", frase)
            }
            override fun onError(e: Int) {
                runCatching { r.destroy() }; reconocedor = null
                js("dictado", "")
                when (e) {
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> aviso("Falta el permiso de micrófono para Sr. Plex Music")
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> aviso("Sin conexión para entender la voz")
                }
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        runCatching { r.startListening(i) }.onFailure { js("dictado", ""); aviso("El dictado no partió. Escríbelo") }
    }

    /** Respaldo: la ventana de dictado de Google. */
    private fun dictadoGoogle() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "¿Qué quieres escuchar?")
        try { startActivityForResult(i, PEDIR_VOZ) }
        catch (e: Exception) { js("dictado", ""); aviso("Este equipo no tiene dictado por voz: escríbelo") }
    }

    @Deprecated("")
    override fun onActivityResult(codigo: Int, resultado: Int, datos: Intent?) {
        super.onActivityResult(codigo, resultado, datos)
        if (codigo != PEDIR_VOZ) return
        js("dictado", if (resultado == RESULT_OK) datos?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty() else "")
    }

    @Deprecated("")
    override fun onRequestPermissionsResult(codigo: Int, permisos: Array<out String>, resultados: IntArray) {
        super.onRequestPermissionsResult(codigo, permisos, resultados)
        if (codigo != PEDIR_MICROFONO) return
        if (resultados.firstOrNull() == PackageManager.PERMISSION_GRANTED) escuchar()
        else { js("dictado", ""); aviso("Sin permiso de micrófono: puedes escribir la búsqueda") }
    }

    // ───────────────────────── Teclas del control ─────────────────────────
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP) {
            when (e.keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    // en la portada: se cierra la app y se corta la música (también la de Spotify)
                    web.evaluateJavascript("window.atras ? window.atras() : false") { r -> if (r != "true") preguntarSalir() }
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    web.evaluateJavascript("window.alternarPlay && alternarPlay()", null); return true }
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    web.evaluateJavascript("window.siguiente && siguiente(true)", null); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    web.evaluateJavascript("window.anterior && anterior()", null); return true }
                KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST -> { escuchar(); return true }
                KeyEvent.KEYCODE_MENU -> {   // Menú: abre ⚙️ Ajustes de la página (ahí está «Salir» y la dirección)
                    web.evaluateJavascript("window.abrirAjustesTV ? (abrirAjustesTV(), true) : false") { r -> if (r != "true") pedirServidor(primeraVez = false) }
                    return true
                }
            }
        }
        if (e.keyCode in setOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND)) return true
        return super.dispatchKeyEvent(e)
    }

    // ───────────────────────── Actualización ─────────────────────────
    private fun revisarActualizacion(avisarSiNoHay: Boolean) {
        Thread {
            val nueva = runCatching { Actualizador.buscar() }.getOrNull()
            principal.post {
                if (isFinishing) return@post
                if (nueva == null || nueva.numero <= Actualizador.versionActual) {
                    if (avisarSiNoHay) aviso("Ya tienes la última versión (${BuildConfig.VERSION_NAME})")
                    return@post
                }
                AlertDialog.Builder(this)
                    .setTitle("Hay una versión nueva")
                    .setMessage("Tienes la ${BuildConfig.VERSION_NAME} y está disponible la ${Actualizador.nombreDe(nueva.numero)}.")
                    .setPositiveButton("Actualizar") { _, _ -> actualizar(nueva) }
                    .setNegativeButton("Después", null)
                    .show()
            }
        }.start()
    }

    private fun actualizar(v: Actualizador.Version) {
        if (!Actualizador.puedeInstalar(this)) {
            aviso("Permite que Sr. Plex Music instale apps y vuelve a intentarlo")
            Actualizador.pedirPermiso(this)
            return
        }
        aviso("Descargando la versión ${Actualizador.nombreDe(v.numero)}…")
        Thread {
            val apk = runCatching { Actualizador.descargar(this, v.urlApk) { } }.getOrNull()
            principal.post {
                if (apk == null) aviso("No se pudo descargar la actualización") else Actualizador.instalar(this, apk)
            }
        }.start()
    }

    override fun onPause() {
        // guarda la sesión (cookie) para no pedir el PIN cada vez
        android.webkit.CookieManager.getInstance().flush()
        super.onPause()
        web.resumeTimers()   // la página sigue llevando la cola aunque la app quede atrás
    }

    override fun onStop() {
        super.onStop()
        web.resumeTimers()
    }

    private fun preguntarSalir() {
        AlertDialog.Builder(this)
            .setTitle("¿Salir de Sr. Plex Music?")
            .setMessage("Se corta la música.")
            .setPositiveButton("Salir") { _, _ -> cerrar() }
            .setNegativeButton("Seguir escuchando", null)
            .show()
    }

    /** Cierra la app y corta todo lo que suena. */
    private fun cerrar() {
        Motor.detener()
        pausarSpotify()
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopService(Intent(this, Servicio::class.java))
        finishAndRemoveTask()
    }

    /** Spotify suena en su propia app: se le pide pausa a través del servidor. */
    private fun pausarSpotify() {
        if (base.isBlank()) return
        val cookie = android.webkit.CookieManager.getInstance().getCookie(base).orEmpty()
        Thread {
            runCatching {
                val c = java.net.URL("$base/music/api/spotify/control").openConnection() as java.net.HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 3000; c.readTimeout = 4000
                c.setRequestProperty("Content-Type", "application/json")
                if (cookie.isNotBlank()) c.setRequestProperty("Cookie", cookie)
                c.outputStream.use { it.write("""{"accion":"pausa"}""".toByteArray()) }
                c.responseCode; c.disconnect()
            }
        }.start()
    }

    override fun onDestroy() {
        Motor.aviso = null; Motor.alSiguiente = null; Motor.alAnterior = null
        Motor.detener()
        if (isFinishing) {   // también al cerrarla desde «recientes»
            pausarSpotify()
            stopService(Intent(this, Servicio::class.java))
        }
        runCatching { reconocedor?.destroy() }
        web.destroy()
        super.onDestroy()
    }

    companion object {
        /** casa → Tailscale → internet (Funnel) */
        private val DIRECCIONES = listOf("http://192.168.1.150:8090", "http://100.102.185.14:8090", "https://plex.tail203bf.ts.net")
        private const val PEDIR_MICROFONO = 4712
        private const val PEDIR_VOZ = 4713
    }
}
