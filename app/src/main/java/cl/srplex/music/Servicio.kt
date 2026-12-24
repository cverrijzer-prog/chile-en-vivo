package cl.srplex.music

import android.content.Context
import android.content.Intent
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/**
 * Mantiene la música sonando aunque la app quede atrás o se apague la pantalla,
 * y conecta los botones ⏯ ⏭ ⏮ del control y el «Reproduciendo» de Google TV.
 */
class Servicio : MediaSessionService() {
    private var sesion: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        val base = Motor.player(this)
        // ⏭ y ⏮ los resuelve la cola de la página
        val jugador = object : ForwardingPlayer(base) {
            override fun getAvailableCommands(): Player.Commands = super.getAvailableCommands().buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT).add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM).add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM).build()
            override fun isCommandAvailable(c: Int) = c in setOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) || super.isCommandAvailable(c)
            override fun seekToNext() { Motor.alSiguiente?.invoke() }
            override fun seekToNextMediaItem() { Motor.alSiguiente?.invoke() }
            override fun seekToPrevious() { Motor.alAnterior?.invoke() }
            override fun seekToPreviousMediaItem() { Motor.alAnterior?.invoke() }
        }
        sesion = MediaSession.Builder(this, jugador).build()
    }

    override fun onGetSession(info: MediaSession.ControllerInfo): MediaSession? = sesion

    override fun onTaskRemoved(rootIntent: Intent?) {
        // si se cierra la app desde «recientes» y no está sonando, se apaga todo
        val p = sesion?.player
        if (p == null || !p.playWhenReady) stopSelf()
    }

    override fun onDestroy() {
        sesion?.run { release(); sesion = null }
        super.onDestroy()
    }

    companion object {
        private var iniciado = false
        fun asegurar(ctx: Context) {
            if (iniciado) return
            iniciado = true
            ctx.startService(Intent(ctx, Servicio::class.java))
        }
    }
}
