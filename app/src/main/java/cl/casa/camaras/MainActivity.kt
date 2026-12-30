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
 * Sr. Plex Cámaras (casa y trabajo): muestra las cámaras de un NVR Hikvision (RTSP) en Android TV.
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
    private lateinit var grilla: FrameLayout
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
    private val rotar = Runnable { if (rotando && !rotacionPausada && completo != null && !enGrabacion) cambiarCompleto(+1) }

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

        raiz = FrameLayout(this).apply { setBackgroundColor(FONDO) }
        raiz.addView(crearBarra(), FrameLayout.LayoutParams(MATCH, dp(ALTO_BARRA)))
        grilla = FrameLayout(this)
        raiz.addView(grilla, FrameLayout.LayoutParams(MATCH, MATCH).apply {
            topMargin = dp(ALTO_BARRA); leftMargin = dp(6); rightMargin = dp(6); bottomMargin = dp(6)
        })
        aviso = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = dp(8).toFloat() }
            visibility = View.GONE
        }
        raiz.addView(aviso, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
            setMargins(dp(16), dp(ALTO_BARRA + 10), dp(16), dp(16))
        })
        // 🔁 chico en la esquina mientras el mosaico rota solo
        indicadorRotacion = TextView(this).apply {
            text = "🔁"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = GradientDrawable().apply { setColor(0x99000000.toInt()); cornerRadius = dp(6).toFloat() }
            visibility = View.GONE
        }
        setContentView(raiz)

        libVLC = LibVLC(this, arrayListOf("--rtsp-tcp", "--no-stats", "--no-sub-autodetect-file"))
        cargarRadios()
        handler.postDelayed(vigilante, 10_000)
        handler.postDelayed({ buscarActualizacion(manual = false) }, 8000)
        handler.postDelayed(anotarMemoria, 60_000L)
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
        descartarPrecargaGrande()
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

    /** Sitio elegido: "casa" (claves de siempre) o "trabajo" (claves con prefijo t_). */
    private fun sitio() = if (prefs.getString("sitio", "casa") == "trabajo") "trabajo" else "casa"
    private fun k(clave: String) = if (sitio() == "trabajo") "t_$clave" else clave
    private fun nombreSitio(s: String = sitio()) = if (s == "trabajo") "Cámaras trabajo" else "Cámaras casa"

    private fun cambiarSitio(nuevo: String) {
        if (nuevo == sitio()) return
        prefs.edit().putString("sitio", nuevo).apply()
        cerrarCompleto(reanudarMosaico = false)
        descartarPrecargaGrande()
        visores.forEach { it.detener() }
        pagina = 0
        destacada = 1
        pintarBarra()
        if (activo && configurado()) conectar()
        else { generacion++; visores.forEach { grilla.removeView(it.marco) }; visores.clear() }
    }

    private fun configurado() = !prefs.getString(k("local"), "").isNullOrBlank() || !prefs.getString(k("remota"), "").isNullOrBlank()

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
        val puertoBase = prefs.getInt(k("puerto"), 554)
        val local = separar(prefs.getString(k("local"), "") ?: "", puertoBase)
        val remota = separar(prefs.getString(k("remota"), "") ?: "", puertoBase)
        mostrarAviso("Conectando a ${nombreSitio().lowercase()}…", 0)
        construirMosaico()
        thread {
            val elegido: Pair<String, Int>?
            val texto: String
            when {
                local != null && responde(local, 1500) -> { elegido = local; texto = "${nombreSitio()}: conectado en la red local" }
                remota != null -> { elegido = remota; texto = "${nombreSitio()}: conectado desde fuera" }
                else -> { elegido = local; texto = "El NVR no responde. Reintentando…"; registrarFalla("${nombreSitio()}: el NVR no responde") }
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
        val usuario = prefs.getString(k("usuario"), "") ?: ""
        val clave = prefs.getString(k("clave"), "") ?: ""
        val credenciales = if (usuario.isNotEmpty()) "${Uri.encode(usuario)}:${Uri.encode(clave)}@" else ""
        val h = host ?: ""
        val hostUrl = if (h.contains(':')) "[$h]" else h // IPv6
        return "rtsp://$credenciales$hostUrl:$puerto/Streaming/Channels/$camara${if (alta) "01" else "02"}"
    }

    /**
     * Lo grabado en el NVR Hikvision desde una hora, en calidad alta. Los NVR no esperan todos la hora igual,
     * así que hay 4 formas (hora local o UTC, con o sin hora de término); la que funciona se recuerda.
     */
    private val FORMAS_GRABACION = 4

    private fun urlGrabacion(camara: Int, desde: Long, forma: Int): String {
        val vivo = urlCanal(camara, true)
        val f = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", java.util.Locale.US)
        if (forma % 2 == 1) f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        val fin = minOf(desde + 24 * 3_600_000L, System.currentTimeMillis())
        return vivo.replace("/Streaming/Channels/", "/Streaming/tracks/") + "?starttime=" + f.format(java.util.Date(desde)) +
            (if (forma >= 2) "&endtime=" + f.format(java.util.Date(fin)) else "")
    }

    private fun formaGrabacion() = prefs.getInt(k("forma_grabacion"), 0).coerceIn(0, FORMAS_GRABACION - 1)

    /** Calidad de las cámaras chicas del mosaico (la grande y la pantalla completa van siempre en HD). */
    private fun hdMosaico() = prefs.getBoolean(k("hd_mosaico"), false)
    private fun textoCalidad() = "📺 Calidad del mosaico: " + if (hdMosaico()) "HD" else "SD"
    private fun alternarCalidad() {
        prefs.edit().putBoolean(k("hd_mosaico"), !hdMosaico()).apply()
        if (hdMosaico()) mostrarAviso("📺 Mosaico en HD: más nítido, pero más pesado para el equipo y la conexión", 4000)
        else mostrarAviso("📺 Mosaico en SD", 2500)
        if (completo == null) construirMosaico()
        pintarBarra()
    }

    private fun cantidad() = prefs.getInt(k("cantidad"), 7).coerceIn(1, 32)

    private fun nombre(camara: Int): String {
        val nombres = (prefs.getString(k("nombres"), "") ?: "").split(',').map { it.trim() }
        return nombres.getOrNull(camara - 1)?.takeIf { it.isNotEmpty() } ?: "Cámara $camara"
    }

    // ---------------------------------------------------------------- mosaico

    // ---------------------------------------------------------------- vistas de mosaico
    //
    // Todas las vistas usan una grilla cuadrada (1×1, 2×2, 3×3 o 4×4), así cada cuadro
    // queda en 16:9 y la pantalla se llena sin franjas negras. Las vistas "1 grande"
    // ocupan un bloque de 2×2 o 3×3 de esa grilla.

    private val VISTAS = listOf(
        // todas parten quietas; la rotación se activa con OK sostenido, ▶⏸ del control o el menú
        "auto" to "✋ Selección manual",
        "4" to "⊞ Cámaras 2×2",
        "9" to "▦ Cámaras 3×3",
        "16" to "▦ Cámaras 4×4",
        "1+5" to "◧ 1 grande + 5 chicas",
        "1+7" to "◧ 1 grande + 7 chicas"
    )
    /** true: el mosaico pasa de página (o de cámara grande) solo. */
    private var rotandoMosaico = false
    private fun puedeRotarMosaico() = conGrande() || (rotaPaginas() && paginas() > 1)
    private fun alternarRotarMosaico() {
        if (!puedeRotarMosaico()) { rotandoMosaico = false; mostrarAviso("Todas las cámaras caben en esta pantalla", 2500); indicadorRotacion.visibility = View.GONE; pintarBarra(); return }
        rotandoMosaico = !rotandoMosaico
        mostrarAviso(if (rotandoMosaico) "🔁 Rotando cada ${segundosRotacion()} s" else "⏸ Quieto", 2500)
        indicadorRotacion.visibility = if (rotandoMosaico) View.VISIBLE else View.GONE
        pintarBarra()
        programarPagina()
    }
    private lateinit var indicadorRotacion: TextView

    /** Un cuadro de la grilla: columna, fila, tamaño (en cuadros), cámara (0 = botón). */
    private data class Celda(val col: Int, val fila: Int, val tam: Int, val camara: Int, val alta: Boolean,
                             val grande: Boolean = false, val boton: Int = -1)

    private var pagina = 0
    private var destacada = 1
    private var columnasActual = 1

    private fun vista(): String {
        val v = prefs.getString("vista", "auto") ?: "auto"
        return if (VISTAS.any { it.first == v }) v else "auto"
    }
    private fun nombreVista() = VISTAS.first { it.first == vista() }.second.substringAfter(" ")
    /** Selección manual: todas en 3×3 si caben (hasta 7 + botones); si son más, 4×4 por páginas que no rotan solas. */
    private fun vistaEfectiva(): String {
        val v = vista()
        return if (v == "auto" && cantidad() > 7) "manual16" else v
    }
    private fun manualPaginas() = vistaEfectiva() == "manual16"
    private fun conGrande() = vistaEfectiva() == "1+7" || vistaEfectiva() == "1+5"
    /** Vistas con varias páginas (se cambian con el cursor en los bordes o rotando). */
    private fun rotaPaginas() = vistaEfectiva() in listOf("4", "9", "16", "manual16")

    private fun paginas(): Int {
        val n = cantidad()
        return when (vistaEfectiva()) {
            "1" -> n
            "4" -> if (n <= 4) 1 else ceil(n / 4.0).toInt()
            "9" -> if (n <= 9) 1 else ceil(n / 9.0).toInt()
            "16" -> if (n <= 16) 1 else ceil(n / 16.0).toInt()
            "manual16" -> ceil(n / 16.0).toInt()
            else -> 1
        }
    }

    /** Arma la lista de cuadros de la vista actual. Devuelve el tamaño de la grilla y los cuadros. */
    private fun distribucion(): Pair<Int, List<Celda>> {
        val n = cantidad()
        if (destacada !in 1..n) destacada = 1
        fun cam(i: Int) = ((i % n) + n) % n + 1 // vuelve a empezar: la pantalla siempre llena
        val hd = hdMosaico()
        return when (vistaEfectiva()) {
            "1" -> 1 to listOf(Celda(0, 0, 1, cam(pagina), alta = true))
            "manual16" -> 4 to (0 until 16).map { i ->
                val g = pagina * 16 + i
                if (g < n) Celda(i % 4, i / 4, 1, g + 1, alta = hd)
                else Celda(i % 4, i / 4, 1, 0, false, boton = g - n) // 0: "Rotar solas"; después "Sin cámara"
            }
            "9", "16" -> {
                // grilla fija y sin repetir: los cuadros que sobran llevan los botones o dicen "Sin cámara"
                val lado = if (vistaEfectiva() == "9") 3 else 4
                val porPagina = lado * lado
                val desde = pagina * porPagina
                var vacio = 0
                lado to (0 until porPagina).map { i ->
                    val numero = desde + i + 1
                    if (numero <= n) Celda(i % lado, i / lado, 1, numero, alta = hd)
                    else Celda(i % lado, i / lado, 1, 0, false, boton = vacio++)
                }
            }
            "4" -> 2 to (0 until minOf(4, n)).map { i -> Celda(i % 2, i / 2, 1, cam(pagina * 4 + i), alta = hd) }
            "1+5" -> {
                val otras = (1 until n).map { cam(destacada - 1 + it) }.take(5)
                val pos = listOf(2 to 0, 2 to 1, 0 to 2, 1 to 2, 2 to 2)
                3 to (listOf(Celda(0, 0, 2, destacada, alta = true, grande = true)) +
                    otras.mapIndexed { i, c -> Celda(pos[i].first, pos[i].second, 1, c, alta = hd) })
            }
            "1+7" -> {
                val chicas = (1..minOf(n, 7)).toList()
                val pos = listOf(3 to 0, 3 to 1, 3 to 2, 0 to 3, 1 to 3, 2 to 3, 3 to 3)
                val lista = mutableListOf(Celda(0, 0, 3, destacada, alta = true, grande = true))
                chicas.forEachIndexed { i, c -> lista += Celda(pos[i].first, pos[i].second, 1, c, alta = hd) }
                for (i in chicas.size until 7) lista += Celda(pos[i].first, pos[i].second, 1, 0, false, boton = i - chicas.size)
                4 to lista
            }
            else -> { // todas: cámaras + "Rotar solas" (los ajustes van en el botón de menú)
                val celdas = n + 1
                val lado = maxOf(1, ceil(sqrt(celdas.toDouble())).toInt())
                lado to (0 until lado * lado).map { i ->
                    val c = i % lado; val f = i / lado
                    if (i < n) Celda(c, f, 1, i + 1, alta = hd) else Celda(c, f, 1, 0, false, boton = i - n)
                }
            }
        }
    }

    private val pasarPagina = Runnable {
        if (!activo || completo != null) return@Runnable
        when {
            !rotandoMosaico -> {}
            conGrande() -> cambiarDestacada(destacada % cantidad() + 1)
            rotaPaginas() && paginas() > 1 -> irPagina(pagina + 1)
        }
    }

    private fun programarPagina() {
        handler.removeCallbacks(pasarPagina)
        if (activo && completo == null && rotandoMosaico && puedeRotarMosaico())
            handler.postDelayed(pasarPagina, segundosRotacion() * 1000L)
    }

    private fun irPagina(p: Int, enfocarUltima: Boolean = false) {
        val total = paginas()
        pagina = ((p % total) + total) % total
        construirMosaico()
        if (enfocarUltima) visores.lastOrNull()?.marco?.requestFocus()
        // si el cursor quedó fuera (p. ej. una página solo con botones), que quede en algo visible
        grilla.post {
            val f = currentFocus
            if (f == null || (visores.none { it.marco === f } && !botonesMosaico.contains(f)))
                (visores.firstOrNull()?.marco ?: botonesMosaico.firstOrNull { it.isFocusable })?.requestFocus()
        }
        handler.removeCallbacks(avisoCalidad)
        if (total > 1) {
            if (vistaEfectiva() == "1") { intentosCalidad = 0; mostrarAviso(textoCamaraDe(), 3000); handler.postDelayed(avisoCalidad, 700) }
            else mostrarAviso("Página ${pagina + 1} de $total", 2500)
        }
    }

    /** De a una cámara: "Cámara 3 de 7 · Patio" y, apenas llega el video, la calidad que transmite. */
    private fun textoCamaraDe(): String {
        val total = paginas()
        val camara = visores.firstOrNull()?.camara ?: (pagina + 1)
        val base = "Cámara ${pagina + 1} de $total · ${nombre(camara)}"
        val t = visores.firstOrNull()?.pista()
        if (t == null || t.width <= 0) return base
        val c = t.codec ?: ""
        val codec = when { c.contains("265") || c.contains("HEVC") -> "H.265"; c.contains("264") -> "H.264"; else -> "" }
        return "$base · ${t.width}×${t.height}" + (if (codec.isNotEmpty()) " · $codec" else "")
    }
    private var intentosCalidad = 0
    private val avisoCalidad: Runnable = object : Runnable {
        override fun run() {
            if (!activo || completo != null || vistaEfectiva() != "1") return
            val t = visores.firstOrNull()?.pista()
            if (t != null && t.width > 0) { mostrarAviso(textoCamaraDe(), 3500); return }
            if (++intentosCalidad < 12) handler.postDelayed(this, 500)
        }
    }

    private val botonesMosaico = mutableListOf<View>()

    /**
     * Arma (o reacomoda) el mosaico. Las cámaras que siguen en pantalla no se reconectan:
     * solo cambian de lugar o de tamaño, así la rotación de la grande no hace parpadear las chicas.
     */
    private fun construirMosaico() {
        if (grilla.width == 0) { grilla.post { construirMosaico() }; return }
        val (lado, celdas) = distribucion()
        columnasActual = lado
        val enfocada = currentFocus

        val libres = visores.toMutableList()
        val nuevos = mutableListOf<Visor>()
        botonesMosaico.forEach { grilla.removeView(it) }
        botonesMosaico.clear()

        fun params(c: Celda) = caja(c, lado)

        var grande: View? = null
        for (c in celdas) {
            if (c.camara == 0) {
                val b = when (c.boton) {
                    0 -> boton("▶\nRotar solas") { iniciarRotacion() }
                    else -> sinCamara()
                }
                botonesMosaico += b
                grilla.addView(b, params(c))
                continue
            }
            val reusado = libres.firstOrNull { it.camara == c.camara && it.alta == c.alta && it.textura == c.grande }
            val visor = if (reusado != null) {
                libres.remove(reusado)
                reusado.marco.layoutParams = params(c)
                reusado
            } else {
                Visor(c.camara, alta = c.alta, tamanoTexto = if (c.grande || lado == 1) 18f else 14f, textura = c.grande).also {
                    if (c.alta) it.silencio = true
                    grilla.addView(it.marco, params(c))
                    nuevos += it
                }
            }
            val camara = c.camara
            visor.marco.setOnClickListener {
                if (conGrande() && !c.grande) cambiarDestacada(camara) // OK en una chica: pasa a la grande
                else abrirCompleto(camara)
            }
            visor.marco.setOnLongClickListener { menuCamara(camara); true }
            if (c.grande) grande = visor.marco
            nuevos.remove(visor); nuevos += visor
        }
        libres.forEach { it.detener(); grilla.removeView(it.marco) }
        val anteriores = visores.toSet()
        visores.clear()
        visores.addAll(nuevos)
        if (host != null) visores.filter { it !in anteriores }.forEach { it.iniciar() }

        val sigueEnfocada = enfocada != null && (visores.any { it.marco === enfocada })
        if (!sigueEnfocada) (grande ?: visores.firstOrNull()?.marco ?: botonesMosaico.firstOrNull())?.requestFocus()
        pintarBarra()
        programarPagina()
    }

    private var precargaGrande: Visor? = null
    private var tiempoPrecarga: Runnable? = null

    /**
     * Cambia la cámara grande sin pasar por negro: la nueva se conecta escondida detrás de la
     * actual y recién cuando ya tiene imagen ocupa su lugar.
     */
    private fun cambiarDestacada(nueva: Int) {
        descartarPrecargaGrande()
        if (host == null || nueva == destacada) { destacada = nueva; construirMosaico(); return }
        val celda = distribucion().second.firstOrNull { it.grande }
        if (celda == null) { destacada = nueva; construirMosaico(); return }
        handler.removeCallbacks(pasarPagina)
        val v = Visor(nueva, alta = true, tamanoTexto = 18f, textura = true)
        v.silencio = true
        grilla.addView(v.marco, 0, caja(celda, columnasActual))
        fun usar() {
            if (precargaGrande !== v) return
            precargaGrande = null
            tiempoPrecarga?.let { handler.removeCallbacks(it) }
            visores.add(v) // construirMosaico la reutiliza en el lugar de la grande
            destacada = nueva
            construirMosaico()
        }
        v.alListo = { usar() }
        // Si no aparece en 15 s, se cambia igual (quedará "Conectando…" en la grande)
        tiempoPrecarga = Runnable { usar() }.also { handler.postDelayed(it, 15_000) }
        precargaGrande = v
        v.iniciar()
    }

    private fun descartarPrecargaGrande() {
        tiempoPrecarga?.let { handler.removeCallbacks(it) }
        tiempoPrecarga = null
        precargaGrande?.let { it.detener(); grilla.removeView(it.marco) }
        precargaGrande = null
    }

    /** OK sostenido sobre una cámara. */
    private fun menuCamara(camara: Int) {
        val opciones = mutableListOf<Pair<String, () -> Unit>>(
            "🔲 Ver en grande" to { abrirCompleto(camara) },
            "🔁 Rotar desde esta (de a una)" to {
                if (host != null) { rotando = true; rotacionPausada = false; abrirCompleto(camara) }
            }
        )
        if (puedeRotarMosaico())
            opciones += (if (rotandoMosaico) "⏸ Detener el mosaico" else "🔁 Rotar el mosaico") to { alternarRotarMosaico() }
        dialogo().setTitle(nombre(camara))
            .setItems(opciones.map { it.first }.toTypedArray()) { _, i -> opciones[i].second() }
            .setNegativeButton("Cerrar", null)
            .show().also { estiloMenu(it); ajustarAncho(it) }
    }

    private fun elegirVista(listo: () -> Unit, alCerrar: () -> Unit = {}) {
        val actual = VISTAS.indexOfFirst { it.first == vista() }.coerceAtLeast(0)
        dialogo().setTitle("Vista de mosaico")
            .setSingleChoiceItems(VISTAS.map { it.second }.toTypedArray(), actual) { d, i ->
                prefs.edit().putString("vista", VISTAS[i].first).apply()
                d.dismiss()
                pagina = 0
                rotandoMosaico = false; indicadorRotacion.visibility = View.GONE
                if (completo == null) construirMosaico()
                pintarBarra()
                listo()
            }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { alCerrar() }
            .show().also { estiloMenu(it); ajustarAncho(it) }
    }

    /** Fondo de las opciones del menú: se ilumina cuando el control está encima. */
    private fun fondoOpcion() = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
            setColor(Color.argb(90, 255, 255, 255)); cornerRadius = dp(6).toFloat(); setStroke(dp(2), Color.WHITE)
        })
        addState(intArrayOf(), GradientDrawable().apply { setColor(0x33FFFFFF); cornerRadius = dp(6).toFloat() })
    }

    /** Cuadro vacío del mosaico (no se puede elegir). */
    private fun sinCamara(): View = FrameLayout(this).apply {
        background = tarjeta(PANEL)
        addView(TextView(context).apply {
            text = "Sin cámara"
            gravity = Gravity.CENTER
            setTextColor(0xFF4A5560.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun boton(texto: String, accion: () -> Unit): View = FrameLayout(this).apply {
        isFocusable = true
        isClickable = true
        background = tarjeta(PANEL)
        setOnFocusChangeListener { v, tiene -> v.background = tarjeta(PANEL, tiene) }
        setOnClickListener { accion() }
        addView(TextView(context).apply {
            text = texto
            gravity = Gravity.CENTER
            setTextColor(SUAVE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        }, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    /** Tarjeta redondeada (como la web); la elegida, con borde naranjo. */
    private fun tarjeta(color: Int, enfocada: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(RADIO).toFloat()
        if (enfocada) setStroke(dp(3), NARANJO)
    }

    /** Lugar de un cuadro en la grilla, dejando la separación entre tarjetas. */
    private fun caja(c: Celda, lado: Int): FrameLayout.LayoutParams {
        val w = grilla.width; val h = grilla.height; val sep = dp(SEPARACION)
        val x0 = c.col * w / lado; val x1 = (c.col + c.tam) * w / lado
        val y0 = c.fila * h / lado; val y1 = (c.fila + c.tam) * h / lado
        return FrameLayout.LayoutParams(x1 - x0 - sep, y1 - y0 - sep).apply { leftMargin = x0 + sep / 2; topMargin = y0 + sep / 2 }
    }

    // ---------------------------------------------------------------- barra de arriba (igual que la web)

    private lateinit var barraPaginas: TextView
    private lateinit var barraRotar: TextView
    private lateinit var barraVista: TextView
    private lateinit var barraSitio: TextView
    private lateinit var barraCalidad: TextView

    private fun chip(texto: String = "") = TextView(this).apply {
        text = texto
        setTextColor(TEXTO)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        background = tarjeta(PANEL2)
        includeFontPadding = false
    }

    private fun crearBarra(): View {
        val barra = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF101418.toInt())
            setPadding(dp(14), 0, dp(14), 0)
        }
        barra.addView(android.widget.ImageView(this).apply {
            setImageResource(R.mipmap.ic_srplex_lente)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, dp(8).toFloat()) }
            }
        }, LinearLayout.LayoutParams(dp(34), dp(34)))
        val titulo = android.text.SpannableString("Sr. Plex Cámaras").apply {
            setSpan(android.text.style.ForegroundColorSpan(NARANJO), 9, length, android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        barra.addView(TextView(this).apply {
            text = titulo
            setTextColor(TEXTO)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(10) })
        barra.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        barraPaginas = chip(); barraRotar = chip("⏱"); barraVista = chip(); barraCalidad = chip(); barraSitio = chip()
        for (c in listOf(barraPaginas, barraRotar, barraVista, barraCalidad, barraSitio))
            barra.addView(c, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(8) })
        pintarBarra()
        return barra
    }

    /** Lo que muestra la barra: página, si rota solo, la vista y el lugar (casa / trabajo). */
    private fun pintarBarra() {
        if (!::barraPaginas.isInitialized) return
        val total = paginas()
        barraPaginas.text = "◀  ${pagina + 1} / $total  ▶"
        barraPaginas.visibility = if (rotaPaginas() && total > 1) View.VISIBLE else View.GONE
        barraRotar.background = tarjeta(if (rotandoMosaico) NARANJO else PANEL2)
        barraRotar.setTextColor(if (rotandoMosaico) Color.BLACK else TEXTO)
        barraRotar.text = if (rotandoMosaico) "⏱ ${segundosRotacion()} s" else "⏱"
        barraVista.text = "▦  " + nombreVista()
        barraCalidad.text = if (hdMosaico()) "HD" else "SD"
        barraCalidad.setTextColor(if (hdMosaico()) NARANJO else TEXTO)
        barraSitio.text = if (sitio() == "trabajo") "🏢 Trabajo" else "🏠 Casa"
    }

    /** Sobre el video: esquinas redondeadas (el video va en una superficie que no se recorta) y el borde naranjo de la elegida. */
    private inner class Esquinas : View(this@MainActivity) {
        var enfocada = false
            set(v) { field = v; invalidate() }
        private val fondo = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = FONDO }
        private val linea = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = NARANJO; style = android.graphics.Paint.Style.STROKE; strokeWidth = dp(3).toFloat()
        }
        private val camino = android.graphics.Path()
        override fun onDraw(c: android.graphics.Canvas) {
            val r = dp(RADIO).toFloat(); val w = width.toFloat(); val h = height.toFloat()
            camino.reset()
            camino.fillType = android.graphics.Path.FillType.EVEN_ODD
            camino.addRect(0f, 0f, w, h, android.graphics.Path.Direction.CW)
            camino.addRoundRect(0f, 0f, w, h, r, r, android.graphics.Path.Direction.CW)
            c.drawPath(camino, fondo)
            if (enfocada) { val m = linea.strokeWidth / 2; c.drawRoundRect(m, m, w - m, h - m, r - m, r - m, linea) }
        }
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
        v.esquinas.visibility = View.GONE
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
        descartarPrecargaGrande()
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
        // como la web: el nombre en una franja con degradado arriba
        val etiqueta = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(18), dp(14), dp(18), dp(28))
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
        }
        capa.addView(etiqueta, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP))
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
        if (t == null || t.width <= 0) return nombre(camaraCompleta) + "  ·  ▼ ver lo grabado"
        val c = t.codec ?: ""
        val codec = when { c.contains("265") || c.contains("HEVC") -> "H.265"; c.contains("264") -> "H.264"; else -> c }
        return "${nombre(camaraCompleta)} · ${t.width}×${t.height}" + (if (codec.isNotEmpty()) " · $codec" else "") + "  ·  ▼ ver lo grabado"
    }

    private val ocultarEtiqueta = Runnable { if (!enGrabacion) etiquetaCompleta?.visibility = View.GONE }

    // ---------------------------------------------------------------- lo grabado

    private var enGrabacion = false
    private val formatoHora = java.text.SimpleDateFormat("EEE d MMM · HH:mm:ss", java.util.Locale("es", "CL"))

    /** ▼ en pantalla completa: desde cuándo ver lo grabado de esta cámara. */
    private fun elegirGrabacion() {
        if (completo == null) return
        val ahora = System.currentTimeMillis()
        val minutos = intArrayOf(5, 15, 30, 60, 120, 180, 360, 720, 1440)
        val nombres = minutos.map { m -> if (m < 60) "Hace $m minutos" else if (m == 60) "Hace 1 hora" else "Hace ${m / 60} horas" } +
            listOf("📅 Elegir día y hora…") + (if (enGrabacion) listOf("🔴 Volver al vivo") else emptyList())
        estiloMenu(dialogo().setTitle("⏪ Ver lo grabado · ${nombre(camaraCompleta)}")
            .setItems(nombres.toTypedArray()) { _, i ->
                when {
                    i < minutos.size -> verGrabacion(ahora - minutos[i] * 60_000L)
                    i == minutos.size -> elegirDia()
                    else -> volverEnVivo()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show())
    }

    private fun elegirDia() {
        val cal = java.util.Calendar.getInstance()
        val dias = (0 until 30).map { d ->
            (cal.clone() as java.util.Calendar).apply { add(java.util.Calendar.DAY_OF_YEAR, -d) }
        }
        val f = java.text.SimpleDateFormat("EEEE d 'de' MMMM", java.util.Locale("es", "CL"))
        val nombres = dias.mapIndexed { i, c -> when (i) { 0 -> "Hoy"; 1 -> "Ayer"; else -> f.format(c.time) } }
        estiloMenu(dialogo().setTitle("📅 ¿Qué día?")
            .setItems(nombres.toTypedArray()) { _, i -> elegirHora(dias[i]) }
            .setNegativeButton("Cancelar", null).show())
    }

    private fun elegirHora(dia: java.util.Calendar) {
        val horas = (0..23).map { "%02d:00".format(it) }
        estiloMenu(dialogo().setTitle("🕐 ¿A qué hora?")
            .setItems(horas.toTypedArray()) { _, h ->
                val minutos = (0 until 60 step 10).map { "%02d:%02d".format(h, it) }
                estiloMenu(dialogo().setTitle("🕐 ¿Desde qué minuto?")
                    .setItems(minutos.toTypedArray()) { _, m ->
                        val c = (dia.clone() as java.util.Calendar).apply {
                            set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, m * 10)
                            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
                        }
                        if (c.timeInMillis > System.currentTimeMillis()) mostrarAviso("Esa hora todavía no pasa", 4000)
                        else verGrabacion(c.timeInMillis)
                    }.setNegativeButton("Cancelar", null).show())
            }
            .setNegativeButton("Cancelar", null).show())
    }

    /** Reproduce lo grabado desde [desde] en la cámara de pantalla completa. */
    private var servidorDescarga: ServidorDescarga? = null
    /** Lo grabado se está viendo por descarga (permite 2x, 3x, 4x, 8x). */
    private var modoDescarga = false
    private var velocidadGrab = 1f
    /** Retroceso rápido: 0 = apagado; si no, cuántas veces más rápido que el tiempo real. */
    private var retroceso = 0
    private val VELOCIDADES = intArrayOf(1, 2, 3, 4, 8)

    private fun nvrIsapi(): NvrIsapi? {
        val h = host ?: return null
        val hostUrl = if (h.contains(':')) "[$h]" else h
        return NvrIsapi("http://$hostUrl:${prefs.getInt(k("puerto_web"), 80)}",
            prefs.getString(k("usuario"), "") ?: "", prefs.getString(k("clave"), "") ?: "", utc = formaGrabacion() % 2 == 1)
    }

    private fun cerrarDescarga() {
        servidorDescarga?.cerrar()
        servidorDescarga = null
    }

    private fun verGrabacion(desde: Long, descarga: Boolean = modoDescarga) {
        val v = completo ?: return
        handler.removeCallbacks(rotar)
        handler.removeCallbacks(cambioLento)
        descartarCarga()
        enGrabacion = true
        cerrarDescarga()
        modoDescarga = descarga
        val api = if (descarga) nvrIsapi() else null
        if (api != null) {
            val h = host ?: ""
            val cam = camaraCompleta
            val hasta = minOf(desde + 2 * 3_600_000L, System.currentTimeMillis())
            val srv = ServidorDescarga { api.abrirDescarga(h, cam, desde, hasta) }
            servidorDescarga = srv
            v.urlDescarga = srv.url
            v.velocidad = velocidadGrab
            v.alCortarseDescarga = { visor, hubo -> runOnUiThread { descargaCortada(visor, hubo, srv) } }
        } else {
            modoDescarga = false
            v.urlDescarga = null
            v.velocidad = 1f
        }
        v.verGrabado(desde)
        handler.removeCallbacks(relojGrabacion)
        handler.post(relojGrabacion)
    }

    /** La descarga se cortó: si ya mostraba, sigue desde ahí; si nunca llegó imagen, vuelve a la forma normal. */
    private fun descargaCortada(v: Visor, huboImagen: Boolean, srv: ServidorDescarga) {
        if (completo !== v || !enGrabacion || servidorDescarga !== srv) return
        if (huboImagen) { verGrabacion(v.grabacionDesde, descarga = true); return }
        val motivo = srv.error ?: "el NVR no entregó la descarga"
        velocidadGrab = 1f; retroceso = 0; handler.removeCallbacks(pasoRetroceso)
        mostrarAviso("No se pudo ver acelerado: $motivo. Revisa el «Puerto web del NVR» en Ajustes (normalmente 80).", 9000)
        verGrabacion(v.grabacionDesde, descarga = false)
    }

    /** ⏩: 1x → 2x → 3x → 4x → 8x → 1x (por descarga). */
    private fun acelerarGrabacion() {
        val v = completo ?: return
        if (retroceso > 0) { retroceso = 0; handler.removeCallbacks(pasoRetroceso) }
        if (v.pausado()) v.alternarPausa()
        val i = VELOCIDADES.indexOf(velocidadGrab.toInt()).coerceAtLeast(0)
        velocidadGrab = VELOCIDADES[(i + 1) % VELOCIDADES.size].toFloat()
        if (velocidadGrab > 1f && !modoDescarga) verGrabacion(horaGrabacion(), descarga = true)
        else v.ponerVelocidad(velocidadGrab)
        handler.removeCallbacks(relojGrabacion); handler.post(relojGrabacion)
    }

    /** ⏪: retroceso rápido 1x → 2x → 3x → 4x → 8x → apagado (a saltos hacia atrás). */
    private fun retrocederGrabacion() {
        val v = completo ?: return
        if (v.pausado()) v.alternarPausa()
        velocidadGrab = 1f
        v.ponerVelocidad(1f)
        val i = VELOCIDADES.indexOf(retroceso)
        retroceso = if (i < 0) VELOCIDADES[0] else if (i == VELOCIDADES.size - 1) 0 else VELOCIDADES[i + 1]
        handler.removeCallbacks(pasoRetroceso)
        if (retroceso > 0) handler.post(pasoRetroceso)
        handler.removeCallbacks(relojGrabacion); handler.post(relojGrabacion)
    }

    /** Cada 2 s salta hacia atrás lo que corresponde a la velocidad (más los 2 s que avanzó). */
    private val pasoRetroceso = object : Runnable {
        override fun run() {
            if (!enGrabacion || retroceso <= 0) return
            verGrabacion(horaGrabacion() - (2L * retroceso + 2L) * 1000L)
            handler.postDelayed(this, 2000)
        }
    }

    private fun horaGrabacion(): Long {
        val v = completo ?: return 0
        return v.grabacionDesde + v.tiempo()
    }

    /**
     * Saltos que se acumulan: cada toque suma (◀▶ 30 s, ▼▲ 5 min, ⏪⏩ 1 min) y, cuando se deja de apretar,
     * se salta una sola vez (el NVR no reproduce acelerado, así que se avanza a saltos).
     */
    private var saltoPendiente = 0L
    private val hacerSalto = Runnable {
        val destino = horaGrabacion() + saltoPendiente * 1000L
        saltoPendiente = 0
        if (destino > System.currentTimeMillis() - 10_000) volverEnVivo() else verGrabacion(destino)
    }

    private fun saltarGrabacion(segundos: Int) {
        saltoPendiente += segundos
        handler.removeCallbacks(hacerSalto)
        handler.postDelayed(hacerSalto, 700)
        handler.removeCallbacks(relojGrabacion); handler.post(relojGrabacion)
    }

    private fun textoSalto(seg: Long): String {
        val a = kotlin.math.abs(seg)
        val t = if (a >= 3600) "%d h %02d min".format(a / 3600, (a % 3600) / 60) else if (a >= 60) "${a / 60} min" + (if (a % 60 > 0) " ${a % 60} s" else "") else "$a s"
        return (if (seg > 0) "⏩ +" else "⏪ −") + t
    }

    /** OK mientras se ve lo grabado: pausa y ofrece seguir, elegir otra hora o volver al vivo. */
    private fun menuGrabacion() {
        val v = completo ?: return
        if (!v.pausado()) v.alternarPausa()
        handler.removeCallbacks(relojGrabacion); handler.post(relojGrabacion)
        val opciones = arrayOf("▶ Seguir viendo", "🕐 Elegir otra hora", "🔴 Volver al vivo")
        estiloMenu(dialogo().setTitle("⏸ ${formatoHora.format(java.util.Date(horaGrabacion()))}")
            .setItems(opciones) { _, i ->
                when (i) {
                    0 -> { if (v.pausado()) v.alternarPausa() }
                    1 -> elegirGrabacion()
                    2 -> volverEnVivo()
                }
            }
            .show())
    }

    private fun pausarGrabacion() {
        val v = completo ?: return
        v.alternarPausa()
        handler.removeCallbacks(relojGrabacion); handler.post(relojGrabacion)
    }

    private fun volverEnVivo() {
        val v = completo ?: return
        handler.removeCallbacks(hacerSalto); saltoPendiente = 0
        handler.removeCallbacks(pasoRetroceso); retroceso = 0; velocidadGrab = 1f
        cerrarDescarga(); modoDescarga = false; v.urlDescarga = null; v.velocidad = 1f
        enGrabacion = false
        handler.removeCallbacks(relojGrabacion)
        v.grabacionDesde = 0
        v.iniciar()
        mostrarEtiqueta("🔴 En vivo · ${nombre(camaraCompleta)}")
        programarRotacion()
        precargarSiguiente()
    }

    /** Mientras se ve lo grabado, la fecha y hora de lo que se está viendo, siempre visible. */
    private val relojGrabacion = object : Runnable {
        override fun run() {
            if (!enGrabacion) return
            val e = etiquetaCompleta ?: return
            val v = completo ?: return
            val salto = if (saltoPendiente != 0L) "   " + textoSalto(saltoPendiente) + " → " +
                formatoHora.format(java.util.Date(horaGrabacion() + saltoPendiente * 1000L)).substringAfter("· ") else ""
            val vel = when {
                v.pausado() -> "⏸ "
                retroceso > 0 -> "⏪ ${retroceso}x · "
                velocidadGrab > 1f -> "⏩ ${velocidadGrab.toInt()}x · "
                else -> "⏪ "
            }
            e.text = vel + "Grabación · ${nombre(camaraCompleta)} · ${formatoHora.format(java.util.Date(horaGrabacion()))}$salto\n" +
                "◀ ▶ 30 s  ·  ▼ ▲ 5 min  ·  ⏩ ⏪ 2x 3x 4x 8x  ·  ⏯ pausa  ·  OK: otra hora o en vivo  ·  Atrás: en vivo"
            e.visibility = View.VISIBLE
            e.bringToFront()
            handler.removeCallbacks(ocultarEtiqueta)
            handler.postDelayed(this, 500)
        }
    }

    private fun siguienteDe(camara: Int, paso: Int): Int {
        val n = cantidad()
        return ((camara - 1 + paso) % n + n) % n + 1
    }

    /** ◀ ▶ o rotación: la cámara actual sigue en pantalla hasta que la nueva ya muestra imagen. */
    private fun cambiarCompleto(paso: Int) {
        if (completo == null || cantidad() < 2 || enGrabacion) return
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
        if (completo == null || cantidad() < 2 || enGrabacion) return
        val sig = siguienteDe(camaraCompleta, +1)
        if (cargando?.camara == sig) return
        cargarPorDetras(sig, mostrarAlTiro = false)
    }

    private fun cerrarCompleto(reanudarMosaico: Boolean = true) {
        handler.removeCallbacks(hacerSalto); saltoPendiente = 0
        handler.removeCallbacks(pasoRetroceso); retroceso = 0; velocidadGrab = 1f
        cerrarDescarga(); modoDescarga = false
        enGrabacion = false
        handler.removeCallbacks(relojGrabacion)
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
            if (completo != null && enGrabacion) {
                when (k) {
                    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { tragarSoltarAtras = true; volverEnVivo(); return true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { saltarGrabacion(-30); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { saltarGrabacion(+30); return true }
                    // botones del control de la Shield: ⏩ y ⏪ cambian la velocidad (1x, 2x, 3x, 4x, 8x)
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (event.repeatCount == 0) acelerarGrabacion(); return true }
                    KeyEvent.KEYCODE_MEDIA_REWIND -> { if (event.repeatCount == 0) retrocederGrabacion(); return true }
                    KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> { pausarGrabacion(); return true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { saltarGrabacion(-5 * 60); return true }
                    KeyEvent.KEYCODE_DPAD_UP -> { saltarGrabacion(+5 * 60); return true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (event.repeatCount == 0) menuGrabacion(); return true }
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { pausarGrabacion(); return true }
                    KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> { menuGrabacion(); return true }
                }
            }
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
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                        elegirGrabacion(); return true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        mostrarEtiqueta(); return true
                    }
                }
            }
            if (completo == null && event.repeatCount == 0 && (k == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                    k == KeyEvent.KEYCODE_MEDIA_PLAY || k == KeyEvent.KEYCODE_MEDIA_PAUSE)) {
                alternarRotarMosaico(); return true
            }
            if (completo == null && rotaPaginas() && paginas() > 1) {
                val idx = visores.indexOfFirst { it.marco === currentFocus }
                // fila y columna del cuadro con el cursor (cámara o botón)
                val foco = currentFocus
                val lp = foco?.layoutParams as? FrameLayout.LayoutParams
                val enGrilla = foco != null && lp != null && (idx >= 0 || botonesMosaico.contains(foco))
                val arriba = enGrilla && lp!!.topMargin <= dp(10)
                val abajo = enGrilla && lp!!.topMargin + foco!!.height >= grilla.height - dp(10)
                when {
                    k == KeyEvent.KEYCODE_DPAD_DOWN && abajo -> { irPagina(pagina + 1); return true }
                    k == KeyEvent.KEYCODE_DPAD_UP && arriba -> { irPagina(pagina - 1, enfocarUltima = true); return true }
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
            if (esAtras && completo == null && event.repeatCount == 0) {
                tragarSoltarAtras = true
                dialogo()
                    .setTitle("¿Salir de Sr. Plex Cámaras?")
                    .setPositiveButton("Salir") { _, _ -> salirDelTodo() }
                    .setNegativeButton("Seguir viendo", null)
                    .setNeutralButton("☰ Menú") { _, _ -> abrirAjustes() }
                    .show().also { estiloMenu(it) }
                return true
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
            setPadding(dp(24), dp(4), dp(24), dp(4))
        }

        // Los datos van de a dos por fila para que todo quepa en una pantalla.
        var columna: LinearLayout = caja
        fun fila(): Pair<LinearLayout, LinearLayout> {
            val f = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            caja.addView(f, LinearLayout.LayoutParams(MATCH, WRAP))
            fun col(izq: Boolean) = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also {
                f.addView(it, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (izq) rightMargin = dp(10) else leftMargin = dp(10) })
            }
            return col(true) to col(false)
        }
        fun campo(titulo: String, valor: String, tipo: Int, pista: String = ""): EditText {
            columna.addView(TextView(this).apply {
                text = titulo
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(4), 0, 0)
            })
            val e = EditText(this).apply {
                setText(valor)
                hint = pista
                isSingleLine = true
                inputType = tipo // después de isSingleLine: si no, la clave se ve en claro
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); minHeight = 0; minimumHeight = 0; setPadding(paddingLeft, dp(2), paddingRight, dp(5))
            }
            columna.addView(e, LinearLayout.LayoutParams(MATCH, WRAP))
            return e
        }
        fun opcion(destino: LinearLayout, texto: String, alHacerOk: (TextView) -> Unit) {
            destino.addView(TextView(this).apply {
                text = texto
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(8), dp(6), dp(8), dp(6)); minHeight = 0; minimumHeight = 0
                isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
                isFocusable = true
                isClickable = true
                background = fondoOpcion()
                setOnClickListener { alHacerOk(this) }
            }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(3) })
        }

        var dialogoAjustes: AlertDialog? = null
        val (o1, o2) = fila()
        val (o3, o4) = fila()
        val (o5, o6) = fila()
        val (o7, _) = fila()
        // al abrir un submenú, el menú se esconde y vuelve igual al cerrarlo (no quedan dos menús encima)
        val volver = { dialogoAjustes?.show(); Unit }
        opcion(o1, "📍 Viendo: ${nombreSitio()}") {
            val sitios = arrayOf("casa", "trabajo")
            var cambiado = false
            dialogoAjustes?.hide()
            dialogo().setTitle("¿Qué cámaras quieres ver?")
                .setSingleChoiceItems(sitios.map { (if (it == "trabajo") "🏢 " else "🏠 ") + nombreSitio(it) }.toTypedArray(), sitios.indexOf(sitio())) { d, i ->
                    cambiado = true
                    d.dismiss()
                    dialogoAjustes?.dismiss()
                    cambiarSitio(sitios[i])
                    abrirAjustes() // muestra los datos del NVR elegido
                }
                .setNegativeButton("Cancelar", null)
                .setOnDismissListener { if (!cambiado) volver() }
                .show().also { estiloMenu(it); ajustarAncho(it) }
        }
        opcion(o2, "🎵 Sonido: ${nombreRadioActual()}") { v ->
            dialogoAjustes?.hide(); elegirRadio({ v.text = "🎵 Sonido: ${nombreRadioActual()}" }, volver)
        }
        opcion(o3, "▦ Mosaico: ${nombreVista()}") { v ->
            dialogoAjustes?.hide(); elegirVista({ v.text = "▦ Mosaico: ${nombreVista()}" }, volver)
        }
        opcion(o4, "📝 Registro de fallas y estado") { dialogoAjustes?.dismiss(); verFallas() }
        opcion(o5, "🔁 Rotar solas (de a una)") { dialogoAjustes?.dismiss(); iniciarRotacion() }
        opcion(o6, if (rotandoMosaico) "⏸ Detener el mosaico" else "🔁 Rotar el mosaico") { dialogoAjustes?.dismiss(); alternarRotarMosaico() }
        opcion(o7, textoCalidad()) { v -> alternarCalidad(); v.text = textoCalidad() }

        val texto = InputType.TYPE_CLASS_TEXT
        var par = fila()
        columna = par.first
        val eLocal = campo("🏠 IP del NVR en la red local", prefs.getString(k("local"), "") ?: "",
            texto or InputType.TYPE_TEXT_VARIATION_URI, "ej. 192.168.1.64")
        columna = par.second
        val eRemota = campo("🌐 Desde fuera", prefs.getString(k("remota"), "") ?: "",
            texto or InputType.TYPE_TEXT_VARIATION_URI, "IP de Tailscale o DDNS (:puerto)")
        par = fila(); columna = par.first
        val ePuerto = campo("🔢 Puerto RTSP", prefs.getInt(k("puerto"), 554).toString(), InputType.TYPE_CLASS_NUMBER)
        columna = par.second
        val ePuertoWeb = campo("🔢 Puerto web (ver lo grabado)", prefs.getInt(k("puerto_web"), 80).toString(), InputType.TYPE_CLASS_NUMBER)
        par = fila(); columna = par.first
        val eUsuario = campo("👤 Usuario", prefs.getString(k("usuario"), "") ?: "", texto)
        columna = par.second
        val eClave = campo("🔑 Clave", prefs.getString(k("clave"), "") ?: "",
            texto or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        par = fila(); columna = par.first
        val eCantidad = campo("📷 Nº de cámaras", cantidad().toString(), InputType.TYPE_CLASS_NUMBER)
        columna = par.second
        val eSegundos = campo("⏱️ Segundos al rotar", segundosRotacion().toString(), InputType.TYPE_CLASS_NUMBER)
        columna = caja
        val eNombres = campo("🏷️ Nombres de las cámaras (opcional)", prefs.getString(k("nombres"), "") ?: "", texto,
            "en orden, separados por coma")

        val scroll = ScrollView(this).apply { addView(caja) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Sr. Plex Cámaras · ${nombreSitio()}")
            .setView(scroll)
            .setPositiveButton("Guardar") { _, _ ->
                prefs.edit()
                    .putString(k("local"), eLocal.text.toString().trim())
                    .putString(k("remota"), eRemota.text.toString().trim())
                    .putInt(k("puerto"), ePuerto.text.toString().toIntOrNull() ?: 554)
                    .putInt(k("puerto_web"), ePuertoWeb.text.toString().toIntOrNull() ?: 80)
                    .putString(k("usuario"), eUsuario.text.toString().trim())
                    .putString(k("clave"), eClave.text.toString())
                    .putInt(k("cantidad"), (eCantidad.text.toString().toIntOrNull() ?: 7).coerceIn(1, 32))
                    .putString(k("nombres"), eNombres.text.toString())
                    .putInt("segundos", (eSegundos.text.toString().toIntOrNull() ?: 15).coerceIn(5, 3600))
                    .apply()
                cerrarCompleto(reanudarMosaico = false)
                if (activo && configurado()) conectar()
            }
            .setNegativeButton("Cancelar", null)
            .setNeutralButton("⬆️ Actualizar (v${BuildConfig.VERSION_NAME})") { _, _ -> buscarActualizacion(manual = true) }
            .show().also {
                dialogoAjustes = it; estiloMenu(it)
                // más ancho para las dos columnas
                it.window?.setLayout((resources.displayMetrics.widthPixels * 0.72f).toInt(), WRAP)
            }
    }

    // ---------------------------------------------------------------- registro de fallas y estado de la Shield

    private fun agregarLinea(clave: String, texto: String, max: Int) {
        val hora = java.text.SimpleDateFormat("dd-MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val lista = (prefs.getString(clave, "") ?: "").split("\n").filter { it.isNotBlank() }
        prefs.edit().putString(clave, (listOf("$hora · $texto") + lista).take(max).joinToString("\n")).commit()
    }
    private fun lineas(clave: String) = (prefs.getString(clave, "") ?: "").split("\n").filter { it.isNotBlank() }
    private fun registrarFalla(texto: String) = agregarLinea("fallas", texto, 30)

    /** Última vez que se anotó cada cámara sin señal (para no llenar el registro con cada reintento). */
    private val sinSenalAnotada = mutableMapOf<String, Long>()
    private fun anotarSinSenal(camara: Int) {
        val clave = "${sitio()}:$camara"
        val ahora = System.currentTimeMillis()
        if (ahora - (sinSenalAnotada[clave] ?: 0L) < 60_000L) return
        sinSenalAnotada[clave] = ahora
        agregarLinea("cortes", "${nombreSitio()} · Cámara Nº ${camara + 1} ${nombre(camara)} · sin señal (reintentando)", 60)
    }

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
            append("\nSR. PLEX CÁMARAS\n")
            append("Usa: ${mb(usoApp)}\n")
            append("Abierta hace: ${duracionTexto(System.currentTimeMillis() - inicioApp)}\n")
            append("Versión: v${BuildConfig.VERSION_NAME} · viendo ${nombreSitio().lowercase()}\n")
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
        val opciones = arrayOf("💥 Fallas de la app (${app.size})", "📵 Cámaras sin señal (${cortes.size})", "🧠 Estado de la Shield")
        dialogo().setTitle("Registro de fallas")
            .setItems(opciones) { _, cual ->
                when (cual) {
                    0 -> verRegistro("Fallas de la app", app.ifEmpty { listOf("Sin fallas.") }.joinToString("\n\n"))
                    1 -> verRegistro("Cámaras sin señal", cortes.ifEmpty { listOf("Ninguna.") }.joinToString("\n"))
                    else -> verRegistro("Estado de la Shield", estadoShield())
                }
            }
            .setNeutralButton("Borrar todo") { _, _ -> prefs.edit().remove("fallas").remove("cortes").apply(); mostrarAviso("Registro borrado", 2500) }
            .setNegativeButton("Cerrar", null)
            .show().also { estiloMenu(it); ajustarAncho(it) }
    }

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
        val ancho = (largo + dp(110)).coerceIn(dp(300).toFloat(), resources.displayMetrics.widthPixels * 0.7f)
        d.window?.setLayout(ancho.toInt(), WRAP)
    }

    /** Igual que Chile en Vivo: el fondo original del menú con algo de transparencia, sin oscurecer las cámaras de atrás. */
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
        else -> radios.firstOrNull { it.second == u }?.first ?: prefs.getString("radio_nombre", null) ?: "radio"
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

    /** Sonido por categoría (igual que Sr. Plex Music): primero la categoría y después la radio. */
    private fun elegirRadio(listo: () -> Unit, alCerrar: () -> Unit = {}) {
        RadioDirectorio.elegir(
            this, { dialogo() }, { b -> b.show().also { estiloMenu(it); ajustarAncho(it) } },
            titulo = "Sonido · ahora: ${nombreRadioActual()}",
            arriba = listOf("🔈 Sonido de las cámaras" to "", "🔇 Sin sonido" to "-"),
            srPlex = radios,
            urlActual = urlRadio(),
            aviso = { mostrarAviso(it, 3000) },
            alElegir = { nombre, url ->
                prefs.edit().putString("radio", url).putString("radio_nombre", nombre).apply()
                iniciarRadio()
                completo?.let { it.ponerSilencio(musica()); it.iniciar() }
                listo()
            },
            alCerrar = alCerrar
        )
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
        // Volumen normal (100 %), igual que la música de Sr. Plex Chile en Vivo
        p.setVolume(100)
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
                        if (manual) mostrarAviso("Ya tienes la última versión (v${BuildConfig.VERSION_NAME})", 5000)
                    manual -> confirmarActualizacion(nueva)
                    else -> mostrarAviso("Hay una versión nueva (v${Actualizador.visible(nueva)}). Ajustes → Buscar actualización", 8000)
                }
            }
        }
    }

    private fun confirmarActualizacion(v: Actualizador.Version) {
        dialogo()
            .setTitle("Actualización disponible")
            .setMessage("Tienes la v${BuildConfig.VERSION_NAME} y está disponible la v${Actualizador.visible(v)}. ¿Descargarla e instalarla?")
            .setPositiveButton("Actualizar") { _, _ -> descargarEInstalar(v) }
            .setNegativeButton("Ahora no", null)
            .show().also { estiloMenu(it) }
    }

    private fun descargarEInstalar(v: Actualizador.Version) {
        if (!Actualizador.puedeInstalar(this)) {
            dialogo()
                .setTitle("Falta un permiso")
                .setMessage("Android tiene que permitir que Sr. Plex Cámaras instale actualizaciones. En la pantalla que se abrirá, activa el permiso, vuelve con Atrás y elige otra vez «Buscar actualización». Esto se hace una sola vez.")
                .setPositiveButton("Abrir ajustes") { _, _ -> Actualizador.pedirPermiso(this) }
                .setNegativeButton("Cancelar", null)
                .show().also { estiloMenu(it) }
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
        val enVivo = TextView(this@MainActivity)
        val codec = TextView(this@MainActivity)
        val esquinas = Esquinas()
        private var player: MediaPlayer? = null
        /** 0 = en vivo; si no, la hora desde la que se reproduce lo grabado. */
        var grabacionDesde = 0L
        private var enPausa = false
        /** Cuál de las formas de pedir lo grabado se está probando, y cuántas van en este intento. */
        private var forma = 0
        private var formasProbadas = 0
        private var huboImagen = false
        /** Si no es null, lo grabado llega por descarga (servidor local) y se puede ver acelerado. */
        var urlDescarga: String? = null
        var velocidad = 1f
        /** Descarga: (visor, hubo imagen antes de cortarse). */
        var alCortarseDescarga: ((Visor, Boolean) -> Unit)? = null
        fun ponerVelocidad(r: Float) { velocidad = r; player?.rate = r }
        private val sinImagen = Runnable { if (vivo && grabacionDesde > 0 && !huboImagen) programarReintento() }
        fun tiempo(): Long = runCatching { player?.time ?: 0L }.getOrDefault(0L).coerceAtLeast(0L)
        fun pausado() = enPausa
        fun alternarPausa() {
            val p = player ?: return
            if (enPausa) p.play() else p.pause()
            enPausa = !enPausa
        }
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
            marco.setBackgroundColor(Color.BLACK)
            marco.setOnFocusChangeListener { _, tiene -> esquinas.enfocada = tiene }
            marco.addView(video, FrameLayout.LayoutParams(MATCH, MATCH))

            estado.setTextColor(SUAVE)
            estado.setTextSize(TypedValue.COMPLEX_UNIT_SP, tamanoTexto)
            estado.gravity = Gravity.CENTER
            estado.text = "Conectando…"
            marco.addView(estado, FrameLayout.LayoutParams(MATCH, MATCH))

            // como la web: nombre arriba a la izquierda, EN VIVO arriba a la derecha y el códec abajo a la derecha
            etiqueta.text = nombre(camara)
            etiqueta.setTextColor(Color.WHITE)
            etiqueta.setTextSize(TypedValue.COMPLEX_UNIT_SP, tamanoTexto * 0.85f)
            etiqueta.typeface = Typeface.DEFAULT_BOLD
            etiqueta.setPadding(dp(9), dp(3), dp(9), dp(3))
            etiqueta.background = GradientDrawable().apply { setColor(0xAA000000.toInt()); cornerRadius = dp(8).toFloat() }
            marco.addView(etiqueta, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            })
            enVivo.text = "EN VIVO"
            enVivo.setTextColor(Color.WHITE)
            enVivo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            enVivo.typeface = Typeface.DEFAULT_BOLD
            enVivo.setPadding(dp(7), dp(2), dp(7), dp(2))
            enVivo.background = GradientDrawable().apply { setColor(ROJO); cornerRadius = dp(6).toFloat() }
            enVivo.visibility = View.GONE
            marco.addView(enVivo, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            })
            codec.setTextColor(0xFFCCCCCC.toInt())
            codec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            codec.setPadding(dp(6), dp(1), dp(6), dp(1))
            codec.background = GradientDrawable().apply { setColor(0x88000000.toInt()); cornerRadius = dp(5).toFloat() }
            codec.visibility = View.GONE
            marco.addView(codec, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.END).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            })
            marco.addView(esquinas, FrameLayout.LayoutParams(MATCH, MATCH))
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
            enPausa = false
            huboImagen = false
            if (grabacionDesde > 0) handler.postDelayed(sinImagen, 10_000)
            val url = if (grabacionDesde > 0) (urlDescarga ?: urlGrabacion(camara, grabacionDesde, forma)) else urlCanal(camara, alta)
            val media = Media(vlc, Uri.parse(url))
            media.setHWDecoderEnabled(true, false)
            media.addOption(":network-caching=" + if (grabacionDesde > 0) 1000 else if (alta) 300 else 600)
            if (grabacionDesde > 0 && urlDescarga != null) media.addOption(":demux=ps")
            if (alta) media.addOption(":avcodec-skiploopfilter=0")
            if (!alta || musica()) media.addOption(":no-audio")
            p.setMedia(media)
            media.release()
            p.setEventListener(MediaPlayer.EventListener { ev ->
                runOnUiThread {
                    if (!vivo || player !== p) return@runOnUiThread
                    when (ev.type) {
                        MediaPlayer.Event.Playing -> {
                            estado.visibility = View.GONE
                            if (velocidad != 1f) p.rate = velocidad
                        }
                        MediaPlayer.Event.Vout -> if (ev.voutCount > 0) {
                            estado.visibility = View.GONE
                            enVivo.visibility = if (grabacionDesde > 0) View.GONE else View.VISIBLE
                            handler.postDelayed({ if (player === p) ponerCodec() }, 1500)
                            huboImagen = true
                            // esta forma de pedir lo grabado funciona en este NVR: se recuerda
                            if (grabacionDesde > 0) prefs.edit().putInt(k("forma_grabacion"), forma).apply()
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
            if (!vivo || enPausa) return
            val p = player ?: return
            val espera = if (grabacionDesde > 0 && !huboImagen) 12_000 else 20_000
            if ((!p.isPlaying || (grabacionDesde > 0 && !huboImagen)) && SystemClock.elapsedRealtime() - inicio > espera) programarReintento()
        }

        /** Empieza a ver lo grabado desde [desde], partiendo por la forma que ya funcionó antes. */
        fun verGrabado(desde: Long) {
            grabacionDesde = desde
            forma = formaGrabacion()
            formasProbadas = 0
            iniciar()
        }

        private fun programarReintento() {
            if (grabacionDesde > 0 && urlDescarga != null) {
                // la descarga falló o terminó: lo decide la pantalla completa
                val hubo = huboImagen
                if (hubo) grabacionDesde += tiempo()
                detener()
                alCortarseDescarga?.invoke(this, hubo)
                return
            }
            if (grabacionDesde > 0) {
                if (huboImagen) {
                    // se cortó a la mitad: se sigue desde donde iba
                    grabacionDesde += tiempo()
                    formasProbadas = 0
                } else {
                    // no llegó imagen: se prueba la siguiente forma de pedirlo
                    formasProbadas++
                    if (formasProbadas >= FORMAS_GRABACION) {
                        detener()   // deja de intentar
                        ponerEstado("El NVR no entregó lo grabado.\nRevisa que el usuario tenga permiso de «Reproducción»\ny que haya grabación a esa hora. Atrás: volver al vivo")
                        return
                    }
                    forma = (forma + 1) % FORMAS_GRABACION
                    ponerEstado("Buscando lo grabado… (forma ${formasProbadas + 1} de $FORMAS_GRABACION)")
                    handler.removeCallbacks(reintento)
                    handler.postDelayed(reintento, 500)
                    inicio = SystemClock.elapsedRealtime()
                    return
                }
            }
            ponerEstado("Sin señal · reintentando…")
            anotarSinSenal(camara)
            handler.removeCallbacks(reintento)
            handler.postDelayed(reintento, 5000)
            inicio = SystemClock.elapsedRealtime()
        }

        private fun ponerEstado(texto: String) {
            estado.text = texto
            estado.visibility = View.VISIBLE
            enVivo.visibility = View.GONE
        }

        private fun ponerCodec() {
            val c = pista()?.codec ?: ""
            codec.text = when { c.contains("265") || c.contains("HEVC") || c.contains("hevc") -> "H.265"; c.contains("264") -> "H.264"; else -> "" }
            codec.visibility = if (codec.text.isNotEmpty() && esquinas.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        }

        fun detener() {
            vivo = false
            enVivo.visibility = View.GONE
            handler.removeCallbacks(reintento)
            handler.removeCallbacks(sinImagen)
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
        // los mismos colores de la web de Sr. Plex Cámaras
        private const val FONDO = 0xFF0D1014.toInt()
        private const val PANEL = 0xFF171C22.toInt()
        private const val PANEL2 = 0xFF212831.toInt()
        private const val TEXTO = 0xFFE8EDF3.toInt()
        private const val SUAVE = 0xFF93A1B2.toInt()
        private const val NARANJO = 0xFFFF9B3D.toInt()
        private const val ROJO = 0xFFFF5A5A.toInt()
        private const val ALTO_BARRA = 54
        private const val SEPARACION = 8
        private const val RADIO = 12
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
