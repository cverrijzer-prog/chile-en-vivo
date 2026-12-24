package cl.camaras.envivo

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Busca en GitHub (Releases → "ultima") si hay una versión más nueva de la app,
 * la descarga y abre el instalador de Android.
 */
object Actualizador {

    data class Version(val numero: Int, val nombre: String, val urlApk: String)

    /** Nombre visible de una compilación: 1.N antes de la versión 2; después 2.0, 2.1, … */
    fun nombreDe(n: Int): String = if (n >= BuildConfig.BASE_V2) "2.${n - BuildConfig.BASE_V2}" else "1.$n"

    /** Versión visible de una publicación: la que viene en su título («… v3.0 (compilación v1.N)»). */
    fun visible(v: Version): String =
        Regex("""v(\d+\.\d+) \(""").find(v.nombre)?.groupValues?.get(1) ?: nombreDe(v.numero)

    /** Número de la versión instalada (es el número de compilación de GitHub). */
    val versionActual: Int get() = BuildConfig.VERSION_CODE

    /** Consulta GitHub. Hace conexión de red: llamar fuera del hilo principal. */
    fun buscar(): Version? {
        if (BuildConfig.REPO.isBlank()) return null
        // Primero un archivo chico junto al APK: no cuenta para el límite de consultas de GitHub.
        runCatching {
            val base = "https://github.com/${BuildConfig.REPO}/releases/download/ultima/"
            val con = URL(base + "version3.txt?t=" + System.currentTimeMillis()).openConnection() as HttpURLConnection
            con.connectTimeout = 10_000; con.readTimeout = 10_000
            con.setRequestProperty("User-Agent", "ChileEnVivo")
            val texto = try { con.inputStream.bufferedReader().use { it.readText() } } finally { con.disconnect() }
            // «N V» (desde la v3.0); las versiones anteriores solo traían N
            val partes = texto.trim().split(Regex("\\s+"))
            val n = partes[0].toInt()
            val v = partes.getOrNull(1) ?: nombreDe(n)
            return Version(n, "Sr. Plex En Vivo v$v (compilación v1.$n)", base + "ChileEnVivo.apk")
        }
        val con = URL("https://api.github.com/repos/${BuildConfig.REPO}/releases/tags/ultima")
            .openConnection() as HttpURLConnection
        con.connectTimeout = 10_000
        con.readTimeout = 10_000
        con.setRequestProperty("Accept", "application/vnd.github+json")
        con.setRequestProperty("User-Agent", "ChileEnVivo")
        val texto = try { con.inputStream.bufferedReader().use { it.readText() } } finally { con.disconnect() }
        val json = JSONObject(texto)
        val nombre = json.optString("name")
        val numero = Regex("""v1\.(\d+)""").find(nombre)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name").endsWith(".apk")) {
                return Version(numero, nombre, a.optString("browser_download_url"))
            }
        }
        return null
    }

    /** Descarga el APK al caché. [progreso] recibe 0–100. Llamar fuera del hilo principal. */
    fun descargar(actividad: Activity, url: String, progreso: (Int) -> Unit): File {
        val destino = File(actividad.cacheDir, "ChileEnVivo-nueva.apk")
        var direccion = url
        var con: HttpURLConnection
        var saltos = 0
        while (true) { // GitHub redirige a su servidor de archivos
            con = URL(direccion).openConnection() as HttpURLConnection
            con.instanceFollowRedirects = false
            con.connectTimeout = 15_000
            con.readTimeout = 30_000
            con.setRequestProperty("User-Agent", "ChileEnVivo")
            val codigo = con.responseCode
            if (codigo in 300..399 && saltos < 5) {
                direccion = con.getHeaderField("Location")
                con.disconnect()
                saltos++
                continue
            }
            if (codigo != 200) throw IllegalStateException("respuesta $codigo")
            break
        }
        val total = con.contentLength
        con.inputStream.use { entrada ->
            destino.outputStream().use { salida ->
                val buf = ByteArray(64 * 1024)
                var leido = 0L
                var ultimo = -1
                while (true) {
                    val n = entrada.read(buf)
                    if (n < 0) break
                    salida.write(buf, 0, n)
                    leido += n
                    if (total > 0) {
                        val p = (leido * 100 / total).toInt()
                        if (p != ultimo) { ultimo = p; progreso(p) }
                    }
                }
            }
        }
        con.disconnect()
        return destino
    }

    /** ¿Android permite que esta app instale otras? (Android 8 en adelante pide permiso). */
    fun puedeInstalar(actividad: Activity): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || actividad.packageManager.canRequestPackageInstalls()

    fun pedirPermiso(actividad: Activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            actividad.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + actividad.packageName))
            )
        }
    }

    /**
     * Instala con el instalador de paquetes de Android (sesión). Es más confiable que pasarle el
     * archivo al instalador: en la Shield, eso a veces no abría nada la primera vez.
     * Si falla, se usa la forma antigua.
     */
    fun instalar(actividad: Activity, apk: File) {
        try {
            instalarConSesion(actividad, apk)
        } catch (e: Exception) {
            instalarConArchivo(actividad, apk)
        }
    }

    private fun instalarConSesion(actividad: Activity, apk: File) {
        val instalador = actividad.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(actividad.packageName)
        val id = instalador.createSession(params)
        instalador.openSession(id).use { sesion ->
            sesion.openWrite("chile-en-vivo.apk", 0, apk.length()).use { salida ->
                apk.inputStream().use { it.copyTo(salida) }
                sesion.fsync(salida)
            }
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags = flags or PendingIntent.FLAG_MUTABLE
            val aviso = PendingIntent.getBroadcast(
                actividad, id, Intent(actividad, ResultadoInstalacion::class.java), flags
            )
            sesion.commit(aviso.intentSender)
        }
    }

    private fun instalarConArchivo(actividad: Activity, apk: File) {
        val uri = FileProvider.getUriForFile(actividad, actividad.packageName + ".archivos", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        actividad.startActivity(intent)
    }
}

/** Recibe la respuesta de Android: cuando pide confirmación, abre la pantalla de "Instalar". */
class ResultadoInstalacion : BroadcastReceiver() {
    override fun onReceive(contexto: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmar = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                contexto.startActivity(confirmar)
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error desconocido"
                android.widget.Toast.makeText(contexto, "No se pudo instalar: $msg", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}
