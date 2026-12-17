package cl.camaras.envivo

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * La música es de toda la app: sigue sonando al pasar entre Chile y el mundo,
 * y se apaga solo cuando se sale de la app.
 */
object RadioApp {

    private val handler = Handler(Looper.getMainLooper())
    private var reproductor: ExoPlayer? = null
    private var urlActual = ""
    private var pantallasAbiertas = 0
    private var contexto: Context? = null
    private var nombreActual = ""
    /** Desde cuándo la radio no está sonando (0 = está sonando). */
    private var calladaDesde = 0L

    /**
     * Guardián de la música: si la radio lleva 20 s sin sonar (se cortó la conexión, la emisora
     * cerró la transmisión o quedó pegada cargando), se vuelve a conectar desde cero.
     */
    private val guardian = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 5_000)
            val p = reproductor ?: return
            val ctx = contexto ?: return
            if (p.isPlaying) { calladaDesde = 0L; return }
            val ahora = System.currentTimeMillis()
            if (calladaDesde == 0L) { calladaDesde = ahora; return }
            if (ahora - calladaDesde >= 20_000) {
                calladaDesde = 0L
                iniciar(ctx, urlActual, nombreActual)
            }
        }
    }

    /** Aviso para mostrar en pantalla si la radio no conecta. */
    var alFallar: ((String) -> Unit)? = null

    /** URL guardada de la radio elegida (vacía = música apagada). */
    fun urlGuardada(ctx: Context): String =
        ctx.getSharedPreferences("ajustes", Context.MODE_PRIVATE).getString("radio", "") ?: ""

    /** Llamar en onStart de cada pantalla. */
    fun entrar(ctx: Context, nombre: String = "la radio") {
        pantallasAbiertas++
        handler.removeCallbacks(apagar)
        val url = urlGuardada(ctx)
        if (url.isEmpty()) { detener(); return }
        if (url != urlActual || reproductor == null) iniciar(ctx.applicationContext, url, nombre)
    }

    /** Llamar en onStop de cada pantalla. Si no queda ninguna abierta, la música se apaga. */
    fun salir() {
        pantallasAbiertas = (pantallasAbiertas - 1).coerceAtLeast(0)
        if (pantallasAbiertas == 0) handler.postDelayed(apagar, 1500)
    }

    /** Cambia de radio (o la apaga con url vacía) desde el menú. */
    fun cambiar(ctx: Context, url: String, nombre: String) {
        if (url.isEmpty()) detener() else iniciar(ctx.applicationContext, url, nombre)
    }

    private val apagar = Runnable { if (pantallasAbiertas == 0) detener() }

    @OptIn(UnstableApi::class)
    private fun iniciar(ctx: Context, url: String, nombre: String) {
        detener()
        val datos = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("ChileEnVivo/1.0 (Android TV)")
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
        val p = ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(datos))
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // el guardián la reconecta desde cero en unos segundos
                alFallar?.invoke("Se cortó $nombre. Reconectando…")
            }
            override fun onPlaybackStateChanged(estado: Int) {
                // la emisora cerró la conexión: sin esto la música quedaba detenida para siempre
                if (estado == Player.STATE_ENDED && reproductor === p) {
                    handler.post { if (reproductor === p) iniciar(ctx, url, nombre) }
                }
            }
        })
        p.setMediaItem(MediaItem.fromUri(url))
        p.volume = 1.0f // mismo volumen que la música de Sr. Plex Cámaras Casa
        p.prepare()
        p.play()
        reproductor = p
        urlActual = url
        nombreActual = nombre
        contexto = ctx
        calladaDesde = 0L
        handler.removeCallbacks(guardian)
        handler.postDelayed(guardian, 5_000)
    }

    private fun detener() {
        handler.removeCallbacks(guardian)
        reproductor?.release()
        reproductor = null
        urlActual = ""
    }
}
