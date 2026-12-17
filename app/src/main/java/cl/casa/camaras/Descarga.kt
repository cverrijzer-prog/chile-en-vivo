package cl.casa.camaras

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Descarga de lo grabado desde un NVR Hikvision por ISAPI (HTTP, con autenticación Digest).
 * La descarga llega más rápido que el tiempo real, lo que permite verla a 2x, 4x u 8x.
 */
class NvrIsapi(private val base: String, private val usuario: String, private val clave: String, private val utc: Boolean) {

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    /** POST con Digest (o Basic si el NVR lo pide). Devuelve la conexión ya abierta y con respuesta 200. */
    fun post(ruta: String, cuerpo: String, timeoutLectura: Int = 15000): HttpURLConnection {
        fun abrir(autorizacion: String?): HttpURLConnection =
            (URL(base + ruta).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 8000
                readTimeout = timeoutLectura
                setRequestProperty("Content-Type", "application/xml")
                if (autorizacion != null) setRequestProperty("Authorization", autorizacion)
                outputStream.use { it.write(cuerpo.toByteArray()) }
            }
        var c = abrir(null)
        if (c.responseCode == 401) {
            val desafio = c.getHeaderFields().entries.firstOrNull { it.key.equals("WWW-Authenticate", true) }?.value
                ?.firstOrNull { it.startsWith("Digest", true) }
                ?: c.getHeaderField("WWW-Authenticate").orEmpty()
            c.disconnect()
            val autorizacion = if (desafio.startsWith("Digest", true)) {
                fun valor(n: String) = Regex("""$n="?([^",]*)"?""").find(desafio)?.groupValues?.get(1).orEmpty()
                val realm = valor("realm"); val nonce = valor("nonce"); val opaque = valor("opaque")
                val qop = if (desafio.contains("auth")) "auth" else ""
                val nc = "00000001"; val cnonce = UUID.randomUUID().toString().replace("-", "").take(16)
                val ha1 = md5("$usuario:$realm:$clave"); val ha2 = md5("POST:$ruta")
                val resp = if (qop.isNotEmpty()) md5("$ha1:$nonce:$nc:$cnonce:$qop:$ha2") else md5("$ha1:$nonce:$ha2")
                buildString {
                    append("Digest username=\"$usuario\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$ruta\", response=\"$resp\"")
                    if (qop.isNotEmpty()) append(", qop=$qop, nc=$nc, cnonce=\"$cnonce\"")
                    if (opaque.isNotEmpty()) append(", opaque=\"$opaque\"")
                }
            } else "Basic " + android.util.Base64.encodeToString("$usuario:$clave".toByteArray(), android.util.Base64.NO_WRAP)
            c = abrir(autorizacion)
        }
        if (c.responseCode != 200) {
            val cod = c.responseCode
            c.disconnect()
            throw IllegalStateException(if (cod == 401 || cod == 403) "el NVR no aceptó el usuario para descargar (HTTP $cod)" else "el NVR respondió HTTP $cod")
        }
        return c
    }

    private fun formato(patron: String) = SimpleDateFormat(patron, Locale.US).apply { if (utc) timeZone = TimeZone.getTimeZone("UTC") }
    private fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /** El dato playbackURI que el NVR entrega en la búsqueda, ajustado para partir en [desde]. */
    private fun buscarUri(camara: Int, desde: Long, hasta: Long): String? {
        val f = formato("yyyy-MM-dd'T'HH:mm:ss'Z'")
        val cuerpo = """<?xml version="1.0" encoding="UTF-8"?><CMSearchDescription><searchID>${UUID.randomUUID()}</searchID>""" +
            """<trackList><trackID>${camara}01</trackID></trackList><timeSpanList><timeSpan><startTime>${f.format(Date(desde - 6 * 3_600_000L))}</startTime>""" +
            """<endTime>${f.format(Date(hasta))}</endTime></timeSpan></timeSpanList><maxResults>100</maxResults><searchResultPostion>0</searchResultPostion>""" +
            """<metadataList><metadataDescriptor>//recordType.meta.std-cgi.com</metadataDescriptor></metadataList></CMSearchDescription>"""
        val texto = post("/ISAPI/ContentMgmt/search", cuerpo).let { c -> c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }.also { c.disconnect() } }
        val uris = Regex("<playbackURI>([^<]+)</playbackURI>").findAll(texto).map {
            it.groupValues[1].replace("&amp;", "&")
        }.toList()
        val fUri = formato("yyyyMMdd'T'HHmmss'Z'")
        // el tramo que contiene [desde] (o el último antes)
        val elegido = uris.lastOrNull { u ->
            Regex("starttime=([0-9TZ]+)").find(u)?.groupValues?.get(1)?.let { runCatching { fUri.parse(it)?.time }.getOrNull() }?.let { it <= desde } == true
        } ?: uris.firstOrNull() ?: return null
        return elegido.replace(Regex("starttime=[0-9TZ]+"), "starttime=" + fUri.format(Date(desde)))
            .replace(Regex("endtime=[0-9TZ]+"), "endtime=" + fUri.format(Date(hasta)))
    }

    /** Abre la descarga de lo grabado de [camara] entre [desde] y [hasta]. */
    fun abrirDescarga(host: String, camara: Int, desde: Long, hasta: Long): InputStream {
        val f = formato("yyyyMMdd'T'HHmmss'Z'")
        val directa = "rtsp://$host/Streaming/tracks/${camara}01/?starttime=${f.format(Date(desde))}&endtime=${f.format(Date(hasta))}"
        fun pedir(uri: String): InputStream {
            val cuerpo = """<?xml version="1.0" encoding="UTF-8"?><downloadRequest version="1.0" xmlns="http://www.isapi.org/ver20/XMLSchema"><playbackURI>${xml(uri)}</playbackURI></downloadRequest>"""
            val c = post("/ISAPI/ContentMgmt/download", cuerpo, timeoutLectura = 30000)
            return c.inputStream
        }
        return try {
            pedir(directa)
        } catch (e: Exception) {
            // algunos NVR piden el nombre y tamaño del archivo: se buscan primero
            val uri = buscarUri(camara, desde, hasta) ?: throw IllegalStateException("no hay grabación a esa hora")
            pedir(uri)
        }
    }
}

/**
 * Servidor local (127.0.0.1) que entrega a VLC lo que va llegando de la descarga del NVR,
 * para reproducirlo apenas empieza a llegar.
 */
class ServidorDescarga(private val abrir: () -> InputStream) {
    private val servidor = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    @Volatile private var cerrado = false
    @Volatile var error: String? = null
    private val conexiones = mutableListOf<Socket>()
    private val abiertos = mutableListOf<InputStream>()
    val url = "http://127.0.0.1:${servidor.localPort}/grabacion.ps"

    init {
        thread(isDaemon = true) {
            while (!cerrado) {
                val s = runCatching { servidor.accept() }.getOrNull() ?: break
                synchronized(conexiones) { conexiones += s }
                thread(isDaemon = true) { atender(s) }
            }
        }
    }

    private fun atender(s: Socket) {
        try {
            val entrada = s.getInputStream().bufferedReader()
            while (true) { val l = entrada.readLine() ?: break; if (l.isEmpty()) break }
            val origen = try { abrir() } catch (e: Exception) {
                error = e.message ?: "no se pudo descargar"
                s.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            synchronized(conexiones) { abiertos += origen }
            val salida = s.getOutputStream()
            salida.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2p\r\nConnection: close\r\n\r\n".toByteArray())
            val buf = ByteArray(64 * 1024)
            while (!cerrado) {
                val n = origen.read(buf)
                if (n < 0) break
                salida.write(buf, 0, n)
            }
            salida.flush()
        } catch (_: Exception) {
        } finally {
            runCatching { s.close() }
        }
    }

    fun cerrar() {
        cerrado = true
        runCatching { servidor.close() }
        synchronized(conexiones) {
            conexiones.forEach { runCatching { it.close() } }
            abiertos.forEach { runCatching { it.close() } }
        }
    }
}
