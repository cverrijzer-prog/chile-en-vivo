package cl.srplex.fotos

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.bumptech.glide.request.target.CustomTarget
import com.bumptech.glide.request.transition.Transition
import org.json.JSONObject
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.util.VLCVideoLayout
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Sr. Plex Fotos: las fotos y videos de Immich (PC de Plex) en Android TV.
 *  - Inicio: presentación al azar, "Un día como hoy", años, personas, lugares y ajustes.
 *  - Grillas que se recorren con el control; OK abre la foto; ▶/⏯ o "Presentación" las pasa solas con música.
 *  - Solo lee: nunca borra ni cambia nada en Immich.
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val hilos = Executors.newFixedThreadPool(4)
    private lateinit var prefs: SharedPreferences
    private lateinit var capa: FrameLayout
    private lateinit var aviso: TextView
    private val pila = ArrayList<Pantalla>()
    private var api: Immich? = null
    /** Años por modo ("IMAGE" o "VIDEO"). */
    private val aniosCache = HashMap<String, List<Pair<Int, Int>>>()
    /** "IMAGE" = Fotos, "VIDEO" = Videos. Todo (línea de tiempo, años, personas, lugares) se ve por separado. */
    private var modo: String
        get() = prefs.getString("modo", "IMAGE") ?: "IMAGE"
        set(v) { prefs.edit().putString("modo", v).apply() }
    private val esVideo get() = modo == "VIDEO"
    private fun palabra() = if (esVideo) "videos" else "fotos"
    private fun conTipo(f: JSONObject) = JSONObject(f.toString()).put("type", modo)
    private fun aniosDe(i: Immich) = aniosCache[modo] ?: i.anios(modo).also { aniosCache[modo] = it }
    private var descargando = false
    private var radio: ExoPlayer? = null
    /** true mientras hay una presentación (la música suena solo ahí). */
    private var conMusica = false
    /** La última foto que se vio en la presentación: al volver, la grilla y el visor quedan en esa. */
    private var ultimaVista: String? = null
    private var conectando = false

    private val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    private val AZUL = 0xFF2F6FE0.toInt()

    // ================================================================ ciclo de vida

    /** Salir de verdad: la quita de recientes y cierra el proceso para liberar memoria. */
    private fun salirDelTodo() {
        finishAndRemoveTask()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 400)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val anterior = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { registrarFalla("La app se cerró por un error: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}") }
            anterior?.uncaughtException(t, e)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("ajustes", MODE_PRIVATE)
        val raiz = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        capa = FrameLayout(this)
        raiz.addView(capa, FrameLayout.LayoutParams(MATCH, MATCH))
        aviso = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = dp(8).toFloat() }
            visibility = View.GONE
        }
        raiz.addView(aviso, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(24), dp(20), dp(24), dp(20))
        })
        crearPanelesLado(raiz)
        ubicarAviso()
        setContentView(raiz)
        cargarRadios()
        handler.postDelayed({ buscarActualizacion(manual = false) }, 10_000)
        handler.postDelayed(anotarMemoria, 60_000L)
        handler.post(relojBanner)
        handler.postDelayed(actualizarClima, 4000)
    }

    override fun onStart() {
        super.onStart()
        if (api == null) conectar() else pila.lastOrNull()?.alEntrar()
        handler.removeCallbacks(vigilarDireccion)
        handler.postDelayed(vigilarDireccion, 5_000)
    }

    override fun onStop() {
        handler.removeCallbacks(vigilarDireccion)
        pila.lastOrNull()?.alSalir()
        detenerRadio()
        super.onStop()
    }

    override fun onDestroy() {
        pila.forEach { it.destruir() }
        hilos.shutdownNow()
        super.onDestroy()
    }

    // ================================================================ conexión

    private fun clave() = prefs.getString("clave", "") ?: ""
    private fun token() = prefs.getString("token", "") ?: ""
    /** Contraseña recién escrita en Ajustes: se usa una vez para entrar y no se guarda. */
    private var contrasenaPendiente: String? = null

    /**
     * Las direcciones del PC de Plex, de la más rápida a la más lenta:
     * casa (red local) → Tailscale (si la TV lo tiene activo) → Funnel (por internet, siempre funciona, más lento).
     */
    private fun direcciones(): List<String> = listOf("local", "remota", "funnel")
        .map { Immich.normalizar(prefs.getString(it, "") ?: "") }
        .filter { it.isNotBlank() }.distinct()

    private fun nombreDireccion(base: String): String = when (base) {
        Immich.normalizar(prefs.getString("local", "") ?: "") -> "en la casa"
        Immich.normalizar(prefs.getString("remota", "") ?: "") -> "por Tailscale"
        else -> "por internet (Funnel, más lento)"
    }

    /** Quien puso la dirección de Funnel en el campo de Tailscale: pasa a su propio campo. */
    private fun ordenarDirecciones() {
        val remota = prefs.getString("remota", "")?.trim().orEmpty()
        if (remota.startsWith("https://") && prefs.getString("funnel", "").isNullOrBlank())
            prefs.edit().putString("funnel", remota).putString("remota", "100.102.185.14").apply()
    }

    /**
     * Cada minuto revisa cuál es la dirección más rápida que responde. Si es otra (se cayó la actual,
     * o volviste a la casa), cambia sola sin cerrar lo que estás viendo.
     */
    private val vigilarDireccion: Runnable = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 60_000)
            val actual = api ?: return
            if (conectando) return
            thread {
                val mejor = direcciones().firstOrNull { Immich.responde(it) } ?: return@thread
                if (mejor == actual.base) return@thread
                val nuevo = runCatching {
                    Immich(mejor, clave(), token()).also {
                        it.probar()
                        it.conPareja = prefs.getBoolean("pareja", true) && it.hayPareja()
                        it.soloDe = prefs.getString("solo_de", "") ?: ""
                    }
                }.getOrNull() ?: return@thread
                runOnUiThread {
                    if (api !== actual) return@runOnUiThread
                    api = nuevo
                    mostrarAviso("Conectado ${nombreDireccion(mejor)}", 3000)
                    pila.lastOrNull()?.alEntrar()
                }
            }
        }
    }

    private fun conectar() {
        if (conectando) return
        ordenarDirecciones()
        val candidatas = direcciones()
        if ((clave().isBlank() && token().isBlank() && contrasenaPendiente == null) || candidatas.isEmpty()) {
            handler.post { abrirAjustes(primeraVez = true) }
            return
        }
        conectando = true
        mostrarAviso("Conectando con las fotos…", 0)
        thread {
            val base = candidatas.firstOrNull { Immich.responde(it) }
            var error: String? = null
            var nuevo: Immich? = null
            if (base == null) {
                error = "No encuentro Immich. ¿Está encendido el PC de Plex? Fuera de casa, revisa la dirección de Funnel en Ajustes."
            } else {
                val r = runCatching {
                    contrasenaPendiente?.let { pw ->
                        val t = Immich.entrar(base, prefs.getString("correo", "") ?: "", pw)
                        prefs.edit().putString("token", t).apply()
                    }
                    Immich(base, clave(), token()).also {
                        it.probar()
                        it.conPareja = prefs.getBoolean("pareja", true) && it.hayPareja()
                        it.soloDe = prefs.getString("solo_de", "") ?: ""
                    }
                }
                contrasenaPendiente = null
                if (r.isSuccess) nuevo = r.getOrNull()
                else {
                    val e = r.exceptionOrNull()
                    error = if (e is Immich.ErrorImmich && e.codigo == 401) "Immich no me dejó entrar. Revisa el correo y la contraseña en Ajustes."
                    else "Immich no respondió bien: ${e?.message}"
                }
            }
            runOnUiThread {
                conectando = false
                if (nuevo != null) {
                    api = nuevo
                    mostrarAviso("Conectado ${nombreDireccion(base!!)}", 2500)
                    if (pila.isEmpty()) abrir(PantallaInicio())
                } else {
                    mostrarAviso(error ?: "Error", 8000)
                    registrarFalla("Sin conexión con Immich: ${error ?: "error"}")
                    abrirAjustes(primeraVez = pila.isEmpty())
                }
            }
        }
    }

    // ================================================================ navegación entre pantallas

    abstract inner class Pantalla {
        abstract val vista: View
        open fun alEntrar() {}
        open fun alSalir() {}
        open fun destruir() {}
        /** Teclas del control. true = ya la usó. */
        open fun tecla(codigo: Int, evento: KeyEvent): Boolean = false
        /** Se abrió o cerró la vista nerd o la lista mini (el banner se esconde mientras estén a la vista). */
        open fun panelesCambiaron() {}
        /** Se eligió otra esquina para el banner. */
        open fun bannerMovido() {}
    }

    private fun abrir(p: Pantalla) {
        pila.lastOrNull()?.let { it.alSalir(); it.vista.visibility = View.GONE }
        pila.add(p)
        capa.addView(p.vista, FrameLayout.LayoutParams(MATCH, MATCH))
        p.alEntrar()
    }

    private fun volver() {
        if (pila.size <= 1) { confirmarSalida(); return }
        val p = pila.removeAt(pila.size - 1)
        p.alSalir()
        p.destruir()
        capa.removeView(p.vista)
        pila.last().vista.visibility = View.VISIBLE
        pila.last().alEntrar()
    }

    private fun confirmarSalida() {
        dialogo().setTitle("¿Salir de Sr. Plex Fotos?")
            .setPositiveButton("Salir") { _, _ -> salirDelTodo() }
            .setNegativeButton("Seguir viendo", null)
            .show().also { estiloMenu(it) }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        if (miniAbierta()) { teclaMini(event); return true }
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                val p = pila.lastOrNull()
                if (p == null || !p.tecla(k, event)) volver()
            }
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_SETTINGS) {
                // viendo una foto o video, el botón de menú ofrece "Más como este" (y desde ahí, Ajustes)
                val p = pila.lastOrNull()
                if (k == KeyEvent.KEYCODE_MENU && p is PantallaVisor) p.masComoEste()
                else if (k == KeyEvent.KEYCODE_MENU && p is PantallaPresentacion) p.masComoEste()
                else abrirAjustes(false)
                return true
            }
            // botón de búsqueda del control (si lo tiene): búsqueda por voz directa
            if (k == KeyEvent.KEYCODE_SEARCH && event.repeatCount == 0) { escucharBusqueda(); return true }
            if (pila.lastOrNull()?.tecla(k, event) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }

    // ================================================================ pantalla de inicio

    inner class PantallaInicio : Pantalla() {
        private val fondo = Fundido()
        private val raiz = FrameLayout(this@MainActivity)
        private val botonesModo = HashMap<String, View>()
        private var botonPresentacion: View? = null
        private var fotos: List<Foto> = emptyList()
        private var yaFueAAlbumes = false
        private var i = 0
        private val cambiar = object : Runnable {
            override fun run() {
                if (fotos.isNotEmpty()) {
                    val f = fotos[i % fotos.size]; i++
                    api?.let { fondo.mostrar(it.nitida(f)) }
                }
                handler.postDelayed(this, 12_000)
            }
        }
        override val vista: View = raiz

        init {
            raiz.addView(fondo.vista, FrameLayout.LayoutParams(MATCH, MATCH))
            raiz.addView(View(this@MainActivity).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x33000000, 0x66000000, 0xEE000000.toInt()))
            }, FrameLayout.LayoutParams(MATCH, MATCH))
            val columna = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(48), 0, dp(48), dp(36))
                clipChildren = false; clipToPadding = false
            }
            columna.addView(TextView(this@MainActivity).apply {
                text = "Sr. Plex Fotos"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 40f)
                typeface = Typeface.DEFAULT_BOLD
                setShadowLayer(8f, 0f, 2f, Color.BLACK)
            })
            columna.addView(TextView(this@MainActivity).apply {
                text = "Tus fotos y videos del PC de Plex"
                setTextColor(0xFFDDDDDD.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(0, 0, 0, dp(14))
            })
            val pestanas = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false; clipToPadding = false
                setPadding(dp(7), dp(4), 0, dp(6))
            }
            for ((m, t) in listOf("IMAGE" to "📷  Fotos", "VIDEO" to "🎬  Videos")) {
                val p = pestana(t) { elegirModo(m) }
                pestanas.addView(p, LinearLayout.LayoutParams(dp(150), dp(44)).apply { setMargins(0, 0, dp(14), 0) })
                botonesModo[m] = p
            }
            columna.addView(pestanas, LinearLayout.LayoutParams(WRAP, WRAP))
            // sin recortar: el botón con el foco crece un poco y su borde blanco tiene que verse entero
            val fila = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false; clipToPadding = false
                setPadding(0, dp(8), 0, dp(8))
            }
            raiz.clipChildren = false
            val opciones = listOf(
                "📽️" to "Presentación" to { abrir(PantallaPresentacion(null, 0)) },
                "🎞" to "Línea de tiempo" to { abrir(PantallaGrilla(if (esVideo) "Videos" else "Fotos", JSONObject(), mutableListOf(), conMeses = true)) },
                "📅" to "Un día como hoy" to { abrirUnDiaComoHoy() },
                "🗓" to "Años" to { abrir(PantallaGrupos("Años")) },
                "👤" to "Personas" to { abrir(PantallaGrupos("Personas")) },
                "📍" to "Lugares" to { abrir(PantallaGrupos("Lugares")) },
                "📁" to "Álbumes" to { abrir(PantallaGrupos("Álbumes")) },
                "🔍" to "Buscar" to { abrirBuscador() },
                "⚙" to "Ajustes" to { abrirAjustes(false) }
            )
            var primero: View? = null
            for ((textos, accion) in opciones) {
                val b = botonGrande(textos.first, textos.second) { accion() }
                if (textos.second == "Presentación") botonPresentacion = b
                if (primero == null) primero = b
                fila.addView(b, LinearLayout.LayoutParams(0, dp(78), 1f).apply { setMargins(dp(7), 0, dp(7), 0) })
            }
            columna.addView(fila, LinearLayout.LayoutParams(MATCH, WRAP))
            raiz.addView(columna, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
            marcarModo()
            val p = if (esVideo) fila.getChildAt(1) else primero
            p?.post { p.requestFocus() }
        }

        private fun elegirModo(m: String) {
            if (m == modo) return
            modo = m
            marcarModo()
            mostrarAviso(if (esVideo) "Viendo solo videos" else "Viendo solo fotos", 2000)
        }

        /** Pestaña elegida marcada; en Videos no hay presentación (es para fotos). */
        private fun marcarModo() {
            botonesModo.forEach { (m, v) -> v.isSelected = m == modo }
            botonPresentacion?.visibility = if (esVideo) View.GONE else View.VISIBLE
        }

        override fun alEntrar() {
            handler.removeCallbacks(cambiar)
            if (fotos.isEmpty()) hilos.execute {
                var l = runCatching { api?.azar(60) }.getOrNull().orEmpty()
                val sinPropias = l.isEmpty()
                if (sinPropias) l = runCatching { api?.azarDeAlbumes(60) }.getOrNull().orEmpty()
                runOnUiThread {
                    fotos = l; handler.removeCallbacks(cambiar); handler.post(cambiar)
                    // quien no tiene fotos propias (solo álbumes compartidos) parte directo en sus álbumes
                    if (sinPropias && !yaFueAAlbumes && pila.lastOrNull() === this) {
                        yaFueAAlbumes = true
                        abrir(PantallaGrupos("Álbumes"))
                    }
                }
            } else handler.post(cambiar)
        }

        override fun alSalir() { handler.removeCallbacks(cambiar) }
    }

    private fun abrirAlbum(g: Grupo) {
        val i = api ?: return
        mostrarAviso("Abriendo ${g.titulo}…", 0)
        hilos.execute {
            val r = runCatching { i.fotosAlbum(g.id) }
            runOnUiThread {
                r.onSuccess { l ->
                    if (l.isEmpty()) mostrarAviso("El álbum está vacío", 3000)
                    else { ocultarAviso(); abrir(PantallaGrilla(g.titulo, null, l.toMutableList(), l.size, conMeses = true, conAnios = false, mixto = true)) }
                }.onFailure { mostrarAviso("No se pudo abrir el álbum (${it.message})", 6000); registrarFalla("No se pudo abrir el álbum «${g.titulo}»: ${it.message}") }
            }
        }
    }

    private fun abrirUnDiaComoHoy() {
        val i = api ?: return
        mostrarAviso("Buscando ${palabra()} de un día como hoy…", 0)
        val tipo = modo
        hilos.execute {
            val anios = runCatching { aniosDe(i) }.getOrNull().orEmpty()
            val fotos = runCatching { i.unDiaComoHoy(anios.map { it.first }, tipo) }.getOrNull().orEmpty()
            runOnUiThread {
                if (fotos.isEmpty()) mostrarAviso("No hay ${palabra()} de un día como hoy en años anteriores", 5000)
                else {
                    ocultarAviso()
                    abrir(PantallaGrilla("Un día como hoy", null, fotos.toMutableList()))
                }
            }
        }
    }

    // ================================================================ buscador con inteligencia artificial
    //
    // Se dice o escribe una frase ("video de Amanda disfrazada de pollo"). La app saca de la frase:
    // las personas con nombre en Immich (Amanda), si es foto o video, y el resto ("disfrazada de pollo")
    // va a la búsqueda inteligente de Immich (CLIP), que corre en el PC de Plex.

    private val PEDIR_VOZ = 4711

    private fun abrirBuscador(textoInicial: String = "") {
        val campo = EditText(this).apply {
            setText(textoInicial); hint = "ej. video de Amanda disfrazada de pollo"; isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val caja = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(6), dp(24), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Describe lo que buscas: quién aparece, qué pasa, si es foto o video. 🎤 para dictarlo."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            addView(campo, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val d = dialogo().setTitle("🔍 Buscar con inteligencia artificial")
            .setView(caja)
            .setPositiveButton("Buscar") { _, _ -> buscarFrase(campo.text.toString()) }
            .setNeutralButton("🎤 Hablar") { _, _ -> escucharBusqueda() }
            .setNegativeButton("Cancelar", null)
            .show()
        estiloMenu(d)
        campo.setOnEditorActionListener { _, _, _ -> d.dismiss(); buscarFrase(campo.text.toString()); true }
        // escribiendo desde el celular no hay Enter: a los 3 s de dejar de escribir, busca solo
        val buscarSolo = Runnable {
            val t = campo.text.toString().trim()
            if (d.isShowing && t.length >= 3) { d.dismiss(); buscarFrase(t) }
        }
        campo.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                handler.removeCallbacks(buscarSolo)
                if ((s?.toString()?.trim()?.length ?: 0) >= 3) handler.postDelayed(buscarSolo, 3000)
            }
        })
        d.setOnDismissListener { handler.removeCallbacks(buscarSolo) }
    }

    private val PEDIR_MICROFONO = 4712
    private var reconocedor: android.speech.SpeechRecognizer? = null

    /**
     * Dictado con el micrófono del control, escuchando desde la propia app (como YouTube). La ventana genérica
     * de Google se queda esperando en algunas Shield; queda solo como respaldo.
     */
    private fun escucharBusqueda() {
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(this)) { dictadoGoogle(); return }
        if (android.os.Build.VERSION.SDK_INT >= 23 &&
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), PEDIR_MICROFONO)
            return
        }
        runCatching { reconocedor?.destroy() }
        val r = android.speech.SpeechRecognizer.createSpeechRecognizer(this)
        reconocedor = r
        r.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) { mostrarAviso("🎤 Escuchando… di qué buscas", 0) }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() { mostrarAviso("🎤 Entendiendo…", 0) }
            override fun onEvent(t: Int, p: Bundle?) {}
            override fun onPartialResults(p: Bundle?) {
                p?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let { mostrarAviso("🎤 «$it»", 0) }
            }
            override fun onResults(p: Bundle?) {
                val frase = p?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                runCatching { r.destroy() }; reconocedor = null
                if (frase.isNotBlank()) buscarFrase(frase) else { mostrarAviso("No te escuché. Inténtalo de nuevo o escríbelo", 4000) }
            }
            override fun onError(e: Int) {
                runCatching { r.destroy() }; reconocedor = null
                val msg = when (e) {
                    android.speech.SpeechRecognizer.ERROR_NO_MATCH, android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No te escuché. Inténtalo de nuevo o escríbelo"
                    android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Falta el permiso de micrófono para Sr. Plex Fotos"
                    android.speech.SpeechRecognizer.ERROR_NETWORK, android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Sin conexión para entender la voz"
                    else -> "El dictado no respondió (error $e). Escríbelo"
                }
                mostrarAviso(msg, 4000)
            }
        })
        val i = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
            .putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        mostrarAviso("🎤 Preparando el micrófono…", 0)
        runCatching { r.startListening(i) }.onFailure { mostrarAviso("El dictado no partió. Escríbelo", 4000) }
    }

    @Deprecated("")
    override fun onRequestPermissionsResult(codigo: Int, permisos: Array<out String>, resultados: IntArray) {
        super.onRequestPermissionsResult(codigo, permisos, resultados)
        if (codigo != PEDIR_MICROFONO) return
        if (resultados.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) escucharBusqueda()
        else mostrarAviso("Sin permiso de micrófono: puedes escribir la búsqueda", 5000)
    }

    /** Respaldo: la ventana de dictado de Google. */
    private fun dictadoGoogle() {
        val i = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "es-CL")
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "¿Qué foto o video buscas?")
        try { startActivityForResult(i, PEDIR_VOZ) }
        catch (e: Exception) { mostrarAviso("Este equipo no tiene dictado por voz: escríbelo", 4000); abrirBuscador() }
    }

    @Deprecated("")
    override fun onActivityResult(codigo: Int, resultado: Int, datos: android.content.Intent?) {
        super.onActivityResult(codigo, resultado, datos)
        if (codigo != PEDIR_VOZ || resultado != RESULT_OK) return
        val frase = datos?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        if (frase.isNotBlank()) buscarFrase(frase)
    }

    private fun sinTildes(t: String) = java.text.Normalizer.normalize(t.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")

    /** Palabras de relleno que no describen la imagen. */
    private val relleno = setOf("por", "favor", "busca", "buscar", "buscame", "busqueme", "encuentra", "encuentrame",
        "muestra", "muestrame", "quiero", "ver", "un", "una", "unos", "unas", "el", "la", "los", "las", "donde",
        "aparezca", "aparece", "aparecen", "aparezcan", "salga", "sale", "salen", "esta", "este", "esten",
        "video", "videos", "foto", "fotos", "fotografia", "fotografias", "imagen", "imagenes", "que", "hay")

    private fun buscarFrase(frase: String) {
        val i = api ?: return
        val f = frase.trim()
        if (f.isEmpty()) return
        mostrarAviso("🔍 Buscando «$f»…", 0)
        hilos.execute {
            val r = runCatching {
                val norm = sinTildes(f)
                val palabras = Regex("[a-z0-9ñ]+").findAll(norm).map { it.value }.toList()
                val tipo = when {
                    palabras.any { it.startsWith("video") } -> "VIDEO"
                    palabras.any { it.startsWith("foto") || it.startsWith("imagen") } -> "IMAGE"
                    else -> null
                }
                // personas nombradas en la frase (nombre completo o solo el primer nombre)
                val gente = runCatching { i.personas() }.getOrDefault(emptyList())
                val nombradas = gente.filter { g ->
                    val n = sinTildes(g.titulo).trim()
                    n.isNotEmpty() && (Regex("\\b${Regex.escape(n)}\\b").containsMatchIn(norm) ||
                        Regex("\\b${Regex.escape(n.substringBefore(' '))}\\b").containsMatchIn(norm))
                }
                val quitar = nombradas.flatMap { sinTildes(it.titulo).split(' ') }.toSet()
                var resto = palabras.filter { it !in quitar && it !in relleno }
                // conectores sueltos al principio ("de", "con", "y", "a") no describen nada
                while (resto.isNotEmpty() && resto.first() in setOf("de", "con", "y", "a", "en", "del", "al")) resto = resto.drop(1)
                val descripcion = resto.joinToString(" ")
                val ids = nombradas.mapNotNull { it.id.ifBlank { null } }
                val fotos = if (descripcion.isNotBlank()) i.buscarInteligente(descripcion, ids, tipo)
                    else if (ids.isNotEmpty()) {
                        val filtro = org.json.JSONObject().put("personIds", org.json.JSONArray(ids))
                        tipo?.let { filtro.put("type", it) }
                        i.buscar(filtro, 1, 200).first
                    } else emptyList()
                Triple(fotos, nombradas.map { it.titulo }, descripcion)
            }
            runOnUiThread {
                r.onFailure { mostrarAviso("No se pudo buscar: ${it.message?.take(80)}", 6000); anotarFallaBusqueda(f, it) }
                r.onSuccess { (fotos, nombres, descripcion) ->
                    if (fotos.isEmpty()) mostrarAviso("No encontré nada para «$f»", 5000)
                    else {
                        val partes = listOfNotNull(nombres.takeIf { it.isNotEmpty() }?.joinToString(", "), descripcion.ifBlank { null })
                        mostrarAviso("Encontré ${fotos.size}: los más parecidos primero", 4000)
                        abrir(PantallaGrilla("🔍 " + partes.joinToString(" · ").ifBlank { f }, null, fotos.toMutableList(), fotos.size, mixto = true))
                    }
                }
            }
        }
    }

    private fun anotarFallaBusqueda(frase: String, e: Throwable) {
        runCatching { registrarFalla("Búsqueda «$frase»: ${e.message?.take(150)}") }
    }

    // ================================================================ años, personas, lugares

    inner class PantallaGrupos(private val tipo: String) : Pantalla() {
        private val raiz = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        private val esAlbum = tipo == "Álbumes"
        private val titulo = encabezado(if (esAlbum) "Álbumes · cargando…" else "${if (esVideo) "Videos" else "Fotos"} · $tipo · cargando…")
        private val nombreTipo = if (esAlbum) "Fotos y videos" else if (esVideo) "Videos" else "Fotos"
        private val tipoMedio = modo
        private val lista = RecyclerView(this@MainActivity)
        private val grupos = mutableListOf<Grupo>()
        private val portadas = HashMap<String, String?>()
        private var posFoco = 0
        private val redonda = tipo == "Personas"
        override val vista: View = raiz

        private val adaptador = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = grupos.size
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder =
                object : RecyclerView.ViewHolder(fichaGrupo(redonda)) {}
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val g = grupos[pos]
                val ficha = h.itemView as FrameLayout
                val img = ficha.getChildAt(0) as ImageView
                val texto = ficha.getChildAt(2) as TextView
                texto.text = if (g.detalle.isNotBlank()) "${g.titulo}\n${g.detalle}" else g.titulo
                val portada = g.portada ?: portadas[g.titulo]
                if (portada != null) cargar(img, portada, redonda) else {
                    img.setImageDrawable(null)
                    if (!portadas.containsKey(g.titulo)) {
                        portadas[g.titulo] = null
                        hilos.execute {
                            val u = api?.portada(g.filtro)
                            runOnUiThread {
                                portadas[g.titulo] = u
                                val p = grupos.indexOf(g)
                                if (p >= 0 && u != null) notifyItemChanged(p)
                            }
                        }
                    }
                }
                ficha.setOnClickListener {
                    posFoco = pos
                    if (esAlbum) { abrirAlbum(g); return@setOnClickListener }
                    if (modo != tipoMedio) modo = tipoMedio
                    abrir(PantallaGrilla(g.titulo, g.filtro, mutableListOf(), g.cantidad))
                }
                ficha.setOnFocusChangeListener { v, f -> enfocar(v, f); if (f) posFoco = pos }
            }
        }

        init {
            raiz.addView(titulo)
            lista.layoutManager = GridLayoutManager(this@MainActivity, 5)
            lista.adapter = adaptador
            lista.setPadding(dp(36), dp(10), dp(36), dp(30))
            lista.clipToPadding = false
            lista.clipChildren = false
            raiz.clipChildren = false
            raiz.addView(lista, LinearLayout.LayoutParams(MATCH, 0, 1f))
            cargarGrupos()
        }

        private fun cargarGrupos() {
            val i = api ?: return
            hilos.execute {
                val r = runCatching {
                    when (tipo) {
                        "Álbumes" -> i.albumes().map { it.copy(detalle = it.detalle.replaceFirst(Regex("^\\d+"), "${miles(it.cantidad ?: 0)} fotos y videos")) }
                        "Años" -> aniosDe(i).map { (a, n) ->
                            Grupo(a.toString(), "${miles(n)} ${palabra()}", null, conTipo(i.filtroAnio(a)), cantidad = n)
                        }
                        else -> i.conCantidades(if (tipo == "Personas") i.personas(tipoMedio) else i.lugares(tipoMedio)).map {
                            it.copy(detalle = listOfNotNull(it.detalle.ifBlank { null }, it.cantidad?.let { n -> "${miles(n)} ${palabra()}" }).joinToString(" · "))
                        }
                    }
                }
                runOnUiThread {
                    r.onSuccess {
                        grupos.clear(); grupos.addAll(it)
                        adaptador.notifyDataSetChanged()
                        titulo.text = when {
                            it.isEmpty() && tipo == "Personas" && !esVideo -> "Fotos · Personas · ponles nombre en Immich (Explorar → Personas) para verlas aquí"
                            it.isEmpty() && esAlbum -> "Álbumes · todavía no hay álbumes (ni compartidos contigo)"
                            esAlbum -> "Álbumes · ${it.size}"
                            it.isEmpty() -> "$nombreTipo · $tipo · no hay nada todavía"
                            else -> "$nombreTipo · $tipo · ${it.size}"
                        }
                        enfocarPosicion(lista, 0)
                    }.onFailure { titulo.text = "$nombreTipo · $tipo · no se pudo cargar (${it.message})" }
                }
            }
        }

        override fun alEntrar() { enfocarPosicion(lista, posFoco) }
    }

    // ================================================================ grilla de fotos

    /**
     * Grilla de fotos. Con [conMeses] es la línea de tiempo: toda la biblioteca, de lo más nuevo a lo más
     * antiguo, con un título por cada mes.
     */
    inner class PantallaGrilla(
        private val nombre: String,
        filtroBase: JSONObject?,
        val fotos: MutableList<Foto>,
        private var total: Int? = null,
        private val conMeses: Boolean = false,
        /** Columna de años a la derecha (en la línea de tiempo; no en un álbum). */
        private val conAnios: Boolean = conMeses,
        /** Fotos y videos juntos (un álbum). */
        private val mixto: Boolean = false
    ) : Pantalla() {
        private val filtroInicial: JSONObject? = filtroBase?.let { conTipo(it) }
        private var filtro: JSONObject? = filtroInicial
        /** Columna de años a la derecha (solo en la línea de tiempo). */
        private val columnaAnios = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
        private val botonesAnio = LinkedHashMap<Int, TextView>()
        private var anioMarcado = 0
        private var cargas = 0
        private val unidad = if (mixto) "fotos y videos" else palabra()
        private val raiz = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
        private val titulo = encabezado(nombre)
        private val lista = RecyclerView(this@MainActivity)
        private var pagina = 0
        private var hayMas = filtro != null
        private var cargando = false
        /** Foto (índice en [fotos]) donde quedó el control. */
        var fotoFoco = 0
        /**
         * La foto a la que hay que volver, guardada por el visor. Al reaparecer la grilla, Android pone el foco
         * solo en la primera ficha que ve (y eso cambiaba fotoFoco a una anterior); esta no la toca nadie más.
         */
        var volverA: Int? = null
        override val vista: View = raiz
        private val columnas = 7
        private val alto = (resources.displayMetrics.widthPixels - dp(64)) / columnas * 3 / 4
        /** Lo que muestra la grilla: n ≥ 0 es la foto n; n < 0 es el título de mes número -n-1. */
        private val filas = ArrayList<Int>()
        private val meses = ArrayList<String>()
        private val filaDeFoto = ArrayList<Int>()
        private var ultimoMes = ""
        private var mesVisible = ""

        private val adaptador = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount() = filas.size
            override fun getItemViewType(pos: Int) = if (filas[pos] < 0) 1 else 0
            override fun onCreateViewHolder(p: ViewGroup, t: Int): RecyclerView.ViewHolder =
                object : RecyclerView.ViewHolder(if (t == 1) tituloMes() else fichaFoto(alto)) {}
            override fun onBindViewHolder(h: RecyclerView.ViewHolder, pos: Int) {
                val n = filas[pos]
                if (n < 0) { (h.itemView as TextView).text = meses[-n - 1]; return }
                val f = fotos[n]
                val ficha = h.itemView as FrameLayout
                cargar(ficha.getChildAt(0) as ImageView, api?.miniatura(f.id))
                ficha.getChildAt(1).visibility = if (f.video) View.VISIBLE else View.GONE
                ficha.setOnClickListener { fotoFoco = n; abrir(PantallaVisor(this@PantallaGrilla, n)) }
                ficha.setOnLongClickListener { fotoFoco = n; abrir(PantallaPresentacion(fotos, n)); true }
                ficha.setOnFocusChangeListener { v, foco -> enfocar(v, foco); if (foco) { fotoFoco = n; mostrarMes(n) } }
                // ↓ / ↑: siempre a la foto más cercana de la fila siguiente (aunque sea más corta o haya un mes
                // entremedio). Nunca salta al menú de años (a ese se entra con →).
                ficha.setOnKeyListener { _, codigo, ev ->
                    if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (codigo) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> { moverVertical(filaDeFoto[n], true); true }
                        KeyEvent.KEYCODE_DPAD_UP -> moverVertical(filaDeFoto[n], false)
                        else -> false
                    }
                }
                if (n >= fotos.size - 60) cargarMas()
            }
        }

        init {
            raiz.addView(titulo)
            lista.layoutManager = GridLayoutManager(this@MainActivity, columnas).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(pos: Int) = if (filas.getOrNull(pos)?.let { it < 0 } == true) columnas else 1
                }
            }
            lista.adapter = adaptador
            lista.setPadding(dp(36), dp(10), dp(36), dp(30))
            lista.clipToPadding = false
            lista.clipChildren = false
            lista.setItemViewCacheSize(40)
            if (conAnios) {
                val cuerpo = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
                cuerpo.addView(lista, LinearLayout.LayoutParams(0, MATCH, 1f))
                cuerpo.addView(android.widget.ScrollView(this@MainActivity).apply {
                    isVerticalScrollBarEnabled = false
                    setPadding(0, dp(6), dp(24), dp(24)); clipToPadding = false
                    addView(columnaAnios)
                }, LinearLayout.LayoutParams(dp(104), MATCH))
                raiz.addView(cuerpo, LinearLayout.LayoutParams(MATCH, 0, 1f))
                cargarAnios()
            } else raiz.addView(lista, LinearLayout.LayoutParams(MATCH, 0, 1f))
            agregarFilas(0)
            actualizarTitulo()
            if (filtro != null) cargarMas() else enfocarPosicion(lista, 0)
            if (total == null && filtro != null) hilos.execute {
                val t = filtroInicial?.let { api?.total(it) }
                if (t != null) runOnUiThread { total = t; actualizarTitulo() }
            }
        }

        private fun mesDe(f: Foto): String {
            val nombres = listOf("Enero", "Febrero", "Marzo", "Abril", "Mayo", "Junio", "Julio", "Agosto",
                "Septiembre", "Octubre", "Noviembre", "Diciembre")
            val m = f.fecha.drop(5).take(2).toIntOrNull() ?: return f.fecha.take(4)
            return if (m in 1..12) "${nombres[m - 1]} ${f.fecha.take(4)}" else f.fecha.take(4)
        }

        private fun agregarFilas(desde: Int) {
            for (n in desde until fotos.size) {
                if (conMeses) {
                    val m = mesDe(fotos[n])
                    if (m != ultimoMes) { ultimoMes = m; meses.add(m); filas.add(-meses.size) }
                }
                filaDeFoto.add(filas.size)
                filas.add(n)
            }
        }

        /** Primera y última+1 posición (en «filas») del mes donde está p (sin el título). */
        private fun tramo(p: Int): Pair<Int, Int> {
            var ini = p
            while (ini > 0 && filas[ini - 1] >= 0) ini--
            var fin = p
            while (fin < filas.size && filas[fin] >= 0) fin++
            return ini to fin
        }

        /** Mueve el foco una fila abajo o arriba, a la misma columna o la más cercana. Devuelve si lo hizo. */
        private fun moverVertical(p: Int, abajo: Boolean): Boolean {
            if (p !in filas.indices) return false
            val (ini, fin) = tramo(p)
            val col = (p - ini) % columnas
            val inicioFila = p - col
            val destino: Int? = if (abajo) {
                if (inicioFila + columnas < fin) minOf(inicioFila + columnas + col, fin - 1)
                else {
                    // mes siguiente: después del título
                    var sig = fin
                    while (sig < filas.size && filas[sig] < 0) sig++
                    if (sig < filas.size) { val (i2, f2) = tramo(sig); minOf(i2 + col, f2 - 1) } else null
                }
            } else {
                if (inicioFila > ini) inicioFila - columnas + col
                else {
                    // mes anterior: su última fila
                    var ant = ini - 1
                    while (ant >= 0 && filas[ant] < 0) ant--
                    if (ant >= 0) {
                        val (i2, f2) = tramo(ant)
                        val ultimaFila = i2 + ((f2 - i2 - 1) / columnas) * columnas
                        minOf(ultimaFila + col, f2 - 1)
                    } else null
                }
            }
            if (destino == null) {
                if (abajo) cargarMas()   // abajo todavía no hay nada: se queda donde está mientras carga
                return abajo
            }
            val h = lista.findViewHolderForAdapterPosition(destino)
            if (h != null && h.itemView.isShown) {
                h.itemView.requestFocus()
                lista.smoothScrollBy(0, 0)
            } else enfocarPosicion(lista, destino)
            return true
        }

        private fun mostrarMes(n: Int) {
            if (!conMeses) return
            val m = mesDe(fotos[n])
            if (m != mesVisible) { mesVisible = m; actualizarTitulo() }
            fotos[n].fecha.take(4).toIntOrNull()?.let { marcarAnio(it) }
        }

        private fun cargarAnios() {
            val i = api ?: return
            hilos.execute {
                val l = runCatching { aniosDe(i) }.getOrNull().orEmpty()
                runOnUiThread {
                    for ((a, _) in l) {
                        val b = TextView(this@MainActivity).apply {
                            text = a.toString()
                            gravity = Gravity.CENTER
                            setTextColor(0xFFBBBBBB.toInt())
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                            setPadding(0, dp(7), 0, dp(7))
                            isFocusable = true; isClickable = true
                            background = fondoOpcion()
                            setOnClickListener { saltarA(a) }
                        }
                        columnaAnios.addView(b, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
                        botonesAnio[a] = b
                    }
                    val a = anioMarcado.takeIf { it != 0 } ?: fotos.firstOrNull()?.fecha?.take(4)?.toIntOrNull()
                    anioMarcado = 0
                    a?.let { marcarAnio(it) }
                }
            }
        }

        private fun marcarAnio(a: Int) {
            if (a == anioMarcado) return
            botonesAnio[anioMarcado]?.apply { setTextColor(0xFFBBBBBB.toInt()); typeface = Typeface.DEFAULT }
            anioMarcado = a
            botonesAnio[a]?.apply { setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD }
        }

        /** Vuelve a cargar la línea de tiempo partiendo en diciembre de ese año. */
        private fun saltarA(anio: Int) {
            filtro = JSONObject((filtroInicial ?: JSONObject()).toString())
                .put("takenBefore", "${anio + 1}-01-01T00:00:00.000Z")
            fotos.clear(); filas.clear(); meses.clear(); filaDeFoto.clear()
            ultimoMes = ""; mesVisible = ""
            pagina = 0; hayMas = true; cargando = false; fotoFoco = 0
            adaptador.notifyDataSetChanged()
            marcarAnio(anio)
            titulo.text = "$nombre · cargando $anio…"
            cargarMas()
        }

        private fun actualizarTitulo() {
            val cuenta = total?.let { "${miles(it)} $unidad" }
                ?: if (hayMas) "${miles(fotos.size)}+" else "${miles(fotos.size)} $unidad"
            val mes = if (conMeses && mesVisible.isNotEmpty()) "   ·   $mesVisible" else ""
            titulo.text = "$nombre · $cuenta$mes"
        }

        private fun cargarMas() {
            val i = api ?: return
            val f = filtro
            if (cargando || !hayMas || f == null) return
            cargando = true
            val siguiente = pagina + 1
            val generacion = ++cargas
            hilos.execute {
                val r = runCatching { i.buscar(f, siguiente, if (conMeses) 400 else 200) }
                runOnUiThread {
                    if (generacion != cargas) return@runOnUiThread   // llegó tarde: ya se saltó a otro año
                    cargando = false
                    r.onSuccess { (nuevas, mas) ->
                        val antes = fotos.size
                        val filasAntes = filas.size
                        fotos.addAll(nuevas)
                        agregarFilas(antes)
                        pagina = siguiente
                        hayMas = mas && nuevas.isNotEmpty()
                        adaptador.notifyItemRangeInserted(filasAntes, filas.size - filasAntes)
                        if (!hayMas && total == null) total = fotos.size
                        actualizarTitulo()
                        if (antes == 0) {
                            if (fotos.isEmpty()) titulo.text = "$nombre · no hay $unidad"
                            enfocarPosicion(lista, filaDeFoto.firstOrNull() ?: 0)
                        }
                    }.onFailure {
                        hayMas = false
                        titulo.text = "$nombre · no se pudo cargar (${it.message})"
                    }
                }
            }
        }

        override fun tecla(codigo: Int, evento: KeyEvent): Boolean {
            if (codigo == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || codigo == KeyEvent.KEYCODE_MEDIA_PLAY) {
                if (fotos.isNotEmpty()) abrir(PantallaPresentacion(fotos, fotoFoco))
                return true
            }
            return false
        }

        override fun alEntrar() {
            volverA?.let { fotoFoco = it }
            volverA = null
            ultimaVista?.let { id -> fotos.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { fotoFoco = it } }
            ultimaVista = null
            enfocarPosicion(lista, filaDeFoto.getOrNull(fotoFoco) ?: 0)
        }
    }

    // ================================================================ visor: una foto o video a pantalla completa

    inner class PantallaVisor(private val grilla: PantallaGrilla, private var i: Int) : Pantalla() {
        private val raiz = FrameLayout(this@MainActivity).apply { setBackgroundColor(Color.BLACK) }
        private val imagen = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val reproductor = PlayerView(this@MainActivity).apply {
            useController = false
            setShutterBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        private val info = TextView(this@MainActivity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(dp(32), dp(16), dp(32), dp(24))
        }
        private val capaVlc = VLCVideoLayout(this@MainActivity).apply { visibility = View.GONE }
        private val banner = Banner()
        private fun ponerRes(texto: String?) = banner.ponerRes(texto)
        // línea de tiempo del video: minuto actual, barra y duración total
        private val tiempoActual = textoTiempo()
        private val tiempoTotal = textoTiempo()
        private val barraTiempo = android.widget.ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(AZUL)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x55FFFFFF)
        }
        private val pausaIcono = TextView(this@MainActivity).apply {
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); setPadding(0, 0, dp(14), 0)
        }
        private val panelTiempo = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(40), dp(40), dp(40), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xCC000000.toInt()))
            visibility = View.GONE
            addView(pausaIcono)
            addView(tiempoActual)
            addView(barraTiempo, LinearLayout.LayoutParams(0, dp(6), 1f).apply { setMargins(dp(16), 0, dp(16), 0) })
            addView(tiempoTotal)
        }
        private var sonando = true
        private var verTiempoHasta = 0L
        private val actualizarTiempo = object : Runnable {
            override fun run() {
                val v = video ?: run { panelTiempo.visibility = View.GONE; return }
                val pos = v.posicion(); val dur = v.duracion()
                tiempoActual.text = reloj(pos)
                tiempoTotal.text = if (dur > 0) reloj(dur) else "--:--"
                barraTiempo.progress = if (dur > 0) (pos * 1000 / dur).toInt() else 0
                pausaIcono.text = if (sonando) "▶" else "⏸"
                // se ve en pausa, al adelantar y los primeros segundos; mientras corre se esconde
                panelTiempo.visibility = if (!sonando || System.currentTimeMillis() < verTiempoHasta) View.VISIBLE else View.GONE
                handler.postDelayed(this, 300)
            }
        }
        private fun verTiempo(ms: Long = 4000) {
            verTiempoHasta = System.currentTimeMillis() + ms
            handler.removeCallbacks(actualizarTiempo); handler.post(actualizarTiempo)
        }
        private var video: Reproduccion? = null
        private val ocultarInfo = Runnable { info.animate().alpha(0f).setDuration(600).start() }
        override val vista: View = raiz
        private val fotos get() = grilla.fotos

        init {
            raiz.addView(imagen, FrameLayout.LayoutParams(MATCH, MATCH))
            raiz.addView(reproductor, FrameLayout.LayoutParams(MATCH, MATCH))
            raiz.addView(capaVlc, FrameLayout.LayoutParams(MATCH, MATCH))
            raiz.addView(panelTiempo, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
            raiz.addView(banner.vista, banner.ubicacion())
            raiz.addView(info, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
            raiz.isFocusable = true
            mostrar()
        }

        private fun mostrar() {
            detenerVideo()
            if (fotos.isEmpty()) return
            i = i.coerceIn(0, fotos.size - 1)
            grilla.fotoFoco = i
            grilla.volverA = i
            val f = fotos[i]
            val a = api ?: return
            pedirGrande(a.nitida(f)).into(imagen)
            // deja listas la anterior y la siguiente
            for (d in listOf(1, -1)) fotos.getOrNull(i + d)?.let {
                pedirGrande(a.nitida(it)).preload(anchoPantalla, altoPantalla)
            }
            // fecha, lugar y resolución en el recuadro de arriba (los videos ponen su resolución apenas se sabe)
            banner.mostrar(f)
            refrescarNerd(f)
            info.text = "${i + 1} de ${fotos.size}" + if (f.video) "\n🎬 ◀ ▶ retroceder o adelantar · OK pausa · Atrás volver" else "\nOK: presentación · ▶ detalles · ◀ lista"
            info.alpha = 1f
            handler.removeCallbacks(ocultarInfo)
            handler.postDelayed(ocultarInfo, 5000)
            if (f.video) reproducirVideo()   // al elegir un video, parte solo
        }

        private fun reproducirVideo() {
            val a = api ?: return
            val f = fotos.getOrNull(i) ?: return
            ProxyVideo.base = a.base
            ProxyVideo.cabeceras = a.cabeceras
            when (reproductorElegido()) {
                "externo" -> {
                    // otra app (VLC, Kodi, MX Player…): Android pregunta cuál la primera vez
                    val intento = android.content.Intent(android.content.Intent.ACTION_VIEW)
                        .setDataAndType(Uri.parse(ProxyVideo.url(f.id)), "video/*")
                        .putExtra("title", f.fecha.take(10))
                    try { startActivity(intento) }
                    catch (e: Exception) { mostrarAviso("No hay otra app de video instalada. Instala VLC desde Google Play o elige otro reproductor en Ajustes.", 7000) }
                    return
                }
                "vlc" -> {
                    capaVlc.visibility = View.VISIBLE
                    video = ReproduccionVlc(capaVlc, ProxyVideo.url(f.id)) { runOnUiThread { detenerVideo() } }
                }
                else -> {
                    val fuente = DefaultHttpDataSource.Factory().setDefaultRequestProperties(a.cabeceras)
                    val p = ExoPlayer.Builder(this@MainActivity)
                        .setMediaSourceFactory(DefaultMediaSourceFactory(this@MainActivity).setDataSourceFactory(fuente))
                        .build()
                    // el archivo ORIGINAL (calidad completa), a través del servidorcito de la app
                    p.setMediaItem(MediaItem.fromUri(Uri.parse(ProxyVideo.url(f.id))))
                    p.volume = 1f
                    p.prepare()
                    p.playWhenReady = true
                    var hayImagen = false
                    val esteVideo = f.id
                    // Si el reproductor de Android no sabe mostrar la imagen de este video (formatos antiguos o
                    // raros: solo se escucharía), se pasa solo a VLC, que abre casi todo.
                    fun aVlc(motivo: String) {
                        if (video !is ReproduccionExo || fotos.getOrNull(i)?.id != esteVideo) return
                        val pos = p.currentPosition
                        video?.liberar(); video = null
                        reproductor.player = null
                        reproductor.visibility = View.GONE
                        capaVlc.visibility = View.VISIBLE
                        val v = ReproduccionVlc(capaVlc, ProxyVideo.url(esteVideo)) { runOnUiThread { detenerVideo() } }
                        if (pos > 1000) handler.postDelayed({ if (video === v) v.saltar(pos) }, 800)
                        video = v
                        mostrarAviso("Este video se abrió con VLC ($motivo)", 3000)
                        registrarCorte("Video del ${fechaBonita(f.fecha)} se pasó a VLC: $motivo")
                    }
                    p.addListener(object : Player.Listener {
                        override fun onPlaybackStateChanged(estado: Int) {
                            if (estado == Player.STATE_ENDED) detenerVideo()
                        }
                        override fun onRenderedFirstFrame() { hayImagen = true }
                        override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                            val grupos = tracks.groups.filter { it.type == androidx.media3.common.C.TRACK_TYPE_VIDEO }
                            if (grupos.isNotEmpty() && grupos.none { it.isSupported }) aVlc("formato de imagen no compatible")
                        }
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) { aVlc("error del reproductor") }
                    })
                    // si a los 5 s suena pero no se ha visto ninguna imagen, también se pasa a VLC
                    handler.postDelayed({ if (!hayImagen && p.isPlaying) aVlc("no mostraba imagen") }, 5000)
                    reproductor.player = p
                    reproductor.visibility = View.VISIBLE
                    video = ReproduccionExo(p)
                }
            }
            pausarRadioPorVideo(true)
            handler.removeCallbacks(ocultarInfo)
            handler.postDelayed(ocultarInfo, 3500)
            sonando = true
            verTiempo(5000)
            // a los pocos segundos muestra la resolución real del video (para saber si el original es de buena calidad)
            fun calidad(intento: Int) {
                val v = video ?: return
                val d = v.descripcion()
                if (d != null) ponerRes(d.removeSuffix(" · original"))
                else if (intento < 8) handler.postDelayed({ if (video === v) calidad(intento + 1) }, 700)
            }
            handler.postDelayed({ calidad(0) }, 1500)
        }

        private fun detenerVideo() {
            video?.liberar()
            video = null
            reproductor.player = null
            reproductor.visibility = View.GONE
            capaVlc.visibility = View.GONE
            handler.removeCallbacks(actualizarTiempo)
            panelTiempo.visibility = View.GONE
            pausarRadioPorVideo(false)
        }

        override fun tecla(codigo: Int, evento: KeyEvent): Boolean {
            val v = video
            if (v != null) {
                when (codigo) {
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> return false   // sale del visor de una vez
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                        sonando = v.alternar(); verTiempo(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { v.saltar(10_000); verTiempo(); return true }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { v.saltar(-10_000); verTiempo(); return true }
                    // ▲ ▼ en un video: vista nerd (◀ ▶ siguen adelantando y retrocediendo)
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { alternarNerd(fotos.getOrNull(i)); return true }
                }
                return false
            }
            when (codigo) {
                // → vista nerd · ← lista mini (en videos, ← → siguen retrocediendo y adelantando)
                KeyEvent.KEYCODE_DPAD_RIGHT -> { alternarNerd(fotos.getOrNull(i)); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { abrirMini(fotos, i) { n -> i = n; mostrar() }; return true }
                // abajo = siguiente y arriba = anterior
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    if (i < fotos.size - 1) { i++; mostrar() } else mostrarAviso("Es la última", 1500)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    if (i > 0) { i--; mostrar() } else mostrarAviso("Es la primera", 1500)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> {
                    val f = fotos.getOrNull(i) ?: return true
                    if (f.video && codigo != KeyEvent.KEYCODE_MEDIA_PLAY) reproducirVideo()
                    else abrir(PantallaPresentacion(fotos, i))
                    return true
                }
            }
            return false
        }

        override fun alEntrar() {
            // si se vuelve de una presentación, queda en la última foto que se mostró
            ultimaVista?.let { id ->
                val n = fotos.indexOfFirst { it.id == id }
                if (n >= 0 && n != i) { i = n; mostrar() }
            }
            ultimaVista = null
            raiz.requestFocus()
        }
        override fun alSalir() { detenerVideo(); handler.removeCallbacks(ocultarInfo); cerrarPaneles() }
        override fun destruir() { detenerVideo() }
        override fun panelesCambiaron() { banner.vista.visibility = if (panelesVisibles()) View.INVISIBLE else View.VISIBLE }
        override fun bannerMovido() = banner.reubicar()

        /** Botón de menú en el visor: buscar más del mismo lugar, parecidos o del mismo día. */
        fun masComoEste() { fotos.getOrNull(i)?.let { menuMasComoEste(it) } }
    }

    /**
     * «Más como este» para una foto o video (desde el visor o la presentación). [alCerrar] corre si se cierra
     * sin elegir nada (la presentación sigue).
     */
    private fun menuMasComoEste(f: Foto, alCerrar: (() -> Unit)? = null) {
        var eligio = false
        val opciones = listOf(
            "📍 Mismo lugar" to { elegirTipo(f) { t -> buscarMismoLugar(f, t) } },
            "🧠 Parecidos (IA)" to { elegirTipo(f) { t -> buscarParecidos(f, t) } },
            "📅 Mismo día" to { elegirTipo(f) { t -> buscarMismoDia(f, t) } },
            "⚙ Ajustes" to { abrirAjustes(false) }
        )
        dialogo().setTitle("🔍 Más como " + if (f.video) "este video" else "esta foto")
            .setItems(opciones.map { it.first }.toTypedArray()) { _, n -> eligio = true; opciones[n].second() }
            .setNegativeButton("Cerrar", null)
            .setOnDismissListener { if (!eligio) alCerrar?.invoke() }
            .show().also { estiloMenu(it); ajustarAncho(it) }
    }

    // ================================================================ "más como este" (desde el visor)

    /** Pregunta qué buscar: solo videos, solo fotos o todo (desde una foto o un video). */
    private fun elegirTipo(f: Foto, luego: (String?) -> Unit) {
        val tipos = if (f.video) listOf("🎬 Solo videos" to "VIDEO", "📷🎬 Fotos y videos" to null)
            else listOf("🎬 Solo videos" to "VIDEO", "📷 Solo fotos" to "IMAGE", "📷🎬 Todo" to null)
        dialogo().setTitle("¿Qué buscar?")
            .setItems(tipos.map { it.first }.toTypedArray()) { _, n -> luego(tipos[n].second) }
            .setNegativeButton("Cancelar", null)
            .show().also { estiloMenu(it); ajustarAncho(it) }
    }

    /** Busca en segundo plano y abre el resultado en una grilla. */
    private fun buscarYMostrar(aviso: String, titulo: String, tipo: String?, buscar: (Immich) -> List<Foto>) {
        val i = api ?: return
        mostrarAviso(aviso, 0)
        hilos.execute {
            val r = runCatching { buscar(i) }
            runOnUiThread {
                r.onFailure { mostrarAviso(it.message?.takeIf { m -> m.startsWith("🙁") } ?: "No se pudo buscar: ${it.message?.take(80)}", 6000) }
                r.onSuccess { lista ->
                    if (lista.isEmpty()) mostrarAviso("No encontré más", 4000)
                    else {
                        ocultarAviso()
                        abrir(PantallaGrilla(titulo, null, lista.toMutableList(), lista.size, conMeses = true, conAnios = false, mixto = tipo == null))
                    }
                }
            }
        }
    }

    private fun buscarMismoLugar(f: Foto, tipo: String?) =
        buscarYMostrar("📍 Buscando del mismo lugar…", "📍 " + f.lugar.ifBlank { "Mismo lugar" }, tipo) { i ->
            val exif = i.detalle(f.id).optJSONObject("exifInfo")
            fun campo(k: String) = exif?.optString(k).orEmpty().takeIf { it.isNotBlank() && it != "null" }
            val ciudad = campo("city") ?: throw Exception("🙁 Esta foto no tiene ubicación (GPS). Prueba «Parecidos (IA)».")
            val filtro = org.json.JSONObject().put("city", ciudad)
            campo("state")?.let { filtro.put("state", it) }
            campo("country")?.let { filtro.put("country", it) }
            tipo?.let { filtro.put("type", it) }
            val (p1, hayMas) = i.buscar(filtro, 1, 250)
            if (hayMas) p1 + i.buscar(filtro, 2, 250).first else p1
        }

    private fun buscarParecidos(f: Foto, tipo: String?) =
        buscarYMostrar("🧠 Buscando parecidos…", "🧠 Parecidos", tipo) { i ->
            try { i.parecidos(f.id, tipo) }
            catch (e: Immich.ErrorImmich) {
                // lo normal es que Immich aún no analice esta foto con IA (la búsqueda inteligente sigue procesando)
                if (e.codigo == 400 || e.codigo == 404) throw Exception("🧠 Immich todavía está analizando esta foto con IA. Prueba más tarde, o usa «Mismo lugar» / «Mismo día».") else throw e
            }
        }

    private fun buscarMismoDia(f: Foto, tipo: String?) {
        val dia = f.fecha.take(10)
        if (dia.length < 10) { mostrarAviso("Esta foto no tiene fecha", 4000); return }
        buscarYMostrar("📅 Buscando del mismo día…", "📅 " + dia.split("-").reversed().joinToString("-"), tipo) { i ->
            // la fecha guardada es hora local: se pide un margen de un día y se filtra por el día local
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            val base = fmt.parse(dia)!!.time
            val desde = fmt.format(java.util.Date(base - 86_400_000L))
            val hasta = fmt.format(java.util.Date(base + 2 * 86_400_000L))
            val filtro = org.json.JSONObject()
                .put("takenAfter", "${desde}T00:00:00.000Z").put("takenBefore", "${hasta}T00:00:00.000Z")
            tipo?.let { filtro.put("type", it) }
            val (p1, hayMas) = i.buscar(filtro, 1, 500)
            (if (hayMas) p1 + i.buscar(filtro, 2, 500).first else p1).filter { it.fecha.startsWith(dia) }
        }
    }

    // ================================================================ presentación con música

    /** [lista] null = fotos al azar de toda la biblioteca. */
    inner class PantallaPresentacion(lista: List<Foto>?, inicio: Int) : Pantalla() {
        private val azar = lista == null
        private val fotos = (lista ?: emptyList()).filter { !it.video }.toMutableList()
        private var i: Int
        private val fondo = Fundido()
        private val raiz = FrameLayout(this@MainActivity).apply { setBackgroundColor(Color.BLACK) }
        private val banner = Banner()
        private val info = TextView(this@MainActivity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(dp(32), dp(12), dp(32), dp(20))
        }
        private var pausada = false
        private var cargandoAzar = false
        override val vista: View = raiz

        private val siguiente = Runnable { avanzar(1) }

        init {
            // la posición de partida, contando solo fotos (los videos se saltan)
            val inicial = lista?.getOrNull(inicio)
            i = if (inicial != null) fotos.indexOfFirst { it.id == inicial.id }.coerceAtLeast(0) else 0
            raiz.addView(fondo.vista, FrameLayout.LayoutParams(MATCH, MATCH))
            raiz.addView(banner.vista, banner.ubicacion())
            raiz.isFocusable = true
        }

        override fun alEntrar() {
            raiz.requestFocus()
            conMusica = true
            iniciarRadio()
            if (fotos.isEmpty()) {
                if (azar) traerAzar { mostrarActual() } else mostrarAviso("No hay fotos para mostrar", 4000)
            } else mostrarActual()
            mostrarAviso("Presentación · ▲ ▼ cambiar · OK pausa · ▶ detalles · ◀ lista · Atrás salir", 4000)
        }

        override fun alSalir() {
            handler.removeCallbacks(siguiente)
            conMusica = false
            detenerRadio()
            cerrarPaneles()
        }

        private fun traerAzar(luego: () -> Unit) {
            val a = api ?: return
            if (cargandoAzar) return
            cargandoAzar = true
            hilos.execute {
                val nuevas = runCatching { a.azar(200) }.getOrNull().orEmpty()
                runOnUiThread { cargandoAzar = false; fotos.addAll(nuevas.filter { !it.video }); luego() }
            }
        }

        private fun mostrarActual() {
            val a = api ?: return
            val f = fotos.getOrNull(i) ?: return
            if (!azar) ultimaVista = f.id
            banner.mostrar(f)
            refrescarNerd(f)
            fondo.mostrar(a.nitida(f))
            // deja listas (ya decodificadas, al tamaño de la pantalla) las dos que vienen
            for (d in 1..2) fotos.getOrNull(i + d)?.let { pedirGrande(a.nitida(it)).preload(anchoPantalla, altoPantalla) }
            if (azar && i >= fotos.size - 10) traerAzar {}
            handler.removeCallbacks(siguiente)
            if (!pausada) handler.postDelayed(siguiente, segundos() * 1000L)
        }

        private fun avanzar(d: Int) {
            if (fotos.isEmpty()) return
            i = if (azar) (i + d).coerceAtLeast(0).coerceAtMost(fotos.size - 1)
            else ((i + d) % fotos.size + fotos.size) % fotos.size
            mostrarActual()
        }

        override fun tecla(codigo: Int, evento: KeyEvent): Boolean {
            when (codigo) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { avanzar(1); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { avanzar(-1); return true }
                // → vista nerd · ← lista mini (la presentación se detiene mientras está abierta)
                KeyEvent.KEYCODE_DPAD_RIGHT -> { alternarNerd(fotos.getOrNull(i)); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (fotos.isEmpty()) return true
                    handler.removeCallbacks(siguiente)
                    abrirMini(fotos, i, alCerrar = { if (!pausada) { handler.removeCallbacks(siguiente); handler.postDelayed(siguiente, segundos() * 1000L) } }) { n ->
                        i = n; mostrarActual()
                    }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    pausada = !pausada
                    if (pausada) { handler.removeCallbacks(siguiente); mostrarAviso("⏸ En pausa", 2000) }
                    else { mostrarAviso("▶", 1200); handler.postDelayed(siguiente, 1500) }
                    return true
                }
            }
            return false
        }

        override fun destruir() { handler.removeCallbacks(siguiente) }
        override fun panelesCambiaron() { banner.vista.visibility = if (panelesVisibles()) View.INVISIBLE else View.VISIBLE }
        override fun bannerMovido() = banner.reubicar()

        /** Menú del control: «Más como este» con la foto en pantalla; la presentación se detiene mientras tanto. */
        fun masComoEste() {
            val f = fotos.getOrNull(i) ?: return
            handler.removeCallbacks(siguiente)
            menuMasComoEste(f) { if (!pausada) { handler.removeCallbacks(siguiente); handler.postDelayed(siguiente, segundos() * 1000L) } }
        }
    }

    /** Dos imágenes superpuestas: la nueva aparece con un fundido sobre la anterior. */
    /** La nueva aparece con un fundido suave encima de la anterior. */
    inner class Fundido {
        private val a = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        private val b = ImageView(this@MainActivity).apply { scaleType = ImageView.ScaleType.FIT_CENTER; alpha = 0f }
        val vista = FrameLayout(this@MainActivity).apply {
            addView(a, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(b, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        private var visible = a
        private var pedida = ""

        fun mostrar(url: String) {
            pedida = url
            pedirGrande(url).into(object : CustomTarget<Drawable>(anchoPantalla, altoPantalla) {
                override fun onResourceReady(recurso: Drawable, t: Transition<in Drawable>?) {
                    if (pedida != url) return
                    val viejo = visible
                    val nuevo = if (viejo === a) b else a
                    viejo.animate().cancel(); nuevo.animate().cancel()
                    nuevo.setImageDrawable(recurso)
                    // cruce: la nueva aparece mientras la anterior se desvanece al mismo tiempo, así una foto
                    // chica o vertical no deja la grande "pegada" detrás
                    nuevo.translationZ = 1f; viejo.translationZ = 0f
                    nuevo.alpha = 0f
                    val curva = android.view.animation.AccelerateDecelerateInterpolator()
                    viejo.animate().alpha(0f).setDuration(1500).setInterpolator(curva).withLayer()
                        .withEndAction { if (visible !== viejo) viejo.setImageDrawable(null) }
                        .start()
                    nuevo.animate().alpha(1f).setDuration(1500).setInterpolator(curva).withLayer().start()
                    visible = nuevo
                }
                override fun onLoadCleared(p: Drawable?) {}
            })
        }
    }

    private val anchoPantalla by lazy { resources.displayMetrics.widthPixels.coerceAtMost(1920) }
    private val altoPantalla by lazy { resources.displayMetrics.heightPixels.coerceAtMost(1080) }

    /**
     * Pide una foto grande siempre igual (mismo tamaño y ajuste), para que la que se dejó lista
     * antes se use al tiro desde la memoria, sin volver a decodificarla en el momento del cambio.
     */
    private fun pedirGrande(url: String): com.bumptech.glide.RequestBuilder<Drawable> {
        val pedido = Glide.with(this).load(conClave(url)).override(anchoPantalla, altoPantalla).fitCenter()
            .dontAnimate().timeout(30_000)
        // si el original no se puede abrir (un formato raro), se usa la versión de Immich
        if (!url.endsWith("/original")) return pedido
        val respaldo = url.removeSuffix("/original") + "/thumbnail?size=preview"
        return pedido.error(Glide.with(this).load(conClave(respaldo)).override(anchoPantalla, altoPantalla).fitCenter().dontAnimate())
    }

    // ================================================================ música (las radios de Chile en Vivo)

    private var radios: List<Pair<String, String>> = listOf(
        "Radio Paradise · Mellow" to "https://stream.radioparadise.com/mellow-320",
        "Radio Paradise · Main" to "https://stream.radioparadise.com/aac-320",
        "Radio Paradise · Global" to "https://stream.radioparadise.com/global-320",
        "SomaFM · Groove Salad" to "https://ice1.somafm.com/groovesalad-256-mp3"
    )

    /** "-" = sin música. Por defecto, música tranquila. */
    private fun urlRadio() = prefs.getString("radio", "https://stream.radioparadise.com/mellow-320") ?: ""

    private fun nombreRadio(): String = when (val u = urlRadio()) {
        "-", "" -> "sin música"
        else -> radios.firstOrNull { it.second == u }?.first ?: prefs.getString("radio_nombre", null) ?: "radio"
    }

    private fun cargarRadios() {
        thread {
            runCatching {
                val txt = java.net.URL("https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/main/lista/camaras.json").readText()
                val arr = JSONObject(txt).optJSONArray("radios") ?: return@thread
                val l = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val n = o.optString("nombre"); val u = o.optString("url")
                    if (n.isNotBlank() && u.startsWith("http")) n to u else null
                }
                if (l.isNotEmpty()) runOnUiThread { radios = l }
            }
        }
    }

    private fun iniciarRadio() {
        detenerRadio()
        val u = urlRadio()
        if (u.isBlank() || u == "-") return
        val p = ExoPlayer.Builder(this).build()
        p.setMediaItem(MediaItem.fromUri(u))
        p.volume = 1f
        p.prepare()
        p.playWhenReady = true
        radio = p
    }

    private fun detenerRadio() { radio?.release(); radio = null }

    private fun pausarRadioPorVideo(pausar: Boolean) { radio?.playWhenReady = !pausar }

    private fun segundos() = prefs.getInt("segundos", 8)

    // ================================================================ ajustes

    /** Elegir de quién ver las fotos: todos o una persona de la familia (de quienes me comparten en Immich). */
    private fun elegirDueno(listo: () -> Unit) {
        val i = api ?: run { mostrarAviso("Primero conecta con Immich", 3000); return }
        thread {
            val fam = i.familia()
            runOnUiThread {
                if (fam.size < 2) {
                    mostrarAviso("Nadie te comparte sus fotos todavía: en Immich, cada uno te agrega en Ajustes → Compartidos → Miembros.", 6000)
                    return@runOnUiThread
                }
                val opciones = listOf("" to "Todos") + fam
                val actual = opciones.indexOfFirst { it.first == (prefs.getString("solo_de", "") ?: "") }.coerceAtLeast(0)
                dialogo().setTitle("¿De quién ver las fotos?")
                    .setSingleChoiceItems(opciones.map { it.second }.toTypedArray(), actual) { d, cual ->
                        val (id, nombre) = opciones[cual]
                        prefs.edit().putString("solo_de", id).putString("solo_de_nombre", if (id.isBlank()) "" else nombre).apply()
                        i.soloDe = id
                        d.dismiss()
                        mostrarAviso(if (id.isBlank()) "Fotos de todos" else "Solo las fotos de $nombre (Línea de tiempo, Años y Un día como hoy)", 4000)
                        listo()
                    }
                    .setNegativeButton("Cancelar", null).show().also { estiloMenu(it); ajustarAncho(it) }
            }
        }
    }

    private fun abrirAjustes(primeraVez: Boolean) {
        ordenarDirecciones()
        val caja = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(4))
        }
        // De a dos por fila para que todo quepa en una pantalla.
        var columna: LinearLayout = caja
        fun fila(): Pair<LinearLayout, LinearLayout> {
            val f = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            caja.addView(f, LinearLayout.LayoutParams(MATCH, WRAP))
            fun col(izq: Boolean) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also {
                f.addView(it, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (izq) rightMargin = dp(10) else leftMargin = dp(10) })
            }
            return col(true) to col(false)
        }
        fun campo(titulo: String, valor: String, pista: String, tipo: Int = InputType.TYPE_CLASS_TEXT): EditText {
            columna.addView(TextView(this).apply {
                text = titulo; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); setPadding(0, dp(4), 0, 0)
            })
            val e = EditText(this).apply { setText(valor); hint = pista; isSingleLine = true; inputType = tipo
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); minHeight = 0; minimumHeight = 0; setPadding(paddingLeft, dp(2), paddingRight, dp(5)) }
            columna.addView(e, LinearLayout.LayoutParams(MATCH, WRAP))
            return e
        }
        fun opcion(destino: LinearLayout, texto: () -> String, accion: (TextView) -> Unit) {
            destino.addView(TextView(this).apply {
                text = texto()
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(8), dp(6), dp(8), dp(6)); minHeight = 0; minimumHeight = 0
                isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
                isFocusable = true; isClickable = true
                background = fondoOpcion()
                setOnClickListener { v -> accion(v as TextView) }
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(3) })
        }
        var par = fila()
        opcion(par.first, { "🎵 Música: ${nombreRadio()}" }) { v -> elegirRadio { v.text = "🎵 Música: ${nombreRadio()}" } }
        opcion(par.second, { "⏱ Cada foto: ${segundos()} s" }) { v -> elegirSegundos { v.text = "⏱ Cada foto: ${segundos()} s" } }
        par = fila()
        opcion(par.first, { "🎬 Videos: ${nombreReproductor()}" }) { v -> elegirReproductor { v.text = "🎬 Videos: ${nombreReproductor()}" } }
        opcion(par.second, { "📝 Registro de fallas y estado" }) { _ -> verFallas() }
        par = fila()
        opcion(par.first, { "🌤️ Clima: ${textoClima()}" }) { v -> elegirClima { v.text = "🌤️ Clima: ${textoClima()}" } }
        opcion(par.second, { "📌 Banner: ${nombrePosBanner()}" }) { v -> elegirPosBanner { v.text = "📌 Banner: ${nombrePosBanner()}" } }
        par = fila()
        fun textoPareja() = "👥 Fotos de pareja: " + if (prefs.getBoolean("pareja", true)) "incluidas" else "no"
        opcion(par.first, { textoPareja() }) { v ->
            val incluir = !prefs.getBoolean("pareja", true)
            prefs.edit().putBoolean("pareja", incluir).apply()
            v.text = textoPareja()
            val i = api
            if (i == null) return@opcion
            thread {
                val hay = incluir && i.hayPareja()
                i.conPareja = hay
                runOnUiThread {
                    mostrarAviso(when {
                        !incluir -> "Solo tus fotos. Vuelve a entrar a Años o a la Línea de tiempo."
                        hay -> "Incluye las fotos de pareja. Vuelve a entrar a Años o a la Línea de tiempo."
                        else -> "Nadie te comparte sus fotos como pareja en Immich (con «Mostrar en línea de tiempo»)."
                    }, 5000)
                }
            }
        }
        fun textoDueno() = "👤 Ver fotos de: " + (prefs.getString("solo_de_nombre", "") ?: "").ifBlank { "Todos" }
        opcion(par.second, { textoDueno() }) { v -> elegirDueno { v.text = textoDueno() } }
        par = fila(); columna = par.first
        val eLocal = campo("🏠 IP del PC de Plex (casa)", prefs.getString("local", "") ?: "", "ej. 192.168.1.50")
        columna = par.second
        val eRemota = campo("🛰 IP de Tailscale (fuera, rápida)", prefs.getString("remota", "") ?: "", "ej. 100.102.185.14")
        columna = caja
        val eFunnel = campo("🌐 Dirección por internet (Funnel, siempre funciona)", prefs.getString("funnel", "") ?: "", "https://plex.tail203bf.ts.net:8443")
        par = fila(); columna = par.first
        val eCorreo = campo("👤 Correo de Immich", prefs.getString("correo", "") ?: "", "el de Immich",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        columna = par.second
        val eContrasena = campo("🔑 Contraseña de Immich",
            "", if (token().isNotBlank()) "ya entraste; vacía = sigue igual" else "contraseña",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        columna = caja
        val eClave = campo("🗝️ O bien, clave API de Immich (opcional)", clave(), "solo si no usas correo y contraseña",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        caja.addView(TextView(this).apply {
            text = "La contraseña no queda guardada. Tip: con la app Google TV del iPhone escribes con el teclado del teléfono."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setPadding(0, dp(4), 0, 0)
        })
        val d = dialogo()
            .setTitle(if (primeraVez) "Configurar Sr. Plex Fotos" else "Ajustes de Sr. Plex Fotos")
            .setView(android.widget.ScrollView(this).apply { addView(caja) })
            .setPositiveButton("Guardar") { _, _ ->
                // si no cambió nada de la conexión, solo se cierra el menú (así no se corta la presentación)
                val sinCambios = !primeraVez && pila.isNotEmpty() && eContrasena.text.isEmpty() &&
                    eLocal.text.toString().trim() == (prefs.getString("local", "") ?: "") &&
                    eRemota.text.toString().trim() == (prefs.getString("remota", "") ?: "") &&
                    eFunnel.text.toString().trim() == (prefs.getString("funnel", "") ?: "") &&
                    eClave.text.toString().trim() == clave() &&
                    eCorreo.text.toString().trim() == (prefs.getString("correo", "") ?: "")
                if (sinCambios) return@setPositiveButton
                prefs.edit()
                    .putString("local", eLocal.text.toString().trim())
                    .putString("remota", eRemota.text.toString().trim())
                    .putString("funnel", eFunnel.text.toString().trim())
                    .putString("clave", eClave.text.toString().trim())
                    .putString("correo", eCorreo.text.toString().trim())
                    .apply()
                val pw = eContrasena.text.toString()
                if (pw.isNotEmpty()) { contrasenaPendiente = pw; prefs.edit().remove("token").apply() }
                api = null
                aniosCache.clear()
                pila.toList().forEach { it.destruir(); capa.removeView(it.vista) }
                pila.clear()
                conectar()
            }
            .setNeutralButton("⬆️ Actualizar (v${BuildConfig.VERSION_NAME})") { _, _ -> buscarActualizacion(true) }
        if (!primeraVez) d.setNegativeButton("Cancelar", null)
        else d.setOnCancelListener { if (pila.isEmpty()) finish() }
        d.show().also {
            estiloMenu(it)
            it.window?.setLayout((resources.displayMetrics.widthPixels * 0.72f).toInt(), WRAP)
        }
    }

    // ================================================================ clima (en el recuadro, a la derecha del reloj)
    //
    // Igual que en Sr. Plex En Vivo: ciudad donde está el equipo (por la conexión a internet, o escrita a mano)
    // y pronóstico de Open-Meteo. Ninguno pide clave. Todos los recuadros muestran el mismo clima.

    private class Clima(val ciudad: String, val hoyIcono: String, val hoyTemp: Int, val maxFalta: Int?,
                        val manIcono: String, val manMin: Int, val manMax: Int, val lluvia: String, val lluviaVisible: Boolean)
    private var climaActual: Clima? = null
    private val pintoresClima = mutableListOf<(Clima?) -> Unit>()

    private fun climaActivo() = prefs.getBoolean("clima", true)
    private fun ciudadManual() = prefs.getString("clima_ciudad", "")?.trim().orEmpty()
    private fun textoClima() = when {
        !climaActivo() -> "no"
        ciudadManual().isNotEmpty() -> ciudadManual() + " · " + nombreFuente(fuenteClima()).second
        else -> "automático · " + nombreFuente(fuenteClima()).second
    }

    // ---- proveedores del pronóstico (todos gratis y sin clave)
    private val FUENTES_CLIMA = arrayOf("auto", "ecmwf", "gfs", "icon", "met")
    private fun fuenteClima() = prefs.getString("clima_fuente", "auto")?.takeIf { it in FUENTES_CLIMA } ?: "auto"
    /** (nombre largo, nombre corto) */
    private fun nombreFuente(f: String) = when (f) {
        "ecmwf" -> "🇪🇺 ECMWF (modelo europeo)" to "ECMWF"
        "gfs" -> "🇺🇸 GFS (NOAA, EE.UU.)" to "GFS"
        "icon" -> "🇩🇪 ICON (modelo alemán)" to "ICON"
        "met" -> "🇳🇴 MET Norway (yr.no)" to "MET Norway"
        else -> "🤖 Automático (Open-Meteo elige)" to "Automático"
    }

    /** Lo que muestra el recuadro, venga de quien venga. */
    private class Pronostico(val tempAhora: Int, val iconoAhora: String, val maxHoy: Int, val faltaMax: Boolean,
                             val iconoManana: String, val minManana: Int, val maxManana: Int, val lluvia: String, val lluviaVisible: Boolean)

    private fun pronostico(fuente: String, lat: Double, lon: Double): Pronostico =
        if (fuente == "met") pronosticoMet(lat, lon) else pronosticoOpenMeteo(fuente, lat, lon)

    private fun pronosticoOpenMeteo(fuente: String, lat: Double, lon: Double): Pronostico {
        val modelo = when (fuente) { "ecmwf" -> "&models=ecmwf_ifs025"; "gfs" -> "&models=gfs_seamless"; "icon" -> "&models=icon_seamless"; else -> "" }
        val j = leerJson("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,weather_code,is_day&hourly=temperature_2m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum" +
            "&timezone=auto&forecast_days=2$modelo")
        val actual = j.getJSONObject("current")
        val diario = j.getJSONObject("daily")
        val horas = j.getJSONObject("hourly")
        val ahora = actual.getString("time")
        val tempAhora = actual.getDouble("temperature_2m").let { Math.round(it).toInt() }
        val maxHoy = diario.getJSONArray("temperature_2m_max").getDouble(0).let { Math.round(it).toInt() }
        val tiempos = horas.getJSONArray("time"); val temps = horas.getJSONArray("temperature_2m")
        var falta = false
        for (i in 0 until tiempos.length()) {
            val t = tiempos.getString(i)
            if (t.take(10) == ahora.take(10) && t > ahora && temps.optDouble(i).let { Math.round(it).toInt() } >= maxHoy) { falta = true; break }
        }
        // probabilidad de lluvia si el modelo la da; si no, los milímetros
        val prob = diario.optJSONArray("precipitation_probability_max")?.let { if (it.isNull(1)) -1 else it.optInt(1, -1) } ?: -1
        val mm = diario.optJSONArray("precipitation_sum")?.optDouble(1, 0.0) ?: 0.0
        return Pronostico(tempAhora, iconoClima(actual.getInt("weather_code"), actual.optInt("is_day", 1) == 1), maxHoy, falta && maxHoy > tempAhora,
            iconoClima(diario.getJSONArray("weather_code").getInt(1)),
            diario.getJSONArray("temperature_2m_min").getDouble(1).let { Math.round(it).toInt() }, diario.getJSONArray("temperature_2m_max").getDouble(1).let { Math.round(it).toInt() },
            if (prob >= 0) "💧$prob%" else "💧${mm.let { Math.round(it).toInt() }} mm", if (prob >= 0) prob > 30 else mm >= 1.0)
    }

    /** MET Norway (yr.no): horas en UTC, se pasan a la hora de este equipo. */
    private fun pronosticoMet(lat: Double, lon: Double): Pronostico {
        val la = String.format(java.util.Locale.US, "%.4f", lat); val lo = String.format(java.util.Locale.US, "%.4f", lon)
        val serie = leerJson("https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=$la&lon=$lo")
            .getJSONObject("properties").getJSONArray("timeseries")
        val utc = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val dia = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US)
        val horaF = java.text.SimpleDateFormat("H", java.util.Locale.US)
        val ahora = System.currentTimeMillis()
        val hoy = dia.format(java.util.Date(ahora)); val manana = dia.format(java.util.Date(ahora + 24 * 3600_000L))
        fun icono(sym: String): String {
            val noche = sym.endsWith("_night")
            return when {
                sym.startsWith("clearsky") -> if (noche) "🌙" else "☀️"
                sym.startsWith("fair") -> if (noche) "🌙" else "🌤️"
                sym.startsWith("partlycloudy") -> if (noche) "☁️" else "⛅"
                sym.startsWith("cloudy") -> "☁️"
                sym.startsWith("fog") -> "🌫️"
                "thunder" in sym -> "⛈️"
                "snow" in sym || "sleet" in sym -> "❄️"
                sym.startsWith("light") && "rain" in sym -> "🌦️"
                "rain" in sym -> "🌧️"
                else -> "🌡️"
            }
        }
        var tempAhora: Int? = null; var iconoAhora = "🌡️"
        var maxHoy = Int.MIN_VALUE; var faltaMax = false
        var minM = Int.MAX_VALUE; var maxM = Int.MIN_VALUE; var iconoM = "🌡️"; var mmM = 0.0
        for (i in 0 until serie.length()) {
            val o = serie.getJSONObject(i)
            val t = runCatching { utc.parse(o.getString("time"))!!.time }.getOrNull() ?: continue
            val datos = o.getJSONObject("data")
            val temp = datos.getJSONObject("instant").getJSONObject("details").optDouble("air_temperature").let { Math.round(it).toInt() }
            val d = dia.format(java.util.Date(t))
            if (tempAhora == null && t >= ahora - 3600_000L) {
                tempAhora = temp
                iconoAhora = datos.optJSONObject("next_1_hours")?.optJSONObject("summary")?.optString("symbol_code")?.let { icono(it) } ?: iconoAhora
            }
            if (d == hoy) { if (temp > maxHoy) maxHoy = temp; if (t > ahora && tempAhora != null && temp >= maxHoy && temp > tempAhora) faltaMax = true }
            if (d == manana) {
                if (temp < minM) minM = temp; if (temp > maxM) maxM = temp
                val h = horaF.format(java.util.Date(t)).toInt()
                if (h in 11..13) datos.optJSONObject("next_6_hours")?.optJSONObject("summary")?.optString("symbol_code")?.let { iconoM = icono(it) }
                mmM += datos.optJSONObject("next_1_hours")?.optJSONObject("details")?.optDouble("precipitation_amount", 0.0)
                    ?: (datos.optJSONObject("next_6_hours")?.optJSONObject("details")?.optDouble("precipitation_amount", 0.0)?.let { if (h % 6 == 0) it else 0.0 } ?: 0.0)
            }
        }
        val ta = tempAhora ?: throw IllegalStateException("MET sin datos")
        return Pronostico(ta, iconoAhora, if (maxHoy == Int.MIN_VALUE) ta else maxHoy, faltaMax,
            iconoM, if (minM == Int.MAX_VALUE) ta else minM, if (maxM == Int.MIN_VALUE) ta else maxM,
            "💧${mmM.let { Math.round(it).toInt() }} mm", mmM >= 1.0)
    }


    private fun crearClima(): View {
        fun texto(sp: Float, color: Int = Color.WHITE, negrita: Boolean = false) = TextView(this).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (negrita) typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            isSingleLine = true
            gravity = Gravity.CENTER_HORIZONTAL
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        val gris = Color.argb(210, 255, 255, 255)
        val ciudad = texto(9.5f, gris)
        val hoyIcono = texto(15f); val hoyTemp = texto(12f, negrita = true); val hoyExtra = texto(9f, gris)
        val manIcono = texto(15f); val manTemp = texto(10.5f); val manExtra = texto(9f, Color.rgb(150, 200, 255))
        fun dia(titulo: String, icono: TextView, temp: TextView, extra: TextView) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(texto(9f, gris).apply { text = titulo })
            addView(icono, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(1) })
            addView(temp)
            addView(extra)
        }
        val dias = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(dia("Hoy", hoyIcono, hoyTemp, hoyExtra), LinearLayout.LayoutParams(dp(40), WRAP))
            addView(dia("Mañana", manIcono, manTemp, manExtra), LinearLayout.LayoutParams(dp(46), WRAP))
        }
        val columna = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), 0, 0, 0)
            // línea fina a la izquierda que lo separa del logo
            background = object : android.graphics.drawable.Drawable() {
                val pintura = android.graphics.Paint().apply { color = Color.argb(70, 255, 255, 255) }
                override fun draw(c: android.graphics.Canvas) { c.drawRect(0f, bounds.height() * 0.1f, dp(1).toFloat(), bounds.height() * 0.9f, pintura) }
                override fun setAlpha(a: Int) {}
                override fun setColorFilter(f: android.graphics.ColorFilter?) {}
                @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            }
            addView(ciudad)
            addView(dias)
            visibility = View.GONE
        }
        val pintar: (Clima?) -> Unit = { c ->
            if (c == null || !climaActivo()) columna.visibility = View.GONE
            else {
                ciudad.text = "📍 " + c.ciudad.ifBlank { "Mi ciudad" }
                hoyIcono.text = c.hoyIcono
                hoyTemp.text = "${c.hoyTemp}°"
                hoyExtra.text = c.maxFalta?.let { "máx $it°" } ?: ""
                hoyExtra.visibility = if (c.maxFalta != null) View.VISIBLE else View.GONE
                manIcono.text = c.manIcono
                manTemp.text = "${c.manMin}° / ${c.manMax}°"
                manExtra.text = c.lluvia
                manExtra.visibility = if (c.lluviaVisible) View.VISIBLE else View.GONE
                columna.visibility = View.VISIBLE
            }
        }
        pintoresClima += pintar
        pintar(climaActual)
        return columna
    }

    private val actualizarClima: Runnable = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (!climaActivo()) { climaActual = null; pintoresClima.forEach { it(null) }; return }
            Thread { runCatching { buscarClima() }.onFailure { anotarClima("sin datos: ${it.javaClass.simpleName}") } }.start()
            handler.postDelayed(this, 60 * 60_000L) // cada 1 hora
        }
    }
    private fun anotarClima(texto: String) { prefs.edit().putString("clima_estado", texto).apply() }

    private fun leerJson(url: String): JSONObject {
        val con = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        con.connectTimeout = 8000; con.readTimeout = 8000
        con.setRequestProperty("User-Agent", "SrPlexFotos/${BuildConfig.VERSION_SRPLEX} github.com/cverrijzer-prog/chile-en-vivo")   // MET Norway pide identificarse
        try { return JSONObject(con.inputStream.bufferedReader().readText()) } finally { con.disconnect() }
    }

    /** Latitud, longitud y ciudad (se guarda un día). */
    private fun ubicacionClima(): Triple<Double, Double, String>? {
        val manual = ciudadManual()
        val clave = if (manual.isNotEmpty()) "m:$manual" else "auto"
        val partes = (prefs.getString("clima_ubic", "") ?: "").split("|")
        if (partes.size == 5 && partes[0] == clave && System.currentTimeMillis() - (partes[1].toLongOrNull() ?: 0) < 24 * 3600_000L)
            return Triple(partes[2].toDouble(), partes[3].toDouble(), partes[4])
        val r: Triple<Double, Double, String>? = if (manual.isNotEmpty()) {
            val q = java.net.URLEncoder.encode(manual, "UTF-8")
            leerJson("https://geocoding-api.open-meteo.com/v1/search?name=$q&count=1&language=es").optJSONArray("results")
                ?.optJSONObject(0)?.let { Triple(it.getDouble("latitude"), it.getDouble("longitude"), it.optString("name", manual)) }
        } else {
            runCatching {
                val j = leerJson("https://ipwho.is/?lang=es")
                if (j.optBoolean("success", false)) Triple(j.getDouble("latitude"), j.getDouble("longitude"), j.optString("city")) else null
            }.getOrNull() ?: runCatching {
                val j = leerJson("https://get.geojs.io/v1/ip/geo.json")
                Triple(j.getString("latitude").toDouble(), j.getString("longitude").toDouble(), j.optString("city"))
            }.getOrNull()
        }
        if (r != null) prefs.edit().putString("clima_ubic", "$clave|${System.currentTimeMillis()}|${r.first}|${r.second}|${r.third.replace("|", " ")}").apply()
        return r
    }

    /** Código del tiempo (WMO) → ícono. De noche, cielo despejado = luna. */
    private fun iconoClima(codigo: Int, deDia: Boolean = true) = when (codigo) {
        0 -> if (deDia) "☀️" else "🌙"
        1 -> if (deDia) "🌤️" else "🌙"
        2 -> if (deDia) "⛅" else "☁️"
        3 -> "☁️"
        45, 48 -> "🌫️"
        in 51..57 -> "🌦️"
        in 61..67, in 80..82 -> "🌧️"
        in 71..77, 85, 86 -> "❄️"
        in 95..99 -> "⛈️"
        else -> "🌡️"
    }

    private fun buscarClima() {
        val (lat, lon, ciudad) = ubicacionClima() ?: run { anotarClima("no se encontró la ubicación"); return }
        val fuente = fuenteClima()
        val p = runCatching { pronostico(fuente, lat, lon) }.getOrElse {
            if (fuente != "auto") pronostico("auto", lat, lon) else throw it   // si el elegido falla, el automático
        }
        val c = Clima(ciudad, p.iconoAhora, p.tempAhora, if (p.faltaMax) p.maxHoy else null,
            p.iconoManana, p.minManana, p.maxManana, p.lluvia, p.lluviaVisible)
        anotarClima("$ciudad · ${nombreFuente(fuente).second} · ahora ${p.tempAhora}° · mañana ${p.minManana}°/${p.maxManana}° · ${p.lluvia}")
        runOnUiThread { climaActual = c; pintoresClima.forEach { it(c) } }
    }

    private fun elegirClima(listo: () -> Unit) {
        val actual = when { !climaActivo() -> 2; ciudadManual().isNotEmpty() -> 1; else -> 0 }
        val base = arrayOf("🌤️ Sí, ubicación automática", "✍️ Escribir la ciudad a mano", "🚫 No mostrar el clima")
        val nombres = base.mapIndexed { i, n -> if (i == actual) "$n  ✓" else n }.toTypedArray() +
            arrayOf("📡 Fuente del pronóstico: ${nombreFuente(fuenteClima()).second}", "🔍 Comparar fuentes")
        dialogo().setTitle("Clima en el recuadro")
            .setItems(nombres) { d, cual ->
                d.dismiss()
                when (cual) {
                    0 -> { prefs.edit().putBoolean("clima", true).putString("clima_ciudad", "").apply(); handler.post(actualizarClima); listo() }
                    1 -> escribirCiudad(listo)
                    2 -> { prefs.edit().putBoolean("clima", false).apply(); handler.post(actualizarClima); listo() }
                    3 -> elegirFuenteClima(listo)
                    else -> compararFuentes()
                }
            }
            .setNegativeButton("Cancelar", null).show().also { estiloMenu(it); ajustarAncho(it) }
    }

    private fun elegirFuenteClima(listo: () -> Unit) {
        val nombres = FUENTES_CLIMA.map { nombreFuente(it).first }.toTypedArray()
        dialogo().setTitle("¿Quién da el pronóstico?")
            .setSingleChoiceItems(nombres, FUENTES_CLIMA.indexOf(fuenteClima())) { d, cual ->
                prefs.edit().putString("clima_fuente", FUENTES_CLIMA[cual]).apply()
                d.dismiss()
                mostrarAviso("Pronóstico: " + nombreFuente(FUENTES_CLIMA[cual]).second, 2500)
                handler.post(actualizarClima); listo()
            }
            .setNegativeButton("Cancelar", null).show().also { estiloMenu(it); ajustarAncho(it) }
    }

    /** Lo que dice cada proveedor para la misma ciudad, lado a lado: para ver cuál le achunta más. */
    private fun compararFuentes() {
        val dlg = dialogo().setTitle("Comparar fuentes del pronóstico")
            .setMessage("Consultando las 5 fuentes…")
            .setPositiveButton("Cerrar", null)
            .show().also { estiloMenu(it); ajustarAncho(it) }
        Thread {
            val texto = runCatching {
                val (lat, lon, ciudad) = ubicacionClima() ?: return@runCatching "No se encontró la ubicación."
                val sb = StringBuilder("📍 ${ciudad.ifBlank { "Mi ciudad" }}\n\n")
                for (f in FUENTES_CLIMA) {
                    val linea = runCatching {
                        val p = pronostico(f, lat, lon)
                        "${p.iconoAhora} ahora ${p.tempAhora}°" + (if (p.faltaMax) " (máx ${p.maxHoy}°)" else "") +
                            "  ·  mañana ${p.iconoManana} ${p.minManana}°/${p.maxManana}° ${p.lluvia}"
                    }.getOrElse { "sin datos" }
                    sb.append(nombreFuente(f).first).append(if (f == fuenteClima()) "  ✓" else "").append("\n   ").append(linea).append("\n\n")
                }
                sb.append("Anota unos días cuál se acerca más a lo que pasa de verdad, y elígela en «Fuente del pronóstico».")
                sb.toString()
            }.getOrElse { "No se pudo consultar: ${it.javaClass.simpleName}" }
            runOnUiThread { runCatching { dlg.setMessage(texto) } }
        }.start()
    }

    private fun escribirCiudad(listo: () -> Unit) {
        val campo = EditText(this).apply { setText(ciudadManual()); hint = "ej. Puente Alto"; isSingleLine = true }
        val caja = FrameLayout(this).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(campo) }
        dialogo().setTitle("¿De qué ciudad mostrar el clima?")
            .setView(caja)
            .setPositiveButton("Guardar") { _, _ ->
                prefs.edit().putBoolean("clima", true).putString("clima_ciudad", campo.text.toString().trim()).apply()
                handler.post(actualizarClima); listo()
            }
            .setNegativeButton("Cancelar", null).show().also { estiloMenu(it) }
    }

    /** Música por categoría (igual que Sr. Plex Music): primero la categoría y después la radio. */
    private fun elegirRadio(listo: () -> Unit) {
        RadioDirectorio.elegir(
            this, { dialogo() }, { b -> b.show().also { estiloMenu(it); ajustarAncho(it) } },
            titulo = "Música de la presentación · ahora: ${nombreRadio()}",
            arriba = listOf("🔇 Sin música" to "-"),
            srPlex = radios,
            urlActual = urlRadio(),
            aviso = { mostrarAviso(it, 3000) },
            alElegir = { nombre, url ->
                prefs.edit().putString("radio", url).putString("radio_nombre", nombre).apply()
                // si la presentación está sonando, cambia al tiro
                if (conMusica) iniciarRadio() else mostrarAviso("Sonará en la presentación: ${nombreRadio()}", 3000)
                listo()
            }
        )
    }

    // ---------------------------------------------------------------- reproductor de videos

    private val reproductores = listOf(
        "exo" to "🤖 Android (recomendado)",
        "vlc" to "🟠 VLC integrado (para formatos raros)",
        "externo" to "📦 Otra app (VLC, Kodi, MX Player…)"
    )
    private fun reproductorElegido() = prefs.getString("reproductor2", "exo") ?: "exo"
    private fun nombreReproductor() = reproductores.firstOrNull { it.first == reproductorElegido() }?.second ?: "Android"

    private fun elegirReproductor(listo: () -> Unit) {
        val actual = reproductores.indexOfFirst { it.first == reproductorElegido() }.coerceAtLeast(0)
        dialogo().setTitle("Reproductor de videos")
            .setSingleChoiceItems(reproductores.map { it.second }.toTypedArray(), actual) { d, i ->
                prefs.edit().putString("reproductor2", reproductores[i].first).apply(); d.dismiss(); listo()
            }.setNegativeButton("Cancelar", null).show().also { estiloMenu(it); ajustarAncho(it) }
    }

    private val libVlc by lazy {
        LibVLC(this, arrayListOf("--no-stats", "--no-sub-autodetect-file", "--network-caching=1500", "--audio-time-stretch",
            "--avcodec-skiploopfilter=0"))
    }

    /** Lo común entre los reproductores integrados. */
    interface Reproduccion {
        /** Pausa o sigue; devuelve true si quedó reproduciendo. */
        fun alternar(): Boolean
        fun saltar(ms: Long)
        fun liberar()
        /** Dónde va y cuánto dura, en milisegundos (0 si todavía no se sabe). */
        fun posicion(): Long
        fun duracion(): Long
        /** "3840×2160 · H.265" (null si todavía no se sabe). */
        fun descripcion(): String?
    }

    inner class ReproduccionExo(private val p: ExoPlayer) : Reproduccion {
        override fun alternar(): Boolean { p.playWhenReady = !p.playWhenReady; return p.playWhenReady }
        override fun saltar(ms: Long) { p.seekTo(maxOf(0, p.currentPosition + ms)) }
        override fun liberar() { p.release() }
        override fun posicion() = maxOf(0L, p.currentPosition)
        override fun duracion() = p.duration.takeIf { it > 0 } ?: 0L
        override fun descripcion() = p.videoFormat?.takeIf { it.width > 0 }?.let { "${it.width}×${it.height} · original" }
    }

    inner class ReproduccionVlc(private val capa: VLCVideoLayout, url: String, alTerminar: () -> Unit) : Reproduccion {
        private val p = org.videolan.libvlc.MediaPlayer(libVlc)
        init {
            p.attachViews(capa, null, false, false)
            val m = Media(libVlc, Uri.parse(url))
            m.setHWDecoderEnabled(true, false)
            // sin esto, cuando VLC decodifica por software se salta el filtro que suaviza los bloques (se ve pixelado)
            m.addOption(":avcodec-skiploopfilter=0")
            p.media = m
            m.release()
            p.volume = 100
            p.setEventListener { e -> if (e.type == org.videolan.libvlc.MediaPlayer.Event.EndReached) alTerminar() }
            p.play()
        }
        private var sonando = true
        override fun alternar(): Boolean { if (sonando) p.pause() else p.play(); sonando = !sonando; return sonando }
        override fun saltar(ms: Long) { p.time = maxOf(0, p.time + ms) }
        override fun posicion() = maxOf(0L, p.time)
        override fun duracion() = maxOf(0L, p.length)
        override fun descripcion(): String? {
            val t = runCatching { p.currentVideoTrack }.getOrNull() ?: return null
            if (t.width <= 0) return null
            val c = t.codec ?: ""
            val codec = when { c.contains("265") || c.contains("hevc", true) -> "H.265"; c.contains("264") -> "H.264"; else -> c }
            return "${t.width}×${t.height}" + (if (codec.isNotBlank()) " · $codec" else "") + " · original"
        }
        override fun liberar() {
            p.setEventListener(null)
            runCatching { p.stop() }
            runCatching { p.detachViews() }
            p.release()
        }
    }

    // ---- posición del banner (cada Shield recuerda la suya)

    private val POS_BANNER = listOf("arriba-izquierda" to "↖ Arriba a la izquierda", "arriba-derecha" to "↗ Arriba a la derecha",
        "abajo-izquierda" to "↙ Abajo a la izquierda", "abajo-derecha" to "↘ Abajo a la derecha")

    private fun posBanner() = prefs.getString("banner_pos", "abajo-derecha") ?: "abajo-derecha"

    private fun nombrePosBanner() = (POS_BANNER.firstOrNull { it.first == posBanner() }?.second ?: "↘ Abajo a la derecha")
        .drop(2).replaceFirstChar { it.lowercase() }

    private fun gravedadBanner(): Int {
        val p = posBanner()
        return (if (p.startsWith("arriba")) Gravity.TOP else Gravity.BOTTOM) or (if (p.endsWith("izquierda")) Gravity.START else Gravity.END)
    }

    /** Los avisos van arriba a la derecha, salvo que ahí esté el banner: entonces abajo a la derecha. */
    private fun ubicarAviso() {
        if (!::aviso.isInitialized) return
        (aviso.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = (if (posBanner() == "arriba-derecha") Gravity.BOTTOM else Gravity.TOP) or Gravity.END
            aviso.layoutParams = lp
        }
    }

    private fun elegirPosBanner(listo: () -> Unit) {
        val actual = POS_BANNER.indexOfFirst { it.first == posBanner() }.coerceAtLeast(0)
        dialogo().setTitle("¿Dónde va el banner?")
            .setSingleChoiceItems(POS_BANNER.map { it.second }.toTypedArray(), actual) { d, i ->
                prefs.edit().putString("banner_pos", POS_BANNER[i].first).apply(); d.dismiss()
                ubicarAviso()
                pila.forEach { it.bannerMovido() }
                listo()
            }.setNegativeButton("Cancelar", null).show().also { estiloMenu(it); ajustarAncho(it) }
    }

    private fun elegirSegundos(listo: () -> Unit) {
        val opciones = intArrayOf(5, 8, 10, 15, 20, 30, 60)
        val actual = opciones.indexOf(segundos()).coerceAtLeast(0)
        dialogo().setTitle("Cada foto dura")
            .setSingleChoiceItems(opciones.map { "⏱ $it segundos" }.toTypedArray(), actual) { d, i ->
                prefs.edit().putInt("segundos", opciones[i]).apply(); d.dismiss(); listo()
            }.setNegativeButton("Cancelar", null).show().also { estiloMenu(it); ajustarAncho(it) }
    }

    // ================================================================ actualización en línea

    private fun buscarActualizacion(manual: Boolean) {
        if (descargando) return
        if (manual) mostrarAviso("Buscando actualización…", 0)
        thread {
            val nueva = runCatching { Actualizador.buscar() }.getOrNull()
            runOnUiThread {
                when {
                    nueva == null -> if (manual) mostrarAviso("No se pudo revisar si hay actualización", 5000)
                    nueva.numero <= Actualizador.versionActual ->
                        if (manual) mostrarAviso("Ya tienes la última versión (v${BuildConfig.VERSION_NAME})", 5000)
                    manual -> confirmarActualizacion(nueva)
                    else -> mostrarAviso("Hay una versión nueva (v${Actualizador.visible(nueva)}). Menú → Ajustes → Buscar actualización", 8000)
                }
            }
        }
    }

    private fun confirmarActualizacion(v: Actualizador.Version) {
        dialogo().setTitle("Actualización disponible")
            .setMessage("Tienes la v${BuildConfig.VERSION_NAME} y está disponible la v${Actualizador.visible(v)}. ¿Descargarla e instalarla?")
            .setPositiveButton("Actualizar") { _, _ -> descargarEInstalar(v) }
            .setNegativeButton("Ahora no", null).show().also { estiloMenu(it) }
    }

    private fun descargarEInstalar(v: Actualizador.Version) {
        if (!Actualizador.puedeInstalar(this)) {
            dialogo().setTitle("Falta un permiso")
                .setMessage("Android tiene que permitir que Sr. Plex Fotos instale actualizaciones. En la pantalla que se abrirá, activa el permiso, vuelve con Atrás y elige otra vez «Buscar actualización». Esto se hace una sola vez.")
                .setPositiveButton("Abrir ajustes") { _, _ -> Actualizador.pedirPermiso(this) }
                .setNegativeButton("Cancelar", null).show().also { estiloMenu(it) }
            return
        }
        descargando = true
        mostrarAviso("Descargando actualización… 0%", 0)
        thread {
            val archivo = runCatching {
                Actualizador.descargar(this, v.urlApk) { p -> runOnUiThread { mostrarAviso("Descargando actualización… $p%", 0) } }
            }
            runOnUiThread {
                descargando = false
                archivo.onSuccess {
                    mostrarAviso("Descarga lista. Confirma la instalación.", 6000)
                    runCatching { Actualizador.instalar(this, it) }.onFailure { mostrarAviso("No se pudo abrir el instalador", 5000) }
                }.onFailure { mostrarAviso("No se pudo descargar la actualización", 5000) }
            }
        }
    }

    // ================================================================ piezas de la interfaz

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun dialogo() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun conClave(url: String): GlideUrl =
        GlideUrl(url, LazyHeaders.Builder().apply {
            (api?.cabeceras ?: mapOf("x-api-key" to clave())).forEach { (k, v) -> addHeader(k, v) }
        }.build())

    private fun cargar(img: ImageView, url: String?, redonda: Boolean = false) {
        if (url == null) { img.setImageDrawable(null); return }
        // Immich a veces se demora en entregar miniaturas (sobre todo de videos, o con muchas pedidas a la vez):
        // se espera hasta 20 s (Glide espera solo 2,5 s por defecto) y si falla se reintenta una vez.
        fun pedir(intento: Int) {
            val g = Glide.with(this).load(conClave(url)).timeout(20_000)
                .listener(object : com.bumptech.glide.request.RequestListener<Drawable> {
                    override fun onLoadFailed(e: com.bumptech.glide.load.engine.GlideException?, m: Any?,
                                              t: com.bumptech.glide.request.target.Target<Drawable>, primero: Boolean): Boolean {
                        if (intento == 0) img.postDelayed({ if (img.getTag(R.id.url_miniatura) == url) pedir(1) }, 1500)
                        return false
                    }
                    override fun onResourceReady(r: Drawable, m: Any, t: com.bumptech.glide.request.target.Target<Drawable>?,
                                                 d: com.bumptech.glide.load.DataSource, primero: Boolean) = false
                })
            (if (redonda) g.transform(Ovalado()) else g.centerCrop()).into(img)
        }
        img.setTag(R.id.url_miniatura, url)
        pedir(0)
    }

    private fun encabezado(texto: String) = TextView(this).apply {
        text = texto
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(40), dp(24), dp(40), dp(12))
        // franja fija: fondo propio y siempre por encima de las miniaturas (al bajar, pasan por debajo
        // y no tapan el título ni el mes y año)
        setBackgroundColor(Color.BLACK)
        translationZ = 30f
    }

    private fun fondoOpcion() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            setColor(Color.argb(90, 255, 255, 255)); cornerRadius = dp(6).toFloat(); setStroke(dp(2), Color.WHITE)
        })
        addState(intArrayOf(), GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(6).toFloat() })
    }

    // ================================================================ registro de fallas y estado de la Shield

    private fun agregarLinea(clave: String, texto: String, max: Int) {
        val hora = java.text.SimpleDateFormat("dd-MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val lista = (prefs.getString(clave, "") ?: "").split("\n").filter { it.isNotBlank() }
        prefs.edit().putString(clave, (listOf("$hora · $texto") + lista).take(max).joinToString("\n")).commit()
    }
    private fun lineas(clave: String) = (prefs.getString(clave, "") ?: "").split("\n").filter { it.isNotBlank() }

    /** Fallas de la app: cierres, conexión con Immich, álbumes que no abren. */
    private fun registrarFalla(texto: String) = agregarLinea("fallas", texto, 30)

    /** Problemas con videos (por ejemplo, cuando hay que pasarlos a VLC). */
    private fun registrarCorte(texto: String) = agregarLinea("cortes", texto, 60)

    private val inicioApp = System.currentTimeMillis()
    private fun mb(b: Long) = "${b / (1024 * 1024)} MB"
    private fun duracionTexto(ms: Long): String { val m = ms / 60_000; return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min" }

    private fun estadoShield(): String {
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val usoApp = runCatching { am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss * 1024L }.getOrDefault(0L)
        return buildString {
            append("MEMORIA DE LA SHIELD\n")
            append("Total: ${mb(mi.totalMem)} · Libre: ${mb(mi.availMem)} (${mi.availMem * 100 / mi.totalMem}%)\n")
            append(if (mi.lowMemory) "⚠ Android está con POCA MEMORIA\n" else "Android con memoria suficiente\n")
            append("\nCLIMA: ${textoClima()} · ${prefs.getString("clima_estado", "todavía sin datos")}\n")
            append("\nSR. PLEX FOTOS\n")
            append("Usa: ${mb(usoApp)}\n")
            append("Abierta hace: ${duracionTexto(System.currentTimeMillis() - inicioApp)}\n")
            append("Versión: v${BuildConfig.VERSION_NAME}\n")
            append("\nHISTORIAL (cada 15 min: libre de la Shield · usada por la app)\n")
            append(lineas("memoria").ifEmpty { listOf("Todavía sin datos (se anota cada 15 minutos).") }.joinToString("\n"))
        }
    }

    private val anotarMemoria = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 15 * 60_000L)
            runCatching {
                val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val usoApp = am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss * 1024L
                agregarLinea("memoria", "libre ${mb(mi.availMem)} · app ${mb(usoApp)}" + if (mi.lowMemory) " · ⚠ poca memoria" else "", 48)
            }
        }
    }

    private fun verFallas() {
        val app = lineas("fallas"); val cortes = lineas("cortes")
        val opciones = arrayOf("💥 Fallas de la app (${app.size})", "🎬 Problemas con videos (${cortes.size})", "🧠 Estado de la Shield")
        dialogo().setTitle("Registro de fallas")
            .setItems(opciones) { _, cual ->
                when (cual) {
                    0 -> verRegistro("Fallas de la app", app.ifEmpty { listOf("Sin fallas.") }.joinToString("\n\n"))
                    1 -> verRegistro("Problemas con videos", cortes.ifEmpty { listOf("Ninguno.") }.joinToString("\n"))
                    else -> verRegistro("Estado de la Shield", estadoShield())
                }
            }
            .setNeutralButton("Borrar todo") { _, _ -> prefs.edit().remove("fallas").remove("cortes").apply(); mostrarAviso("Registro borrado", 2500) }
            .setNegativeButton("Cerrar", null)
            .show().also { estiloMenu(it); ajustarAncho(it) }
    }

    /** Un registro en pantalla completa; «Volver» regresa a elegir. */
    private fun verRegistro(titulo: String, texto: String) {
        val d = dialogo().setTitle(titulo).setMessage(texto)
            .setPositiveButton("Volver") { _, _ -> verFallas() }
            .show()
        estiloMenu(d)
        d.findViewById<TextView>(android.R.id.message)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        d.window?.setLayout(MATCH, MATCH)
    }

    /** Menú del ancho de su opción más larga (como en Sr. Plex En Vivo); tope 60% de la pantalla. */
    private fun ajustarAncho(d: AlertDialog) {
        val pintura = android.text.TextPaint().apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18f, resources.displayMetrics) }
        val textos = mutableListOf<String>()
        d.listView?.adapter?.let { a -> for (i in 0 until a.count) textos += a.getItem(i).toString() }
        d.findViewById<TextView>(resources.getIdentifier("alertTitle", "id", "android"))?.text?.let { textos += it.toString() }
        val largo = textos.maxOfOrNull { pintura.measureText(it) } ?: 0f
        val ancho = (largo + dp(110)).coerceIn(dp(300).toFloat(), resources.displayMetrics.widthPixels * 0.6f)
        d.window?.setLayout(ancho.toInt(), WRAP)
    }

    /** Igual que Chile en Vivo: el fondo original del menú con algo de transparencia, sin oscurecer lo de atrás. */
    private fun estiloMenu(d: AlertDialog) {
        d.window?.decorView?.background?.mutate()?.alpha = 205
        d.window?.setDimAmount(0f)
        // solo se marca donde está el cursor: si baja a los botones, la lista deja de verse marcada
        // y el botón elegido queda con borde blanco (igual que en Sr. Plex En Vivo)
        fun marca() = GradientDrawable().apply {
            setColor(Color.argb(90, 255, 255, 255)); setStroke(dp(2), Color.WHITE); cornerRadius = dp(6).toFloat()
        }
        d.listView?.let { lista ->
            val sel = marca()
            lista.selector = sel
            lista.setDrawSelectorOnTop(false)
            lista.setOnFocusChangeListener { _, foco ->
                lista.selector = if (foco) sel else android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                lista.invalidate()
            }
        }
        for (b in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            d.getButton(b)?.apply {
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), marca())
                    addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                }
                // botones más chicos, para que quepan en una sola fila
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                isAllCaps = false
                minWidth = 0; minimumWidth = 0
                setPadding(dp(10), paddingTop, dp(10), paddingBottom)
            }
        }
        // los botones siempre en una fila horizontal (si no caben, Android los apila y se pierden abajo)
        (d.getButton(AlertDialog.BUTTON_POSITIVE)?.parent as? LinearLayout)?.let { fila ->
            runCatching { fila.javaClass.getMethod("setAllowStacking", Boolean::class.javaPrimitiveType).invoke(fila, false) }
            fila.orientation = LinearLayout.HORIZONTAL
            fila.requestLayout()
        }
    }

    /** Borde blanco y un leve zoom en el cuadro donde está el control. */
    private fun enfocar(v: View, foco: Boolean) {
        v.animate().scaleX(if (foco) 1.05f else 1f).scaleY(if (foco) 1.05f else 1f).setDuration(120).start()
        v.translationZ = if (foco) 10f else 0f
    }

    private fun bordeFoco() = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            setColor(Color.WHITE); cornerRadius = dp(8).toFloat()
        })
        addState(intArrayOf(), GradientDrawable().apply { setColor(0xFF1E1E1E.toInt()); cornerRadius = dp(8).toFloat() })
    }

    private fun fichaFoto(alto: Int) = FrameLayout(this).apply {
        layoutParams = RecyclerView.LayoutParams(MATCH, alto).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = bordeFoco()
        isFocusable = true; isClickable = true
        addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(TextView(context).apply {
            text = "▶"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END))
    }

    private fun textoTiempo() = TextView(this).apply {
        setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); typeface = Typeface.MONOSPACE
    }

    /** 75000 → "1:15"; 3725000 → "1:02:05" */
    private fun reloj(ms: Long): String {
        val t = ms / 1000; val h = t / 3600; val m = (t % 3600) / 60; val s = t % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    /**
     * Recuadro de información, abajo a la derecha (visor y presentación), igual al de Chile en Vivo:
     * la fecha en negrita, debajo el lugar y la resolución (en verde), y el logo de la app al final.
     */
    /** Relojes de los recuadros (24 h con segundos), se actualizan cada segundo. */
    private val relojes = mutableListOf<TextView>()
    private val formatoReloj = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
    private val relojBanner = object : Runnable {
        override fun run() {
            val ahora = System.currentTimeMillis()
            val t = formatoReloj.format(java.util.Date(ahora))
            relojes.forEach { it.text = t }
            handler.postDelayed(this, 1000 - ahora % 1000)
        }
    }

    // ================================================================ vista nerd y lista mini

    private lateinit var txtNerd: TextView
    private lateinit var colMini: LinearLayout
    private val imgsMini = mutableListOf<ImageView>()
    private val textosMini = mutableListOf<Pair<TextView, TextView>>()
    private val filasMini = mutableListOf<View>()
    private var nerdActivo = false
    private var nerdId = ""
    private val detalles = HashMap<String, CharSequence>()
    private var miniFotos: List<Foto> = emptyList()
    private var miniSel = 0
    private var miniElegir: ((Int) -> Unit)? = null
    private var miniAlCerrar: (() -> Unit)? = null

    private fun panelOscuro() = GradientDrawable().apply { setColor(Color.argb(150, 10, 14, 20)); cornerRadius = dp(8).toFloat() }

    private fun crearPanelesLado(raiz: FrameLayout) {
        txtNerd = TextView(this).apply {
            setTextColor(Color.rgb(230, 230, 230))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.1f)
            background = panelOscuro()
            setPadding(dp(12), dp(9), dp(12), dp(9))
            visibility = View.GONE
        }
        // al centro a la derecha (la lista mini va al centro a la izquierda)
        raiz.addView(txtNerd, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.END).apply {
            rightMargin = dp(20)
        })
        colMini = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        // tres recuadros como el banner: miniatura, fecha y lugar; la elegida al medio con borde azul
        repeat(3) { k ->
            val medio = k == 1
            val fila = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.argb(if (medio) 185 else 130, 10, 14, 20)); cornerRadius = dp(8).toFloat()
                    if (medio) setStroke(dp(2), AZUL)
                }
                setPadding(dp(if (medio) 8 else 6), dp(6), dp(10), dp(6))
                alpha = if (medio) 1f else 0.6f
            }
            val w = dp(if (medio) 64 else 52)
            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(4).toFloat())
                }
            }
            val textos = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
            val fecha = TextView(this).apply {
                setTextColor(Color.WHITE); isSingleLine = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (medio) 15f else 13f)
                if (medio) typeface = Typeface.DEFAULT_BOLD
            }
            val lugar = TextView(this).apply {
                setTextColor(Color.argb(200, 255, 255, 255)); isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            textos.addView(fecha, LinearLayout.LayoutParams(MATCH, WRAP)); textos.addView(lugar, LinearLayout.LayoutParams(MATCH, WRAP))
            fila.addView(img, LinearLayout.LayoutParams(w, w * 3 / 4))
            fila.addView(textos, LinearLayout.LayoutParams(0, WRAP, 1f))
            imgsMini.add(img); textosMini.add(fecha to lugar); filasMini.add(fila)
            colMini.addView(fila, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = if (k == 0) 0 else dp(5) })
        }
        raiz.addView(colMini, FrameLayout.LayoutParams(dp(300), WRAP, Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dp(20) })
    }

    private fun anchoPantallaReal() = resources.displayMetrics.widthPixels

    private fun panelesVisibles() = (::txtNerd.isInitialized && txtNerd.visibility == View.VISIBLE) || miniAbierta()

    private fun avisarPaneles() = pila.lastOrNull()?.panelesCambiaron()

    private fun cerrarPaneles() {
        if (!::txtNerd.isInitialized) return
        nerdActivo = false; txtNerd.visibility = View.GONE
        handler.removeCallbacks(cerrarMiniSolo); colMini.visibility = View.GONE
        miniElegir = null; miniAlCerrar = null
    }

    // ---- vista nerd: → la abre y la cierra; se va actualizando con cada foto

    private fun alternarNerd(f: Foto?) {
        nerdActivo = !nerdActivo
        if (nerdActivo) { txtNerd.bringToFront(); refrescarNerd(f) } else txtNerd.visibility = View.GONE
        avisarPaneles()
    }

    private fun refrescarNerd(f: Foto?) {
        if (!nerdActivo || f == null) return
        nerdId = f.id
        txtNerd.visibility = View.VISIBLE
        detalles[f.id]?.let { txtNerd.text = it; return }
        txtNerd.text = textoNerd(f, null)
        val a = api ?: return
        hilos.execute {
            val d = runCatching { a.detalle(f.id) }.getOrNull()
            runOnUiThread {
                val t = textoNerd(f, d)
                if (d != null) detalles[f.id] = t
                if (nerdId == f.id && nerdActivo) txtNerd.text = t
            }
        }
    }

    private fun textoNerd(f: Foto, d: org.json.JSONObject?): CharSequence {
        fun limpio(v: String?) = v?.takeIf { it.isNotBlank() && it != "null" }
        val exif = d?.optJSONObject("exifInfo")
        val nombre = limpio(d?.optString("originalFileName")) ?: (if (f.video) "Video" else "Foto")
        val fecha = f.fecha.take(10).split("-").reversed().joinToString("-")
        val equipo = listOfNotNull(limpio(exif?.optString("make")), limpio(exif?.optString("model")))
            .distinct().joinToString(" ").let { m -> if (m.startsWith("Apple ")) m.removePrefix("Apple ") else m }
        val lugar = limpio(exif?.optString("city")) ?: f.lugar.substringBefore(",").ifBlank { null }
        val w = exif?.optInt("exifImageWidth")?.takeIf { it > 0 } ?: f.ancho
        val h = exif?.optInt("exifImageHeight")?.takeIf { it > 0 } ?: f.alto
        val bytes = exif?.optLong("fileSizeInByte") ?: 0L
        val tam = if (bytes > 0) String.format(java.util.Locale("es", "CL"), "%.1f MB", bytes / 1048576.0) else null
        val personas = d?.optJSONArray("people")?.let { arr ->
            (0 until arr.length()).mapNotNull { limpio(arr.optJSONObject(it)?.optString("name")) }
        }.orEmpty()
        val carpeta = limpio(d?.optString("originalPath"))?.let { r ->
            r.removePrefix("/mnt/fotos/").substringBeforeLast("/").substringAfterLast("/").ifBlank { null }
        }
        val sb = android.text.SpannableStringBuilder()
        sb.append(nombre)
        sb.setSpan(android.text.style.ForegroundColorSpan(Color.rgb(93, 202, 165)), 0, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("\n" + listOfNotNull(fecha, equipo.ifBlank { null }).joinToString(" · "))
        sb.append("\n" + listOfNotNull(lugar, if (w > 0 && h > 0) "${w}×${h}" else null).joinToString(" · ").ifBlank { "sin lugar" })
        val ultima = listOfNotNull(tam, personas.take(3).joinToString(", ").ifBlank { null }).joinToString(" · ")
        if (ultima.isNotBlank()) sb.append("\n" + ultima)
        if (carpeta != null) sb.append("\n📁 $carpeta")
        if (f.video) {
            // duración que informa Immich ("0:01:23.456") y el reproductor que se usa
            val dur = limpio(d?.optString("duration"))?.substringBefore(".")?.removePrefix("0:")?.removePrefix("00:")
            val rep = when (reproductorElegido()) { "vlc" -> "VLC"; "externo" -> "otra app"; else -> "Android" }
            sb.append("\n🎬 " + listOfNotNull(dur, "reproductor $rep").joinToString(" · "))
        }
        if (d == null) sb.append("\n…")
        return sb
    }

    // ---- lista mini: ↑ ↓ mueven, OK elige, ← o Atrás cierran; se cierra sola a los 8 s

    private fun miniAbierta() = ::colMini.isInitialized && colMini.visibility == View.VISIBLE

    private val cerrarMiniSolo = Runnable { cerrarMini() }

    private fun abrirMini(fotos: List<Foto>, i: Int, alCerrar: (() -> Unit)? = null, elegir: (Int) -> Unit) {
        if (fotos.isEmpty()) return
        miniFotos = fotos; miniSel = i.coerceIn(0, fotos.size - 1); miniElegir = elegir; miniAlCerrar = alCerrar
        // una o la otra: al abrir la lista mini se cierra la vista nerd
        if (nerdActivo) { nerdActivo = false; txtNerd.visibility = View.GONE }
        colMini.visibility = View.VISIBLE
        colMini.bringToFront()
        pintarMini()
        avisarPaneles()
    }

    private fun cerrarMini(eligio: Int? = null) {
        handler.removeCallbacks(cerrarMiniSolo)
        colMini.visibility = View.GONE
        val e = miniElegir; val c = miniAlCerrar
        miniElegir = null; miniAlCerrar = null
        if (eligio != null) e?.invoke(eligio) else c?.invoke()
        avisarPaneles()
    }

    private fun pintarMini() {
        val a = api
        for (k in 0..2) {
            val f = miniFotos.getOrNull(miniSel + k - 1)
            filasMini[k].visibility = if (f == null) View.INVISIBLE else View.VISIBLE
            if (f == null) continue
            if (a != null) cargar(imgsMini[k], a.miniatura(f.id))
            val (fecha, lugar) = textosMini[k]
            fecha.text = fechaCorta(f.fecha) + if (f.video) "  🎬" else ""
            lugar.text = f.lugar.substringBefore(",").ifBlank { "${miniSel + k} de ${miniFotos.size}" }
        }
        handler.removeCallbacks(cerrarMiniSolo)
        handler.postDelayed(cerrarMiniSolo, 8000)
    }

    private val MESES = listOf("ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic")
    private fun fechaCorta(f: String): String {
        val p = f.take(10).split("-")
        val m = p.getOrNull(1)?.toIntOrNull() ?: return f.take(10)
        return "${p.getOrNull(2)?.toIntOrNull() ?: ""} ${MESES.getOrElse(m - 1) { "" }} ${p[0]}"
    }

    private fun teclaMini(event: KeyEvent) {
        val k = event.keyCode
        val ok = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER
        // Atrás se toma al soltar (así no sigue hacia la pantalla de atrás)
        if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE) { if (event.action == KeyEvent.ACTION_UP) cerrarMini(); return }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0 && !(k == KeyEvent.KEYCODE_DPAD_UP || k == KeyEvent.KEYCODE_DPAD_DOWN)) return
        when {
            ok -> cerrarMini(miniSel)
            k == KeyEvent.KEYCODE_DPAD_UP -> { if (miniSel > 0) { miniSel--; pintarMini() } }
            k == KeyEvent.KEYCODE_DPAD_DOWN -> { if (miniSel < miniFotos.size - 1) { miniSel++; pintarMini() } }
            else -> cerrarMini()
        }
    }

    inner class Banner {
        private val txtFecha = TextView(this@MainActivity).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        private val txtDetalle = TextView(this@MainActivity).apply {
            setTextColor(Color.argb(220, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        private var lugar = ""
        private var res: String? = null
        private val textos = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(txtFecha); addView(txtDetalle)
        }
        private val columnaLogo = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.mipmap.ic_srplex_fotos)
                scaleType = ImageView.ScaleType.CENTER_CROP
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) =
                        o.setRoundRect(0, 0, v.width, v.height, dp(6).toFloat())
                }
            }, LinearLayout.LayoutParams(dp(36), dp(36)))
            addView(TextView(this@MainActivity).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                includeFontPadding = false
                isSingleLine = true
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, dp(2), 0, 0)
                relojes += this
            }, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        val vista = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(9), dp(13), dp(9))
            background = GradientDrawable().apply { setColor(Color.argb(120, 0, 0, 0)); cornerRadius = dp(8).toFloat() }
            addView(textos)
            addView(columnaLogo, LinearLayout.LayoutParams(dp(58), WRAP).apply { leftMargin = dp(12) })
            addView(crearClima(), LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(6) })
        }
        fun ubicacion() = FrameLayout.LayoutParams(WRAP, WRAP, gravedadBanner()).apply {
            setMargins(dp(24), dp(24), dp(24), dp(24))
        }
        fun reubicar() { vista.layoutParams = ubicacion() }
        fun mostrar(f: Foto) {
            txtFecha.text = fechaBonita(f.fecha)
            lugar = f.lugar
            res = textoRes(f)
            pintar()
        }
        fun ponerRes(texto: String?) { res = etiquetaVideo(texto); pintar() }
        private fun pintar() {
            val sb = android.text.SpannableStringBuilder()
            // ancho fijo = lo que mide un texto de referencia con la letra real del banner (elegido por Cristian);
            // el lugar se resume si no cabe; los MP siempre se ven
            val pinta = android.text.TextPaint(txtDetalle.paint)
            val anchoFijo = pinta.measureText("📷 La Romana, Rep. Dom.  ·  ") +
                android.text.TextPaint(pinta).apply { isFakeBoldText = true }.measureText("9 MP")
            val finTxt = res?.takeIf { it.isNotBlank() }?.let { "  ·  $it" } ?: ""
            val pintaRes = android.text.TextPaint(pinta).apply { isFakeBoldText = true }
            val libre = anchoFijo - pinta.measureText("📷 ") - pintaRes.measureText(finTxt) - dp(4)
            var l = abreviarPais(lugar.trim())
            if (l.isNotEmpty() && pinta.measureText(l) > libre) l = l.substringBefore(",").trim()
            if (l.isNotEmpty() && pinta.measureText(l) > libre) {
                while (l.length > 2 && pinta.measureText("$l…") > libre) l = l.dropLast(1)
                l = l.trimEnd(' ', ',') + "…"
            }
            if (l.isNotBlank()) sb.append("📷 ").append(l) // 📍 queda para la ciudad del clima
            res?.takeIf { it.isNotBlank() }?.let {
                if (sb.isNotEmpty()) sb.append("  ·  ")
                val ini = sb.length
                sb.append(it)
                sb.setSpan(android.text.style.ForegroundColorSpan(Color.rgb(40, 175, 85)), ini, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), ini, sb.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            txtDetalle.text = sb
            txtDetalle.visibility = if (sb.isEmpty()) View.GONE else View.VISIBLE
            // siempre el mismo ancho: el logo, el reloj y el clima no se mueven de foto en foto
            val ancho = maxOf(anchoFijo, android.text.Layout.getDesiredWidth(txtFecha.text, txtFecha.paint)).toInt() + dp(2)
            textos.layoutParams = (textos.layoutParams as LinearLayout.LayoutParams).apply { width = ancho }
            txtFecha.requestLayout(); txtDetalle.requestLayout(); vista.requestLayout()
        }
    }

    private fun textoRes(f: Foto): String? {
        if (f.video || f.ancho <= 0 || f.alto <= 0) return null
        val mp = f.ancho.toLong() * f.alto / 1_000_000.0
        return "${"%.0f".format(mp.coerceAtLeast(1.0))} MP"
    }

    /** Países largos abreviados en el banner («República Dominicana» → «Rep. Dom.»). */
    private val PAISES_CORTOS = mapOf(
        "República Dominicana" to "Rep. Dom.", "Dominican Republic" to "Rep. Dom.",
        "Estados Unidos" to "EE. UU.", "United States" to "EE. UU.", "United States of America" to "EE. UU.",
        "Reino Unido" to "R. Unido", "United Kingdom" to "R. Unido", "Emiratos Árabes Unidos" to "EAU",
        "United Arab Emirates" to "EAU", "Países Bajos" to "P. Bajos", "Netherlands" to "P. Bajos",
        "Nueva Zelanda" to "N. Zelanda", "New Zealand" to "N. Zelanda", "Sudáfrica" to "Sudáfrica",
        "Bosnia y Herzegovina" to "Bosnia", "Trinidad y Tobago" to "Trinidad", "Costa Rica" to "C. Rica",
        "Puerto Rico" to "P. Rico", "Arabia Saudita" to "A. Saudita", "Saudi Arabia" to "A. Saudita"
    )

    private fun abreviarPais(lugar: String): String {
        val i = lugar.lastIndexOf(',')
        if (i < 0) return lugar
        val pais = lugar.substring(i + 1).trim()
        return PAISES_CORTOS[pais]?.let { lugar.substring(0, i).trim() + ", " + it } ?: lugar
    }

    /** Videos: «3840×2160 · H.265» → «4K» (SD/HD/FHD/2K/4K). */
    private fun etiquetaVideo(t: String?): String? {
        val m = Regex("(\\d+)\\s*[×x]\\s*(\\d+)").find(t ?: return null) ?: return t
        val (a, b) = m.destructured
        val lado = maxOf(a.toInt(), b.toInt())
        return when { lado >= 3200 -> "4K"; lado >= 2200 -> "2K"; lado >= 1700 -> "FHD"; lado >= 1100 -> "HD"; else -> "SD" }
    }

    private fun miles(n: Int) = String.format(java.util.Locale("es", "CL"), "%,d", n)

    private fun tituloMes() = TextView(this).apply {
        layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(6), dp(18), dp(6), dp(6))
        isFocusable = false
    }

    private fun fichaGrupo(redonda: Boolean = false): FrameLayout {
        if (redonda) return fichaPersona()
        return fichaRectangular()
    }

    /** Persona: la cara en un óvalo (un pelín más alto que ancho), con el nombre debajo. Con el foco, se rodea de blanco. */
    private fun fichaPersona() = FrameLayout(this).apply {
        val ancho = (resources.displayMetrics.widthPixels - dp(72)) / 5
        val anchoOvalo = ancho * 7 / 10
        val altoOvalo = anchoOvalo * 6 / 5
        layoutParams = RecyclerView.LayoutParams(MATCH, altoOvalo + dp(58)).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) }
        isFocusable = true; isClickable = true
        addView(ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setPadding(dp(4), dp(4), dp(4), dp(4))
            isDuplicateParentStateEnabled = true
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(Color.WHITE)
                })
                addState(intArrayOf(), GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF1E1E1E.toInt()) })
            }
        }, FrameLayout.LayoutParams(anchoOvalo, altoOvalo, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        addView(View(context).apply { visibility = View.GONE }, FrameLayout.LayoutParams(0, 0))
        addView(TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), dp(4))
        }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
    }

    private fun fichaRectangular() = FrameLayout(this).apply {
        val ancho = (resources.displayMetrics.widthPixels - dp(72)) / 5
        layoutParams = RecyclerView.LayoutParams(MATCH, ancho * 3 / 4).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) }
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = bordeFoco()
        isFocusable = true; isClickable = true
        addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(View(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xDD000000.toInt()))
        }, FrameLayout.LayoutParams(MATCH, MATCH))
        addView(TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(dp(12), dp(8), dp(12), dp(10))
        }, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
    }

    private fun botonGrande(icono: String, texto: String, accion: () -> Unit) = TextView(this).apply {
        text = "$icono\n$texto"
        // ícono siempre a la misma altura y el texto debajo (una o dos líneas): la fila queda pareja
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        setPadding(dp(4), dp(11), dp(4), dp(4))
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(dp(2).toFloat(), 1f)
        isFocusable = true; isClickable = true
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                setColor(AZUL); cornerRadius = dp(12).toFloat(); setStroke(dp(2), Color.WHITE)
            })
            addState(intArrayOf(), GradientDrawable().apply { setColor(0x99202020.toInt()); cornerRadius = dp(12).toFloat() })
        }
        setOnClickListener { accion() }
        setOnFocusChangeListener { v, f ->   // zoom más suave que en las grillas, para que no se vea desalineado
            v.animate().scaleX(if (f) 1.03f else 1f).scaleY(if (f) 1.03f else 1f).setDuration(120).start()
            v.translationZ = if (f) 10f else 0f
        }
        // si la palabra más larga no cabe en el ancho del botón ("Presentación"), la letra se achica lo justo
        // para que no se corte en dos líneas; los demás botones quedan igual
        addOnLayoutChangeListener { v, l, _, r, _, ol, _, or_, _ ->
            if (r - l == or_ - ol) return@addOnLayoutChangeListener
            val tv = v as TextView
            val disponible = (r - l - tv.paddingLeft - tv.paddingRight - dp(6)).toFloat()
            if (disponible <= 0) return@addOnLayoutChangeListener
            val p = android.text.TextPaint(tv.paint).apply { textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics) }
            val larga = texto.split(" ").maxOf { p.measureText(it) }
            val sp = if (larga > disponible) maxOf(9f, 14f * disponible / larga) else 14f
            tv.post { tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp) }
        }
    }

    /** Pestaña Fotos / Videos: azul si está elegida, borde blanco si tiene el foco. */
    private fun pestana(texto: String, accion: () -> Unit) = TextView(this).apply {
        text = texto
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        typeface = Typeface.DEFAULT_BOLD
        isFocusable = true; isClickable = true
        val r = dp(22).toFloat()
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused, android.R.attr.state_selected), GradientDrawable().apply {
                setColor(AZUL); cornerRadius = r; setStroke(dp(2), Color.WHITE)
            })
            addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                setColor(0xCC404040.toInt()); cornerRadius = r; setStroke(dp(2), Color.WHITE)
            })
            addState(intArrayOf(android.R.attr.state_selected), GradientDrawable().apply { setColor(AZUL); cornerRadius = r })
            addState(intArrayOf(), GradientDrawable().apply { setColor(0x99202020.toInt()); cornerRadius = r })
        }
        setOnClickListener { accion() }
        setOnFocusChangeListener { v, f -> enfocar(v, f) }
    }

    private fun enfocarPosicion(lista: RecyclerView, pos: Int) {
        val n = lista.adapter?.itemCount ?: 0
        if (n == 0) { lista.requestFocus(); return }
        val p = pos.coerceIn(0, n - 1)
        // la deja a un tercio de la pantalla, con su fila de arriba a la vista
        val lm = lista.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager
        if (lm != null) lm.scrollToPositionWithOffset(p, lista.height / 3) else lista.scrollToPosition(p)
        // el RecyclerView tarda un momento en acomodar las fichas (sobre todo al volver de otra pantalla):
        // se reintenta hasta que la ficha exista, en vez de caer en la primera que esté a la vista
        fun intentar(veces: Int) {
            val h = lista.findViewHolderForAdapterPosition(p)
            when {
                h != null -> h.itemView.requestFocus()
                veces > 0 -> lista.postDelayed({ intentar(veces - 1) }, 40)
                else -> lista.getChildAt(0)?.requestFocus()
            }
        }
        lista.post { intentar(15) }
    }

    private fun fechaBonita(iso: String): String {
        val meses = listOf("ene", "feb", "mar", "abr", "may", "jun", "jul", "ago", "sep", "oct", "nov", "dic")
        val a = iso.take(4); val m = iso.drop(5).take(2).toIntOrNull(); val d = iso.drop(8).take(2).toIntOrNull()
        return if (m == null || d == null || m !in 1..12) a else "$d ${meses[m - 1]} $a"
    }

    private val quitarAviso = Runnable { aviso.visibility = View.GONE }

    private fun mostrarAviso(texto: String, ms: Long) {
        aviso.text = texto
        aviso.visibility = View.VISIBLE
        aviso.bringToFront()
        handler.removeCallbacks(quitarAviso)
        if (ms > 0) handler.postDelayed(quitarAviso, ms)
    }

    private fun ocultarAviso() { handler.removeCallbacks(quitarAviso); aviso.visibility = View.GONE }
}
