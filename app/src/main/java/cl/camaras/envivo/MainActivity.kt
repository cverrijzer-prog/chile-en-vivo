package cl.camaras.envivo

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.net.HttpURLConnection
import kotlin.math.roundToInt
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {

    companion object {
        /** Origen con el que se carga el reproductor de YouTube (YouTube exige un Referer válido). */
        private const val ORIGEN = "https://cl.camaras.envivo/"
        private const val UA_ESCRITORIO =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
        private const val ESPERA_ARRANQUE_MS = 20_000L
        /** Duración del fundido al cambiar de cámara (milisegundos). */
        private const val DURACION_FUNDIDO = 450L

        private val OPCIONES_SEGUNDOS = intArrayOf(5, 10, 15, 20, 30, 60)
        private val OPCIONES_CALIDAD = arrayOf("auto", "1080", "720", "480")
        private val NOMBRES_CALIDAD = arrayOf(
            "Máxima (hasta 4K)", "Alta · 1080p", "Media · 720p", "Baja · 480p (ahorra internet)"
        )

        /** Radios por defecto, si la lista no trae ninguna. */
        private val RADIOS_POR_DEFECTO = listOf(
            Radio("Concierto (Chile)", "https://playerservices.streamtheworld.com/api/livestream-redirect/CONCIERTOAAC_SC"),
            Radio("Futuro (Chile)", "https://playerservices.streamtheworld.com/api/livestream-redirect/FUTUROAAC_SC"),
            Radio("SomaFM Groove Salad (relajada)", "https://ice1.somafm.com/groovesalad-128-mp3"),
            Radio("SomaFM Drone Zone (ambiental)", "https://ice1.somafm.com/dronezone-128-mp3")
        )

        /**
         * Se inyecta en páginas web (y en la página móvil de YouTube como plan B): deja solo el video
         * más grande a pantalla completa, le da play y avisa a la app cuando realmente avanza.
         */
        private const val JS_PANTALLA_COMPLETA = """
(function(){
  if (window.__cv) return; window.__cv = 1;
  function avisar(fn, v) { try { Android[fn](String(v)); } catch(e) {} }
  var css = document.createElement('style');
  css.textContent = 'html,body{background:#000!important;overflow:hidden!important}' +
    'body *{visibility:hidden!important}' +
    'video.__cvsel{visibility:visible!important;position:fixed!important;top:0!important;left:0!important;' +
    'width:100vw!important;height:100vh!important;max-width:none!important;max-height:none!important;' +
    'z-index:2147483647!important;background:#000!important;transform:none!important}' +
    // los controles propios del video (círculo de play/carga, barra) que algunas páginas dejan encendidos
    'video::-webkit-media-controls,video::-webkit-media-controls-enclosure,video::-webkit-media-controls-panel,' +
    'video::-webkit-media-controls-overlay-play-button,video::-webkit-media-controls-start-playback-button,' +
    'video::-webkit-media-controls-overlay-enclosure{display:none!important;opacity:0!important;-webkit-appearance:none!important}';
  (document.head || document.documentElement).appendChild(css);
  var ultimo = -1, avances = 0, avisado = false, ticks = 0, quieto = 0;
  // Deja el video elegido a pantalla completa. Los contenedores de la página de YouTube (bordes redondeados,
  // "contain", transform…) encierran al video en un recuadro chico: se anulan con !important en línea,
  // que le gana a las reglas de la página, y se repite porque YouTube los vuelve a dibujar.
  function acomodar() {
    var vids = document.querySelectorAll('video'), mejor = null, area = 0;
    for (var i = 0; i < vids.length; i++) {
      var v = vids[i];
      var a = v.classList.contains('__cvsel') ? 1e12 : (v.videoWidth * v.videoHeight || v.clientWidth * v.clientHeight || 1);
      if (a > area) { area = a; mejor = v; }
    }
    if (!mejor) return null;
    if (!mejor.classList.contains('__cvsel')) {
      for (var j = 0; j < vids.length; j++) vids[j].classList.remove('__cvsel');
      mejor.classList.add('__cvsel');
    }
    mejor.style.setProperty('object-fit', window.__cvAjuste === 'contain' ? 'contain' : 'cover', 'important');
    mejor.style.setProperty('border-radius', '0', 'important');
    var p = mejor.parentElement;
    while (p && p !== document.documentElement) {
      var s = p.style;
      s.setProperty('transform', 'none', 'important'); s.setProperty('filter', 'none', 'important');
      s.setProperty('contain', 'none', 'important'); s.setProperty('will-change', 'auto', 'important');
      s.setProperty('perspective', 'none', 'important'); s.setProperty('clip-path', 'none', 'important');
      s.setProperty('border-radius', '0', 'important'); s.setProperty('overflow', 'visible', 'important');
      p = p.parentElement;
    }
    return mejor;
  }
  // los primeros 30 s se acomoda cada 0,25 s, así parte a pantalla completa y no en un recuadro chico
  var rapido = setInterval(acomodar, 250);
  setTimeout(function(){ clearInterval(rapido); }, 30000);
  setInterval(function(){
    ticks++;
    var vids = document.querySelectorAll('video'), mejor = null, area = 0;
    for (var i = 0; i < vids.length; i++) {
      var v = vids[i];
      var a = v.classList.contains('__cvsel') ? 1e12 : (v.videoWidth * v.videoHeight || v.clientWidth * v.clientHeight || 1);
      if (a > area) { area = a; mejor = v; }
    }
    if (!mejor) return;
    if (mejor.controls) { mejor.controls = false; mejor.removeAttribute('controls'); }
    mejor = acomodar() || mejor;
    var reproductorYT = document.getElementById('movie_player');
    var enAnuncio = !!(reproductorYT && (reproductorYT.classList.contains('ad-showing') || reproductorYT.classList.contains('ad-interrupting')));
    if (enAnuncio) {
      // Anuncio: en silencio, se presiona "Omitir" apenas aparezca y no se cuenta como cámara lista.
      mejor.muted = true;
      var omitir = document.querySelectorAll('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button');
      for (var k = 0; k < omitir.length; k++) { try { omitir[k].click(); } catch(e) {} }
      avances = 0; ultimo = -1;
      if (mejor.paused) { var pa = mejor.play(); if (pa && pa.catch) pa.catch(function(){}); }
      return;
    }
    var mudo = !!window.__cvMute;
    if (mejor.muted !== mudo && !mejor.__cvForzado) mejor.muted = mudo;
    if (mejor.paused) {
      if (ticks % 3 === 1) {
        var bs = document.querySelectorAll('.ytp-large-play-button, .ytm-large-play-button, .player-control-play-pause-icon, .vjs-big-play-button, .play-button, [aria-label*="Play"], [aria-label*="Reproducir"]');
        for (var b = 0; b < bs.length; b++) { try { bs[b].click(); } catch(e) {} }
      }
      var pr = mejor.play();
      if (pr && pr.catch) pr.catch(function(){ mejor.__cvForzado = true; mejor.muted = true; mejor.play().catch(function(){}); });
    }
    if (!mejor.paused && mejor.currentTime !== ultimo) { avances++; quieto = 0; }
    else if (avisado && location.hostname.indexOf('youtube') >= 0) {
      quieto++;
      // detenido ~9 s: se salta al momento en vivo (muchas veces basta)
      if (quieto === 6) try {
        var sk = mejor.seekable; if (sk && sk.length) mejor.currentTime = Math.max(0, sk.end(sk.length - 1) - 2);
        var pp = mejor.play(); if (pp && pp.catch) pp.catch(function(){});
      } catch (e) {}
      // detenido ~18 s: se recarga la página, aunque el video no esté vacío (antes quedaba en negro para siempre)
      if (quieto === 12) { avisar('onCorte', '18000|la página de YouTube se recargó (el video se detuvo)'); location.reload(); }
    }
    ultimo = mejor.currentTime;
    if (avances >= 2 && !avisado) { avisado = true; avisar('onState', 1); }
  }, 1500);
})();
"""

        /**
         * Se instala al comienzo de cada página (antes de que el sitio corra su código):
         * mientras window.__cvMute sea true, todo video o audio queda en silencio, aunque el sitio
         * intente activar el sonido. Solo actúa en la página principal; el reproductor incrustado de
         * YouTube se silencia con su propia opción.
         */
        fun jsSilencio(silencio: Boolean) = """
window.__cvMute = $silencio;
(function(){
  if (window.top !== window || window.__cvMuteInst) return; window.__cvMuteInst = 1;
  function callar(el) { if (window.__cvMute && el && (el.tagName === 'VIDEO' || el.tagName === 'AUDIO')) el.muted = true; }
  ['play','playing','loadeddata','volumechange'].forEach(function(ev){
    document.addEventListener(ev, function(e){ callar(e.target); }, true);
  });
  var original = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function(){ callar(this); return original.apply(this, arguments); };
})();
"""

        fun textoIntervalo(seg: Int): String = when {
            seg < 60 -> "$seg segundos"
            seg == 60 -> "1 minuto"
            seg < 3600 -> "${seg / 60} minutos"
            else -> "1 hora"
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var raiz: FrameLayout
    /** Dos reproductores: uno se ve y el otro precarga la siguiente cámara en silencio. */
    private lateinit var activo: Slot
    private lateinit var reserva: Slot
    private lateinit var txtNombre: TextView
    /** Número de la cámara en la lista (grande, a la izquierda del nombre) y el recuadro completo. */
    private lateinit var txtNumero: TextView
    private lateinit var rotulo: View
    /** Pantalla de carga (Torres del Paine con "Sr. Plex") mientras la primera cámara se conecta. */
    private lateinit var imgFondo: ImageView
    private lateinit var txtRegion: TextView
    private lateinit var textosRotulo: LinearLayout
    /** Aviso en rojo dentro del recuadro (por ejemplo, qué cámaras se saltaron). */
    private lateinit var txtAvisoRotulo: TextView
    private lateinit var txtReloj: TextView
    private val formatoReloj = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())

    /** Mini reloj del recuadro: se actualiza justo al cambiar cada segundo. */
    private val relojRotulo = object : Runnable {
        override fun run() {
            val ahora = System.currentTimeMillis()
            if (::txtReloj.isInitialized) txtReloj.text = formatoReloj.format(java.util.Date(ahora))
            handler.postDelayed(this, 1000 - ahora % 1000)
        }
    }
    private lateinit var txtEstado: TextView
    private val prefs by lazy { getSharedPreferences("ajustes", Context.MODE_PRIVATE) }

    private var camaras: List<Camara> = emptyList()
    private var radios: List<Radio> = RADIOS_POR_DEFECTO
    private var fallosSeguidos = 0
    private var avisoHasta = 0L
    /** Ya se cumplió el tiempo, pero la siguiente cámara aún no está lista: se cambia apenas lo esté. */
    private var cambioPendiente = false
    private var momentoPendiente = 0L
    /** Si ya tocaba cambiar y la siguiente no aparece en este tiempo, se salta (queda en rojo). */
    // si la siguiente aún no está lista cuando toca cambiar, se le da este margen (la actual sigue en pantalla)
    private val ESPERA_PENDIENTE_MS = 20_000L

    private val plantillaReproductor by lazy {
        assets.open("player.html").bufferedReader().use { it.readText() }
    }

    private var segundosRotacion: Int
        get() = prefs.getInt("segundos", 30).let { if (it in OPCIONES_SEGUNDOS) it else 30 }
        set(v) { prefs.edit().putInt("segundos", v).apply() }

    private var calidad: String
        get() = prefs.getString("calidad", "auto") ?: "auto"
        set(v) { prefs.edit().putString("calidad", v).apply() }

    /** "cover" = llenar la pantalla (recorta bordes), "contain" = imagen completa con bordes negros. */
    /** La calidad para una cámara: la de Ajustes, salvo que la cámara tenga un tope más bajo en la lista. */
    private fun calidadDe(indice: Int): String {
        val propia = camaras.getOrNull(indice)?.calidad.orEmpty()
        val elegida = if (propia.isEmpty()) calidad
            else if (calidad == "auto" || propia.toInt() < calidad.toInt()) propia else calidad
        // no se pide más de lo que la tele puede mostrar: con salida HD o Full HD, máximo 1080p
        // (se lee cada vez: si a esta Shield le conectan una tele 4K, vuelve sola a pedir hasta 4K)
        val tele = altoSalida()
        val tope = if (modoLiviano()) 720 else if (tele in 1..1080) 1080 else 0
        return if (tope > 0 && (elegida == "auto" || elegida.toInt() > tope)) tope.toString() else elegida
    }

    /** Memoria total del equipo en MB (Shield ~3000; Mi Box S ~1800). */
    private val memoriaTotalMb: Long by lazy {
        runCatching {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi); mi.totalMem / (1024 * 1024)
        }.getOrDefault(0L)
    }

    /** "auto" (según la memoria del equipo), "si" o "no". */
    private var preferenciaLiviano: String
        get() = prefs.getString("liviano", "auto") ?: "auto"
        set(v) { prefs.edit().putString("liviano", v).apply() }

    /**
     * Modo liviano: calidad máxima 720p y la cámara siguiente se precarga solo unos segundos antes del cambio,
     * así no hay dos videos andando todo el rato. En automático parte APAGADO y se prende solo (24 h) si el
     * equipo da problemas: poca memoria, el video se traba seguido o la app se cerró mal la vez anterior.
     */
    private fun modoLiviano(): Boolean = when (preferenciaLiviano) {
        "si" -> true
        "no" -> false
        else -> System.currentTimeMillis() < prefs.getLong("liv_hasta", 0L)
    }

    /** Motivo en una palabra (trabas, memoria, saltos, cierre, internet), para que la vista nerd no se ensanche. */
    private fun motivoLiviano(): String = when (val m = prefs.getString("liv_motivo", "") ?: "") {
        "se trabó" -> "trabas"; "poca memoria" -> "memoria"; "saltos de imagen" -> "saltos"; "se cerró mal" -> "cierre"; else -> m
    }

    /** El mismo motivo explicado, para el menú. */
    private fun motivoLivianoLargo(): String = when (motivoLiviano()) {
        "trabas" -> "se trabó"; "memoria" -> "poca memoria"; "saltos" -> "saltos de imagen"; "cierre" -> "se cerró mal"
        "internet" -> "internet lento"; else -> motivoLiviano()
    }

    private fun textoLiviano(): String = when (preferenciaLiviano) {
        "si" -> "ON · siempre"
        "no" -> "OFF · nunca"
        else -> "automático · " + (if (modoLiviano()) "ON (${motivoLivianoLargo()})" else "OFF")
    }

    /** En automático, prende el modo liviano por 24 horas y avisa por qué. */
    private fun activarLivianoAuto(motivo: String) {
        if (preferenciaLiviano != "auto" || modoLiviano()) return
        // aprende: 1 h la primera vez del día, 3 h la segunda y 24 h la tercera (ya es el equipo el que no da)
        val hoy = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        val veces = (if (prefs.getString("liv_dia", "") == hoy) prefs.getInt("liv_veces", 0) else 0) + 1
        val horas = when (veces) { 1 -> 1; 2 -> 3; else -> 24 }
        prefs.edit().putLong("liv_hasta", System.currentTimeMillis() + horas * 3600_000L).putString("liv_motivo", motivo)
            .putString("liv_dia", hoy).putInt("liv_veces", veces).apply()
        mostrarAviso("⚡ Modo light ON por $horas ${if (horas == 1) "hora" else "horas"}: ${motivoLivianoLargo()}")
    }

    /** Para que una sola cámara mala no prenda el modo light: el problema tiene que verse en 2 cámaras distintas. */
    private val problemas = mutableMapOf<String, ArrayDeque<Pair<Long, String>>>()   // motivo -> (cuándo, cámara)
    private fun anotarProblema(motivo: String, ventanaMs: Long, minimo: Int) {
        val cam = camaras.getOrNull(activo.cam)?.nombre ?: return
        val t = System.currentTimeMillis()
        val l = problemas.getOrPut(motivo) { ArrayDeque() }
        l.addLast(t to cam)
        while (l.isNotEmpty() && t - l.first().first > ventanaMs) l.removeFirst()
        if (l.size >= minimo && l.map { it.second }.toSet().size >= 2) activarLivianoAuto(motivo)
    }
    private fun recienEmpezo() = activo.desde == 0L || System.currentTimeMillis() - activo.desde < 15_000L

    /** El video se detuvo a cargar: 3 veces en 10 minutos, en al menos 2 cámaras distintas. */
    private fun registrarTrabon() {
        if (recienEmpezo()) return
        anotarProblema("trabas", 600_000L, 3)
    }

    /**
     * Cada 10 s: poca memoria (aviso oficial de Android, 3 veces seguidas). Y cada minuto, con el promedio del minuto
     * (sin los primeros 15 s de cada cámara): saltos de imagen sobre 15 % o internet que no alcanza; cada uno
     * tiene que repetirse en 2 cámaras distintas en 30 minutos.
     */
    private var memoriaBaja = 0
    private val muestrasSaltos = mutableListOf<Int>()
    private val muestrasRedOk = mutableListOf<Boolean>()
    private var camMuestras = -1
    private var minutoDesde = 0L
    private val vigiaEquipo = object : Runnable {
        override fun run() {
            runCatching {
                val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
                // solo el aviso oficial de Android, y 3 revisiones seguidas (Android usa casi toda la memoria a propósito)
                memoriaBaja = if (mi.lowMemory) memoriaBaja + 1 else 0
                if (memoriaBaja >= 3) activarLivianoAuto("memoria")
            }
            val ahora = System.currentTimeMillis()
            if (activo.cam != camMuestras) { camMuestras = activo.cam; muestrasSaltos.clear(); muestrasRedOk.clear(); minutoDesde = ahora }
            if (activo.listo && !recienEmpezo()) {
                muestrasSaltos += activo.saltos
                if (mbps >= 0) {
                    val necesita = when (etiquetaCalidad(activo.resolucion)) { "4K" -> 8.0; "2K" -> 5.0; "FHD" -> 2.5; "HD" -> 1.5; else -> 0.7 }
                        .let { if (fpsDe(activo) > 40) it * 1.5 else it }
                    muestrasRedOk += mbps >= necesita / 2
                }
            }
            if (ahora - minutoDesde >= 60_000L) {
                if (muestrasSaltos.size >= 4 && muestrasSaltos.average() > 15) anotarProblema("saltos", 30 * 60_000L, 2)
                if (muestrasRedOk.size >= 4 && muestrasRedOk.count { !it } * 2 > muestrasRedOk.size) anotarProblema("internet", 30 * 60_000L, 2)
                muestrasSaltos.clear(); muestrasRedOk.clear(); minutoDesde = ahora
            }
            handler.postDelayed(this, 10_000L)
        }
    }

    /** Alto (en píxeles) de la salida de la Shield hacia la tele; 0 si no se sabe. */
    private fun altoSalida(): Int = runCatching {
        @Suppress("DEPRECATION")
        val m = windowManager.defaultDisplay.mode
        minOf(m.physicalWidth, m.physicalHeight)
    }.getOrDefault(0)

    private var ajuste: String
        get() = prefs.getString("ajuste", "cover") ?: "cover"
        set(v) { prefs.edit().putString("ajuste", v).apply() }

    /** URL de la radio elegida, o vacío si la música está apagada. */
    private var urlRadio: String
        get() = prefs.getString("radio", "") ?: ""
        set(v) { prefs.edit().putString("radio", v).apply() }

    // ---------------------------------------------------------------- ciclo de vida

    /** Salir de verdad: la quita de recientes y cierra el proceso para liberar memoria. */
    private fun salirDelTodo() {
        prefs.edit().putBoolean("abierta", false).commit()   // salida normal: no es un «cierre» malo
        finishAndRemoveTask()
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            android.os.Process.killProcess(android.os.Process.myPid())
        }, 400)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val anterior = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { registrarFalla("La app se cerró por un error: ${e.javaClass.simpleName} ${e.message.orEmpty().take(80)}") }
            runCatching { prefs.edit().putBoolean("liv_caida", true).commit() }   // para el modo light: se cayó de verdad
            anterior?.uncaughtException(t, e)
        }
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        construirInterfaz()
        pantallaCompleta()

        // "Mi casa" ya no está en esta app (quedó solo en Sr. Plex Cámaras): se borran sus datos guardados
        // (IP, usuario y clave del NVR) para que no queden repetidos aquí.
        runCatching { getSharedPreferences("casa", MODE_PRIVATE).edit().clear().apply() }
        // v1.85: todas las cámaras pasan a la calidad original (máxima). Una sola vez.
        if (!prefs.getBoolean("calidad_maxima_v185", false))
            prefs.edit().putString("calidad", "auto").putBoolean("calidad_maxima_v185", true).apply()
        migrarNombres()
        aplicarLista(cargarListaLocal())
        aplicarMundo(cargarMundoLocal())
        if (camaras.isEmpty()) {
            mostrarEstado("No hay cámaras en la lista")
        } else {
            mostrarCamara(prefs.getInt(claveUltima, 0).coerceIn(0, camaras.size - 1))
        }
        // al abrir se avisa que se está revisando la lista en GitHub y cómo quedó
        actualizarListaRemota(avisar = true)
        handler.postDelayed({ buscarActualizacion(manual = false) }, 8000)
        handler.postDelayed(guardian, 2000)
        handler.postDelayed(limpiezaFija, 60_000L)
        handler.postDelayed(anotarMemoria, 60_000L)
    }

    override fun onStart() {
        super.onStart()
        RadioApp.alFallar = { mostrarAviso(it) }
        RadioApp.entrar(this, nombreRadio("la radio"))
        if (urlRadio.isNotEmpty()) silenciarCamaras(true)
        // «cierre» solo si la app se cayó de verdad la vez anterior (falla registrada) y no fue una actualización:
        // al actualizarse, Android la cierra de golpe sin que sea una falla
        val version = BuildConfig.VERSION_CODE
        val actualizada = prefs.getInt("liv_ver", version) != version
        if (prefs.getBoolean("abierta", false) && prefs.getBoolean("liv_caida", false) && !actualizada) activarLivianoAuto("cierre")
        prefs.edit().putBoolean("abierta", true).putBoolean("liv_caida", false).putInt("liv_ver", version).apply()
        handler.removeCallbacks(vigiaEquipo); handler.postDelayed(vigiaEquipo, 10_000L)
    }

    override fun onStop() {
        prefs.edit().putBoolean("abierta", false).apply()
        handler.removeCallbacks(vigiaEquipo)
        RadioApp.salir()
        // Se detienen las cámaras (por ejemplo, al salir de la app) para no gastar internet ni sonar de fondo.
        handler.removeCallbacks(rotar)
        cambioPendiente = false
        transicion++
        activo.vista.animate().cancel()
        activo.detener()
        reserva.detener()
        super.onStop()
    }

    override fun onRestart() {
        super.onRestart()
        // al volver a entrar (Android suele dejar la app abierta por detrás) se parte de cero: todas en verde
        reiniciarMarcas()
        if (camaras.isNotEmpty()) mostrarCamara(prefs.getInt(claveUltima, 0).coerceIn(0, camaras.size - 1))
    }

    override fun onResume() {
        super.onResume()
        if (prefs.getString("liv_reglas", "") != "3.8") {   // reglas nuevas: el modo light parte apagado
            prefs.edit().putLong("liv_hasta", 0L).putInt("liv_veces", 0).putString("liv_reglas", "3.8").apply()
        }
        pantallaCompleta()
        activo.web.onResume(); reserva.web.onResume()
    }

    override fun onPause() {
        activo.web.onPause(); reserva.web.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        activo.destruir(); reserva.destruir()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- interfaz

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    @SuppressLint("SetJavaScriptEnabled")
    private fun construirInterfaz() {
        raiz = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        reserva = Slot()
        activo = Slot()
        reserva.vista.alpha = 0f
        raiz.addView(reserva.vista, FrameLayout.LayoutParams(-1, -1))
        raiz.addView(activo.vista, FrameLayout.LayoutParams(-1, -1))
        imgFondo = ImageView(this).apply {
            setImageResource(R.drawable.fondo)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        raiz.addView(imgFondo, FrameLayout.LayoutParams(-1, -1))

        val caja = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pad = dp(9f).toInt()
            setPadding(pad + 4, pad, pad + 4, pad)
            background = GradientDrawable().apply {
                setColor(Color.argb(120, 0, 0, 0))
                cornerRadius = dp(8f)
            }
        }
        txtNombre = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        txtRegion = TextView(this).apply {
            setTextColor(Color.argb(220, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            // región (y fija) en una línea; debajo, lo que transmite y lo que llega
            maxLines = 2
            setHorizontallyScrolling(false)
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        // el número ocupa el alto de las dos líneas (nombre y región), en negrita
        txtNumero = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            setPadding(0, 0, dp(10f).toInt(), 0)
        }
        val textos = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textosRotulo = textos
        textos.addView(txtNombre)
        textos.addView(txtRegion)
        txtAvisoRotulo = TextView(this).apply {
            setTextColor(Color.rgb(255, 110, 110))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            visibility = View.GONE
        }
        textos.addView(txtAvisoRotulo)
        caja.addView(txtNumero)
        caja.addView(textos)
        // el logo de la app, al final del recuadro (a la derecha), del alto de las dos líneas
        val logo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_srplex)
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) =
                    o.setRoundRect(0, 0, v.width, v.height, dp(6f))
            }
        }
        // logo con un mini reloj (24 h, con segundos) debajo
        val columnaLogo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        columnaLogo.addView(logo, LinearLayout.LayoutParams(dp(36f).toInt(), dp(36f).toInt()))
        txtReloj = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            includeFontPadding = false
            isSingleLine = true
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(2f).toInt(), 0, 0)
        }
        columnaLogo.addView(txtReloj, LinearLayout.LayoutParams(-1, -2))
        // ancho fijo, para que el reloj siempre quepa completo (hh:mm:ss)
        caja.addView(columnaLogo, LinearLayout.LayoutParams(dp(58f).toInt(), -2).apply {
            leftMargin = dp(12f).toInt()
        })
        caja.addView(crearClima(), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6f).toInt() })
        handler.post(relojRotulo)
        handler.postDelayed(actualizarClima, 4000)
        rotulo = caja
        raiz.addView(caja, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            val m = dp(20f).toInt(); setMargins(m, m, m, m)
        })
        crearPanelesLado()
        handler.post(medidorRed)

        txtEstado = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
            val pad = dp(8f).toInt()
            setPadding(pad * 2, pad, pad * 2, pad)
            background = GradientDrawable().apply {
                setColor(Color.argb(120, 0, 0, 0))
                cornerRadius = dp(8f)
            }
            visibility = View.GONE
        }
        raiz.addView(txtEstado, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
            val m = dp(24f).toInt(); setMargins(m, m, m, m)
        })

        setContentView(raiz)
    }

    @Suppress("DEPRECATION")
    private fun pantallaCompleta() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun mostrarEstado(texto: String?) {
        if (texto.isNullOrEmpty()) {
            txtEstado.visibility = View.GONE
        } else {
            txtEstado.text = texto
            txtEstado.visibility = View.VISIBLE
        }
    }

    /** Mensaje temporal (por ejemplo, por qué se saltó una cámara). */
    private fun mostrarAviso(texto: String, ms: Long = 7000) {
        avisoHasta = System.currentTimeMillis() + ms
        mostrarEstado(texto)
        handler.removeCallbacks(limpiarAviso)
        handler.postDelayed(limpiarAviso, ms)
    }

    /** Muestra un aviso en rojo debajo de la región, dentro del recuadro de la cámara, por unos segundos. */
    private fun avisoRotulo(texto: String, ms: Long = 7000) {
        txtAvisoRotulo.text = texto
        txtAvisoRotulo.visibility = View.VISIBLE
        handler.removeCallbacks(quitarAvisoRotulo)
        handler.postDelayed(quitarAvisoRotulo, ms)
        actualizarRotulo()
    }

    private val quitarAvisoRotulo = Runnable {
        txtAvisoRotulo.visibility = View.GONE
        actualizarRotulo()
    }

    private val limpiarAviso = Runnable {
        mostrarEstado(when { activo.listo -> null; activo.enAnuncio() -> "Esperando que termine un anuncio de YouTube…"; else -> "Conectando…" })
    }

    // ---------------------------------------------------------------- control remoto

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (listaMiniAbierta()) cerrarListaMini() else confirmarSalida()
            }
            return true
        }
        val propias = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN
        ) + TECLAS_PLAY
        if (event.keyCode !in propias) return super.dispatchKeyEvent(event)
        if (listaMiniAbierta()) { teclaListaMini(event); return true }
        // OK: toque corto abre la lista lateral; mantenerlo apretado (~1 s) hace lo mismo que ⏯
        // (para controles sin ⏯, como el del Mi Box). Se decide al soltar o cuando ya pasó el segundo.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            val largo = event.eventTime - event.downTime >= 800
            when {
                event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 -> okUsado = false
                event.action == KeyEvent.ACTION_DOWN && largo && !okUsado -> { okUsado = true; alternarRotacion() }
                event.action == KeyEvent.ACTION_UP && !okUsado -> {
                    okUsado = true
                    if (largo) alternarRotacion() else elegirCamara(lateral = true)
                }
            }
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return true
        when (event.keyCode) {
            // ▶ ⏩ ▲ (como subir de canal): siguiente · ⏪ ▼: anterior
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_DPAD_UP -> siguienteCamara()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_DPAD_DOWN -> camaraAnterior()
            // → vista nerd (se queda hasta volver a apretar →) · ← lista mini
            KeyEvent.KEYCODE_DPAD_RIGHT -> alternarNerd()
            KeyEvent.KEYCODE_DPAD_LEFT -> abrirListaMini()
            in TECLAS_PLAY -> alternarRotacion()
            KeyEvent.KEYCODE_MENU -> abrirAjustes()
            // OK: panel lateral con las cámaras disponibles (Atrás lleva al menú principal)
            else -> elegirCamara(lateral = true)
        }
        return true
    }

    /** El OK que se está apretando ya hizo su acción (lista lateral o ⏯). */
    private var okUsado = true

    private fun dialogo() = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)

    private val TECLAS_PLAY = setOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE)

    /** ⏯: las cámaras rotan o queda fija la actual. */
    private fun alternarRotacion() = fijarRotacion(!rotacionActiva, avisar = true)

    /** Atrás no cierra de golpe: pregunta primero. */
    private fun confirmarSalida() {
        dialogo()
            .setTitle("¿Salir de Sr. Plex En Vivo?")
            .setPositiveButton("Salir") { _, _ -> salirDelTodo() }
            .setNegativeButton("Seguir viendo", null)
            .setNeutralButton("Menú principal") { _, _ -> abrirAjustes() }
            .show().also { fondoTransparente(it) }
    }

    private fun abrirAjustes(volviendo: Boolean = false) {
        if (!volviendo) posMenu = 0
        val nombreRadio = if (urlRadio.isEmpty()) "Apagada" else nombreRadio("radio")
        // orden fijo: Chile y Mundo siempre en el mismo lugar. La colección que se está viendo abre su lista;
        // la otra cambia a esa colección.
        val rojas = camaras.count { marcadaRoja(it) }.let { if (it > 0) " · 🔴 $it sin señal" else "" }
        val opciones = listOf<Pair<String, () -> Unit>>(
            ("🇨🇱 Cámaras Chile (${camarasChile.size}" + (if (!mundo) rojas else "") + ")") to { if (mundo) cambiarModo() else elegirCamara() },
            ("🌍 Cámaras del mundo (${camarasMundo.size}" + (if (mundo) rojas else "") + ")") to { if (!mundo) cambiarModo() else elegirCamara() },
            (if (rotacionActiva) "⏸ Dejar cámara fija · también con ⏯ u OK sostenido" else "▶ Rotar cámaras · también con ⏯ u OK sostenido") to
                { fijarRotacion(!rotacionActiva, avisar = true); volverAlMenu() },
            "⏱️ Cambiar de cámara cada: ${textoIntervalo(segundosRotacion)}" to { elegirIntervalo() },
            ("📺 Calidad del video: ${NOMBRES_CALIDAD[OPCIONES_CALIDAD.indexOf(calidad).coerceAtLeast(0)]}" + (if (modoLiviano()) " · máx. 720p" else "")) to { elegirCalidad() },
            "⚡ Modo light: ${textoLiviano()}" to { elegirLiviano() },
            ("🖼️ Imagen: " + (if (ajuste == "contain") "formato imagen original" else "formato 16:9")) to { elegirAjuste() },
            ("🌈 HDR: " + (if (hdrPermitido()) "sí" else "no")) to { elegirHdr() },
            ("▶️ YouTube como: " + (if (youTubeComoAndroid()) "Android" else "Windows")) to { elegirModoYouTube() },
            "🎵 Música: $nombreRadio" to { elegirRadio() },
            "🔄 Actualizar lista de cámaras" to { actualizarListaRemota(avisar = true) },
            ("🌤️ Clima: " + textoClima()) to { elegirClima() },
            "📝 Registro de fallas" to { verFallas() }
        )
        dialogo()
            .setTitle("Sr. Plex En Vivo")
            // filas más juntas (menos espacio entre opciones) para que el menú quepa en una sola pantalla
            .setAdapter(object : android.widget.ArrayAdapter<String>(this, android.R.layout.select_dialog_item, opciones.map { it.first }) {
                override fun getView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    val v = super.getView(pos, convertView, parent) as TextView
                    v.minHeight = 0
                    v.minimumHeight = 0
                    v.setPadding(v.paddingLeft, dp(5f).toInt(), v.paddingRight, dp(5f).toInt())
                    v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    v.letterSpacing = -0.01f
                    // siempre en una sola línea (si un nombre es muy largo, termina en "…")
                    v.isSingleLine = true
                    v.ellipsize = android.text.TextUtils.TruncateAt.END
                    return v
                }
            }) { _, cual -> posMenu = cual; opciones[cual].second() }
            .setNeutralButton("⬆️ Buscar actualización (v${BuildConfig.VERSION_NAME})") { _, _ -> buscarActualizacion(manual = true) }
            .setNegativeButton("Cerrar", null)
            .setOnDismissListener { pantallaCompleta() }
            .show()
            .also { d ->
                fondoTransparente(d)
                // ancho justo para la opción más larga (sin dejar espacio de sobra a la derecha)
                ajustarAncho(d, opcionesSp = 15f, extra = 70f)
                // al volver de un submenú, el cursor queda en la opción de la que se venía
                val pos = posMenu.coerceIn(0, opciones.size - 1)
                d.listView?.let { l -> l.post { l.requestFocus(); l.setSelection(pos) } }
            }
    }

    /** Fondo del menú: el original del tema con algo de transparencia, sin oscurecer el video de atrás. */
    /** Ancho (px) del texto más largo de [textos] con letra de [sp]; cada línea se mide por separado. */
    private fun anchoTexto(textos: List<CharSequence>, sp: Float, negrita: Boolean = false): Float {
        val pintura = android.text.TextPaint().apply {
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
            if (negrita) typeface = Typeface.DEFAULT_BOLD
        }
        return textos.flatMap { it.toString().split('\n') }.maxOfOrNull { pintura.measureText(it) } ?: 0f
    }

    /** Deja el menú del ancho de su opción (o título) más larga, sin espacio de sobra; tope 60% de la pantalla. */
    private fun ajustarAncho(d: AlertDialog, opcionesSp: Float = 18f, extra: Float = 110f) {
        val lista = d.listView
        val textos = mutableListOf<CharSequence>()
        lista?.adapter?.let { a -> for (i in 0 until a.count) (a.getItem(i) as? CharSequence)?.let { textos += it } }
        val titulo = d.findViewById<TextView>(android.R.id.title)?.text ?: d.findViewById<TextView>(resources.getIdentifier("alertTitle", "id", "android"))?.text
        val mensaje = d.findViewById<TextView>(android.R.id.message)?.text
        var ancho = anchoTexto(textos, opcionesSp) + dp(extra)
        titulo?.let { ancho = maxOf(ancho, anchoTexto(listOf(it), 20f) + dp(60f)) }
        mensaje?.let { ancho = maxOf(ancho, anchoTexto(listOf(it), 16f) + dp(60f)) }
        val maximo = resources.displayMetrics.widthPixels * 0.6f
        d.window?.setLayout(ancho.coerceIn(dp(280f), maximo).toInt(), android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun fondoTransparente(d: AlertDialog) {
        // el fondo original del menú (el verde del tema), con algo de transparencia
        d.window?.decorView?.background?.mutate()?.alpha = 205
        d.window?.setDimAmount(0f)
        // del ancho justo de su texto más largo (como el recuadro de la cámara)
        ajustarAncho(d)
        // la opción marcada, bien visible sobre el verde: franja blanca translúcida con borde blanco
        // solo se marca donde está el cursor: si baja a los botones, la lista deja de verse marcada
        // y el botón elegido queda con el mismo borde blanco
        fun marca() = GradientDrawable().apply {
            setColor(Color.argb(90, 255, 255, 255))
            setStroke(dp(2f).toInt(), Color.WHITE)
            cornerRadius = dp(6f)
        }
        d.listView?.let { lista ->
            val sel = marca()
            lista.selector = sel
            lista.setDrawSelectorOnTop(false)
            val previo = lista.onFocusChangeListener
            lista.setOnFocusChangeListener { v, foco ->
                previo?.onFocusChange(v, foco)
                lista.selector = if (foco) sel else android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                lista.invalidate()
            }
        }
        for (b in intArrayOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            d.getButton(b)?.background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), marca())
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
        }
    }

    /** Lista de todas las cámaras: al elegir una se muestra al tiro y la rotación sigue desde ahí. */
    private val FLECHAS_POSICION = mapOf("arriba-izquierda" to "↖", "arriba-derecha" to "↗", "abajo-izquierda" to "↙", "abajo-derecha" to "↘")

    /** Cambia la esquina del recuadro de una cámara (guardada en la app; si coincide con la de la lista, se borra). */
    private fun cambiarPosicionRotulo(cam: Camara, paso: Int) {
        val orden = listOf("arriba-izquierda", "arriba-derecha", "abajo-derecha", "abajo-izquierda")
        val nueva = orden[(orden.indexOf(posicionRotulo(cam)) + paso + orden.size) % orden.size]
        val ed = prefs.edit()
        if (nueva == cam.rotulo) ed.remove("rotulo:" + cam.nombre) else ed.putString("rotulo:" + cam.nombre, nueva)
        ed.apply()
        if (camaras.getOrNull(activo.cam) === cam) actualizarRotulo()
    }

    /** Fila de la lista de cámaras en dos líneas: número y nombre; abajo región, esquina del recuadro y calidad. */
    private fun filaCamara(i: Int, c: Camara): CharSequence {
        val rojo = Color.rgb(255, 95, 95)
        val sb = android.text.SpannableStringBuilder()
        val num = "${i + 1}"
        sb.append(num)
        sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, num.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (marcadaRoja(c)) sb.setSpan(ForegroundColorSpan(rojo), 0, num.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("   ").append(c.nombre).append("\n")
        val ini2 = sb.length
        // segunda línea, más chica
        if (c.lugar().isNotBlank()) {
            sb.append(c.lugar())
            sb.setSpan(ForegroundColorSpan(Color.argb(170, 255, 255, 255)), ini2, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (marcadaRoja(c)) {
            val a = sb.length; sb.append("  ·  sin señal")
            fallidas[c.nombre]?.let { sb.append(" (").append(it).append(")") }
            sb.setSpan(ForegroundColorSpan(rojo), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val a = sb.length
        sb.append("   ").append(FLECHAS_POSICION[posicionRotulo(c)] ?: "↖")
        calidadMaxima(c).takeIf { it.isNotEmpty() }?.let { sb.append("  ").append(it) }
        sb.setSpan(ForegroundColorSpan(VERDE), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    private fun elegirCamara(lateral: Boolean = false) {
        if (camaras.isEmpty()) { mostrarAviso("No hay cámaras en la lista"); return }
        val nombres: Array<CharSequence> = camaras.mapIndexed { i, c -> filaCamara(i, c) }.toTypedArray()
        val caidas = camaras.count { marcadaRoja(it) }
        var marcadaCam = activo.cam.coerceAtLeast(0)
        var elegida = false
        val titulo = if (lateral) (if (mundo) "Cámaras disponibles Mundo" else "Cámaras disponibles Chile")
        else (if (mundo) "Cámaras del mundo" else "Cámaras Chile") + (if (caidas > 0) " · $caidas sin señal" else "")
        val constructor = dialogo()
            .setTitle(titulo)
            .setSingleChoiceItems(adaptadorCompacto(nombres), activo.cam.coerceAtLeast(0)) { d, cual ->
                // primer OK: la muestra detrás del menú; segundo OK sobre la misma: la deja y cierra
                if (cual != marcadaCam) {
                    marcadaCam = cual
                    fijarRotacion(false, avisar = false)
                    if (cual != activo.cam) mostrarCamara(cual) else actualizarRotulo()
                    return@setSingleChoiceItems
                }
                elegida = true
                d.dismiss()
                fijarRotacion(false, avisar = false)
                if (cual != activo.cam) mostrarCamara(cual) else actualizarRotulo()
                mostrarAviso("⏸ Cámara fija. Para volver a rotar: ⏯ o mantener OK")
            }
            .setOnDismissListener { pantallaCompleta(); if (!lateral && !elegida) volverAlMenu() }
        if (!lateral) constructor.setNegativeButton("Cerrar", null)
        val dlg = constructor.create()
        if (lateral) {
            // se cierra solo si pasan 5 s sin tocar nada (la cámara elegida con el primer OK se queda)
            val cerrar = Runnable { if (dlg.isShowing) dlg.dismiss() }
            handler.postDelayed(cerrar, 5_000L)
            dlg.setOnDismissListener { handler.removeCallbacks(cerrar); pantallaCompleta() }
            dlg.setOnKeyListener { d, codigo, ev ->
                handler.removeCallbacks(cerrar)
                handler.postDelayed(cerrar, 5_000L)
                when {
                    // Atrás: se cierra el panel y se abre el menú principal
                    codigo == KeyEvent.KEYCODE_BACK -> {
                        if (ev.action == KeyEvent.ACTION_UP) { d.dismiss(); abrirAjustes() }
                        true
                    }
                    // ⏯: rotar o dejar fija, y se cierra el panel
                    codigo in TECLAS_PLAY -> {
                        if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) { d.dismiss(); alternarRotacion() }
                        true
                    }
                    else -> false
                }
            }
        }
        dlg.setOnShowListener {
            val lista = dlg.listView ?: return@setOnShowListener
            lista.setOnKeyListener { _, codigo, ev ->
                if (ev.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val paso = when (codigo) { KeyEvent.KEYCODE_DPAD_RIGHT -> 1; KeyEvent.KEYCODE_DPAD_LEFT -> -1; else -> return@setOnKeyListener false }
                val i = lista.selectedItemPosition
                val cam = camaras.getOrNull(i) ?: return@setOnKeyListener false
                cambiarPosicionRotulo(cam, paso)
                nombres[i] = filaCamara(i, cam)
                (lista.adapter as? android.widget.BaseAdapter)?.notifyDataSetChanged()
                true
            }
        }
        dlg.show(); fondoTransparente(dlg)
        dlg.window?.let { w ->
            val ancho = resources.displayMetrics.widthPixels
            if (lateral) {
                // panel a la derecha, de alto completo: lo justo para que cada cámara quepa en una línea
                w.setGravity(Gravity.END or Gravity.TOP)
                // del ancho del nombre más largo (se ajusta solo si se agregan o quitan cámaras); tope 50%
                val linea1 = nombres.map { it.subSequence(0, it.indexOf('\n').let { k -> if (k < 0) it.length else k }) }
                val linea2 = nombres.map { val k = it.indexOf('\n'); if (k < 0) "" else it.subSequence(k + 1, it.length) }
                val justo = maxOf(anchoTexto(linea1, 14f, negrita = true), anchoTexto(linea2, 11f), anchoTexto(listOf(titulo), 20f)) + dp(64f)
                w.setLayout(justo.coerceIn(dp(260f), ancho * 0.5f).toInt(), WindowManager.LayoutParams.MATCH_PARENT)
            } else {
                val justo = maxOf(anchoTexto(nombres.toList(), 14f, negrita = true), anchoTexto(listOf(titulo), 20f)) + dp(64f)
                w.setLayout(justo.coerceIn(dp(280f), ancho * 0.6f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    /** Filas bien juntas: nombre arriba y región, esquina y calidad abajo. */
    private fun adaptadorCompacto(filas: Array<CharSequence>) =
        object : android.widget.BaseAdapter() {
            override fun getCount() = filas.size
            override fun getItem(pos: Int) = filas[pos]
            override fun getItemId(pos: Int) = pos.toLong()
            override fun getView(pos: Int, convertView: View?, parent: android.view.ViewGroup): View {
                // fila propia, de ancho completo: arriba número y nombre, abajo región, esquina y calidad
                val caja = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(14f).toInt(), dp(5f).toInt(), dp(14f).toInt(), dp(5f).toInt())
                    addView(TextView(this@MainActivity).apply {
                        setTextColor(Color.WHITE); textSize = 14f; isSingleLine = true
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                    addView(TextView(this@MainActivity).apply {
                        setTextColor(Color.WHITE); textSize = 11f; isSingleLine = true
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    })
                }
                val texto = filas[pos]
                val corte = texto.indexOf('\n').let { if (it < 0) texto.length else it }
                (caja.getChildAt(0) as TextView).text = texto.subSequence(0, corte)
                (caja.getChildAt(1) as TextView).apply {
                    text = if (corte < texto.length) texto.subSequence(corte + 1, texto.length) else ""
                    visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
                }
                // la cámara que se está viendo, con un fondo suave
                caja.setBackgroundColor(if (pos == activo.cam) Color.argb(45, 255, 255, 255) else Color.TRANSPARENT)
                return caja
            }
        }

    /** Después de elegir algo en un submenú (o salir con Atrás), se vuelve al menú principal. */
    private fun volverAlMenu() {
        handler.postDelayed({ if (!isFinishing) abrirAjustes(volviendo = true) }, 150)
    }

    /** Cámara cuya vista se está anotando en "Calidad por cámara" (una vista = desde que aparece hasta que cambia). */
    private var vistaCalidad: String? = null
    private var vistaMenor = false

    /** Registro de calidad: por cámara, lo que transmite (📡), lo que se vio (👀) y cuántas veces se vio menor. */
    private fun anotarCalidad(cam: Camara, transmite: String, ve: String, menor: Boolean, tope: String) {
        runCatching {
            val j = org.json.JSONObject(prefs.getString("calidad_cam", "{}") ?: "{}")
            val e = j.optJSONObject(cam.nombre) ?: org.json.JSONObject()
            if (vistaCalidad != cam.nombre) {
                // se cierra la vista anterior: cuenta como "menor" solo si al final se seguía viendo menor
                // (los primeros segundos, mientras YouTube sube la calidad, no cuentan)
                vistaCalidad?.let { ant -> if (vistaMenor) j.optJSONObject(ant)?.let { it.put("m", it.optInt("m") + 1) } }
                vistaCalidad = cam.nombre
                e.put("n", e.optInt("n") + 1)
            }
            vistaMenor = menor
            e.put("tx", transmite); e.put("ve", ve); e.put("tope", tope)
            j.put(cam.nombre, e)
            prefs.edit().putString("calidad_cam", j.toString()).apply()
        }
    }

    private fun textoCalidad(): List<String> = runCatching {
        val j = org.json.JSONObject(prefs.getString("calidad_cam", "{}") ?: "{}")
        j.keys().asSequence().map { k -> k to j.getJSONObject(k) }.toList()
            .sortedWith(compareByDescending<Pair<String, org.json.JSONObject>> { it.second.optInt("m") }
                .thenBy { p -> camaras.indexOfFirst { it.nombre == p.first }.let { if (it < 0) 9999 else it } })
            .map { (k, e) ->
                val i = camaras.indexOfFirst { it.nombre == k }
                val num = if (i >= 0) "Nº ${i + 1} " else ""
                val n = e.optInt("n"); val m = e.optInt("m")
                val veces = if (n == 1) "1 vez" else "$n veces"
                val tope = e.optString("tope")
                val estado = if (m > 0) "⚠️ menor de lo posible $m de $veces"
                    else if (tope.isNotEmpty()) "limitada por el tope de calidad o la tele ($tope) · $veces"
                    else "igual que la emisión · $veces"
                "$num$k\n      📡 ${e.optString("tx")} → 👀 ${e.optString("ve")} · $estado"
            }
    }.getOrDefault(emptyList())

    /**
     * Cámaras que necesitaron la página de YouTube (plan B, el dueño no deja verlas incrustadas): hasta
     * cuándo partir directo en ella. Queda guardado en el equipo (sobrevive a reinicios y actualizaciones).
     */
    private val planBHasta: MutableMap<String, Long> by lazy {
        val m = mutableMapOf<String, Long>()
        runCatching {
            val j = org.json.JSONObject(prefs.getString("plan_b2", "{}") ?: "{}")
            val ahora = System.currentTimeMillis()
            j.keys().forEach { k -> j.optLong(k).takeIf { it > ahora }?.let { m[k] = it } }
        }
        m
    }
    private fun usaPlanB(c: Camara) = (planBHasta[c.nombre] ?: 0L) > System.currentTimeMillis()
    private fun recordarPlanB(c: Camara) {
        planBHasta[c.nombre] = System.currentTimeMillis() + 24 * 3600_000L
        runCatching { prefs.edit().putString("plan_b2", org.json.JSONObject(planBHasta as Map<*, *>).toString()).apply() }
    }

    /** Opción del menú principal que se abrió por última vez: al volver de un submenú, el cursor queda ahí. */
    private var posMenu = 0
    private var posFallas = 0

    private fun elegirIntervalo() {
        val etiquetas = OPCIONES_SEGUNDOS.map { "Cada " + textoIntervalo(it) }.toTypedArray()
        dialogo()
            .setTitle("Cambiar de cámara…")
            .setSingleChoiceItems(etiquetas, OPCIONES_SEGUNDOS.indexOf(segundosRotacion)) { d, cual ->
                segundosRotacion = OPCIONES_SEGUNDOS[cual]
                d.dismiss()
                programarRotacion()
                mostrarAviso(etiquetas[cual])
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    /** La esquina elegida en la app para esta cámara manda; si no, la de la lista (arriba a la izquierda por defecto). */
    private fun posicionRotulo(cam: Camara): String =
        prefs.getString("rotulo:" + cam.nombre, null)?.takeIf { it in POSICIONES_ROTULO } ?: cam.rotulo

    private fun elegirCalidad() {
        dialogo()
            .setTitle("Calidad del video")
            .setSingleChoiceItems(NOMBRES_CALIDAD, OPCIONES_CALIDAD.indexOf(calidad).coerceAtLeast(0)) { d, cual ->
                calidad = OPCIONES_CALIDAD[cual]
                d.dismiss()
                mostrarAviso("Calidad: " + NOMBRES_CALIDAD[cual])
                if (camaras.isNotEmpty() && activo.cam >= 0) mostrarCamara(activo.cam) // recarga con la nueva calidad
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    /** Versión de Chrome del navegador interno de esta Shield (p. ej. "159.0.8154.58"). */
    private fun versionChrome(): String =
        Regex("Chrome/([\\d.]+)").find(WebSettings.getDefaultUserAgent(this))?.groupValues?.get(1) ?: "124.0.0.0"

    /** Identificación de computador con Windows, con la versión real de Chrome de esta Shield. */
    private fun uaEscritorio() = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/${versionChrome().substringBefore('.')}.0.0.0 Safari/537.36"

    // Android por defecto: entrega la misma calidad (hasta 4K) y no tiene el corte cada ~30 s del modo computador
    private fun youTubeComoAndroid() = prefs.getString("yt_como2", "android") == "android"

    /** Cómo se presenta el reproductor ante YouTube en esta Shield. */
    /** HDR en las cámaras de YouTube: cada Shield lo guarda (sí en teles con HDR, no en las que lo ven lavado). */
    private fun hdrPermitido() = prefs.getBoolean("hdr", true)

    private fun elegirLiviano() {
        val nombres = arrayOf("🤖 Automático (según cómo ande el equipo)", "⚡ Siempre", "🚀 Nunca")
        val valores = arrayOf("auto", "si", "no")
        dialogo()
            .setTitle("Modo light (máx. 720p, precarga corta)")
            .setSingleChoiceItems(nombres, valores.indexOf(preferenciaLiviano).coerceAtLeast(0)) { d, cual ->
                preferenciaLiviano = valores[cual]
                d.dismiss()
                mostrarAviso("Modo light: " + textoLiviano())
                if (camaras.isNotEmpty() && activo.cam >= 0) mostrarCamara(activo.cam)
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it); ajustarAncho(it) }
    }

    // ---------------------------------------------------------------- clima (a la derecha del logo y el reloj)
    //
    // Clima de la ciudad donde está el equipo: la ubicación sale de la conexión a internet (ipwho.is,
    // y si falla get.geojs.io) o de la ciudad escrita a mano; el pronóstico, de Open-Meteo. Ninguno pide clave.

    private lateinit var columnaClima: LinearLayout
    private lateinit var txtCiudadClima: TextView
    private lateinit var txtHoyIcono: TextView
    private lateinit var txtHoyTemp: TextView
    private lateinit var txtHoyExtra: TextView
    private lateinit var txtMananaIcono: TextView
    private lateinit var txtMananaTemp: TextView
    private lateinit var txtMananaExtra: TextView

    private fun climaActivo() = prefs.getBoolean("clima", true)
    private fun ciudadManual() = prefs.getString("clima_ciudad", "")?.trim().orEmpty()
    private fun textoClima() = when {
        !climaActivo() -> "no"
        ciudadManual().isNotEmpty() -> ciudadManual() + " · " + nombreFuente(fuenteClima()).second
        else -> "sí (ubicación automática) · " + nombreFuente(fuenteClima()).second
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
        val tempAhora = actual.getDouble("temperature_2m").roundToInt()
        val maxHoy = diario.getJSONArray("temperature_2m_max").getDouble(0).roundToInt()
        val tiempos = horas.getJSONArray("time"); val temps = horas.getJSONArray("temperature_2m")
        var falta = false
        for (i in 0 until tiempos.length()) {
            val t = tiempos.getString(i)
            if (t.take(10) == ahora.take(10) && t > ahora && temps.optDouble(i).roundToInt() >= maxHoy) { falta = true; break }
        }
        // probabilidad de lluvia si el modelo la da; si no, los milímetros
        val prob = diario.optJSONArray("precipitation_probability_max")?.let { if (it.isNull(1)) -1 else it.optInt(1, -1) } ?: -1
        val mm = diario.optJSONArray("precipitation_sum")?.optDouble(1, 0.0) ?: 0.0
        return Pronostico(tempAhora, iconoClima(actual.getInt("weather_code"), actual.optInt("is_day", 1) == 1), maxHoy, falta && maxHoy > tempAhora,
            iconoClima(diario.getJSONArray("weather_code").getInt(1)),
            diario.getJSONArray("temperature_2m_min").getDouble(1).roundToInt(), diario.getJSONArray("temperature_2m_max").getDouble(1).roundToInt(),
            if (prob >= 0) "💧$prob%" else "💧${mm.roundToInt()} mm", if (prob >= 0) prob > 30 else mm >= 1.0)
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
            val temp = datos.getJSONObject("instant").getJSONObject("details").optDouble("air_temperature").roundToInt()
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
            "💧${mmM.roundToInt()} mm", mmM >= 1.0)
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
        txtCiudadClima = texto(9.5f, gris)
        txtHoyIcono = texto(15f); txtHoyTemp = texto(12f, negrita = true); txtHoyExtra = texto(9f, gris)
        txtMananaIcono = texto(15f); txtMananaTemp = texto(10.5f); txtMananaExtra = texto(9f, Color.rgb(150, 200, 255))
        fun dia(titulo: String, icono: TextView, temp: TextView, extra: TextView) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(texto(9f, gris).apply { text = titulo })
            addView(icono, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(1f).toInt() })
            addView(temp)
            addView(extra)
        }
        val dias = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(dia("Hoy", txtHoyIcono, txtHoyTemp, txtHoyExtra), LinearLayout.LayoutParams(dp(40f).toInt(), -2))
            addView(dia("Mañana", txtMananaIcono, txtMananaTemp, txtMananaExtra), LinearLayout.LayoutParams(dp(46f).toInt(), -2))
        }
        columnaClima = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // línea fina a la izquierda que lo separa del logo
            setPadding(dp(8f).toInt(), 0, 0, 0)
            background = object : android.graphics.drawable.Drawable() {
                val pintura = android.graphics.Paint().apply { color = Color.argb(70, 255, 255, 255) }
                override fun draw(c: android.graphics.Canvas) { c.drawRect(0f, bounds.height() * 0.1f, dp(1f), bounds.height() * 0.9f, pintura) }
                override fun setAlpha(a: Int) {}
                override fun setColorFilter(f: android.graphics.ColorFilter?) {}
                @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
            }
            addView(txtCiudadClima)
            addView(dias)
            visibility = View.GONE // aparece cuando llega el pronóstico
        }
        return columnaClima
    }

    private val actualizarClima: Runnable = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            if (!climaActivo()) { if (::columnaClima.isInitialized) columnaClima.visibility = View.GONE; return }
            Thread { runCatching { buscarClima() }.onFailure { anotarClima("sin datos: ${it.javaClass.simpleName}") } }.start()
            handler.postDelayed(this, 60 * 60_000L) // cada 1 hora
        }
    }
    private fun anotarClima(texto: String) { prefs.edit().putString("clima_estado", texto).apply() }

    private fun leerJson(url: String): org.json.JSONObject {
        val con = URL(url).openConnection() as HttpURLConnection
        con.connectTimeout = 8000; con.readTimeout = 8000
        con.setRequestProperty("User-Agent", "SrPlexEnVivo/${BuildConfig.VERSION_SRPLEX} github.com/cverrijzer-prog/chile-en-vivo")   // MET Norway pide identificarse
        try { return org.json.JSONObject(con.inputStream.bufferedReader().readText()) } finally { con.disconnect() }
    }

    /** Latitud, longitud y nombre de la ciudad (se guarda un día, para no preguntar a cada rato). */
    private fun ubicacion(): Triple<Double, Double, String>? {
        val manual = ciudadManual()
        val clave = if (manual.isNotEmpty()) "m:$manual" else "auto"
        val guardada = prefs.getString("clima_ubic", "") ?: ""
        val partes = guardada.split("|")
        if (partes.size == 5 && partes[0] == clave && System.currentTimeMillis() - (partes[1].toLongOrNull() ?: 0) < 24 * 3600_000L)
            return Triple(partes[2].toDouble(), partes[3].toDouble(), partes[4])
        val r: Triple<Double, Double, String>? = if (manual.isNotEmpty()) {
            val q = java.net.URLEncoder.encode(manual, "UTF-8")
            val res = leerJson("https://geocoding-api.open-meteo.com/v1/search?name=$q&count=1&language=es").optJSONArray("results")
            res?.optJSONObject(0)?.let { Triple(it.getDouble("latitude"), it.getDouble("longitude"), it.optString("name", manual)) }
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
        val (lat, lon, ciudad) = ubicacion() ?: run { anotarClima("no se encontró la ubicación"); return }
        val fuente = fuenteClima()
        val p = runCatching { pronostico(fuente, lat, lon) }.getOrElse {
            if (fuente != "auto") pronostico("auto", lat, lon) else throw it   // si el elegido falla, el automático
        }
        anotarClima("$ciudad · ${nombreFuente(fuente).second} · ahora ${p.tempAhora}° · mañana ${p.minManana}°/${p.maxManana}° · ${p.lluvia}")
        runOnUiThread {
            if (!::columnaClima.isInitialized || !climaActivo()) return@runOnUiThread
            txtCiudadClima.text = "📍 " + ciudad.ifBlank { "Mi ciudad" }
            txtHoyIcono.text = p.iconoAhora
            txtHoyTemp.text = "${p.tempAhora}°"
            txtHoyExtra.text = if (p.faltaMax) "máx ${p.maxHoy}°" else ""
            txtHoyExtra.visibility = if (p.faltaMax) View.VISIBLE else View.GONE
            txtMananaIcono.text = p.iconoManana
            txtMananaTemp.text = "${p.minManana}° / ${p.maxManana}°"
            txtMananaExtra.text = p.lluvia
            txtMananaExtra.visibility = if (p.lluviaVisible) View.VISIBLE else View.GONE
            columnaClima.visibility = View.VISIBLE
        }
    }

    private fun elegirClima() {
        val actual = when { !climaActivo() -> 2; ciudadManual().isNotEmpty() -> 1; else -> 0 }
        val base = arrayOf("🌤️ Sí, ubicación automática", "✍️ Escribir la ciudad a mano", "🚫 No mostrar el clima")
        val nombres = base.mapIndexed { i, n -> if (i == actual) "$n  ✓" else n }.toTypedArray() +
            arrayOf("📡 Fuente del pronóstico: ${nombreFuente(fuenteClima()).second}", "🔍 Comparar fuentes")
        var sigue = false
        dialogo()
            .setTitle("Clima en el recuadro")
            .setItems(nombres) { d, cual ->
                when (cual) {
                    0 -> prefs.edit().putBoolean("clima", true).putString("clima_ciudad", "").apply()
                    1 -> sigue = true
                    2 -> prefs.edit().putBoolean("clima", false).apply()
                    else -> sigue = true
                }
                d.dismiss()
                when (cual) {
                    1 -> escribirCiudad()
                    3 -> elegirFuenteClima()
                    4 -> compararFuentes()
                    else -> {
                        if (cual == 2) columnaClima.visibility = View.GONE
                        handler.post(actualizarClima)
                    }
                }
            }
            .setOnDismissListener { if (!sigue) { pantallaCompleta(); volverAlMenu() } }
            .show().also { fondoTransparente(it) }
    }

    private fun elegirFuenteClima() {
        val nombres = FUENTES_CLIMA.map { nombreFuente(it).first }.toTypedArray()
        dialogo()
            .setTitle("¿Quién da el pronóstico?")
            .setSingleChoiceItems(nombres, FUENTES_CLIMA.indexOf(fuenteClima())) { d, cual ->
                prefs.edit().putString("clima_fuente", FUENTES_CLIMA[cual]).apply()
                d.dismiss()
                mostrarAviso("Pronóstico: " + nombreFuente(FUENTES_CLIMA[cual]).second)
                handler.post(actualizarClima)
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    /** Lo que dice cada proveedor para la misma ciudad, lado a lado: para ver cuál le achunta más. */
    private fun compararFuentes() {
        val dlg = dialogo()
            .setTitle("Comparar fuentes del pronóstico")
            .setMessage("Consultando las 5 fuentes…")
            .setPositiveButton("Cerrar", null)
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
        Thread {
            val texto = runCatching {
                val (lat, lon, ciudad) = ubicacion() ?: return@runCatching "No se encontró la ubicación."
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

    private fun escribirCiudad() {
        val campo = android.widget.EditText(this).apply {
            setText(ciudadManual()); hint = "ej. Puente Alto"; isSingleLine = true
        }
        val caja = FrameLayout(this).apply { setPadding(dp(24f).toInt(), dp(8f).toInt(), dp(24f).toInt(), 0); addView(campo) }
        dialogo()
            .setTitle("¿De qué ciudad mostrar el clima?")
            .setView(caja)
            .setPositiveButton("Guardar") { _, _ ->
                prefs.edit().putBoolean("clima", true).putString("clima_ciudad", campo.text.toString().trim()).apply()
                handler.post(actualizarClima)
            }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    private fun elegirHdr() {
        val nombres = arrayOf("🌈 Sí", "🚫 No")
        dialogo()
            .setTitle("HDR en cámaras de YouTube")
            .setSingleChoiceItems(nombres, if (hdrPermitido()) 0 else 1) { d, cual ->
                prefs.edit().putBoolean("hdr", cual == 0).apply()
                d.dismiss()
                mostrarAviso(if (cual == 0) "HDR activado" else "HDR desactivado")
                if (camaras.isNotEmpty() && activo.cam >= 0) mostrarCamara(activo.cam)
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    private fun elegirModoYouTube() {
        val nombres = arrayOf(
            "💻 Windows",
            "🤖 Android (recomendado)"
        )
        val valores = arrayOf("computador", "android")
        dialogo()
            .setTitle("YouTube como")
            .setSingleChoiceItems(nombres, if (youTubeComoAndroid()) 1 else 0) { d, cual ->
                prefs.edit().putString("yt_como2", valores[cual]).apply()
                d.dismiss()
                mostrarAviso("YouTube como " + (if (cual == 1) "Android" else "Windows"))
                if (camaras.isNotEmpty() && activo.cam >= 0) mostrarCamara(activo.cam)
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    private fun elegirAjuste() {
        val nombres = arrayOf("📺 Formato 16:9", "🖼️ Formato imagen original")
        val valores = arrayOf("cover", "contain")
        dialogo()
            .setTitle("Imagen")
            .setSingleChoiceItems(nombres, valores.indexOf(ajuste).coerceAtLeast(0)) { d, cual ->
                ajuste = valores[cual]
                d.dismiss()
                mostrarAviso("Imagen: " + nombres[cual].substringAfter(" "))
                if (camaras.isNotEmpty() && activo.cam >= 0) mostrarCamara(activo.cam)
            }
            .setOnDismissListener { pantallaCompleta(); volverAlMenu() }
            .show().also { fondoTransparente(it) }
    }

    /** Nombre de la radio elegida: de nuestra lista o, si vino del directorio, el que se guardó al elegirla. */
    private fun nombreRadio(siNo: String): String =
        radios.firstOrNull { it.url == urlRadio }?.nombre
            ?: prefs.getString("radio_nombre", null)?.takeIf { urlRadio.isNotEmpty() } ?: siNo

    /** Música por categoría (igual que Sr. Plex Music): primero la categoría y después la radio. */
    private fun elegirRadio() {
        RadioDirectorio.elegir(
            this, { dialogo() }, { b -> b.show().also { fondoTransparente(it) } },
            titulo = "Música · ahora: " + (if (urlRadio.isEmpty()) "apagada" else nombreRadio("radio")),
            arriba = listOf("🔇 Apagada" to ""),
            srPlex = radios.map { it.nombre to it.url },
            urlActual = urlRadio,
            aviso = { mostrarAviso(it, 4000) },
            probar = true,
            alElegir = { nombre, url ->
                if (url.isEmpty()) {
                    urlRadio = ""
                    detenerRadio()
                    silenciarCamaras(false)
                    mostrarAviso("Música apagada")
                } else if (url != urlRadio) {
                    prefs.edit().putString("radio_nombre", nombre).apply()
                    urlRadio = url
                    iniciarRadio()
                    mostrarAviso("Música: $nombre")
                }
            },
            alCerrar = { pantallaCompleta(); volverAlMenu() }
        )
    }

    // ---------------------------------------------------------------- actualización de la app

    private var descargando = false

    private fun buscarActualizacion(manual: Boolean) {
        if (descargando) return
        if (manual) mostrarAviso("Buscando actualización…")
        thread {
            val nueva = runCatching { Actualizador.buscar() }.getOrNull()
            handler.post {
                when {
                    nueva == null -> if (manual) mostrarAviso("No se pudo revisar si hay actualización")
                    nueva.numero <= Actualizador.versionActual ->
                        if (manual) mostrarAviso("Ya tienes la última versión (v${BuildConfig.VERSION_NAME})")
                    manual -> confirmarActualizacion(nueva)
                    else -> mostrarAviso("Hay una versión nueva (v${Actualizador.visible(nueva)}). OK → Buscar actualización")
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
            .setOnDismissListener { pantallaCompleta() }
            .show().also { fondoTransparente(it) }
    }

    private fun descargarEInstalar(v: Actualizador.Version) {
        if (!Actualizador.puedeInstalar(this)) {
            dialogo()
                .setTitle("Falta un permiso")
                .setMessage("Android tiene que permitir que Sr. Plex En Vivo instale actualizaciones. En la pantalla que se abrirá, activa el permiso, vuelve con Atrás y elige otra vez «Buscar actualización». Esto se hace una sola vez.")
                .setPositiveButton("Abrir ajustes") { _, _ -> Actualizador.pedirPermiso(this) }
                .setNegativeButton("Cancelar", null)
                .setOnDismissListener { pantallaCompleta() }
                .show().also { fondoTransparente(it) }
            return
        }
        descargando = true
        mostrarEstado("Descargando actualización… 0%")
        thread {
            val archivo = runCatching {
                Actualizador.descargar(this, v.urlApk) { p ->
                    handler.post { mostrarEstado("Descargando actualización… $p%") }
                }
            }
            handler.post {
                descargando = false
                archivo.onSuccess {
                    mostrarAviso("Descarga lista. Confirma la instalación.")
                    runCatching { Actualizador.instalar(this, it) }
                        .onFailure { mostrarAviso("No se pudo abrir el instalador") }
                }.onFailure {
                    mostrarAviso("No se pudo descargar la actualización")
                }
            }
        }
    }

    // ---------------------------------------------------------------- radio

    private fun iniciarRadio() {
        val url = urlRadio
        if (url.isEmpty()) return
        RadioApp.cambiar(this, url, nombreRadio("la radio"))
        silenciarCamaras(true)
    }

    private fun detenerRadio() {
        RadioApp.cambiar(this, "", "")
    }

    /** Silencia la cámara visible (la de reserva siempre está en silencio). */
    private fun silenciarCamaras(silencio: Boolean) {
        activo.silenciar(silencio)
    }

    // ---------------------------------------------------------------- reproducción

    /**
     * Cámaras sin señal: nombre → cuándo falló. Se marcan en rojo en la lista y la rotación las salta
     * durante un rato (REINTENTO_SIN_SENAL); después se vuelven a probar por si regresaron.
     * También se cargan del informe diario de GitHub (lista/estado.json).
     */
    private val sinSenal = HashMap<String, Long>()
    /** Una cámara en rojo se vuelve a probar en cada vuelta (lo que dura recorrer toda la lista). */
    private val reintentoSinSenal: Long
        get() = maxOf(2 * 60_000L, camaras.size * segundosRotacion * 1000L)

    /** Cámaras que fallaron y todavía no vuelven a cargar bien (para la lista), con el motivo. */
    private val fallidas = HashMap<String, String>()

    /** Borra las marcas de «sin señal» y los avisos «offline»: cada cámara se vuelve a probar cuando le toque.
     *  Las que no tienen ningún enlace siguen en rojo (no hay nada que probar). */
    private fun reiniciarMarcas() {
        sinSenal.clear(); fallidas.clear(); avisadaOffline.clear()
    }

    /** En rojo en la lista: falló y todavía no vuelve a cargar bien (aunque ya toque reintentarla). */
    private fun marcadaRoja(c: Camara?) = c != null && (c.sinEnlace || estaSinSenal(c) || fallidas.containsKey(c.nombre))

    private fun estaSinSenal(c: Camara?): Boolean {
        if (c?.sinEnlace == true) return true
        val t = c?.let { sinSenal[it.nombre] } ?: return false
        return System.currentTimeMillis() - t < reintentoSinSenal
    }

    /** La siguiente cámara que no esté marcada sin señal (si todas lo están, simplemente la siguiente). */
    private fun siguiente(i: Int): Int {
        val n = camaras.size
        for (paso in 1..n) {
            val j = (i + paso) % n
            if (!estaSinSenal(camaras[j])) return j
        }
        return (i + 1) % n
    }

    /** La anterior que no esté marcada sin señal (si todas lo están, simplemente la anterior). */
    private fun anterior(i: Int): Int {
        val n = camaras.size
        for (paso in 1..n) {
            val j = ((i - paso) % n + n) % n
            if (!estaSinSenal(camaras[j])) return j
        }
        return ((i - 1) % n + n) % n
    }

    /** Dirección en que se está moviendo con el control (1 adelante, -1 atrás, 0 nada). */
    private var navegando = 0

    /**
     * Moverse con el control: la cámara elegida se carga por detrás y la actual se sigue viendo hasta que
     * la nueva esté lista. Si la elegida no responde, se avisa «offline» y se prueba la siguiente en la misma
     * dirección (sin quedarse pegado en la caída).
     */
    private fun moverCon(dir: Int) {
        if (camaras.size < 2) return
        val base = if (navegando != 0 && reserva.cam >= 0 && cambioPendiente) reserva.cam else activo.cam.coerceAtLeast(0)
        val destino = if (dir > 0) siguiente(base) else anterior(base)
        if (destino == activo.cam) return
        if (reserva.listo && reserva.cam == destino) { navegando = 0; intercambiar(); return }
        navegando = dir
        if (!cambioPendiente) momentoPendiente = System.currentTimeMillis()
        cambioPendiente = true
        reserva.silenciado = true
        reserva.cargar(destino)
        mostrarAviso("Cargando cámara Nº ${destino + 1}…", 1000)
    }

    private fun siguienteCamara() = moverCon(1)

    private fun camaraAnterior() = moverCon(-1)

    /** Muestra una cámara directamente (al abrir la app o al moverse con el control). */
    /** Canal (autor) de cada video de YouTube, según oEmbed; se guarda para no preguntarlo de nuevo. */
    private val autores = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun autorDe(id: String): String? {
        autores[id]?.let { return it }
        return runCatching {
            val con = URL("https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v=$id").openConnection() as HttpURLConnection
            con.connectTimeout = 6000; con.readTimeout = 6000
            val t = try { con.inputStream.bufferedReader().use { it.readText() } } finally { con.disconnect() }
            org.json.JSONObject(t).optString("author_name").trim().takeIf { it.isNotEmpty() }
        }.getOrNull()?.also { autores[id] = it }
    }

    /** Último reinicio de los reproductores (los dos comparten el motor: llega un aviso por cada uno). */
    private var ultimoMotorCaido = 0L

    /**
     * Se cayó el motor de video (el que reproduce YouTube y las páginas). Antes se reiniciaba toda la app
     * (se cortaba la música y a veces Android la cerraba); ahora se rehacen solo los dos reproductores,
     * la música sigue y se pasa a la cámara siguiente.
     */
    private fun motorCaido(porMemoria: Boolean) {
        val ahora = System.currentTimeMillis()
        if (ahora - ultimoMotorCaido < 3000) return
        ultimoMotorCaido = ahora
        val cam = activo.cam
        val nombre = camaras.getOrNull(cam)?.nombre ?: "?"
        val precarga = camaras.getOrNull(reserva.cam)?.nombre
        registrarFalla("Se cayó el motor de video" + (if (porMemoria) " (falta de memoria)" else "") +
            " · viendo «$nombre»" + (precarga?.let { " · precargando «$it»" } ?: ""))
        for (viejo in listOf(activo, reserva)) {
            runCatching { viejo.detenerTodo() }
            raiz.removeView(viejo.vista)
        }
        reserva = Slot()
        activo = Slot()
        reserva.vista.alpha = 0f
        raiz.addView(reserva.vista, 0, FrameLayout.LayoutParams(-1, -1))
        raiz.addView(activo.vista, 1, FrameLayout.LayoutParams(-1, -1))
        cambioPendiente = false
        if (camaras.isEmpty()) return
        val sig = if (rotacionActiva && cam >= 0) siguiente(cam) else cam.coerceAtLeast(0)
        mostrarCamara(sig)
        avisoRotulo("El video se reinició" + (if (porMemoria) " (falta de memoria)" else "") + " en «$nombre»")
    }

    /** Guarda las últimas fallas (fecha, qué pasó y con qué cámara) para verlas en el menú. */
    private fun registrarFalla(texto: String) {
        val fecha = java.text.SimpleDateFormat("dd-MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
        val lista = (prefs.getString("fallas", "") ?: "").split("\n").filter { it.isNotBlank() }
        prefs.edit().putString("fallas", (listOf("$fecha · $texto") + lista).take(15).joinToString("\n")).commit()
    }

    /** Reinicios del reproductor en modo Windows (para pasar solo a Android si se repiten). */
    private var reiniciosWindows: List<Long> = emptyList()

    /** Momento en que se abrió la app (para el estado de la Shield). */
    private val inicioApp = System.currentTimeMillis()

    private fun mb(b: Long) = "${b / (1024 * 1024)} MB"

    private fun duracion(ms: Long): String {
        val m = ms / 60_000; return if (m < 60) "$m min" else "${m / 60} h ${m % 60} min"
    }

    /** Memoria de la Shield y de la app, tiempo abierta, última limpieza y el historial de memoria libre. */
    // ---------------------------------------------------------------- internet, vista nerd y lista mini

    /** Ancho fijo del recuadro: lo que ocupa «📡 FHD · 👀 FHD · 📶 15,5 Mbps» más un pequeño margen. */
    private val ANCHO_ROTULO get() = spPx(190f).toFloat()

    private fun spPx(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics).toInt()

    /** Megabits por segundo que está recibiendo la app (promedio de ~10 s); -1 = todavía no se sabe. */
    private var mbps = -1.0
    private val muestrasRed = ArrayDeque<Pair<Long, Long>>()

    private fun textoMbps(v: Double) = if (v < 10) String.format(java.util.Locale("es", "CL"), "%.1f Mbps", v) else "${v.roundToInt()} Mbps"

    /** Verde si llega lo que necesita la calidad que se ve, ámbar si llega la mitad, rojo si menos. */
    private fun colorRed(v: Double, calidad: String, fps: Int): Int {
        val base = when (calidad) { "4K" -> 8.0; "2K" -> 5.0; "FHD" -> 2.5; "HD" -> 1.5; else -> 0.7 }
        val necesita = if (fps > 40) base * 1.5 else base
        return when { v >= necesita -> VERDE; v >= necesita / 2 -> Color.rgb(240, 175, 50); else -> Color.rgb(255, 95, 95) }
    }

    /** Cada 2 s se mide lo que llegó por internet a la app (video, precarga y radio). */
    private val medidorRed = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 2000)
            val rx = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid())
            if (rx < 0) return
            val ahora = System.currentTimeMillis()
            muestrasRed.addLast(ahora to rx)
            while (muestrasRed.size > 6) muestrasRed.removeFirst()
            if (muestrasRed.size < 2) return
            val (t0, b0) = muestrasRed.first()
            if (ahora <= t0) return
            val nuevo = (rx - b0) * 8.0 / ((ahora - t0) / 1000.0) / 1_000_000.0
            val antes = if (mbps >= 0) textoMbps(mbps) else ""
            mbps = nuevo
            if (textoMbps(nuevo) != antes && activo.resolucion.isNotEmpty()) actualizarRotulo()
        }
    }

    private lateinit var txtNerd: TextView
    private lateinit var listaMini: LinearLayout
    private val filasMini = mutableListOf<Triple<TextView, TextView, TextView>>()
    private val filasMiniVista = mutableListOf<View>()
    private var selMini = 0

    private fun panelOscuro() = GradientDrawable().apply {
        setColor(Color.argb(150, 10, 14, 20)); cornerRadius = dp(8f)
    }

    private fun crearPanelesLado() {
        txtNerd = TextView(this).apply {
            setTextColor(Color.rgb(230, 230, 230))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.1f)
            background = panelOscuro()
            val p = dp(12f).toInt(); setPadding(p, dp(9f).toInt(), p, dp(9f).toInt())
            visibility = View.GONE
        }
        // al centro a la derecha (la lista mini va al centro a la izquierda)
        raiz.addView(txtNerd, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END).apply {
            rightMargin = dp(20f).toInt()
        })
        listaMini = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        // tres recuadros como el banner de la cámara: número verde, nombre y región; la elegida al medio
        repeat(3) { k ->
            val medio = k == 1
            val fila = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.argb(if (medio) 185 else 130, 10, 14, 20)); cornerRadius = dp(8f)
                    if (medio) setStroke(dp(2f).toInt(), Color.rgb(55, 138, 221))
                }
                val p = dp(if (medio) 10f else 8f).toInt(); setPadding(p, dp(6f).toInt(), p, dp(6f).toInt())
                alpha = if (medio) 1f else 0.6f
            }
            val num = TextView(this).apply {
                setTextColor(VERDE); typeface = Typeface.DEFAULT_BOLD
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (medio) 26f else 20f)
                setPadding(0, 0, dp(10f).toInt(), 0)
            }
            val textos = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val nombre = TextView(this).apply {
                setTextColor(Color.WHITE); isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (medio) 15f else 13f)
                if (medio) typeface = Typeface.DEFAULT_BOLD
            }
            val region = TextView(this).apply {
                setTextColor(Color.argb(200, 255, 255, 255)); isSingleLine = true
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            textos.addView(nombre, LinearLayout.LayoutParams(-1, -2)); textos.addView(region, LinearLayout.LayoutParams(-1, -2))
            // el texto usa todo el ancho que queda en la fila (si no, se queda con el ancho del nombre anterior)
            fila.addView(num); fila.addView(textos, LinearLayout.LayoutParams(0, -2, 1f))
            filasMini.add(Triple(num, nombre, region)); filasMiniVista.add(fila)
            listaMini.addView(fila, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (k == 0) 0 else dp(5f).toInt() })
        }
        raiz.addView(listaMini, FrameLayout.LayoutParams(dp(320f).toInt(), -2, Gravity.CENTER_VERTICAL or Gravity.START).apply {
            leftMargin = dp(20f).toInt()
        })
    }

    private fun traerPanelesAlFrente() {
        if (!::txtNerd.isInitialized) return
        txtNerd.bringToFront(); listaMini.bringToFront()
    }

    // ---- vista nerd

    /** La vista nerd tiene siempre el ancho del nombre de cámara más largo (Chile y Mundo): no se agranda ni achica. */
    private fun anchoNerd() {
        val todas = camarasChile + camarasMundo
        val mas = todas.withIndex().maxOfOrNull { (i, c) -> txtNerd.paint.measureText("Nº ${i + 1} · ${c.nombre}") } ?: return
        val ancho = (mas + txtNerd.paddingLeft + txtNerd.paddingRight + dp(4f)).toInt()
        txtNerd.minWidth = ancho; txtNerd.maxWidth = ancho
    }

    private fun alternarNerd() {
        if (txtNerd.visibility == View.VISIBLE) { txtNerd.visibility = View.GONE; handler.removeCallbacks(refrescoNerd); verRotulo(); return }
        anchoNerd()
        txtNerd.visibility = View.VISIBLE
        traerPanelesAlFrente()
        verRotulo()
        handler.removeCallbacks(refrescoNerd); handler.post(refrescoNerd)
    }

    private val refrescoNerd = object : Runnable {
        override fun run() {
            if (txtNerd.visibility != View.VISIBLE) return
            txtNerd.text = textoNerd()
            handler.postDelayed(this, 1000)
        }
    }

    private fun textoNerd(): CharSequence {
        val cam = camaras.getOrNull(activo.cam) ?: return "Sin cámara"
        val fuente = when (cam.fuentes.firstOrNull()) {
            is Fuente.Hls -> "HLS"; is Fuente.Web -> "Web"; null -> "—"
            else -> if (activo.enPagina()) "YouTube (página)" else "YouTube"
        }.let { if (it.startsWith("YouTube")) "$it · ${if (youTubeComoAndroid()) "Android" else "Windows"}" else it }
        val fps = fpsDe(activo)
        val codec = activo.formato.replace(Regex("\\s*\\d+\\s*$"), "").trim().ifEmpty { "—" }
        val emite = activo.original.ifEmpty { activo.resolucion }.let { r -> Regex("(\\d+)\\D+(\\d+)").find(r)?.destructured?.let { "${minOf(it.component1().toInt(), it.component2().toInt())}p" } ?: r }
        val llega = Regex("(\\d+)\\D+(\\d+)").find(activo.resolucion)?.destructured?.let { "${minOf(it.component1().toInt(), it.component2().toInt())}p" } ?: activo.resolucion
        val uso = runCatching {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss * 1024L
        }.getOrDefault(0L)
        val sb = android.text.SpannableStringBuilder()
        val ini = sb.length
        // arriba el número y nombre de la cámara (en verde); debajo, la fuente y el modo
        sb.append("Nº ${activo.cam + 1} · ${cam.nombre}\n")
        sb.setSpan(ForegroundColorSpan(Color.rgb(93, 202, 165)), ini, sb.length - 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("$fuente\n")
        // FPS de la cámara: el máximo que se le ha visto (no se sabe en la página de YouTube)
        val fpsCam = if (activo.enPagina()) 0 else maxOf(fps, prefs.getInt("fps:" + cam.nombre, 0))
        sb.append(if (emite.isEmpty()) "conectando…\n" else "$emite${if (fpsCam > 0) "$fpsCam" else ""} → $llega${if (fps > 0) "$fps" else ""}\n")
        sb.append("$codec · ")
        val iniRed = sb.length
        sb.append(if (mbps >= 0) textoMbps(mbps) else "— Mbps")
        if (mbps >= 0) sb.setSpan(ForegroundColorSpan(colorRed(mbps, etiquetaCalidad(activo.resolucion), fps)), iniRed, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.append("\nsaltos ${activo.saltos}% · ${mb(uso)}")
        // modo liviano: si está actuando (amarillo) o no (gris), cómo está configurado y la memoria del equipo
        val liv = modoLiviano()
        // «⚡ Modo light: ON · saltos» en rojo / «⚡ Modo light: OFF» en verde
        val estadoLiv = when (preferenciaLiviano) {
            "si" -> "ON · siempre"; "no" -> "OFF · nunca"
            else -> if (liv) "ON · " + motivoLiviano() else "OFF"
        }
        sb.append("\n")
        val iniLiv = sb.length
        sb.append("⚡ Modo light: $estadoLiv")
        sb.setSpan(ForegroundColorSpan(if (liv) Color.rgb(255, 95, 95) else VERDE), iniLiv, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sb
    }

    // ---- lista mini: ↑ ↓ mueven la selección, OK cambia, ← o Atrás cierra; se cierra sola a los 8 s

    private fun listaMiniAbierta() = ::listaMini.isInitialized && listaMini.visibility == View.VISIBLE

    private val cerrarMiniSolo = Runnable { cerrarListaMini() }

    private fun abrirListaMini() {
        if (camaras.isEmpty()) return
        selMini = activo.cam.coerceIn(0, camaras.size - 1)
        // una o la otra: al abrir la lista mini se cierra la vista nerd
        if (txtNerd.visibility == View.VISIBLE) { txtNerd.visibility = View.GONE; handler.removeCallbacks(refrescoNerd) }
        listaMini.visibility = View.VISIBLE
        traerPanelesAlFrente()
        verRotulo()
        pintarListaMini()
    }

    private fun cerrarListaMini() {
        handler.removeCallbacks(cerrarMiniSolo)
        listaMini.visibility = View.GONE
        verRotulo()
    }

    /** Con la vista nerd o la lista mini a la vista, el recuadro de la cámara se esconde (no se llena la pantalla). */
    private fun verRotulo() {
        val panel = txtNerd.visibility == View.VISIBLE || listaMini.visibility == View.VISIBLE
        rotulo.visibility = if (panel) View.INVISIBLE else View.VISIBLE
    }

    private fun pintarListaMini() {
        val n = camaras.size
        for (k in 0..2) {
            val i = selMini + k - 1
            val cam = if (n > 2 || i in 0 until n) camaras.getOrNull(((i % n) + n) % n) else null
            val (num, nombre, region) = filasMini[k]
            filasMiniVista[k].visibility = if (cam == null) View.INVISIBLE else View.VISIBLE
            if (cam == null) continue
            num.text = (((i % n) + n) % n + 1).toString()
            num.setTextColor(if (estaSinSenal(cam)) ROJO else VERDE)
            nombre.text = cam.nombre
            // igual que el banner: en Chile la región; en el mundo «Ciudad · 🇲🇽 · Continente»
            region.text = cam.lugar()
        }
        handler.removeCallbacks(cerrarMiniSolo)
        handler.postDelayed(cerrarMiniSolo, 8000)
    }

    private fun teclaListaMini(event: KeyEvent) {
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        // OK se toma al soltar (para que el mismo toque no siga hacia otra acción)
        if (ok) {
            if (event.action == KeyEvent.ACTION_UP) {
                cerrarListaMini()
                okUsado = true
                if (selMini != activo.cam) mostrarCamara(selMini)
            }
            return
        }
        if (event.action != KeyEvent.ACTION_DOWN) return
        val n = camaras.size
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { selMini = ((selMini - 1) % n + n) % n; pintarListaMini() }
            KeyEvent.KEYCODE_DPAD_DOWN -> { selMini = (selMini + 1) % n; pintarListaMini() }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { cerrarListaMini(); alternarNerd() }
            else -> cerrarListaMini()
        }
    }

    private fun estadoShield(): String {
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val usoApp = runCatching { am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss * 1024L }.getOrDefault(0L)
        val ahora = System.currentTimeMillis()
        val hist = (prefs.getString("memoria", "") ?: "").split("\n").filter { it.isNotBlank() }
        return buildString {
            append("MEMORIA DE LA SHIELD\n")
            append("Total: ${mb(mi.totalMem)} · Libre: ${mb(mi.availMem)} (${mi.availMem * 100 / mi.totalMem}%)\n")
            append(if (mi.lowMemory) "⚠ Android está con POCA MEMORIA\n" else "Android con memoria suficiente\n")
            append("\nSR. PLEX EN VIVO\n")
            append("Usa: ${mb(usoApp)}\n")
            append("Abierta hace: ${duracion(ahora - inicioApp)}\n")
            append("Última limpieza: hace ${duracion(ahora - ultimaLimpieza)} (cada 1 hora)\n")
            append("Versión: v${BuildConfig.VERSION_NAME} · YouTube como ${if (youTubeComoAndroid()) "Android" else "Windows"}\n")
            append("Modo light: ${textoLiviano()} · memoria del equipo ${memoriaTotalMb} MB\n")
            append("Clima: ${textoClima()} · ${prefs.getString("clima_estado", "todavía sin datos")}\n")
            append("\nHISTORIAL (cada 15 min: libre de la Shield · usada por la app)\n")
            append(hist.ifEmpty { listOf("Todavía sin datos (se anota cada 15 minutos).") }.joinToString("\n"))
        }
    }

    /** Cada 15 minutos se anota la memoria libre de la Shield y la que usa la app (últimas 48 = 12 horas). */
    private val anotarMemoria = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 15 * 60_000L)
            runCatching {
                val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
                val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
                val usoApp = am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))[0].totalPss * 1024L
                val hora = java.text.SimpleDateFormat("dd-MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
                val linea = "$hora · libre ${mb(mi.availMem)} · app ${mb(usoApp)}" + if (mi.lowMemory) " · ⚠ poca memoria" else ""
                val lista = (prefs.getString("memoria", "") ?: "").split("\n").filter { it.isNotBlank() }
                prefs.edit().putString("memoria", (listOf(linea) + lista).take(48).joinToString("\n")).apply()
            }
        }
    }

    /** Anota un corte de video (negro o detenido) de la cámara a la vista: hora, cámara, duración y causa. */
    private fun registrarCorte(indice: Int, ms: Long, motivo: String) {
        val cam = camaras.getOrNull(indice) ?: return
        val hora = java.text.SimpleDateFormat("dd-MM HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
        val dur = if (ms <= 0) "" else if (ms < 1000) " · ${ms} ms" else " · ${"%.1f".format(ms / 1000.0)} s"
        val linea = "$hora · Cámara Nº ${indice + 1} ${cam.nombre}$dur · $motivo"
        val lista = (prefs.getString("cortes", "") ?: "").split("\n").filter { it.isNotBlank() }
        prefs.edit().putString("cortes", (listOf(linea) + lista).take(60).joinToString("\n")).apply()
    }

    /** Cuenta los saltos de cada cámara (cuántas veces, la última vez y por qué), para el registro de fallas. */
    private fun anotarSalto(nombre: String, motivo: String) = runCatching {
        val j = org.json.JSONObject(prefs.getString("saltos_cam", "{}") ?: "{}")
        val e = j.optJSONObject(nombre) ?: org.json.JSONObject()
        e.put("n", e.optInt("n") + 1); e.put("t", System.currentTimeMillis()); e.put("m", motivo)
        j.put(nombre, e)
        prefs.edit().putString("saltos_cam", j.toString()).apply()
    }

    /** Registro de fallas: primero se elige cuál ver; cada uno se abre en pantalla completa. */
    /** Borra del registro las cámaras que ya no están en ninguna lista (retiradas) y las limpiezas de memoria. */
    private fun limpiarRegistroRetiradas() = runCatching {
        if (camarasChile.isEmpty() || camarasMundo.isEmpty()) return@runCatching
        val nombres = (camarasChile + camarasMundo).map { it.nombre }.toSet()
        val ed = prefs.edit()
        for (clave in listOf("saltos_cam", "calidad_cam")) {
            val j = org.json.JSONObject(prefs.getString(clave, "{}") ?: "{}")
            j.keys().asSequence().toList().filter { it !in nombres }.forEach { j.remove(it) }
            ed.putString(clave, j.toString())
        }
        val cortes = (prefs.getString("cortes", "") ?: "").split("\n").filter { it.isNotBlank() }
            .filter { l -> nombres.any { l.contains(it) } }
        ed.putString("cortes", cortes.joinToString("\n"))
        val fallas = (prefs.getString("fallas", "") ?: "").split("\n").filter { it.isNotBlank() }
            .filterNot { it.contains("Limpieza automática de memoria") }
        ed.putString("fallas", fallas.joinToString("\n"))
        ed.apply()
    }

    private fun verFallas() {
        limpiarRegistroRetiradas()
        val app = (prefs.getString("fallas", "") ?: "").split("\n").filter { it.isNotBlank() }
        val fmt = java.text.SimpleDateFormat("dd-MM HH:mm", java.util.Locale.getDefault())
        val saltos = runCatching {
            val j = org.json.JSONObject(prefs.getString("saltos_cam", "{}") ?: "{}")
            j.keys().asSequence().map { k -> k to j.getJSONObject(k) }
                .sortedByDescending { it.second.optInt("n") }
                .map { (k, e) -> "${e.optInt("n")}×  $k\n      última vez ${fmt.format(java.util.Date(e.optLong("t")))} · ${e.optString("m")}" }
                .toList()
        }.getOrDefault(emptyList())
        val cortes = (prefs.getString("cortes", "") ?: "").split("\n").filter { it.isNotBlank() }
        var abrio = false
        val calidades = textoCalidad()
        val opciones = arrayOf("💥 Fallas de la app (${app.size})", "📷 Fallas de cámaras (${saltos.size})", "✂️ Cortes de video (${cortes.size})",
            "📊 Calidad por cámara (${calidades.size})", "🧠 Estado de la Shield", "📍 Posiciones del recuadro")
        dialogo()
            .setTitle("Registro de fallas")
            .setItems(opciones) { _, cual ->
                abrio = true
                posFallas = cual
                when (cual) {
                    0 -> verRegistro("Fallas de la app", app.ifEmpty { listOf("Sin fallas.") }.joinToString("\n\n"))
                    1 -> verRegistro("Fallas de cámaras", saltos.ifEmpty { listOf("Ninguna.") }.joinToString("\n\n"))
                    2 -> verRegistro("Cortes de video", cortes.ifEmpty { listOf("Ninguno.") }.joinToString("\n"))
                    3 -> verRegistro("Calidad por cámara (📡 transmite → 👀 se vio)", calidades.ifEmpty { listOf("Todavía sin datos.") }.joinToString("\n\n"))
                    4 -> verRegistro("Estado de la Shield", estadoShield())
                    else -> verPosiciones()
                }
            }
            .setNeutralButton("Borrar todo") { _, _ -> prefs.edit().remove("fallas").remove("saltos_cam").remove("cortes").remove("calidad_cam").apply(); vistaCalidad = null; mostrarAviso("Registro borrado") }
            .setNegativeButton("Cerrar", null)
            .setOnDismissListener { pantallaCompleta(); if (!abrio) volverAlMenu() }
            .show().also { d ->
                fondoTransparente(d)
                d.listView?.let { l -> l.post { l.requestFocus(); l.setSelection(posFallas) } }
            }
    }

    /** Las esquinas que se cambiaron en esta Shield (Chile y Mundo), para sacarles foto y dejarlas fijas en la lista. */
    private fun verPosiciones() {
        val nombresEsq = mapOf("arriba-izquierda" to "arriba izquierda ↖", "arriba-derecha" to "arriba derecha ↗",
            "abajo-izquierda" to "abajo izquierda ↙", "abajo-derecha" to "abajo derecha ↘")
        fun lineas(lista: List<Camara>, titulo: String): List<String> {
            val l = lista.mapIndexedNotNull { i, c ->
                prefs.getString("rotulo:" + c.nombre, null)?.takeIf { it in POSICIONES_ROTULO && it != c.rotulo }
                    ?.let { "Nº ${i + 1} ${c.nombre} → ${nombresEsq[it]}" }
            }
            return if (l.isEmpty()) emptyList() else listOf(titulo) + l + ""
        }
        val texto = (lineas(camarasChile, "CHILE") + lineas(camarasMundo, "MUNDO")).joinToString("\n")
            .ifBlank { "No hay posiciones cambiadas en esta Shield: todas usan la de la lista." }
        verRegistro("Posiciones del recuadro (esta Shield)", texto) { verFallas() }
    }

    /** Un registro completo en pantalla completa (con ▲▼ se recorre); Atrás vuelve a elegir. */
    private fun verRegistro(titulo: String, texto: String, volver: () -> Unit = { verFallas() }) {
        val d = dialogo()
            .setTitle(titulo)
            .setMessage(texto)
            .setPositiveButton("Volver", null)
            .setOnDismissListener { pantallaCompleta(); handler.postDelayed({ if (!isFinishing) volver() }, 150) }
            .show()
        fondoTransparente(d)
        d.findViewById<TextView>(android.R.id.message)?.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        d.window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun mostrarCamara(i: Int) {
        if (camaras.isEmpty()) return
        ultimoCambio = System.currentTimeMillis()
        cambioPendiente = false
        navegando = 0
        refrescando = false
        handler.removeCallbacks(rotar) // el tiempo empieza a contar cuando la cámara ya se ve
        reserva.detener()
        activo.silenciado = urlRadio.isNotEmpty()
        transicion++
        activo.vista.animate().cancel()
        activo.vista.alpha = 1f
        reserva.vista.alpha = 0f
        imgFondo.bringToFront()
        rotulo.bringToFront()
        traerPanelesAlFrente()
        txtEstado.bringToFront()
        mostrarFondo()
        activo.cargar(i)
        actualizarRotulo()
        if (System.currentTimeMillis() > avisoHasta) mostrarEstado("Conectando…")
    }

    /** true = las cámaras rotan solas; false = la cámara actual queda fija. */
    private var rotacionActiva: Boolean
        get() = prefs.getBoolean("rotar", true)
        set(v) { prefs.edit().putBoolean("rotar", v).apply() }

    private fun fijarRotacion(rotar: Boolean, avisar: Boolean) {
        rotacionActiva = rotar
        if (rotar) {
            ultimoCambio = System.currentTimeMillis()
            if (activo.listo) { programarRotacion(); programarPrecarga() }
            if (avisar) mostrarAviso("▶ Las cámaras vuelven a rotar cada " + textoIntervalo(segundosRotacion))
        } else {
            handler.removeCallbacks(this.rotar)
            cambioPendiente = false
            reserva.detener()
            if (avisar) mostrarAviso("⏸ Cámara fija. Las flechas ◀ ▶ siguen cambiando de cámara")
        }
        actualizarRotulo()
    }

    /**
     * "R1440x1080" = el tamaño real del video que se está viendo → "1440×1080".
     * "O1920x1080" u "O1080p" = la calidad más alta que ofrece la cámara (la original).
     */
    private fun ponerResolucion(slot: Slot, q: String) {
        if (q.startsWith("O")) {
            val o = Regex("^O(\\d+)x(\\d+)$").find(q)?.destructured?.let { (w, h) -> "$w×$h" } ?: q.substring(1)
            if (o.isBlank() || slot.original == o) return
            slot.original = o
            recordarCalidadMaxima(slot)
            if (slot === activo) actualizarRotulo()
            return
        }
        val m = Regex("^R(\\d+)x(\\d+)(?:\\|([^|]*))?(?:\\|(\\d+)/(\\d+))?$").find(q) ?: return
        val (w, h, fmt, tot, sal) = m.destructured
        if (h.toInt() <= 0) return
        val r = "$w×$h"
        // % de cuadros saltados entre dos informes, contando solo mientras la cámara está a la vista
        var saltos = slot.saltos
        val t = tot.toLongOrNull(); val d = sal.toLongOrNull()
        if (t != null && d != null) {
            if (slot === activo && slot.ultT in 0 until t && d >= slot.ultD) saltos = ((d - slot.ultD) * 100 / (t - slot.ultT)).toInt()
            else if (slot !== activo) saltos = 0
            slot.ultT = if (slot === activo) t else -1L; slot.ultD = d
        }
        if (slot.resolucion == r && slot.formato == fmt && slot.saltos == saltos) return
        slot.resolucion = r
        slot.formato = fmt
        slot.saltos = saltos
        recordarCalidadMaxima(slot)
        if (slot === activo) actualizarRotulo()
    }

    /** "1920×1080" o "1440p" → SD, HD, FHD, 2K o 4K. */
    /** Resolución con que la Shield sale hacia la tele (SD/HD/FHD/2K/4K); se lee cada vez, por si cambia la tele. */
    private fun salidaTele(): String = runCatching {
        @Suppress("DEPRECATION")
        val m = windowManager.defaultDisplay.mode
        etiquetaCalidad("${maxOf(m.physicalWidth, m.physicalHeight)}x${minOf(m.physicalWidth, m.physicalHeight)}")
    }.getOrDefault("")

    private fun etiquetaCalidad(t: String): String {
        val wh = Regex("(\\d+)\\D+(\\d+)").find(t)?.destructured
        val ancho = wh?.component1()?.toIntOrNull()
        val alto = wh?.component2()?.toIntOrNull() ?: Regex("(\\d+)").find(t)?.value?.toIntOrNull() ?: return ""
        return if (ancho != null) when {
            ancho >= 3200 -> "4K"; ancho >= 2200 -> "2K"; ancho >= 1700 -> "FHD"; ancho >= 1100 -> "HD"; else -> "SD"
        } else when {
            alto >= 2000 -> "4K"; alto >= 1300 -> "2K"; alto >= 1000 -> "FHD"; alto >= 700 -> "HD"; else -> "SD"
        }
    }

    /** La calidad máxima que transmite cada cámara, recordada desde la última vez que se vio. */
    private fun calidadMaxima(c: Camara): String {
        val e = prefs.getString("orig:" + c.nombre, "") ?: ""
        val f = prefs.getInt("fps:" + c.nombre, 0)
        return if (e.isEmpty()) "" else if (f > 0) "$e / $f FPS" else e
    }

    /** Cuadros por segundo que está entregando el reproductor (0 = no se sabe). */
    private fun fpsDe(slot: Slot) = Regex("(\\d+)\\s*$").find(slot.formato)?.value?.trim()?.toIntOrNull() ?: 0

    private fun recordarCalidadMaxima(slot: Slot) {
        val c = camaras.getOrNull(slot.cam) ?: return
        val t = slot.original.ifEmpty { slot.resolucion }
        val e = etiquetaCalidad(t)
        if (e.isNotEmpty() && prefs.getString("orig:" + c.nombre, "") != e) prefs.edit().putString("orig:" + c.nombre, e).apply()
        // los cuadros por segundo: se guarda el máximo visto en esa cámara
        val f = fpsDe(slot)
        if (f > prefs.getInt("fps:" + c.nombre, 0)) prefs.edit().putInt("fps:" + c.nombre, f).apply()
    }

    private val VERDE = Color.rgb(40, 175, 85)
    private val ROJO = Color.rgb(255, 95, 95)

    private fun actualizarRotulo() {
        val cam = camaras.getOrNull(activo.cam) ?: return
        prefs.edit().putInt(claveUltima, activo.cam).apply()
        txtNombre.text = cam.nombre
        txtNumero.text = (activo.cam + 1).toString()
        ubicarRotulo(posicionRotulo(cam))
        // verde: transmitiendo · rojo: sin señal · blanco: conectando
        txtNumero.setTextColor(when { estaSinSenal(cam) -> ROJO; activo.listo -> VERDE; else -> Color.WHITE })
        txtNumero.visibility = View.VISIBLE
        val fija = if (rotacionActiva) "" else "⏸ fija"
        val base = listOf(cam.lugar(), fija).filter { it.isNotBlank() }.joinToString("  ·  ")
        val sb = android.text.SpannableStringBuilder(base)
        if (activo.resolucion.isNotEmpty()) {
            // la resolución en vivo, en su propia línea (debajo de la región), en verde y negrita
            if (sb.isNotEmpty()) sb.append("\n")
            val ini = sb.length
            // y la original de la cámara, si es distinta de la que llega
            // lo que transmite la cámara (su máxima) y lo que está llegando, como SD/HD/FHD/2K/4K
            val recibe = etiquetaCalidad(activo.resolucion)
            val transmite = etiquetaCalidad(activo.original).ifEmpty { recibe }
            val cam0 = camaras.getOrNull(activo.cam)
            // en la página de YouTube (plan B) no hay datos confiables de cuadros por segundo: se muestra
            // solo la resolución, igual que las cámaras que no son de YouTube (p. ej. "📡 FHD · 👀 FHD")
            val pagina = activo.enPagina()
            val fpsMax = if (pagina) 0 else maxOf(fpsDe(activo), cam0?.let { prefs.getInt("fps:" + it.nombre, 0) } ?: 0)
            val fpsYa = if (pagina) 0 else fpsDe(activo)
            val t = if (fpsMax > 0) "$transmite / $fpsMax FPS" else transmite
            // lo que de verdad se ve: lo menor entre lo que llega y la salida de la Shield hacia la tele
            val orden = listOf("SD", "HD", "FHD", "2K", "4K")
            val tele = salidaTele()
            val ve = if (tele.isNotEmpty() && orden.indexOf(tele) in 0 until orden.indexOf(recibe)) tele else recibe
            val rep = if (fpsYa > 0) "$ve / $fpsYa FPS" else ve
            // en el recuadro solo la calidad (sin FPS, para que quepa el internet); el registro sí guarda los FPS
            sb.append("📡 $transmite  ·  ")
            val iniRep = sb.length
            sb.append("👀 $ve")
            sb.setSpan(ForegroundColorSpan(VERDE), ini, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            // internet que está usando la app, con color según lo que necesita esa calidad
            val finVe = sb.length
            if (mbps >= 0) {
                sb.append("  ·  ")
                val iniRed = sb.length
                sb.append("📶 ${textoMbps(mbps)}")
                sb.setSpan(ForegroundColorSpan(colorRed(mbps, ve, fpsYa)), iniRed, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            // en rojo si en la tele se ve menos de lo que transmite la cámara (resolución o cuadros)
            val menor = orden.indexOf(ve) in 0 until orden.indexOf(transmite) || (fpsYa in 1 until fpsMax)
            if (menor) sb.setSpan(ForegroundColorSpan(Color.rgb(255, 110, 110)), iniRep, finVe, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (activo.listo) {
                // para el registro: se compara con lo máximo que se podía ver (la emisión, limitada por el tope de
                // calidad elegido y por la tele). Verse en FHD con tope 1080p no es una falla.
                val tope = when (calidadDe(activo.cam)) { "2160" -> "4K"; "1440" -> "2K"; "1080" -> "FHD"; "720" -> "HD"; "480" -> "SD"; else -> "" }
                val posibles = listOf(transmite, tope, tele).filter { orden.indexOf(it) >= 0 }
                val esperado = posibles.minByOrNull { orden.indexOf(it) } ?: transmite
                val bajo = orden.indexOf(ve) in 0 until orden.indexOf(esperado) || (fpsYa in 1 until fpsMax)
                anotarCalidad(cam, t, rep, bajo, if (esperado != transmite) esperado else "")
            }
            sb.setSpan(android.text.style.StyleSpan(Typeface.BOLD), ini, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        txtRegion.text = sb
        txtRegion.visibility = if (sb.isEmpty()) View.GONE else View.VISIBLE
        // ancho fijo (el de la línea de calidad con internet): el recuadro queda parejo con todas las cámaras;
        // solo si algún texto no cabe, se agranda lo justo
        val anchoBase = maxOf(
            ANCHO_ROTULO,
            android.text.Layout.getDesiredWidth(txtNombre.text, txtNombre.paint),
            if (sb.isEmpty()) 0f else android.text.Layout.getDesiredWidth(sb, txtRegion.paint)
        )
        val ancho = anchoBase.toInt() + dp(2f).toInt()
        textosRotulo.layoutParams = (textosRotulo.layoutParams as LinearLayout.LayoutParams).apply { width = ancho }
        txtNombre.requestLayout()
        txtRegion.requestLayout(); txtAvisoRotulo.requestLayout()
        rotulo.requestLayout()
    }

    private fun programarRotacion() {
        handler.removeCallbacks(rotar)
        if (!rotacionActiva) return
        handler.postDelayed(rotar, segundosRotacion * 1000L)
    }

    private val rotar = Runnable {
        if (camaras.size < 2) return@Runnable
        if (reserva.listo && !reserva.enAnuncio()) {
            intercambiar()
        } else {
            // La siguiente todavía no está lista: seguimos mostrando la actual y cambiamos apenas lo esté.
            if (!cambioPendiente) momentoPendiente = System.currentTimeMillis()
            cambioPendiente = true
            if (reserva.cam < 0) precargar()
            programarRotacion() // por si ninguna otra responde: se vuelve a intentar en el próximo ciclo
        }
    }

    /**
     * Mientras se ve una cámara, la siguiente se carga oculta durante todo ese tiempo, ya en la calidad
     * elegida en Ajustes (así aparece directamente en su resolución original).
     */
    private val precargaDiferida = Runnable { if (rotacionActiva && reserva.cam < 0) precargar() }

    private fun programarPrecarga() {
        handler.removeCallbacks(precargaDiferida)
        if (!rotacionActiva) { reserva.detener(); return }
        // se precarga apenas parte la visible: tiene todo el tiempo de la rotación para quedar lista.
        // En modo liviano, solo 12 s antes del cambio (así no hay dos videos andando todo el rato).
        val espera = if (modoLiviano()) maxOf(1_000L, segundosRotacion * 1000L - 12_000L) else 1_000L
        handler.postDelayed(precargaDiferida, espera)
    }

    /** Empieza a cargar, oculta y en silencio, la cámara que viene después de la visible. */
    private fun precargar(desde: Int = activo.cam) {
        if (navegando != 0 || refrescando) return // se está cargando la elegida con el control, o la limpieza
        if (!rotacionActiva) { reserva.detener(); return } // cámara fija: no hace falta precargar
        if (camaras.size < 2 || desde < 0) return
        val sig = siguiente(desde)
        if (sig == activo.cam) { reserva.detener(); return } // dimos la vuelta completa
        avisarSaltadas(desde, sig) // se avisa mientras se ve la cámara actual, no en la que sigue
        reserva.silenciado = true
        // se precarga directamente en la calidad que se verá: YouTube no sube de calidad después de partir
        // más baja (queda pegado en lo que pidió al arrancar). La memoria se cuida con el tope según la tele.
        reserva.cargar(sig)
    }

    /** Momento del último cambio de cámara visible (lo usa el guardián). */
    private var ultimoCambio = System.currentTimeMillis()

    /**
     * Guardián: cada 5 segundos revisa que la rotación no se haya quedado pegada.
     * - Si la cámara visible lleva bastante más tiempo del elegido, pasa a la siguiente.
     * - Si la cámara precargada lleva demasiado rato cargando sin avanzar, la da por fallida.
     */
    private val guardian = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 2000)
            if (camaras.size < 2) return
            val ahora = System.currentTimeMillis()
            // Ya tocaba cambiar y la siguiente no aparece: se marca en rojo y se pasa a la otra al tiro.
            // la siguiente está pasando un anuncio de YouTube: no se muestra; se sigue en la actual hasta
            // que termine (máximo 30 s). Si dura más, se deja de lado y se prepara la que sigue.
            val reservaEnAnuncio = reserva.enAnuncio()
            if (reservaEnAnuncio && reserva.cam >= 0 && ahora - reserva.anuncioDesde > 30_000L) {
                val saltada = reserva.cam
                reserva.anuncioHasta = 0L; reserva.anuncioDesde = 0L
                if (navegando != 0) {
                    val otra = if (navegando > 0) siguiente(saltada) else anterior(saltada)
                    if (otra != activo.cam) { reserva.silenciado = true; reserva.cargar(otra) }
                } else if (rotacionActiva) {
                    reserva.detener(); precargar(saltada)
                }
                return
            }
            if (cambioPendiente && reserva.listo && !reservaEnAnuncio && reserva.anuncioDesde != 0L) {
                reserva.anuncioDesde = 0L
                intercambiar()
                return
            }
            if (rotacionActiva && cambioPendiente && reserva.cam >= 0 && !reserva.listo && !reservaEnAnuncio &&
                ahora - momentoPendiente > ESPERA_PENDIENTE_MS && ahora - reserva.inicioCarga > ESPERA_PENDIENTE_MS
            ) {
                momentoPendiente = ahora
                camaraFallida(reserva, "no respondió a tiempo")
                return
            }
            if (reserva.cam >= 0 && !reserva.listo && !reservaEnAnuncio && ahora - reserva.inicioCarga > 2 * ESPERA_ARRANQUE_MS + 15_000) {
                reserva.fallo("no respondió a tiempo")
            }
            val limite = segundosRotacion * 1000L + 2 * ESPERA_ARRANQUE_MS + 15_000
            // solo si la cámara a la vista dejó de funcionar: si transmite bien, se queda en ella
            // mientras se prueban las siguientes (y se avisa cuáles se saltaron)
            if (rotacionActiva && ahora - ultimoCambio > limite && !activo.listo) {
                mostrarCamara(siguiente(activo.cam.coerceAtLeast(0)))
            }
        }
    }

    /** Cuenta los cambios, para que una transición vieja no toque una cámara nueva. */
    private var transicion = 0

    /** Pasa a primer plano la cámara precargada, con un fundido corto sobre la anterior. */
    private val TOKEN_OFFLINE = Any()

    /** Solo el nombre de la cámara (lo que va antes del « · »), p. ej. «Reñaca» de «Reñaca · Viña del Mar». */
    private fun nombreCorto(c: Camara?) = c?.nombre?.trim().orEmpty()

    /** «📴 Cámara 58 · Country Club · Talca · offline», en una línea: si no cabe, el nombre se corta con «…». */
    private fun textoOffline(i: Int): String {
        val ini = "📴 Cámara ${i + 1} · "; val fin = " · offline"
        val completo = nombreCorto(camaras.getOrNull(i))
        val p = txtAvisoRotulo.paint
        if (p.measureText(ini + completo + fin) <= ANCHO_ROTULO) return ini + completo + fin
        var nombre = completo
        while (nombre.length > 3 && p.measureText(ini + nombre + "…" + fin) > ANCHO_ROTULO) nombre = nombre.dropLast(1)
        return ini + nombre.trimEnd(' ', '·') + "…" + fin
    }

    /** Nombres de cámaras que se acortaron (21-12): lo guardado con el nombre antiguo pasa al nuevo. */
    private val NOMBRES_NUEVOS = mapOf(
        "Observatorio ALMA · San Pedro de Atacama" to "ALMA · San Pedro",
        "Plaza de Armas · Vallenar" to "Plaza · Vallenar",
        "Avenida Perú · Viña del Mar" to "Av. Perú · Viña",
        "Playa Acapulco · Viña del Mar" to "Acapulco · Viña",
        "Avenida Álvarez · Viña del Mar" to "Av. Álvarez · Viña",
        "Las Torpederas · Valparaíso" to "Torpederas · Valpo",
        "Vista Panorámica · Valparaíso" to "Panorámica · Valpo",
        "Avenida Ramón Barros Luco · San Antonio" to "Barros Luco · S. Antonio",
        "Desembocadura Río Maipo · San Antonio" to "Río Maipo · S. Antonio",
        "Mirador de Fabres · La Parva" to "Fabres · La Parva",
        "Plaza Comercial · La Parva" to "Plaza · La Parva",
        "Sector Liebre · El Colorado" to "Liebre · El Colorado",
        "Vista Piscina · Valle Nevado" to "Piscina · Valle Nevado",
        "La Góndola · Valle Nevado" to "Góndola · Valle Nevado",
        "Hotel Puerta del Sol · Valle Nevado" to "Puerta del Sol · V. Nevado",
        "Restaurant El Alemán · Farellones" to "El Alemán · Farellones",
        "Restaurant El Alemán Vista 2 · Farellones" to "El Alemán 2 · Farellones",
        "Costanera Center · Providencia" to "Costanera · Providencia",
        "Luis Thayer Ojeda · Providencia" to "Thayer Ojeda · Provid.",
        "Plaza Baquedano · Santiago" to "Baquedano · Santiago",
        "Monitoreo Sísmico · Santiago" to "Sismógrafo · Santiago",
        "Peñalolén Norte · Santiago" to "Norte · Peñalolén",
        "Peñalolén Sur · Santiago" to "Sur · Peñalolén",
        "Torre de Bomberos · San Fernando" to "Bomberos · S. Fernando",
        "Plaza de Armas · Curepto" to "Plaza · Curepto",
        "Acceso Nevados de Chillán · Chillán" to "Acceso Nevados · Chillán",
        "Nevados de Chillán · Chillán" to "Nevados · Chillán",
        "Vista Panorámica · Concepción" to "Panorámica · Concepción",
        "San Pedro de la Paz · Concepción" to "Vista · San Pedro de la Paz",
        "Vista Lago Villarrica · Pucón" to "Lago Villarrica · Pucón",
        "Cono Volcán Osorno · Osorno" to "Cono · Volcán Osorno",
        "Base del Centro de Ski · Volcán Osorno" to "Centro de Ski · V. Osorno",
        "Calle Sargento Aldea · Puerto Aysén" to "Sgto. Aldea · Pto. Aysén",
        "Canal Beagle · Puerto Williams" to "Beagle · Pto. Williams",
        "La Tierra desde el Meteosat-12" to "Tierra · Meteosat-12",
        "Monitoreo Sísmico 2 · Santiago" to "Sismógrafo 2 · Santiago"
    )

    private fun migrarNombres() {
        if (prefs.getBoolean("nombres_21_12", false)) return
        val ed = prefs.edit()
        val todo = prefs.all
        for ((viejo, nuevo) in NOMBRES_NUEVOS) for (pre in listOf("rotulo:", "orig:", "fps:")) {
            when (val v = todo[pre + viejo]) { is String -> ed.putString(pre + nuevo, v); is Int -> ed.putInt(pre + nuevo, v); else -> continue }
            ed.remove(pre + viejo)
        }
        ed.putBoolean("nombres_21_12", true).apply()
    }

    /** Cuándo se mostró por última vez el aviso «offline» de cada cámara (para no repetirlo seguido). */
    private val avisadaOffline = mutableMapOf<String, Long>()

    /** Avisa qué cámaras en rojo se saltaron al pasar de [desde] a [hasta] (antes se saltaban sin decir nada). */
    private fun avisarSaltadas(desde: Int, hasta: Int) {
        val n = camaras.size
        if (n < 3 || desde < 0 || hasta < 0) return
        val saltadas = mutableListOf<Int>()
        var j = (desde + 1) % n
        val ahora = System.currentTimeMillis()
        while (j != hasta && saltadas.size < n) {
            // se avisa cada cámara saltada, salvo que su aviso haya salido hace menos de 1 minuto
            val t = avisadaOffline[camaras[j].nombre] ?: 0L
            if (estaSinSenal(camaras[j]) && ahora - t > 60_000L) saltadas += j
            j = (j + 1) % n
        }
        if (saltadas.isEmpty()) return
        // de a una: cada aviso se ve unos segundos y después viene el de la siguiente
        handler.removeCallbacksAndMessages(TOKEN_OFFLINE)
        saltadas.forEachIndexed { k, j ->
            val motivo = if (camaras.getOrNull(j)?.sinEnlace == true) "sin enlace por ahora" else "se reintenta en la próxima vuelta"
            avisadaOffline[camaras[j].nombre] = ahora
            handler.postAtTime({ avisoRotulo(textoOffline(j), 4500) }, TOKEN_OFFLINE,
                android.os.SystemClock.uptimeMillis() + k * 4000L)
        }
    }

    /** Cada 1 hora se cambia el reproductor oculto por uno nuevo: libera la memoria que YouTube va acumulando. */
    private val LIMPIEZA_MS = 60 * 60_000L
    private var ultimaLimpieza = System.currentTimeMillis()

    /** Se está recargando la misma cámara (fija) en un reproductor nuevo, para la limpieza. */
    private var refrescando = false

    /** Reemplaza el reproductor oculto (reserva) por uno recién creado. No se ve: está detrás. */
    private fun renovarReserva() {
        val viejo = reserva
        runCatching { viejo.detenerTodo() }
        raiz.removeView(viejo.vista)
        reserva = Slot()
        reserva.vista.alpha = 0f
        raiz.addView(reserva.vista, 0, FrameLayout.LayoutParams(-1, -1))
        ultimaLimpieza = System.currentTimeMillis()
        // ya no se anota como falla: la última limpieza se ve en «Estado de la Shield»
    }

    /** Con cámara fija no hay cambios de cámara: cada 1 hora la misma se carga en un reproductor nuevo y se cambia. */
    private val limpiezaFija = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 60_000L)
            if (rotacionActiva || refrescando || navegando != 0 || cambioPendiente) return
            if (System.currentTimeMillis() - ultimaLimpieza < LIMPIEZA_MS || activo.cam < 0 || !activo.listo) return
            // primero un reproductor nuevo para la reserva, y en él se vuelve a cargar la misma cámara
            renovarReserva()
            refrescando = true
            if (!cambioPendiente) momentoPendiente = System.currentTimeMillis()
            cambioPendiente = true
            reserva.silenciado = true
            reserva.cargar(activo.cam)
        }
    }

    private fun intercambiar() {
        navegando = 0
        ultimoCambio = System.currentTimeMillis()
        cambioPendiente = false
        // los avisos de "offline" pertenecen a la cámara anterior: no pasan a la nueva
        handler.removeCallbacksAndMessages(TOKEN_OFFLINE)
        handler.removeCallbacks(quitarAvisoRotulo)
        txtAvisoRotulo.visibility = View.GONE
        val viejo = activo
        activo = reserva
        reserva = viejo
        val miTransicion = ++transicion
        viejo.silenciar(true)
        activo.vista.animate().cancel()
        activo.vista.alpha = 0f
        activo.vista.bringToFront()
        rotulo.bringToFront()
        traerPanelesAlFrente()
        txtEstado.bringToFront()
        activo.silenciar(urlRadio.isNotEmpty())
        activo.subirCalidad()
        imgFondo.visibility = View.GONE
        actualizarRotulo()
        animarRotulo()
        if (System.currentTimeMillis() > avisoHasta) mostrarEstado(null)
        programarRotacion()
        activo.vista.animate().alpha(1f).setDuration(DURACION_FUNDIDO).start()
        // La cámara anterior se suelta cuando la nueva ya apareció encima. Se usa un temporizador
        // (y no el final de la animación, que Android puede cancelar) para que la precarga siempre siga.
        handler.postDelayed({
            if (miTransicion != transicion || reserva !== viejo) return@postDelayed
            activo.vista.alpha = 1f
            viejo.vista.alpha = 0f
            viejo.detener()
            if (refrescando || System.currentTimeMillis() - ultimaLimpieza > LIMPIEZA_MS) renovarReserva()
            refrescando = false
            programarPrecarga()
        }, DURACION_FUNDIDO + 100)
    }

    /** Pone el recuadro en la esquina elegida para la cámara (por defecto arriba a la izquierda),
     *  y el aviso de estado en la esquina derecha que quede libre. */
    private fun ubicarRotulo(pos: String) {
        val vertical = if (pos.startsWith("abajo")) Gravity.BOTTOM else Gravity.TOP
        val horizontal = if (pos.endsWith("derecha")) Gravity.END else Gravity.START
        (rotulo.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.gravity != (vertical or horizontal)) { lp.gravity = vertical or horizontal; rotulo.layoutParams = lp }
        }
        val estadoV = if (pos == "arriba-derecha") Gravity.BOTTOM else Gravity.TOP
        (txtEstado.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (lp.gravity != (estadoV or Gravity.END)) { lp.gravity = estadoV or Gravity.END; txtEstado.layoutParams = lp }
        }
    }

    /** El nombre de la cámara entra deslizándose un poco, desde su lado de la pantalla. */
    private fun animarRotulo() {
        val caja = rotulo
        caja.animate().cancel()
        caja.alpha = 0f
        val derecha = ((caja.layoutParams as? FrameLayout.LayoutParams)?.gravity ?: 0) and Gravity.HORIZONTAL_GRAVITY_MASK == Gravity.END
        caja.translationX = if (derecha) dp(24f) else -dp(24f)
        caja.animate().alpha(1f).translationX(0f).setStartDelay(150).setDuration(DURACION_FUNDIDO).start()
    }

    /** La pantalla de carga se desvanece en vez de desaparecer de golpe. */
    /** YouTube muestra un ícono de play/pausa ~1 s cuando el video parte: esperamos a que desaparezca. */
    // los íconos de YouTube ya se ocultan con CSS: basta medio segundo para que la imagen se asiente
    private val ESPERA_ICONO_MS = 500L

    private fun ocultarFondo() {
        if (imgFondo.visibility != View.VISIBLE) return
        val t = transicion
        handler.postDelayed({ if (t == transicion) ocultarFondoYa() }, ESPERA_ICONO_MS)
    }

    private fun ocultarFondoYa() {
        if (imgFondo.visibility != View.VISIBLE) return
        imgFondo.animate().cancel()
        imgFondo.animate().alpha(0f).setDuration(DURACION_FUNDIDO).withEndAction {
            imgFondo.visibility = View.GONE
            imgFondo.alpha = 1f
        }.start()
    }

    private fun mostrarFondo() {
        imgFondo.animate().cancel()
        imgFondo.alpha = 1f
        imgFondo.visibility = View.VISIBLE
    }

    private fun camaraLista(slot: Slot) {
        fallosSeguidos = 0
        camaras.getOrNull(slot.cam)?.let { sinSenal.remove(it.nombre); fallidas.remove(it.nombre) }
        if (slot === activo) {
            if (::txtNumero.isInitialized) txtNumero.setTextColor(VERDE)
            ocultarFondo()
            animarRotulo()
            if (System.currentTimeMillis() > avisoHasta) mostrarEstado(null)
            programarRotacion()
            programarPrecarga()
        } else if (cambioPendiente) {
            // Recién partió: dejamos pasar el ícono de YouTube antes de mostrarla.
            val t = transicion
            handler.postDelayed({
                if (t == transicion && cambioPendiente && reserva === slot && slot.listo && !slot.enAnuncio()) intercambiar()
            }, ESPERA_ICONO_MS)
        }
    }

    private fun camaraFallida(slot: Slot, motivo: String) {
        // falló la recarga de limpieza (cámara fija): se sigue viendo la actual, sin marcarla caída
        if (slot === reserva && refrescando) {
            refrescando = false; cambioPendiente = false
            reserva.detener()
            return
        }
        val cam = camaras.getOrNull(slot.cam) ?: return
        anotarSalto(cam.nombre, motivo)
        sinSenal[cam.nombre] = System.currentTimeMillis()
        fallidas[cam.nombre] = motivo
        avisadaOffline[cam.nombre] = System.currentTimeMillis()
        avisoRotulo(textoOffline(slot.cam))
        if (slot === reserva) {
            // moviéndose con el control: se prueba la siguiente en la misma dirección
            if (navegando != 0) {
                val otra = if (navegando > 0) siguiente(slot.cam) else anterior(slot.cam)
                if (otra == activo.cam) { navegando = 0; cambioPendiente = false; reserva.detener(); return }
                reserva.silenciado = true
                reserva.cargar(otra)
                return
            }
            // Falló la que se estaba precargando: probamos con la que sigue, sin tocar la pantalla.
            precargar(slot.cam)
            return
        }
        if (!rotacionActiva) {
            // Cámara fija: no se cambia por otra; se vuelve a intentar la misma en 30 segundos.
            val idx = slot.cam
            mostrarAviso("«${cam.nombre}» sin señal. Cámara fija: se reintenta en 30 s")
            handler.postDelayed({
                if (!rotacionActiva && !activo.listo && camaras.getOrNull(idx)?.nombre == cam.nombre) mostrarCamara(idx)
            }, 30_000L)
            return
        }
        fallosSeguidos++
        if (fallosSeguidos >= camaras.size) {
            // Ninguna cámara responde: probablemente no hay internet. Esperamos y reintentamos.
            fallosSeguidos = 0
            val reintento = siguiente(slot.cam)
            handler.removeCallbacks(rotar)
            activo.detener()
            reserva.detener()
            mostrarFondo()
            avisoHasta = System.currentTimeMillis() + 60_000
            ultimoCambio = System.currentTimeMillis() + 60_000 // el guardián espera el reintento
            mostrarEstado("No se pudo conectar con ninguna cámara. Reintentando en 1 minuto…")
            handler.postDelayed({ mostrarCamara(reintento) }, 60_000L)
            return
        }
        val sig = siguiente(slot.cam)
        if (reserva.listo && reserva.cam == sig) intercambiar() else mostrarCamara(sig)
    }

    /** Un reproductor (WebView) con su propio estado. */
    @SuppressLint("SetJavaScriptEnabled")
    inner class Slot {
        val web: WebView = WebView(this@MainActivity)
        /**
         * Transmisiones directas (.m3u8) van con el reproductor nativo de Android (ExoPlayer), más fluido y
         * con mejor calidad que dentro del navegador. Se dibuja en una TextureView para que funcione el fundido.
         */
        private val textura = android.view.TextureView(this@MainActivity).apply { visibility = View.GONE }
        private var exo: ExoPlayer? = null
        /** Lo que se ve de este reproductor (navegador o video nativo): esto es lo que se funde al cambiar. */
        val vista = FrameLayout(this@MainActivity).apply {
            setBackgroundColor(Color.BLACK)
            addView(web, FrameLayout.LayoutParams(-1, -1))
            addView(textura, FrameLayout.LayoutParams(-1, -1))
        }

        init {
            // una sola vez (antes se agregaba uno nuevo en cada carga y se acumulaban)
            textura.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> exo?.videoSize?.let { encuadrar(it.width, it.height) } }
        }

        fun destruir() { soltarExo(); web.destroy() }

        private fun soltarExo() {
            exo?.release()
            exo = null
            textura.visibility = View.GONE
            web.visibility = View.VISIBLE
        }

        /** Ajusta el video nativo a la pantalla: llenar (recorta) o completo (con bordes), según Ajustes. */
        private fun encuadrar(ancho: Int, alto: Int) {
            val vw = textura.width.toFloat(); val vh = textura.height.toFloat()
            if (ancho <= 0 || alto <= 0 || vw <= 0 || vh <= 0) return
            val rv = ancho.toFloat() / alto; val rp = vw / vh
            val m = android.graphics.Matrix()
            val llenar = ajuste != "contain"
            val (sx, sy) = if ((rv > rp) == llenar) (rv / rp) to 1f else 1f to (rp / rv)
            m.setScale(sx, sy, vw / 2, vh / 2)
            textura.setTransform(m)
        }

        @OptIn(UnstableApi::class)
        private fun cargarHlsNativo(url: String, g: Int) {
            soltarExo()
            web.loadUrl("about:blank")
            web.visibility = View.INVISIBLE
            textura.visibility = View.VISIBLE
            val selector = androidx.media3.exoplayer.trackselection.DefaultTrackSelector(this@MainActivity).apply {
                // la mejor calidad que ofrezca la cámara
                val q = calidadDe(cam)
                setParameters(when {
                    liviana -> buildUponParameters().setMaxVideoSize(1280, 720)
                    q != "auto" -> buildUponParameters().setMaxVideoSize(q.toInt() * 16 / 9, q.toInt())
                    else -> buildUponParameters().setForceHighestSupportedBitrate(true)
                })
            }
            selectorExo = selector
            val p = ExoPlayer.Builder(this@MainActivity).setTrackSelector(selector).build()
            p.setVideoTextureView(textura)
            p.volume = if (silenciado) 0f else 1f
            p.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8).build())
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { if (g == gen) empezo() }
                override fun onPlaybackStateChanged(estado: Int) {
                    if (g != gen) return
                    if (estado == Player.STATE_ENDED && listo) { fallo("la transmisión se cortó"); return }
                    // se quedó cargando: si a los 45 s sigue igual, se da por cortada
                    if (estado == Player.STATE_BUFFERING && listo && this@Slot === activo) registrarTrabon()
                    if (estado == Player.STATE_BUFFERING && listo) handler.postDelayed({
                        if (g == gen && exo === p && p.playbackState == Player.STATE_BUFFERING) fallo("la transmisión se congeló")
                    }, 45_000L)
                }
                override fun onVideoSizeChanged(v: androidx.media3.common.VideoSize) {
                    encuadrar(v.width, v.height)
                    if (v.height > 0) ponerResolucion(this@Slot, "R${v.width}x${v.height}")
                }
                override fun onTracksChanged(t: androidx.media3.common.Tracks) {
                    // la variante más alta del m3u8 = la resolución original de la cámara
                    var w = 0; var h = 0
                    for (gr in t.groups) if (gr.type == androidx.media3.common.C.TRACK_TYPE_VIDEO) for (i in 0 until gr.length) {
                        val f = gr.getTrackFormat(i)
                        if (f.height > h) { h = f.height; w = f.width }
                    }
                    if (h > 0) ponerResolucion(this@Slot, "O${w}x${h}")
                }
                override fun onPlayerError(e: PlaybackException) {
                    if (g != gen) return
                    // una transmisión en vivo a veces se adelanta: se vuelve al borde en vivo y se reintenta una vez
                    if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) { p.seekToDefaultPosition(); p.prepare(); return }
                    fallo("la transmisión no responde")
                }
            })
            p.prepare()
            p.playWhenReady = true
            exo = p
        }
        var cam = -1
        var listo = false
        var desde = 0L   // cuándo empezó a verse (los primeros 15 s no cuentan para el modo light)
        var silenciado = true
        /** Resolución a la que está transmitiendo ahora ("1080p", "720p"…); vacía si no se sabe. */
        var resolucion = ""
        /** Formato y cuadros por segundo que entrega YouTube ("VP9 60"); vacío si no se sabe. */
        var formato = ""
        /** Porcentaje de cuadros saltados en los últimos segundos (0 = fluido). */
        var saltos = 0
        /** Últimos cuadros totales/saltados informados mientras estaba a la vista (-1 = aún no). */
        var ultT = -1L
        var ultD = 0L
        var original = ""
        private var fuente = 0
        private var gen = 0
        /** Página de YouTube que se abre como plan B si el reproductor incrustado falla. */
        private var paginaAlternativa: String? = null
        private var probandoPagina = false
        private var modoWeb = false
        private var scriptSilencio: ScriptHandler? = null
        private var scriptCalidad: ScriptHandler? = null

        /**
         * Tope de calidad para YouTube: la "calidad preferida" que YouTube guarda y respeta al partir.
         * Se deja instalada antes de cada carga (Máxima = 4320, o 1080/720/480; la precarga, 1080).
         */
        private fun prepararCalidad(c: String) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
            // Con un tope (1080/720/480, o la precarga liviana) se deja guardado en YouTube, que es lo único
            // que respeta desde el arranque. En "Máxima" no se guarda nada: YouTube elige solo.
            val q = when (c) { "1080" -> 1080; "720" -> 720; "480" -> 480; else -> 0 }
            runCatching {
                scriptCalidad?.remove()
                scriptCalidad = null
                if (q == 0) return
                scriptCalidad = WebViewCompat.addDocumentStartJavaScript(web, """
                    if (location.hostname.indexOf('youtube') >= 0) try { var a = Date.now();
                      localStorage.setItem('yt-player-quality', JSON.stringify({ data: JSON.stringify({ quality: $q, previousQuality: $q }),
                        expiration: a + 31536000000, creation: a })); } catch (e) {}
                """.trimIndent(), setOf("*"))
            }
        }

        private var scriptCalidadPagina: ScriptHandler? = null

        /**
         * Plan B (página de YouTube): la página para Android elige sola 240p/360p. Sin disfrazar nada, se le pide
         * la calidad como lo haría uno en ⚙ → Calidad: se guarda como preferida y, cuando el video parte, se le
         * pide al reproductor la más alta disponible (hasta 4K, o hasta el tope elegido en el menú).
         */
        private fun pedirCalidadPagina(esYouTube: Boolean) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
            runCatching {
                scriptCalidadPagina?.remove(); scriptCalidadPagina = null
                if (!esYouTube) return
                val tope = if (liviana && calidadDe(cam) != "480") "720" else calidadDe(cam)
                val q = when (tope) { "1080" -> 1080; "720" -> 720; "480" -> 480; "1440" -> 1440; else -> 2160 }
                scriptCalidadPagina = WebViewCompat.addDocumentStartJavaScript(web, """
                    if (location.hostname.indexOf('youtube') >= 0) (function () {
                      try { var a = Date.now();
                        localStorage.setItem('yt-player-quality', JSON.stringify({ data: JSON.stringify({ quality: $q, previousQuality: $q }),
                          expiration: a + 31536000000, creation: a })); } catch (e) {}
                      var orden = ['tiny','small','medium','large','hd720','hd1080','hd1440','hd2160','highres'];
                      var max = orden.indexOf(${org.json.JSONObject.quote(when (q) { 480 -> "large"; 720 -> "hd720"; 1080 -> "hd1080"; 1440 -> "hd1440"; else -> "hd2160" })});
                      var veces = 0;
                      (function pedir() {
                        if (++veces > 30) return; setTimeout(pedir, 2000);
                        try { var p = document.getElementById('movie_player'); if (!p || !p.getAvailableQualityLevels) return;
                          var niveles = p.getAvailableQualityLevels() || [], mejor = '';
                          for (var i = 0; i < niveles.length; i++) { var k = orden.indexOf(niveles[i]);
                            if (k >= 0 && k <= max && (mejor === '' || k > orden.indexOf(mejor))) mejor = niveles[i]; }
                          if (!mejor) return;
                          if (p.getPlaybackQuality && p.getPlaybackQuality() === mejor) { veces = 30; return; }
                          if (p.setPlaybackQualityRange) p.setPlaybackQualityRange(mejor, mejor);
                          if (p.setPlaybackQuality) p.setPlaybackQuality(mejor);
                        } catch (e) {}
                      })();
                    })();
                """.trimIndent(), setOf("*"))
            }
        }

        /** Deja instalado el silencio (o sonido) para las próximas páginas que cargue este reproductor. */
        private fun prepararSilencio() {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
            runCatching {
                scriptSilencio?.remove()
                scriptSilencio = WebViewCompat.addDocumentStartJavaScript(web, jsSilencio(silenciado), setOf("*"))
            }
        }

        init {
            // Plan B (página de YouTube): el arreglo de pantalla completa corre desde el primer instante,
            // no recién cuando la página terminó de cargar (antes partía chica y con bordes redondeados).
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) runCatching {
                WebViewCompat.addDocumentStartJavaScript(web,
                    "if (window.top === window && location.hostname.indexOf('youtube.com') >= 0 && " +
                    "/^\\/(watch|channel|live|@)/.test(location.pathname)) {" + JS_PANTALLA_COMPLETA + "}",
                    setOf("https://www.youtube.com", "https://m.youtube.com"))
            }
            // Resolución REAL: el alto del video que se está dibujando, leído dentro de cada página e
            // incluso dentro del reproductor de YouTube (que va en un marco aparte). Lo que YouTube "dice"
            // (getPlaybackQuality) es la calidad pedida, no la que llega, por eso no se usa.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) runCatching {
                WebViewCompat.addDocumentStartJavaScript(web, """
                    (function(){ if (window.__cvResReal) return; window.__cvResReal = 1; var ult = 0;
                      // YouTube no entrega más calidad que el tamaño de la "pantalla" que ve, y la Shield
                      // le dice 1920×1080. Se le muestra una pantalla 4K para que pueda dar 1440p o 2160p
                      // (el tope real sigue siendo el tamaño del reproductor, que pone la app).
                      // SIN disfraces de pantalla ni de Windows: YouTube compara el navegador con lo que dice ser
                      // y, si no calza, corta la transmisión a los ~45 s (pantalla negra). No volver a ponerlos.
                      if (false) try { var sw = 3840, sh = 2160;
                        ['width','availWidth'].forEach(function(k){ Object.defineProperty(screen, k, { get: function(){ return sw; } }); });
                        ['height','availHeight'].forEach(function(k){ Object.defineProperty(screen, k, { get: function(){ return sh; } }); });
                      } catch (e) {}
                      // YouTube recuerda (en su propio almacenamiento) la calidad elegida antes (1080, del tope
                      // antiguo) y un "tope por rendimiento" si alguna vez se trabó. Se borran y se pide la máxima.
                      if (location.hostname.indexOf('youtube') >= 0) try {
                        var ls = window.localStorage, ahora = Date.now();
                        // ya no se fuerza la máxima ni se borra el tope por rendimiento: se borra lo que dejó la
                        // versión anterior para que YouTube vuelva a elegir solo
                        if (!ls.getItem('cv-sin-forzar2')) { ls.removeItem('yt-player-quality'); ls.setItem('cv-sin-forzar2', '1'); }
                      } catch (e) {}
                      // Tope de calidad que manda la app (Máxima / 1080 / 720 / 480): se aplica dentro del
                      // reproductor de YouTube con su función interna, la única que hoy respeta un tope.
                      if (location.hostname.indexOf('youtube') >= 0) {
                        var ORDEN = ['tiny','small','medium','large','hd720','hd1080','hd1440','hd2160','hd2880','highres'], deseo = null, aplicado = null;
                        // Solo el video: fuera todo lo que YouTube dibuja encima (ícono de pausa/play, botón grande,
                        // círculo de carga, "Más videos", barras), venga de donde venga.
                        (function ponerCss() { try {
                          if (!document.head) { setTimeout(ponerCss, 50); return; }
                          var st = document.createElement('style');
                          st.textContent = 'video::-webkit-media-controls,video::-webkit-media-controls-overlay-play-button,video::-webkit-media-controls-start-playback-button,#movie_player>:not(.html5-video-container),.ytp-bezel,.ytp-bezel-text-wrapper,.ytp-large-play-button,.ytp-pause-overlay,.ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-watermark,.ytp-spinner,.ytp-title,.ytp-title-channel,.ytp-impression-link,.ytp-youtube-button,.ytp-small-redirect,.ytp-show-cards-title,.ytp-pause-overlay-container,.ytp-ce-element,.ytp-endscreen-content,.ytp-cards-teaser,.ytp-cards-button,.iv-branding,.branding-img,.ytp-paid-content-overlay,.ytp-watch-later-button,.ytp-share-button,.ytp-overflow-button,.ytp-contextmenu,.ytp-tooltip,.ytp-embed,.ytp-copylink-button,.ytp-mobile-a11y-hidden-seek-button,.ytmVideoInfoVideoTitle,.ytmCuedOverlayHost,.ytp-cued-thumbnail-overlay,.ytp-autonav-endscreen{display:none!important;opacity:0!important}' +
                            // Todo lo que no sea el video queda invisible (sirve para el reproductor de computador y el de
                            // celular, que usan nombres distintos). Si algo se dibuja encima del video, la Shield tiene que
                            // mezclar las capas en cada cuadro y pierde cuadros (tirones); sin nada encima, va directo.
                            ' html,body{background:#000!important} body *{visibility:hidden!important;animation:none!important;transition:none!important}' +
                            ' video{visibility:visible!important}';
                          document.head.appendChild(st);
                        } catch (e) {} })();
                        var aplicar = function () { try {
                          var mp = document.getElementById('movie_player'); if (!deseo || !mp || !mp.getAvailableQualityLevels) return;
                          var lv = mp.getAvailableQualityLevels(), tope = ORDEN.indexOf(deseo), q = null;
                          for (var i = 0; i < lv.length; i++) { var r = ORDEN.indexOf(lv[i]); if (r >= 0 && r <= tope) { q = lv[i]; break; } }
                          // solo un TECHO (desde la más baja hasta q): YouTube sube o baja solo, sin botar lo cargado.
                          var piso = lv.length ? lv[lv.length - 1] : q; if (piso === 'auto') piso = lv[lv.length - 2] || q;
                          // una sola orden por cambio de tope: repetirla hace aparecer los controles de YouTube
                          if (q && q !== aplicado && mp.setPlaybackQualityRange) { aplicado = q; mp.setPlaybackQualityRange(piso, q); }
                        } catch (e) {} };
                        window.addEventListener('message', function (e) { try {
                          var d = typeof e.data === 'string' && e.data.indexOf('cvCalidad:') === 0 ? e.data.substring(10) : null;
                          if (!d || d === deseo) return; deseo = d; aplicado = null; aplicar();
                          var n = 0, t = setInterval(function () { if (aplicado || ++n > 8) { clearInterval(t); return; } aplicar(); }, 1500);
                        } catch (x) {} });
                      }
                      // Android web → YouTube usa su reproductor "móvil" (tope 1080p). Se presenta como Windows.
                      if (false) try { var ua = { brands: [{ brand: 'Chromium', version: '124' }, { brand: 'Google Chrome', version: '124' }], mobile: false, platform: 'Windows',
                          getHighEntropyValues: function () { return Promise.resolve({ brands: ua.brands, mobile: false, platform: 'Windows', platformVersion: '15.0.0',
                            architecture: 'x86', bitness: '64', model: '', uaFullVersion: '124.0.0.0',
                            fullVersionList: [{ brand: 'Chromium', version: '124.0.0.0' }, { brand: 'Google Chrome', version: '124.0.0.0' }] }); },
                          toJSON: function () { return { brands: ua.brands, mobile: false, platform: 'Windows' }; } };
                        Object.defineProperty(navigator, 'userAgentData', { get: function () { return ua; } });
                        Object.defineProperty(navigator, 'platform', { get: function () { return 'Win32'; } });
                        Object.defineProperty(navigator, 'maxTouchPoints', { get: function () { return 0; } });
                      } catch (e) {}
                      // AV1: la Shield NO lo decodifica por hardware (lo hace el procesador y se traba). Se le dice
                      // a YouTube que no existe, así usa VP9/H264. Todo lo demás (HDR incluido) se deja tal cual:
                      // YouTube elige la calidad según lo que la Shield realmente puede reproducir.
                      // HDR: se esconde solo si en esta Shield se eligió "HDR: no" en el menú
                      var sinHdr = false; try { sinHdr = !!(window.Android && Android.sinHdr && Android.sinHdr()); } catch (e) {}
                      var esAv1 = function (t) { return (sinHdr ? /av01|av1|vp09\.02|vp9\.2|smpte2084|arib-std-b67|hlg|pq/i : /av01|av1/i).test(String(t || '')); };
                      if (sinHdr) {
                        try { var mmq = window.matchMedia.bind(window);
                          window.matchMedia = function (q) { var r = mmq(q);
                            if (/dynamic-range\s*:\s*high/i.test(String(q))) {
                              return { matches: false, media: q, onchange: null, addListener: function(){}, removeListener: function(){},
                                addEventListener: function(){}, removeEventListener: function(){}, dispatchEvent: function(){ return false; } }; }
                            return r; }; } catch (e) {}
                        try { var mc0 = navigator.mediaCapabilities; if (mc0 && mc0.decodingInfo) { var dec0 = mc0.decodingInfo.bind(mc0);
                          mc0.decodingInfo = function (c) { var v = c && c.video;
                            if (v && (v.hdrMetadataType || (v.transferFunction && v.transferFunction !== 'srgb') || (v.colorGamut && v.colorGamut !== 'srgb')))
                              return Promise.resolve({ supported: false, smooth: false, powerEfficient: false });
                            return dec0(c); }; } } catch (e) {}
                      }
                      try { if (window.MediaSource && MediaSource.isTypeSupported) { var its = MediaSource.isTypeSupported.bind(MediaSource);
                          MediaSource.isTypeSupported = function (t) { return esAv1(t) ? false : its(t); }; }
                        var cpt = HTMLMediaElement.prototype.canPlayType;
                        HTMLMediaElement.prototype.canPlayType = function (t) { return esAv1(t) ? '' : cpt.call(this, t); };
                      } catch (e) {}
                      try { var mc = navigator.mediaCapabilities;
                        if (mc && mc.decodingInfo) { var orig = mc.decodingInfo.bind(mc);
                          mc.decodingInfo = function (c) {
                            var ct = c && c.video && c.video.contentType;
                            if (esAv1(ct)) return Promise.resolve({ supported: false, smooth: false, powerEfficient: false });
                            return orig(c); }; }
                      } catch (e) {}
                      // anuncio de YouTube: solo se aprieta "Omitir" apenas aparece y se avisa a la app
                      if (location.hostname.indexOf('youtube') >= 0) setInterval(function(){ try {
                        var mpz = document.getElementById('movie_player');
                        if (!mpz || !(mpz.classList.contains('ad-showing') || mpz.classList.contains('ad-interrupting'))) return;
                        try { if (window.Android && Android.onAnuncio) Android.onAnuncio('1'); } catch (e) {}
                        var bz = document.querySelectorAll('.ytp-skip-ad-button, .ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button-container button');
                        for (var k = 0; k < bz.length; k++) { try { bz[k].click(); } catch (e) {} }
                      } catch (e) {} }, 2000);
                      // cortes: el video deja de avanzar (cargando) y vuelve; se informa cuánto duró
                      if (location.hostname.indexOf('youtube') >= 0) document.addEventListener('waiting', function (ev) {
                        var v = ev.target; if (!v || v.tagName !== 'VIDEO' || !(v.currentTime > 0)) return;
                        var mp = document.getElementById('movie_player');
                        if (mp && (mp.classList.contains('ad-showing') || mp.classList.contains('ad-interrupting'))) return;
                        if (!v.__cvCorte) v.__cvCorte = Date.now();
                      }, true);
                      if (location.hostname.indexOf('youtube') >= 0) document.addEventListener('playing', function (ev) {
                        var v = ev.target; if (!v || v.tagName !== 'VIDEO' || !v.__cvCorte) return;
                        var d = Date.now() - v.__cvCorte; v.__cvCorte = 0;
                        if (d >= 300 && window.Android && Android.onCorte) Android.onCorte(d + '|YouTube se quedó cargando');
                      }, true);
                      // se revisa cada 1 s hasta tener el primer dato (la cámara queda lista), después cada 10 s
                      (function revisar(){ setTimeout(revisar, ult ? 10000 : 1000); try {
                        var vs = document.getElementsByTagName('video'), h = 0, w = 0;
                        // durante un anuncio de YouTube no se informa nada (no es la cámara)
                        var mpa = document.getElementById('movie_player');
                        if (mpa && (mpa.classList.contains('ad-showing') || mpa.classList.contains('ad-interrupting'))) return;
                        for (var i = 0; i < vs.length; i++) if (!vs[i].paused && vs[i].readyState >= 2 && vs[i].currentTime > 0 && vs[i].videoHeight > h) { h = vs[i].videoHeight; w = vs[i].videoWidth; }
                        // formato y cuadros por segundo que entrega YouTube (p. ej. "VP9 60")
                        var extra = '';
                        try { var mpx = document.getElementById('movie_player');
                          if (mpx && mpx.getStatsForNerds) { var sn = mpx.getStatsForNerds() || {}, cdc = String(sn.codecs || '').toLowerCase();
                            var nom = /vp0?9/.test(cdc) ? 'VP9' : /av01/.test(cdc) ? 'AV1' : /avc1|avc3/.test(cdc) ? 'H264' : '';
                            var fps = String(sn.resolution || '').match(/@(\d+)/);
                            extra = (nom + (fps ? ' ' + fps[1] : '')).trim(); } } catch (e) {}
                        // cuadros totales y saltados desde que partió el video: la app calcula el porcentaje
                        // solo mientras la cámara está a la vista (en la precarga, oculta, casi todos se saltan)
                        var pct = '';
                        try { var vq = null; for (var q = 0; q < vs.length; q++) if (!vs[q].paused && vs[q].videoHeight === h) vq = vs[q];
                          var pq = vq && vq.getVideoPlaybackQuality ? vq.getVideoPlaybackQuality() : null;
                          if (pq) pct = pq.totalVideoFrames + '/' + pq.droppedVideoFrames; } catch (e) {}
                        var r = 'R' + w + 'x' + h + '|' + extra + '|' + pct;
                        if (h > 0 && r !== ult && window.Android && Android.onCalidad) { ult = r; Android.onCalidad(r); }
                      } catch (e) {} })(); })();
                """.trimIndent(), setOf("*"))
            }
            web.setBackgroundColor(Color.BLACK)
            web.isFocusable = false
            web.isFocusableInTouchMode = false
            web.settings.javaScriptEnabled = true
            web.settings.domStorageEnabled = true
            web.settings.mediaPlaybackRequiresUserGesture = false
            web.addJavascriptInterface(Puente(this), "Android")
            web.webChromeClient = object : WebChromeClient() {
                // Sin esto, Android muestra un ícono de play/pausa en el centro mientras el video se prepara.
                override fun getDefaultVideoPoster(): android.graphics.Bitmap =
                    android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            }
            web.webViewClient = object : WebViewClient() {
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    val porMemoria = !detail.didCrash()
                    handler.post { if (!isFinishing) motorCaido(porMemoria) }
                    return true
                }
                override fun onPageFinished(view: WebView, url: String) {
                    if (modoWeb && cam >= 0) {
                        view.evaluateJavascript("window.__cvMute=$silenciado;window.__cvCalidad='${calidadDe(cam)}';window.__cvAjuste='$ajuste';" + JS_PANTALLA_COMPLETA, null)
                    }
                }
            }
        }

        /** Cuándo empezó a cargar la cámara actual de este reproductor. */
        var inicioCarga = 0L

        /** Precarga oculta: se carga en 1080p para no competir con la cámara visible (se sube al mostrarla). */
        var liviana = false
        private var selectorExo: androidx.media3.exoplayer.trackselection.DefaultTrackSelector? = null

        /** Pasa de la calidad liviana de la precarga a la calidad máxima, sin recargar. */
        fun subirCalidad() {
            if (!liviana) return
            liviana = false
            web.evaluateJavascript("window.cvCalidad && cvCalidad('${calidadDe(cam)}');", null)
            val q = calidadDe(cam)
            selectorExo?.let { it.setParameters(if (q != "auto") it.buildUponParameters().setMaxVideoSize(q.toInt() * 16 / 9, q.toInt())
                else it.buildUponParameters().clearVideoSizeConstraints().setForceHighestSupportedBitrate(true)) }
        }

        fun cargar(indice: Int, liviana: Boolean = false) {
            this.liviana = liviana
            anuncioHasta = 0L; anuncioDesde = 0L
            cam = indice
            fuente = 0
            inicioCarga = System.currentTimeMillis()
            cargarFuente()
        }

        /** Suelta todo (también el navegador): se usa al rehacer los reproductores. */
        fun detenerTodo() {
            detener()
            runCatching { web.stopLoading(); web.destroy() }
        }

        fun detener() {
            gen++
            cam = -1
            listo = false
            modoWeb = false
            soltarExo()
            resolucion = ""; formato = ""; saltos = 0; ultT = -1L
            original = ""
            web.loadUrl("about:blank")
        }

        fun silenciar(s: Boolean, forzar: Boolean = false) {
            // Cualquier orden al reproductor hace que YouTube muestre sus controles (la pausa del
            // centro) unos segundos. Si la cámara ya está en el estado pedido, no se le dice nada.
            if (!forzar && s == silenciado) return
            silenciado = s
            exo?.volume = if (s) 0f else 1f
            prepararSilencio()
            web.evaluateJavascript(
                "if (window.setMute) setMute($s); window.__cvMute=$s;" +
                    "document.querySelectorAll('video').forEach(function(v){v.muted=$s;});", null
            )
        }

        private fun cargarFuente() {
            val camara = camaras.getOrNull(cam) ?: return
            // sin enlace por ahora: se salta al tiro (sigue en la lista con su número, en rojo)
            if (camara.sinEnlace || camara.fuentes.isEmpty()) {
                paginaAlternativa = null; probandoPagina = true
                handler.post { fallo("sin enlace por ahora (se está buscando uno nuevo)") }
                return
            }
            val f = camara.fuentes[fuente.coerceIn(0, camara.fuentes.size - 1)]
            listo = false
            probandoPagina = false
            paginaAlternativa = null
            val g = ++gen
            resolucion = ""; formato = ""; saltos = 0; ultT = -1L
            original = ""
            if (f !is Fuente.Hls) soltarExo()

            when (f) {
                is Fuente.VideoYouTube -> {
                    paginaAlternativa = "https://www.youtube.com/watch?v=" + f.id
                    if (usaPlanB(camara)) { probandoPagina = true; cargarWeb(paginaAlternativa!!) }
                    else cargarReproductor("playVideo('${f.id}')")
                }
                is Fuente.CanalYouTube -> {
                    paginaAlternativa = "https://www.youtube.com/channel/" + f.id + "/live"
                    cargarReproductor("playChannel('${f.id}')")
                }
                is Fuente.BusquedaCanal -> thread {
                    val id = BuscadorEnVivo.buscar(f.canal, f.palabra)
                    handler.post {
                        if (g != gen) return@post
                        if (id != null) {
                            paginaAlternativa = "https://www.youtube.com/watch?v=" + id
                            if (usaPlanB(camara)) { probandoPagina = true; cargarWeb(paginaAlternativa!!) }
                            else cargarReproductor("playVideo('$id')")
                        } else {
                            fallo("no está transmitiendo ahora")
                        }
                    }
                }
                is Fuente.Web -> cargarWeb(f.url)
                is Fuente.Hls -> cargarHlsNativo(f.url, g)
            }
            vigilar(g)
        }

        /** Si en un rato no empieza a reproducirse, probamos el plan B, la siguiente fuente o la siguiente cámara. */
        private fun vigilar(g: Int, intentos: Int = 0) {
            handler.postDelayed({
                if (g != gen || listo) return@postDelayed
                // si está pasando un anuncio, se le da más tiempo (hasta ~1 minuto)
                if (enAnuncio() && intentos < 2) vigilar(g, intentos + 1) else fallo("no respondió a tiempo")
            }, ESPERA_ARRANQUE_MS)
        }

        /** Momento hasta el que se considera que este reproductor está en un anuncio de YouTube. */
        var anuncioHasta = 0L
        /** Desde cuándo está pasando el anuncio actual (para no esperar más de 30 s). */
        var anuncioDesde = 0L
        fun enAnuncio() = System.currentTimeMillis() < anuncioHasta

        /** Está mostrando una página (plan B de YouTube, IPCamLive, HLS) en vez del reproductor incrustado. */
        fun enPagina() = modoWeb

        private fun cargarWeb(url: String) {
            modoWeb = true
            prepararSilencio()
            // En la página de YouTube nos presentamos como computador, para que no elija la calidad de celular.
            web.settings.userAgentString =
                // la página de YouTube (plan B) como computador: en modo celular entrega muy baja calidad
                // …pero solo con "YouTube como Windows": en modo Android el equipo se presenta como Android, y si la
                // página dice ser computador YouTube nota que no calza y corta el video cada cierto rato
                if (url.contains("youtube.com/") && !youTubeComoAndroid()) uaEscritorio() else WebSettings.getDefaultUserAgent(this@MainActivity)
            pedirCalidadPagina(url.contains("youtube.com/"))
            web.loadUrl(url)
        }

        /**
         * Transmisión directa (.m3u8): una página mínima con hls.js. Se carga con la dirección del propio
         * servidor como base, así el navegador lo trata como del mismo sitio (sirve también si es http).
         */
        private fun cargarHls(url: String) {
            modoWeb = true
            prepararSilencio()
            web.settings.userAgentString = WebSettings.getDefaultUserAgent(this@MainActivity)
            val base = Regex("^(https?://[^/]+/)").find(url)?.value ?: url
            val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<style>html,body{margin:0;background:#000;height:100%;overflow:hidden}video{width:100vw;height:100vh;object-fit:cover}</style>
<script src="https://cdn.jsdelivr.net/npm/hls.js@1.5.17/dist/hls.min.js"></script></head><body>
<video id="v" autoplay muted playsinline></video>
<script>
var v=document.getElementById('v'),src=${org.json.JSONObject.quote(url)};
function nativo(){v.src=src;v.play().catch(function(){});}
if(window.Hls&&Hls.isSupported()){var h=new Hls({liveSyncDurationCount:3,maxBufferLength:10});
h.loadSource(src);h.attachMedia(v);h.on(Hls.Events.MANIFEST_PARSED,function(){v.play().catch(function(){});});
h.on(Hls.Events.ERROR,function(e,d){if(d.fatal){if(d.type===Hls.ErrorTypes.NETWORK_ERROR)h.startLoad();else if(d.type===Hls.ErrorTypes.MEDIA_ERROR)h.recoverMediaError();}});}
else nativo();
</script></body></html>"""
            web.loadDataWithBaseURL(base, html, "text/html", "utf-8", null)
        }

        /** También en las "pistas" que el navegador manda a los servidores (Sec-CH-UA-Platform). */
        private fun comoWindows() {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return
            runCatching {
                // la MISMA versión de Chrome que trae el navegador interno de esta Shield: si se dice una versión
                // vieja (antes 124) y el motor es otro, YouTube lo nota y en algunas Shield corta la imagen
                val full = versionChrome(); val mayor = full.substringBefore('.')
                val marcas = listOf("Chromium", "Google Chrome", "Not_A Brand").map {
                    val m = if (it == "Not_A Brand") "24" else mayor
                    androidx.webkit.UserAgentMetadata.BrandVersion.Builder()
                        .setBrand(it).setMajorVersion(m).setFullVersion(if (it == "Not_A Brand") "24.0.0.0" else full).build()
                }
                androidx.webkit.WebSettingsCompat.setUserAgentMetadata(web.settings,
                    androidx.webkit.UserAgentMetadata.Builder()
                        .setBrandVersionList(marcas).setFullVersion(full)
                        .setPlatform("Windows").setPlatformVersion("15.0.0")
                        .setArchitecture("x86").setBitness(64).setMobile(false).setModel("")
                        .build())
            }
        }

        private fun cargarReproductor(llamada: String) {
            modoWeb = false
            prepararSilencio()
            // Android por defecto (misma calidad, sin cortes). "Computador" queda como opción del menú.
            if (youTubeComoAndroid()) {
                web.settings.userAgentString = WebSettings.getDefaultUserAgent(this@MainActivity)
            } else {
                web.settings.userAgentString = uaEscritorio()
                comoWindows()
            }
            val tope = if (liviana && calidadDe(cam) != "480") "720" else calidadDe(cam)
            prepararCalidad(tope)
            val config = "<script>window.CFG={mute:$silenciado,calidad:'$tope',ajuste:'$ajuste'};</script>"
            val html = plantillaReproductor
                .replace("<head>", "<head>$config")
                .replace("</body>", "<script>$llamada;</script></body>")
            web.loadDataWithBaseURL(ORIGEN, html, "text/html", "utf-8", null)
            // canal dueño del video pedido: si YouTube muestra la transmisión de OTRO canal (pasa cuando la
            // original terminó), el reproductor lo detecta y la cámara se salta
            Regex("playVideo\\('([A-Za-z0-9_-]{11})'\\)").find(llamada)?.groupValues?.get(1)?.let { id ->
                val g = gen
                thread {
                    val autor = autorDe(id) ?: return@thread
                    handler.post {
                        if (g != gen) return@post
                        web.evaluateJavascript("window.CFG && (window.CFG.autor = ${org.json.JSONObject.quote(autor)});", null)
                    }
                }
            }
        }

        fun fallo(motivo: String) {
            val camara = camaras.getOrNull(cam) ?: return
            val g = ++gen // invalida avisos pendientes de esta fuente
            listo = false

            // Plan B: si el reproductor incrustado de YouTube no sirve, abrimos la página móvil de YouTube.
            val alternativa = paginaAlternativa
            // si el enlace es una grabación u otra transmisión, la página de YouTube mostraría lo mismo:
            // no se abre el plan B, se pasa directo al siguiente enlace de la cámara
            val enlaceMalo = motivo.contains("grabación") || motivo.contains("otra transmisión")
            if (!probandoPagina && alternativa != null && !enlaceMalo) {
                probandoPagina = true
                // se anota y se recuerda: las próximas veces esta cámara parte directo en la página, sin
                // pasar de nuevo por el reproductor incrustado (antes saltaba entre uno y otro, con negro)
                // abrir la página de YouTube (el dueño no permite verla fuera) no es una falla: no se anota
                // se recuerda solo si el reproductor incrustado no está permitido; si solo tardó en cargar
                // (equipo lento, calidad alta), la próxima vez se vuelve a probar el reproductor normal
                if (motivo.contains("no permite") || motivo.contains("bloqueó")) recordarPlanB(camara)
                cargarWeb(alternativa)
                vigilar(g)
                return
            }
            // si la página falla una vez (lenta, sin señal) el recuerdo se mantiene: la próxima vez se vuelve a
            // probar la página, no el reproductor incrustado (que esta cámara no permite)
            (camara.fuentes.getOrNull(fuente) as? Fuente.BusquedaCanal)?.let {
                BuscadorEnVivo.olvidar(it.canal, it.palabra)
            }
            if (fuente + 1 < camara.fuentes.size) {
                fuente++
                cargarFuente()
                return
            }
            camaraFallida(this, motivo)
        }

        fun empezo() {
            if (listo || cam < 0) return
            listo = true
            desde = System.currentTimeMillis()
            camaraLista(this)
        }
    }

    private inner class Puente(private val slot: Slot) {
        @JavascriptInterface
        fun sinHdr(): Boolean = !hdrPermitido()

        @JavascriptInterface
        fun onState(estado: String) {
            handler.post {
                when (estado) {
                    "1" -> slot.empezo()
                    "0" -> if (slot.cam >= 0) slot.fallo("la transmisión terminó")
                    "3" -> if (slot.listo && slot === activo) registrarTrabon()
                }
            }
        }

        @JavascriptInterface
        fun onGrabacion(v: String) { handler.post { if (slot.cam >= 0) slot.fallo("no está en vivo (es una grabación)") } }

        @JavascriptInterface
        fun onOtra(v: String) { handler.post { if (slot.cam >= 0) slot.fallo("YouTube muestra otra transmisión") } }

        @JavascriptInterface
        fun onCorte(v: String) {
            handler.post {
                if (slot !== activo || slot.cam < 0 || !slot.listo) return@post
                val ms = v.substringBefore('|').toLongOrNull() ?: 0L
                val motivo = v.substringAfter('|', "corte")
                registrarCorte(slot.cam, ms, motivo)
                // en modo Windows, si YouTube detiene el video y hay que reiniciarlo 2 veces en pocos minutos,
                // esta Shield pasa sola a modo Android (en algunas Shield YouTube corta el disfraz cada minuto)
                if (!youTubeComoAndroid() && motivo.contains("reinició")) {
                    val ahora = System.currentTimeMillis()
                    reiniciosWindows = reiniciosWindows.filter { ahora - it < 5 * 60_000L } + ahora
                    if (reiniciosWindows.size >= 2) {
                        reiniciosWindows = emptyList()
                        prefs.edit().putString("yt_como2", "android").apply()
                        registrarFalla("YouTube como Windows se cortaba en esta Shield: se pasó a Android")
                        mostrarAviso("YouTube como Android (Windows se cortaba en esta Shield)", 8000)
                        if (activo.cam >= 0) mostrarCamara(activo.cam)
                    }
                }
            }
        }

        @JavascriptInterface
        fun onCongelada(v: String) { handler.post { if (slot.cam >= 0) slot.fallo("transmisión congelada") } }

        @JavascriptInterface
        fun onCalidad(q: String) {
            handler.post {
                ponerResolucion(slot, q)
                // la cámara en pantalla que ya recibe imagen real se muestra sin esperar a YouTube; la precarga
                // sí espera su confirmación, para no entrar a medio acomodar (más chica o en negro)
                // en la página de YouTube (plan B, para las que no se pueden incrustar) no hay otra confirmación:
                // la imagen real basta, también para la precarga
                if (q.startsWith("R") && (slot === activo || slot.enPagina()) && slot.cam >= 0 && !slot.listo) slot.empezo()
            }
        }

        /** Hay un anuncio: no hacemos nada, la cámara se marca lista cuando empiece la transmisión. */
        @JavascriptInterface
        fun onAnuncio(valor: String) {
            handler.post {
                if (slot.anuncioDesde == 0L || System.currentTimeMillis() > slot.anuncioHasta + 5000) slot.anuncioDesde = System.currentTimeMillis()
                slot.anuncioHasta = System.currentTimeMillis() + 3500
                if (slot === activo && !slot.listo) mostrarEstado("Esperando que termine un anuncio de YouTube…")
            }
        }

        @JavascriptInterface
        fun onError(codigo: String) {
            val motivo = when (codigo) {
                "2" -> "dirección inválida"
                "5" -> "error del reproductor"
                "100" -> "el video ya no existe"
                "101", "150" -> "el dueño no permite verla fuera de YouTube"
                "152", "153" -> "YouTube bloqueó el reproductor"
                else -> "error $codigo de YouTube"
            }
            handler.post {
                // un error tardío del reproductor incrustado no debe cortar el plan B (la página de YouTube)
                if (!slot.listo && slot.cam >= 0 && !slot.enPagina()) slot.fallo(motivo)
            }
        }
    }

    // ---------------------------------------------------------------- lista de cámaras

    /** true = se están viendo las cámaras del mundo; false = las de Chile. */
    private var mundo: Boolean
        get() = prefs.getBoolean("mundo", false)
        set(v) { prefs.edit().putBoolean("mundo", v).apply() }

    private var camarasChile: List<Camara> = emptyList()
    private var camarasMundo: List<Camara> = emptyList()

    /** Cada lista recuerda en qué cámara quedó. */
    private val claveUltima get() = if (mundo) "ultima_mundo" else "ultima"

    private fun aplicarLista(lista: Lista) {
        camarasChile = lista.camaras
        radios = lista.radios.ifEmpty { RADIOS_POR_DEFECTO }
        if (!mundo) camaras = camarasChile
    }

    private fun aplicarMundo(lista: Lista) {
        camarasMundo = lista.camaras
        if (mundo) camaras = camarasMundo
    }

    private fun cargarListaLocal(): Lista {
        prefs.getString("lista_remota", null)?.let { cache ->
            runCatching { ListaCamaras.parsear(cache) }.getOrNull()
                ?.takeIf { it.camaras.isNotEmpty() }?.let { return it }
        }
        return runCatching {
            ListaCamaras.parsear(assets.open("camaras.json").bufferedReader().use { it.readText() })
        }.getOrDefault(Lista(emptyList(), RADIOS_POR_DEFECTO))
    }

    private fun cargarMundoLocal(): Lista {
        prefs.getString("lista_mundo_remota", null)?.let { cache ->
            runCatching { ListaCamaras.parsear(cache) }.getOrNull()?.let { return it }
        }
        return runCatching {
            ListaCamaras.parsear(assets.open("mundo.json").bufferedReader().use { it.readText() })
        }.getOrDefault(Lista(emptyList(), emptyList()))
    }

    /** Pasa de las cámaras de Chile a las del mundo, o al revés. */
    private fun cambiarModo() {
        mundo = !mundo
        camaras = if (mundo) camarasMundo else camarasChile
        val titulo = if (mundo) "🌍 Cámaras del mundo" else "🇨🇱 Cámaras de Chile"
        if (camaras.isEmpty()) {
            handler.removeCallbacks(rotar)
            cambioPendiente = false
            transicion++
            activo.detener()
            reserva.detener()
            mostrarFondo()
            txtNombre.text = titulo
            textosRotulo.layoutParams = (textosRotulo.layoutParams as LinearLayout.LayoutParams).apply { width = LinearLayout.LayoutParams.WRAP_CONTENT }
            txtRegion.visibility = View.GONE
            txtNumero.visibility = View.GONE
            avisoHasta = 0
            mostrarEstado("Esta lista todavía no tiene cámaras. Agrégalas en GitHub (lista/" +
                (if (mundo) "mundo" else "camaras") + ".json)")
            return
        }
        mostrarAviso("$titulo (${camaras.size})")
        mostrarCamara(prefs.getInt(claveUltima, 0).coerceIn(0, camaras.size - 1))
    }

    /** Descarga las listas publicadas en GitHub, para poder editarlas sin reinstalar la app. */
    private fun actualizarListaRemota(avisar: Boolean = false) {
        reiniciarMarcas()   // lista nueva: todas vuelven a partir en verde y se prueban de verdad
        if (avisar && BuildConfig.URL_LISTA.isNotBlank()) mostrarAviso("🔄 Actualizando lista de cámaras…")
        descargarLista(BuildConfig.URL_LISTA, "lista_remota", esMundo = false, avisar = avisar && !mundo)
        descargarLista(BuildConfig.URL_MUNDO, "lista_mundo_remota", esMundo = true, avisar = avisar && mundo)
        descargarInforme()
    }

    /** Lee el informe diario (lista/estado.json) y marca sin señal las cámaras que GitHub vio caídas. */
    /** Baja un archivo de la lista SIN la copia de 5 minutos de raw.githubusercontent.com: primero por la API de
     *  GitHub (siempre la última versión) y, si falla (sin internet, límite de consultas), por la dirección de siempre. */
    private fun bajarListaFresca(urlRaw: String): String? {
        fun bajar(u: String, api: Boolean): String? = runCatching {
            val con = URL(u).openConnection() as HttpURLConnection
            con.connectTimeout = 8000
            con.readTimeout = 8000
            con.useCaches = false
            if (api) {
                con.setRequestProperty("Accept", "application/vnd.github.raw")
                con.setRequestProperty("User-Agent", "SrPlex-EnVivo")
            }
            try {
                if (con.responseCode != 200) null else con.inputStream.bufferedReader().use { it.readText() }
            } finally { con.disconnect() }
        }.getOrNull()
        val m = Regex("^https://raw\\.githubusercontent\\.com/([^/]+/[^/]+)/([^/]+)/(.+)$").find(urlRaw)
        if (m != null) {
            val (repo, rama, ruta) = m.destructured
            bajar("https://api.github.com/repos/$repo/contents/$ruta?ref=$rama&t=${System.currentTimeMillis()}", true)?.let { return it }
        }
        return bajar("$urlRaw?t=${System.currentTimeMillis()}", false)
    }

    private fun descargarInforme() {
        val url = BuildConfig.URL_LISTA.replace("camaras.json", "estado.json")
        if (url.isBlank() || !url.endsWith("estado.json")) return
        thread {
            val caidas = runCatching {
                val texto = bajarListaFresca(url) ?: return@runCatching emptyList<String>()
                val raiz = org.json.JSONObject(texto)
                val listas = raiz.optJSONObject("listas") ?: return@runCatching emptyList<String>()
                val nombres = mutableListOf<String>()
                for (clave in listas.keys()) {
                    val arr = listas.optJSONArray(clave) ?: continue
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        if (o.optBoolean("caida", false)) nombres += o.optString("nombre")
                    }
                }
                nombres
            }.getOrDefault(emptyList())
            // Ya no se marcan en rojo al partir: el informe de GitHub a veces se equivoca (YouTube no le deja
            // revisar). Cada cámara se prueba de verdad en la primera pasada y solo ahí queda en rojo si falla.
            if (caidas.isNotEmpty()) android.util.Log.i("ChileEnVivo", "Informe diario: ${caidas.size} caídas (solo informativo)")
        }
    }

    private fun descargarLista(url: String, clave: String, esMundo: Boolean, avisar: Boolean) {
        if (url.isBlank()) {
            if (avisar) mostrarAviso("Esta versión no tiene lista en línea")
            return
        }
        thread {
            val texto = bajarListaFresca(url)
            val nueva = texto?.let { runCatching { ListaCamaras.parsear(it) }.getOrNull() }
            handler.post {
                if (nueva == null || (!esMundo && nueva.camaras.isEmpty())) {
                    if (avisar) mostrarAviso(
                        if (camaras.isNotEmpty()) "⚠ No se pudo actualizar la lista. Se usa la guardada (${camaras.size} cámaras)"
                        else "⚠ No se pudo descargar la lista de cámaras")
                    return@post
                }
                val cambio = prefs.getString(clave, null) != texto
                // qué cambió respecto de la lista que había (cámaras nuevas, quitadas o con enlace distinto)
                val antes = if (esMundo) camarasMundo else camarasChile
                val porNombre = antes.associateBy { it.nombre }
                val nuevas = nueva.camaras.filter { it.nombre !in porNombre }
                val quitadas = antes.filter { a -> nueva.camaras.none { it.nombre == a.nombre } }
                val cambiadas = nueva.camaras.filter { c -> porNombre[c.nombre]?.let { it.fuentes != c.fuentes } == true }
                val partes = mutableListOf<String>()
                fun numeros(l: List<Camara>) = l.joinToString(", ") { c -> "${nueva.camaras.indexOfFirst { it.nombre == c.nombre } + 1} «${c.nombre}»" }
                if (cambiadas.isNotEmpty()) partes += "enlace nuevo en " + numeros(cambiadas)
                if (nuevas.isNotEmpty()) partes += "nuevas: " + numeros(nuevas)
                if (quitadas.isNotEmpty()) partes += "quitadas: " + quitadas.joinToString(", ") { "«${it.nombre}»" }
                val ed = prefs.edit().putString(clave, texto)
                if (partes.isNotEmpty()) {
                    val hora = java.text.SimpleDateFormat("dd-MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
                    ed.putString("ultimo_cambio_" + clave, "$hora · " + partes.joinToString(" · "))
                }
                ed.apply()
                val visible = esMundo == mundo
                val estabaVacia = camaras.isEmpty()
                val nombreActual = camaras.getOrNull(activo.cam)?.nombre
                if (esMundo) aplicarMundo(nueva) else aplicarLista(nueva)
                if (!visible) return@post
                if (avisar) mostrarAviso(
                    if (partes.isNotEmpty()) "✓ Lista actualizada (${nueva.camaras.size} cámaras): " + partes.joinToString(" · ")
                    else "✓ Sin cambios (${nueva.camaras.size} cámaras)" +
                        (prefs.getString("ultimo_cambio_" + clave, null)?.let { ". Último cambio: $it" } ?: ""))
                if (camaras.isEmpty()) return@post
                val nuevoIndice = camaras.indexOfFirst { it.nombre == nombreActual }
                if (estabaVacia || nuevoIndice < 0) {
                    mostrarCamara(0)
                } else {
                    // si cambió el enlace de la cámara que se está viendo, se vuelve a cargar con el nuevo
                    if (cambiadas.any { it.nombre == nombreActual }) { mostrarCamara(nuevoIndice); return@post }
                    // La cámara visible sigue igual; solo se corrige su posición y se rehace la precarga.
                    activo.cam = nuevoIndice
                    reserva.detener()
                    if (activo.listo) programarPrecarga()
                }
            }
        }
    }
}
