package cl.casa.camaras

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Sr. Plex Cámaras Casa: muestra las cámaras de un NVR Hikvision (RTSP) en Android TV.
 * Los datos del NVR se guardan solo en esta TV.
 * - Mosaico con todas las cámaras en baja calidad (sub-stream, canal X02).
 * - OK abre una cámara a pantalla completa en alta calidad (canal X01); ◀ ▶ cambian de cámara.
 * - "Rotar solas" recorre las cámaras a pantalla completa; OK pausa o reanuda la rotación.
 * - Ajustes: botón del mosaico, mantener OK apretado sobre una cámara o la tecla MENÚ.
 * - Atrás en el mosaico cierra la app.
 * - Usa la IP de la casa si responde; si no, la dirección remota (Tailscale o DDNS).
 */
class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private val handler = Handler(Looper.getMainLooper())
    private var libVLC: LibVLC? = null

    private lateinit var raiz: FrameLayout
    private lateinit var grilla: LinearLayout
    private lateinit var aviso: TextView

    private val visores = mutableListOf<Visor>()
    private var completo: Visor? = null
    private var capaCompleta: FrameLayout? = null
    private var etiquetaCompleta: TextView? = null
    private var camaraCompleta = 1

    /** Dirección (host) y puerto que se están usando ahora. */
    private var host: String? = null
    private var puerto = 554
    private var activo = false
    private var tragarSoltarAtras = false
    private var generacion = 0

    /** Rotación automática a pantalla completa. */
    private var rotando = false
    private var rotacionPausada = false
    private fun segundosRotacion() = prefs.getInt("segundos", 15).coerceIn(5, 3600)
    private val rotar = Runnable { if (rotando && !rotacionPausada && completo != null) cambiarCompleto(+1) }

    private fun programarRotacion() {
        handler.removeCallbacks(rotar)
        if (rotando && !rotacionPausada) handler.postDelayed(rotar, segundosRotacion() * 1000L)
    }

    private val vigilante = object : Runnable {
        override fun run() {
            if (activo) {
                visores.forEach { it.revisar() }
                completo?.revisar()
                cargando?.revisar()
            }
            handler.postDelayed(this, 10_000)
        }
    }

    // ---------------------------------------------------------------- ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("ajustes", MODE_PRIVATE)

        raiz = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        grilla = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        raiz.addView(grilla, FrameLayout.LayoutParams(MATCH, MATCH))
        aviso = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = dp(8).toFloat() }
            visibility = View.GONE
        }
        raiz.addView(aviso, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(16), dp(16), dp(16), dp(16))
        })
        setContentView(raiz)

        libVLC = LibVLC(this, arrayListOf("--rtsp-tcp", "--no-stats", "--no-sub-autodetect-file"))
        cargarRadios()
        handler.postDelayed(vigilante, 10_000)
        handler.postDelayed({ buscarActualizacion(manual = false) }, 8000)
    }

    override fun onStart() {
        super.onStart()
        activo = true
        iniciarRadio()
        if (configurado()) conectar() else handler.post { abrirAjustes() }
    }

    override fun onStop() {
        activo = false
        generacion++
        handler.removeCallbacks(pasarPagina)
        cerrarCompleto(reanudarMosaico = false)
        visores.forEach { it.detener() }
        detenerRadio()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        visores.forEach { it.detener() }
        completo?.detener()
        detenerRadio()
        libVLC?.release()
        libVLC = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- conexión

    private fun configurado() = !prefs.getString("local", "").isNullOrBlank() || !prefs.getString("remota", "").isNullOrBlank()

    /** Separa "host:puerto" (el puerto es opcional). */
    private fun separar(texto: String, puertoPorDefecto: Int): Pair<String, Int>? {
        val t = texto.trim().removePrefix("rtsp://").trimEnd('/')
        if (t.isEmpty()) return null
        val i = t.lastIndexOf(':')
        if (i > 0 && t.count { it == ':' } == 1) {
            val p = t.substring(i + 1).toIntOrNull()
            if (p != null) return t.substring(0, i) to p
        }
        return t to puertoPorDefecto
    }

    private fun responde(destino: Pair<String, Int>, ms: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(destino.first, destino.second), ms) }
        true
    } catch (e: Exception) {
        false
    }

    /** Elige la dirección (casa o remota) y arma el mosaico. */
    private fun conectar() {
        val miGeneracion = ++generacion
        val puertoBase = prefs.getInt("puerto", 554)
        val local = separar(prefs.getString("local", "") ?: "", puertoBase)
        val remota = separar(prefs.getString("remota", "") ?: "", puertoBase)
        mostrarAviso("Conectando…", 0)
        construirMosaico()
        thread {
            val elegido: Pair<String, Int>?
            val texto: String
            when {
                local != null && responde(local, 1500) -> { elegido = local; texto = "Conectado en casa" }
                remota != null -> { elegido = remota; texto = "Conectado desde fuera" }
                else -> { elegido = local; texto = "El NVR no responde. Reintentando…" }
            }
            runOnUiThread {
                if (!activo || miGeneracion != generacion) return@runOnUiThread
                host = elegido?.first
                puerto = elegido?.second ?: puertoBase
                mostrarAviso(texto, 5000)
                visores.forEach { it.iniciar() }
            }
        }
    }

    private fun urlCanal(camara: Int, alta: Boolean): String {
        val usuario = prefs.getString("usuario", "") ?: ""
        val clave = prefs.getString("clave", "") ?: ""
        val credenciales = if (usuario.isNotEmpty()) "${Uri.encode(usuario)}:${Uri.encode(clave)}@" else ""
        val h = host ?: ""
        val hostUrl = if (h.contains(':')) "[$h]" else h // IPv6
        return "rtsp://$credenciales$hostUrl:$puerto/Streaming/Channels/$camara${if (alta) "01" else "02"}"
    }

    private fun cantidad() = prefs.getInt("cantidad", 7).coerceIn(1, 32)

    private fun nombre(camara: Int): String {
        val nombres = (prefs.getString("nombres", "") ?: "").split(',').map { it.trim() }
        return nombres.getOrNull(camara - 1)?.takeIf { it.isNotEmpty() } ?: "Cámara $camara"
    }

    // ---------------------------------------------------------------- mosaico

    // ---------------------------------------------------------------- vistas de mosaico

    /** Vistas posibles: "auto" (todas + botones) o "COLUMNASxFILAS". */
    private val VISTAS = listOf(
        "auto" to "Automático (todas + botones)",
        "1x1" to "1 cámara (1×1)",
        "2x1" to "2 en fila (2×1)",
        "3x1" to "3 en fila (3×1)",
        "4x1" to "4 en fila (4×1)",
        "5x1" to "5 en fila (5×1)",
        "6x1" to "6 en fila (6×1)",
        "7x1" to "7 en fila (7×1)",
        "2x2" to "4 cámaras (2×2)",
        "3x2" to "6 cámaras (3×2)",
        "4x2" to "8 cuadros (4×2)",
        "3x3" to "9 cuadros (3×3)",
        "4x4" to "16 cuadros (4×4)"
    )
    private var pagina = 0
    private var columnasActual = 1

    private fun vista() = prefs.getString("vista", "auto") ?: "auto"
    private fun nombreVista() = VISTAS.firstOrNull { it.first == vista() }?.second ?: "Automático"

    /** Columnas y filas elegidas, o null si es automático. */
    private fun dimensiones(): Pair<Int, Int>? {
        val partes = vista().split("x")
        if (partes.size != 2) return null
        val c = partes[0].toIntOrNull() ?: return null
        val f = partes[1].toIntOrNull() ?: return null
        return c.coerceIn(1, 8) to f.coerceIn(1, 8)
    }

    private fun cuadros() = dimensiones()?.let { it.first * it.second } ?: (cantidad() + 2)
    private fun paginas() = if (dimensiones() == null) 1 else maxOf(1, ceil(cantidad() / cuadros().toDouble()).toInt())

    private val pasarPagina = Runnable { if (activo && completo == null && paginas() > 1) irPagina(pagina + 1) }

    private fun programarPagina() {
        handler.removeCallbacks(pasarPagina)
        if (activo && completo == null && paginas() > 1) handler.postDelayed(pasarPagina, segundosRotacion() * 1000L)
    }

    private fun irPagina(p: Int, enfocarUltima: Boolean = false) {
        val total = paginas()
        pagina = ((p % total) + total) % total
        construirMosaico()
        if (host != null) visores.forEach { it.iniciar() }
        if (enfocarUltima) visores.lastOrNull()?.marco?.requestFocus()
        mostrarAviso("Página ${pagina + 1} de $total", 2500)
    }

    private fun construirMosaico() {
        visores.forEach { it.detener() }
        visores.clear()
        grilla.removeAllViews()

        val n = cantidad()
        val dim = dimensiones()
        val columnas: Int
        val filas: Int
        val primeraCamara: Int
        val camarasEnPagina: Int
        val conBotones: Boolean
        if (dim == null) {
            val celdas = n + 2 // cámaras + "Rotar solas" + "Ajustes"
            columnas = maxOf(1, ceil(sqrt(celdas.toDouble())).toInt())
            filas = ceil(celdas / columnas.toDouble()).toInt()
            primeraCamara = 1; camarasEnPagina = n; conBotones = true
            pagina = 0
        } else {
            columnas = dim.first; filas = dim.second
            val celdas = columnas * filas
            if (pagina >= paginas()) pagina = 0
            primeraCamara = pagina * celdas + 1
            camarasEnPagina = minOf(celdas, n - primeraCamara + 1)
            conBotones = celdas >= n // todas caben: los cuadros que sobran llevan los botones
        }
        columnasActual = columnas
        // Con 1 o 2 cuadros grandes conviene la transmisión principal (más nítida)
        val alta = columnas * filas <= 2
        var primero: View? = null
        var nBotones = 0

        for (f in 0 until filas) {
            val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            grilla.addView(fila, LinearLayout.LayoutParams(MATCH, 0, 1f))
            for (c in 0 until columnas) {
                val indice = f * columnas + c
                val celda: View = when {
                    indice < camarasEnPagina -> {
                        val camara = primeraCamara + indice
                        val visor = Visor(camara, alta = alta, tamanoTexto = if (alta) 18f else 14f)
                        if (alta) visor.silencio = true
                        visores.add(visor)
                        visor.marco.setOnClickListener { abrirCompleto(camara) }
                        visor.marco.setOnLongClickListener { abrirAjustes(); true }
                        visor.marco
                    }
                    conBotones && nBotones == 0 -> { nBotones++; boton("▶\nRotar solas") { iniciarRotacion() } }
                    conBotones && nBotones == 1 -> { nBotones++; boton("⚙\nAjustes") { abrirAjustes() } }
                    else -> View(this)
                }
                if (primero == null) primero = celda
                fila.addView(celda, LinearLayout.LayoutParams(0, MATCH, 1f))
            }
        }
        primero?.requestFocus()
        programarPagina()
    }

    private fun elegirVista(listo: () -> Unit) {
        val actual = VISTAS.indexOfFirst { it.first == vista() }.coerceAtLeast(0)
        dialogo().setTitle("Vista de mosaico")
            .setSingleChoiceItems(VISTAS.map { it.second }.toTypedArray(), actual) { d, i ->
                prefs.edit().putString("vista", VISTAS[i].first).apply()
                d.dismiss()
                pagina = 0
                if (completo == null) {
                    construirMosaico()
                    if (host != null) visores.forEach { it.iniciar() }
                }
                listo()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun boton(texto: String, accion: () -> Unit): View = FrameLayout(this).apply {
        isFocusable = true
        isClickable = true
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = borde(false)
        setOnFocusChangeListener { v, tiene -> v.background = borde(tiene) }
        setOnClickListener { accion() }
        addView(TextView(context).apply {
            text = texto
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setBackgroundColor(0xFF101418.toInt())
        }, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun borde(enfocado: Boolean) = GradientDrawable().apply {
        setColor(Color.BLACK)
        setStroke(dp(3), if (enfocado) Color.WHITE else 0xFF202020.toInt())
    }

    // ---------------------------------------------------------------- pantalla completa

    private fun iniciarRotacion() {
        if (host == null) { mostrarAviso("Todavía no hay conexión con el NVR", 4000); return }
        rotando = true
        rotacionPausada = false
        abrirCompleto(1)
    }

    /** Cámara que se está conectando por detrás (la siguiente, o la que se pidió con ◀ ▶). */
    private var cargando: Visor? = null
    private var cargandoLista = false
    /** true: mostrarla apenas esté lista. false: es solo una precarga de la siguiente. */
    private var cargandoMostrar = false

    private fun nuevoVisorCompleto(camara: Int, silencio: Boolean): Visor {
        val v = Visor(camara, alta = true, tamanoTexto = 20f, textura = true)
        v.marco.setPadding(0, 0, 0, 0)
        v.marco.background = null
        v.marco.isFocusable = false
        v.marco.isClickable = false
        v.etiqueta.visibility = View.GONE
        v.silencio = silencio
        v.alListo = { listo -> visorListo(listo) }
        return v
    }

    /** Abre la pantalla completa desde el mosaico. */
    private fun abrirCompleto(camara: Int) {
        if (host == null) return
        handler.removeCallbacks(pasarPagina)
        visores.forEach { it.detener() } // libera ancho de banda y decodificadores
        val seguirRotando = rotando
        cerrarCompleto(reanudarMosaico = false)
        rotando = seguirRotando
        camaraCompleta = camara

        val capa = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            setOnClickListener { cerrarCompleto() }
        }
        val etiqueta = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply { setColor(0xAA000000.toInt()); cornerRadius = dp(8).toFloat() }
        }
        capa.addView(etiqueta, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(24), dp(24), dp(24), dp(24))
        })
        raiz.addView(capa, FrameLayout.LayoutParams(MATCH, MATCH))
        aviso.bringToFront()
        capaCompleta = capa
        etiquetaCompleta = etiqueta

        val visor = nuevoVisorCompleto(camara, silencio = musica())
        capa.addView(visor.marco, 0, FrameLayout.LayoutParams(MATCH, MATCH))
        completo = visor
        capa.requestFocus()
        visor.iniciar()
        mostrarEtiqueta()
        programarRotacion()
    }

    /** Arriba a la izquierda: nombre y resolución real de la cámara, unos 5 segundos. */
    private fun mostrarEtiqueta(texto: String? = null) {
        val e = etiquetaCompleta ?: return
        e.text = texto ?: textoResolucion()
        e.visibility = View.VISIBLE
        e.bringToFront()
        handler.removeCallbacks(ocultarEtiqueta)
        handler.postDelayed(ocultarEtiqueta, 5000)
    }

    private fun textoResolucion(): String {
        val t = completo?.pista()
        if (t == null || t.width <= 0) return nombre(camaraCompleta)
        val c = t.codec ?: ""
        val codec = when { c.contains("265") || c.contains("HEVC") -> "H.265"; c.contains("264") -> "H.264"; else -> c }
        return "${nombre(camaraCompleta)} · ${t.width}×${t.height}" + if (codec.isNotEmpty()) " · $codec" else ""
    }

    private val ocultarEtiqueta = Runnable { etiquetaCompleta?.visibility = View.GONE }

    private fun siguienteDe(camara: Int, paso: Int): Int {
        val n = cantidad()
        return ((camara - 1 + paso) % n + n) % n + 1
    }

    /** ◀ ▶ o rotación: la cámara actual sigue en pantalla hasta que la nueva ya muestra imagen. */
    private fun cambiarCompleto(paso: Int) {
        if (completo == null || cantidad() < 2) return
        // Si ya había un cambio en curso, se avanza desde esa cámara (permite apretar ▶ varias veces).
        val base = if (cargandoMostrar) cargando?.camara ?: camaraCompleta else camaraCompleta
        val destino = siguienteDe(base, paso)
        if (destino == camaraCompleta) { descartarCarga(); mostrarEtiqueta(); return }
        val c = cargando
        if (c != null && c.camara == destino) {
            if (cargandoLista) { mostrar(c); return }
            cargandoMostrar = true
        } else {
            cargarPorDetras(destino, mostrarAlTiro = true)
        }
        mostrarEtiqueta("Cambiando a ${nombre(destino)}…")
        handler.removeCallbacks(cambioLento)
        handler.postDelayed(cambioLento, 15_000)
        programarRotacion()
    }

    private val cambioLento = Runnable {
        val c = cargando ?: return@Runnable
        if (cargandoMostrar && !cargandoLista) mostrarAviso("«${nombre(c.camara)}» no responde. Sigue intentando…", 5000)
    }

    private fun cargarPorDetras(camara: Int, mostrarAlTiro: Boolean) {
        val capa = capaCompleta ?: return
        descartarCarga()
        val v = nuevoVisorCompleto(camara, silencio = true)
        v.marco.alpha = 0f // invisible pero activo: va conectándose sin tapar la cámara actual
        capa.addView(v.marco, 0, FrameLayout.LayoutParams(MATCH, MATCH))
        cargando = v
        cargandoLista = false
        cargandoMostrar = mostrarAlTiro
        v.iniciar()
    }

    private fun descartarCarga() {
        cargando?.let { it.detener(); capaCompleta?.removeView(it.marco) }
        cargando = null
        cargandoLista = false
        cargandoMostrar = false
    }

    /** Un visor de pantalla completa ya está mostrando imagen. */
    private fun visorListo(v: Visor) {
        if (v === cargando) {
            cargandoLista = true
            if (cargandoMostrar) mostrar(v)
        } else if (v === completo && cargando == null) {
            precargarSiguiente()
        }
    }

    /** Pasa a primer plano la cámara que estaba cargando y suelta la anterior. */
    private fun mostrar(v: Visor) {
        handler.removeCallbacks(cambioLento)
        val viejo = completo
        cargando = null
        cargandoLista = false
        cargandoMostrar = false
        v.marco.alpha = 1f
        v.marco.bringToFront()
        v.ponerSilencio(musica())
        viejo?.let { it.detener(); capaCompleta?.removeView(it.marco) }
        completo = v
        camaraCompleta = v.camara
        mostrarEtiqueta()
        handler.postDelayed({ if (completo === v) mostrarEtiqueta() }, 1200)
        programarRotacion()
        precargarSiguiente()
    }

    /** Deja conectándose, en silencio y oculta, la cámara que viene, para que ▶ y la rotación sean al tiro. */
    private fun precargarSiguiente() {
        if (completo == null || cantidad() < 2) return
        val sig = siguienteDe(camaraCompleta, +1)
        if (cargando?.camara == sig) return
        cargarPorDetras(sig, mostrarAlTiro = false)
    }

    private fun cerrarCompleto(reanudarMosaico: Boolean = true) {
        rotando = false
        handler.removeCallbacks(rotar)
        handler.removeCallbacks(cambioLento)
        descartarCarga()
        val visor = completo ?: return
        visor.detener()
        capaCompleta?.let { raiz.removeView(it) }
        capaCompleta = null
        etiquetaCompleta = null
        completo = null
        if (reanudarMosaico && activo) {
            visores.forEach { it.iniciar() }
            (visores.firstOrNull { it.camara == camaraCompleta } ?: visores.firstOrNull())?.marco?.requestFocus()
            programarPagina()
        }
    }

    // ---------------------------------------------------------------- teclas

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val k = event.keyCode
        val esAtras = k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_ESCAPE
        if (event.action == KeyEvent.ACTION_UP && esAtras && tragarSoltarAtras) {
            tragarSoltarAtras = false
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (completo != null) {
                when (k) {
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                        tragarSoltarAtras = true; cerrarCompleto(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                        cambiarCompleto(-1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                        cambiarCompleto(+1); return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (rotando) {
                            rotacionPausada = !rotacionPausada
                            programarRotacion()
                            mostrarEtiqueta(if (rotacionPausada) "⏸ Rotación en pausa" else "▶ Rotación reanudada")
                        } else mostrarEtiqueta()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        mostrarEtiqueta(); return true
                    }
                }
            }
            if (completo == null && paginas() > 1) {
                val idx = visores.indexOfFirst { it.marco === currentFocus }
                when {
                    k == KeyEvent.KEYCODE_CHANNEL_UP || k == KeyEvent.KEYCODE_MEDIA_NEXT -> { irPagina(pagina + 1); return true }
                    k == KeyEvent.KEYCODE_CHANNEL_DOWN || k == KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { irPagina(pagina - 1); return true }
                    k == KeyEvent.KEYCODE_DPAD_RIGHT && idx >= 0 &&
                        (idx % columnasActual == columnasActual - 1 || idx == visores.size - 1) -> { irPagina(pagina + 1); return true }
                    k == KeyEvent.KEYCODE_DPAD_LEFT && idx >= 0 && idx % columnasActual == 0 -> {
                        irPagina(pagina - 1, enfocarUltima = true); return true
                    }
                }
            }
            if (k == KeyEvent.KEYCODE_MENU || k == KeyEvent.KEYCODE_SETTINGS) {
                abrirAjustes(); return true
            }
        }
        if (completo != null && event.action == KeyEvent.ACTION_UP &&
            (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER)
        ) return true
        return super.dispatchKeyEvent(event)
    }

    // ---------------------------------------------------------------- ajustes

    private fun abrirAjustes() {
        val caja = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }

        fun campo(titulo: String, valor: String, tipo: Int): EditText {
            caja.addView(TextView(this).apply {
                text = titulo
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(10), 0, 0)
            })
            val e = EditText(this).apply {
                setText(valor)
                inputType = tipo
                isSingleLine = true
            }
            caja.addView(e, LinearLayout.LayoutParams(MATCH, WRAP))
            return e
        }

        caja.addView(TextView(this).apply {
            text = "🎵 Sonido: ${nombreRadioActual()}   (OK para cambiar)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(8), dp(14), dp(8), dp(14))
            isFocusable = true
            isClickable = true
            background = GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(6).toFloat() }
            setOnClickListener { v -> elegirRadio { (v as TextView).text = "🎵 Sonido: ${nombreRadioActual()}   (OK para cambiar)" } }
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        caja.addView(TextView(this).apply {
            text = "▦ Mosaico: ${nombreVista()}   (OK para cambiar)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(8), dp(14), dp(8), dp(14))
            isFocusable = true
            isClickable = true
            background = GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(6).toFloat() }
            setOnClickListener { v -> elegirVista { (v as TextView).text = "▦ Mosaico: ${nombreVista()}   (OK para cambiar)" } }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })

        val texto = InputType.TYPE_CLASS_TEXT
        val eLocal = campo("IP del NVR en la casa (ej. 192.168.1.64)", prefs.getString("local", "") ?: "",
            texto or InputType.TYPE_TEXT_VARIATION_URI)
        val eRemota = campo("Dirección para ver desde fuera (IP de Tailscale o dominio DDNS; puede llevar :puerto)",
            prefs.getString("remota", "") ?: "", texto or InputType.TYPE_TEXT_VARIATION_URI)
        val ePuerto = campo("Puerto RTSP", prefs.getInt("puerto", 554).toString(), InputType.TYPE_CLASS_NUMBER)
        val eUsuario = campo("Usuario del NVR", prefs.getString("usuario", "") ?: "", texto)
        val eClave = campo("Clave del NVR", prefs.getString("clave", "") ?: "",
            texto or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val eCantidad = campo("Número de cámaras", cantidad().toString(), InputType.TYPE_CLASS_NUMBER)
        val eSegundos = campo("Segundos en cada cámara al rotar solas", segundosRotacion().toString(),
            InputType.TYPE_CLASS_NUMBER)
        val eNombres = campo("Nombres de las cámaras, en orden y separados por coma (opcional)",
            prefs.getString("nombres", "") ?: "", texto)

        val scroll = ScrollView(this).apply { addView(caja) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Ajustes de Sr. Plex Cámaras Casa")
            .setView(scroll)
            .setPositiveButton("Guardar") { _, _ ->
                prefs.edit()
                    .putString("local", eLocal.text.toString().trim())
                    .putString("remota", eRemota.text.toString().trim())
                    .putInt("puerto", ePuerto.text.toString().toIntOrNull() ?: 554)
                    .putString("usuario", eUsuario.text.toString().trim())
                    .putString("clave", eClave.text.toString())
                    .putInt("cantidad", (eCantidad.text.toString().toIntOrNull() ?: 7).coerceIn(1, 32))
                    .putString("nombres", eNombres.text.toString())
                    .putInt("segundos", (eSegundos.text.toString().toIntOrNull() ?: 15).coerceIn(5, 3600))
                    .apply()
                cerrarCompleto(reanudarMosaico = false)
                if (activo && configurado()) conectar()
            }
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("Buscar actualización (tienes v1.${Actualizador.versionActual})") { _, _ -> buscarActualizacion(manual = true) }
            .show()
    }

    // ---------------------------------------------------------------- música

    /** Las mismas radios de Sr. Plex Chile en Vivo (se leen de su lista; si no hay internet, estas). */
    private var radios: List<Pair<String, String>> = listOf(
        "Radio Paradise · Mellow" to "https://stream.radioparadise.com/mellow-320",
        "Radio Paradise · Main" to "https://stream.radioparadise.com/aac-320",
        "Radio Paradise · Global" to "https://stream.radioparadise.com/global-320",
        "SomaFM · Groove Salad" to "https://ice1.somafm.com/groovesalad-256-mp3"
    )
    private var radio: MediaPlayer? = null

    /** "" = sonido de las cámaras; "-" = sin sonido; otra cosa = URL de la radio. */
    private fun urlRadio() = prefs.getString("radio", "") ?: ""
    private fun musica() = urlRadio().isNotEmpty()

    private fun nombreRadioActual(): String = when (val u = urlRadio()) {
        "" -> "sonido de las cámaras"
        "-" -> "sin sonido"
        else -> radios.firstOrNull { it.second == u }?.first ?: "radio"
    }

    private fun cargarRadios() {
        thread {
            runCatching {
                val txt = java.net.URL("https://raw.githubusercontent.com/cverrijzer-prog/chile-en-vivo/main/lista/camaras.json")
                    .readText()
                val arr = org.json.JSONObject(txt).optJSONArray("radios") ?: return@thread
                val lista = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val n = o.optString("nombre"); val u = o.optString("url")
                    if (n.isNotBlank() && u.startsWith("http")) n to u else null
                }
                if (lista.isNotEmpty()) runOnUiThread { radios = lista }
            }
        }
    }

    private fun elegirRadio(listo: () -> Unit) {
        val nombres = listOf("🔈 Sonido de las cámaras", "🔇 Sin sonido") + radios.map { "🎵 " + it.first }
        val urls = listOf("", "-") + radios.map { it.second }
        val actual = urls.indexOf(urlRadio()).coerceAtLeast(0)
        dialogo().setTitle("Sonido")
            .setSingleChoiceItems(nombres.toTypedArray(), actual) { d, i ->
                prefs.edit().putString("radio", urls[i]).apply()
                d.dismiss()
                iniciarRadio()
                completo?.let { it.ponerSilencio(musica()); it.iniciar() }
                listo()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun iniciarRadio() {
        detenerRadio()
        val u = urlRadio()
        val vlc = libVLC ?: return
        if (u.isEmpty() || u == "-") return
        val p = MediaPlayer(vlc)
        val m = Media(vlc, Uri.parse(u))
        m.addOption(":network-caching=3000")
        m.addOption(":no-video")
        p.setMedia(m)
        m.release()
        p.setEventListener(MediaPlayer.EventListener { ev ->
            if (ev.type == MediaPlayer.Event.EncounteredError || ev.type == MediaPlayer.Event.EndReached)
                handler.postDelayed({ if (radio === p && activo) iniciarRadio() }, 5000)
        })
        p.play()
        // Mismo volumen que la música de Sr. Plex Chile en Vivo (80 %)
        p.setVolume(80)
        radio = p
    }

    private fun detenerRadio() {
        radio?.let {
            it.setEventListener(null as MediaPlayer.EventListener?)
            it.stop()
            it.release()
        }
        radio = null
    }

    // ---------------------------------------------------------------- actualización en línea

    private var descargando = false

    private fun dialogo() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private fun buscarActualizacion(manual: Boolean) {
        if (descargando) return
        if (manual) mostrarAviso("Buscando actualización…", 0)
        thread {
            val nueva = runCatching { Actualizador.buscar() }.getOrNull()
            runOnUiThread {
                when {
                    nueva == null -> if (manual) mostrarAviso("No se pudo revisar si hay actualización", 5000)
                    nueva.numero <= Actualizador.versionActual ->
                        if (manual) mostrarAviso("Ya tienes la última versión (v1.${Actualizador.versionActual})", 5000)
                    manual -> confirmarActualizacion(nueva)
                    else -> mostrarAviso("Hay una versión nueva (v1.${nueva.numero}). Ajustes → Buscar actualización", 8000)
                }
            }
        }
    }

    private fun confirmarActualizacion(v: Actualizador.Version) {
        dialogo()
            .setTitle("Actualización disponible")
            .setMessage("Tienes la v1.${Actualizador.versionActual} y está disponible la v1.${v.numero}. ¿Descargarla e instalarla?")
            .setPositiveButton("Actualizar") { _, _ -> descargarEInstalar(v) }
            .setNegativeButton("Ahora no", null)
            .show()
    }

    private fun descargarEInstalar(v: Actualizador.Version) {
        if (!Actualizador.puedeInstalar(this)) {
            dialogo()
                .setTitle("Falta un permiso")
                .setMessage("Android tiene que permitir que Sr. Plex Cámaras Casa instale actualizaciones. En la pantalla que se abrirá, activa el permiso, vuelve con Atrás y elige otra vez «Buscar actualización». Esto se hace una sola vez.")
                .setPositiveButton("Abrir ajustes") { _, _ -> Actualizador.pedirPermiso(this) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        descargando = true
        mostrarAviso("Descargando actualización… 0%", 0)
        thread {
            val archivo = runCatching {
                Actualizador.descargar(this, v.urlApk) { p ->
                    runOnUiThread { mostrarAviso("Descargando actualización… $p%", 0) }
                }
            }
            runOnUiThread {
                descargando = false
                archivo.onSuccess {
                    mostrarAviso("Descarga lista. Confirma la instalación.", 6000)
                    runCatching { Actualizador.instalar(this, it) }
                        .onFailure { mostrarAviso("No se pudo abrir el instalador", 5000) }
                }.onFailure {
                    mostrarAviso("No se pudo descargar la actualización", 5000)
                }
            }
        }
    }

    // ---------------------------------------------------------------- utilidades

    private fun mostrarAviso(texto: String, ms: Long) {
        aviso.text = texto
        aviso.visibility = View.VISIBLE
        aviso.bringToFront()
        handler.removeCallbacks(ocultarAviso)
        if (ms > 0) handler.postDelayed(ocultarAviso, ms)
    }

    private val ocultarAviso = Runnable { aviso.visibility = View.GONE }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Un recuadro con video de una cámara, su nombre y su estado. */
    private inner class Visor(val camara: Int, val alta: Boolean, tamanoTexto: Float, val textura: Boolean = false) {
        val marco = FrameLayout(this@MainActivity)
        val video = VLCVideoLayout(this@MainActivity)
        val etiqueta = TextView(this@MainActivity)
        val estado = TextView(this@MainActivity)
        private var player: MediaPlayer? = null
        private var vivo = false
        private var inicio = 0L
        private val reintento = Runnable { if (activo && vivo) iniciar() }
        /** Se llama una vez cuando aparece la imagen. */
        var alListo: ((Visor) -> Unit)? = null
        var silencio = false
        private var avisado = false

        fun pista(): org.videolan.libvlc.interfaces.IMedia.VideoTrack? = runCatching { player?.currentVideoTrack }.getOrNull()

        fun ponerSilencio(s: Boolean) {
            silencio = s
            player?.setVolume(if (s) 0 else 100)
        }

        init {
            marco.isFocusable = true
            marco.isClickable = true
            marco.setPadding(dp(3), dp(3), dp(3), dp(3))
            marco.background = borde(false)
            marco.setOnFocusChangeListener { v, tiene -> if (v.background != null) v.background = borde(tiene) }
            marco.addView(video, FrameLayout.LayoutParams(MATCH, MATCH))

            estado.setTextColor(Color.LTGRAY)
            estado.setTextSize(TypedValue.COMPLEX_UNIT_SP, tamanoTexto)
            estado.gravity = Gravity.CENTER
            estado.text = "Conectando…"
            marco.addView(estado, FrameLayout.LayoutParams(MATCH, MATCH))

            etiqueta.text = nombre(camara)
            etiqueta.setTextColor(Color.WHITE)
            etiqueta.setTextSize(TypedValue.COMPLEX_UNIT_SP, tamanoTexto)
            etiqueta.setPadding(dp(8), dp(3), dp(8), dp(3))
            etiqueta.setBackgroundColor(0x99000000.toInt())
            marco.addView(etiqueta, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(dp(6), dp(6), dp(6), dp(6))
            })
        }

        fun iniciar() {
            detener()
            val vlc = libVLC ?: return
            if (host == null) {
                ponerEstado("Sin conexión con el NVR")
                return
            }
            vivo = true
            inicio = SystemClock.elapsedRealtime()
            ponerEstado("Conectando…")
            val p = MediaPlayer(vlc)
            player = p
            p.attachViews(video, null, false, textura)
            val media = Media(vlc, Uri.parse(urlCanal(camara, alta)))
            media.setHWDecoderEnabled(true, false)
            media.addOption(":network-caching=" + if (alta) 300 else 600)
            if (alta) media.addOption(":avcodec-skiploopfilter=0")
            if (!alta || musica()) media.addOption(":no-audio")
            p.setMedia(media)
            media.release()
            p.setEventListener(MediaPlayer.EventListener { ev ->
                runOnUiThread {
                    if (!vivo || player !== p) return@runOnUiThread
                    when (ev.type) {
                        MediaPlayer.Event.Playing -> estado.visibility = View.GONE
                        MediaPlayer.Event.Vout -> if (ev.voutCount > 0) {
                            estado.visibility = View.GONE
                            if (silencio) p.setVolume(0)
                            if (!avisado) { avisado = true; alListo?.invoke(this@Visor) }
                            if (alta) handler.postDelayed({
                                if (completo === this@Visor && player === p) mostrarEtiqueta()
                            }, 1200)
                        }
                        MediaPlayer.Event.EncounteredError, MediaPlayer.Event.EndReached, MediaPlayer.Event.Stopped ->
                            programarReintento()
                    }
                }
            })
            p.play()
            if (silencio) p.setVolume(0)
        }

        /** Si lleva rato sin reproducir, vuelve a intentar. */
        fun revisar() {
            if (!vivo) return
            val p = player ?: return
            if (!p.isPlaying && SystemClock.elapsedRealtime() - inicio > 20_000) programarReintento()
        }

        private fun programarReintento() {
            ponerEstado("Sin señal · reintentando…")
            handler.removeCallbacks(reintento)
            handler.postDelayed(reintento, 5000)
            inicio = SystemClock.elapsedRealtime()
        }

        private fun ponerEstado(texto: String) {
            estado.text = texto
            estado.visibility = View.VISIBLE
        }

        fun detener() {
            vivo = false
            handler.removeCallbacks(reintento)
            player?.let {
                it.setEventListener(null as MediaPlayer.EventListener?)
                it.stop()
                it.detachViews()
                it.release()
            }
            player = null
        }
    }

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
