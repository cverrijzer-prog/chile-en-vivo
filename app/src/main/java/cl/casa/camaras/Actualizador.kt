package cl.casa.camaras

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Busca en GitHub (Releases → "casa") si hay una versión más nueva de la app,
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
        val con = URL("https://api.github.com/repos/${BuildConfig.REPO}/releases/tags/casa")
            .openConnection() as HttpURLConnection
        con.connectTimeout = 10_000
        con.readTimeout = 10_000
        con.setRequestProperty("Accept", "application/vnd.github+json")
        con.setRequestProperty("User-Agent", "CrisCamarasCasa")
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
        val destino = File(actividad.cacheDir, "CamarasCasa-nueva.apk")
        var direccion = url
        var con: HttpURLConnection
        var saltos = 0
        while (true) { // GitHub redirige a su servidor de archivos
            con = URL(direccion).openConnection() as HttpURLConnection
            con.instanceFollowRedirects = false
            con.connectTimeout = 15_000
            con.readTimeout = 30_000
            con.setRequestProperty("User-Agent", "CrisCamarasCasa")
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

    /** Instala con el instalador de paquetes de Android: pide «Instalar» a la primera. */
    fun instalar(actividad: Activity, apk: File) {
        try {
            val instalador = actividad.packageManager.packageInstaller
            val params = android.content.pm.PackageInstaller.SessionParams(
                android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(actividad.packageName)
            val id = instalador.createSession(params)
            instalador.openSession(id).use { sesion ->
                sesion.openWrite("app.apk", 0, apk.length()).use { salida ->
                    apk.inputStream().use { it.copyTo(salida) }
                    sesion.fsync(salida)
                }
                var flags = android.app.PendingIntent.FLAG_UPDATE_CURRENT
                if (android.os.Build.VERSION.SDK_INT >= 31) flags = flags or android.app.PendingIntent.FLAG_MUTABLE
                val aviso = android.app.PendingIntent.getBroadcast(
                    actividad, id, Intent(actividad, ResultadoInstalacion::class.java), flags)
                sesion.commit(aviso.intentSender)
            }
        } catch (e: Exception) {
            val uri = FileProvider.getUriForFile(actividad, actividad.packageName + ".archivos", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            actividad.startActivity(intent)
        }
    }
}

class ResultadoInstalacion : android.content.BroadcastReceiver() {
    override fun onReceive(contexto: android.content.Context, intent: Intent) {
        when (intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, android.content.pm.PackageInstaller.STATUS_FAILURE)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmar = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                contexto.startActivity(confirmar)
            }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> Unit
            else -> android.widget.Toast.makeText(contexto, "No se pudo instalar: " +
                (intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error"), android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
