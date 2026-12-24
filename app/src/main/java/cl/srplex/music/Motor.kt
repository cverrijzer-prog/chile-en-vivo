package cl.srplex.music

import android.content.Context
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * El reproductor de la app (ExoPlayer). La página manda «toca esto» y el motor avisa a la página
 * cómo va (tiempo, pausa, fin) para que ella lleve la cola, el historial y «seguir escuchando».
 */
object Motor {
    private var player: ExoPlayer? = null
    private val principal = Handler(Looper.getMainLooper())
    private val http = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setUserAgent("SrPlexMusicTV/" + BuildConfig.VERSION_NAME)
        .setConnectTimeoutMs(15_000).setReadTimeoutMs(60_000)

    /** La página recibe: {e:"estado"|"fin"|"error", ...}. */
    var aviso: ((JSONObject) -> Unit)? = null
    /** Botones ⏭ ⏮ del control cuando la app está atrás (los maneja la cola de la página). */
    var alSiguiente: (() -> Unit)? = null
    var alAnterior: (() -> Unit)? = null

    private var eq: Equalizer? = null
    private var refuerzo: LoudnessEnhancer? = null
    private var sonido = JSONObject()
    private var volumen = 1f
    private var cargando = false

    fun player(ctx: Context): ExoPlayer {
        player?.let { return it }
        val p = ExoPlayer.Builder(ctx.applicationContext)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(ctx.applicationContext, http)))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) {
                cargando = s == Player.STATE_BUFFERING
                if (s == Player.STATE_ENDED) avisar(JSONObject().put("e", "fin"))
                avisarEstado()
            }
            override fun onIsPlayingChanged(t: Boolean) = avisarEstado()
            override fun onPlayerError(error: PlaybackException) {
                avisar(JSONObject().put("e", "error").put("m", error.errorCodeName))
            }
            override fun onAudioSessionIdChanged(id: Int) = prepararEfectos(id)
        })
        player = p
        principal.post(object : Runnable {   // mientras suena, avisa el tiempo 2 veces por segundo
            override fun run() {
                if (p.isPlaying) avisarEstado()
                principal.postDelayed(this, 500)
            }
        })
        return p
    }

    fun tocar(ctx: Context, url: String, cookie: String, titulo: String, artista: String, imagen: String, desde: Double) {
        val p = player(ctx)
        http.setDefaultRequestProperties(if (cookie.isNotBlank()) mapOf("Cookie" to cookie) else emptyMap())
        val meta = MediaMetadata.Builder().setTitle(titulo).setArtist(artista)
            .apply { if (imagen.isNotBlank()) setArtworkUri(Uri.parse(imagen)) }.build()
        p.setMediaItem(MediaItem.Builder().setUri(url).setMediaMetadata(meta).build(), (desde * 1000).toLong())
        p.prepare()
        p.play()
        Servicio.asegurar(ctx)
    }

    fun pausar() { player?.pause() }
    fun seguir() { player?.play() }
    fun irA(seg: Double) { player?.seekTo((seg * 1000).toLong()) }
    fun detener() { player?.stop() }
    fun volumen(v: Double) { volumen = v.toFloat().coerceIn(0f, 1f); player?.volume = volumen }

    fun estado(): JSONObject {
        val p = player ?: return JSONObject().put("e", "estado").put("pausado", true)
        val d = p.duration
        return JSONObject().put("e", "estado")
            .put("pausado", !p.playWhenReady)
            .put("cargando", cargando)
            .put("t", p.currentPosition / 1000.0)
            .put("d", if (d == C.TIME_UNSET || d < 0) 0.0 else d / 1000.0)
    }

    private fun avisarEstado() = avisar(estado())
    private fun avisar(j: JSONObject) { principal.post { aviso?.invoke(j) } }

    // ───────── Ecualizador y refuerzo (los mismos ajustes de la página) ─────────
    private val bandas = intArrayOf(32, 64, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

    fun aplicarSonido(json: String) {
        sonido = runCatching { JSONObject(json) }.getOrDefault(JSONObject())
        volumen(sonido.optDouble("volumen", 1.0))
        player?.audioSessionId?.let { prepararEfectos(it) }
    }

    private fun prepararEfectos(sesion: Int) {
        if (sesion == C.AUDIO_SESSION_ID_UNSET) return
        val curva = sonido.optJSONArray("curva")
        runCatching {
            if (eq == null) eq = Equalizer(0, sesion)
            val e = eq!!
            val (minNivel, maxNivel) = e.bandLevelRange.let { it[0].toInt() to it[1].toInt() }
            val plano = curva == null || (0 until curva.length()).all { curva.optDouble(it) == 0.0 }
            e.enabled = !plano
            if (!plano) for (b in 0 until e.numberOfBands) {
                val f = e.getCenterFreq(b.toShort()) / 1000.0   // en Hz
                val db = interpolar(curva!!, f)
                e.setBandLevel(b.toShort(), (db * 100).roundToInt().coerceIn(minNivel, maxNivel).toShort())
            }
        }
        runCatching {
            if (refuerzo == null) refuerzo = LoudnessEnhancer(sesion)
            val r = sonido.optDouble("refuerzo", 1.0) * (if (sonido.optBoolean("parejo")) 1.3 else 1.0)
            val mb = if (r > 1) (2000 * log10(r)).roundToInt() else 0   // +200 % ≈ +9,5 dB
            refuerzo!!.setTargetGain(mb)
            refuerzo!!.enabled = mb > 0
        }
    }

    private fun interpolar(curva: org.json.JSONArray, f: Double): Double {
        if (f <= bandas.first()) return curva.optDouble(0)
        if (f >= bandas.last()) return curva.optDouble(bandas.size - 1)
        for (i in 0 until bandas.size - 1) {
            if (f in bandas[i].toDouble()..bandas[i + 1].toDouble()) {
                val t = (ln(f) - ln(bandas[i].toDouble())) / (ln(bandas[i + 1].toDouble()) - ln(bandas[i].toDouble()))
                return curva.optDouble(i) * (1 - t) + curva.optDouble(i + 1) * t
            }
        }
        return 0.0
    }

    @Suppress("unused") private fun limitar(v: Double) = max(-12.0, min(12.0, v))
}
