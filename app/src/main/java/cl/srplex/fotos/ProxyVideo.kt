package cl.srplex.fotos

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import kotlin.concurrent.thread

/**
 * Pequeño servidor dentro de la app, solo para esta TV (127.0.0.1).
 * VLC u otra app de video no saben mandar la clave de Immich; piden aquí http://127.0.0.1:PUERTO/v/<id>
 * y este servidor se lo pide a Immich con la clave, respetando los saltos (Range) para adelantar.
 * Se entrega el ARCHIVO ORIGINAL (calidad completa): /video/playback puede ser una copia achicada a 720p.
 */
object ProxyVideo {
    @Volatile var base = ""
    @Volatile var cabeceras: Map<String, String> = emptyMap()
    private var servidor: ServerSocket? = null

    @Synchronized
    private fun puerto(): Int {
        servidor?.let { if (!it.isClosed) return it.localPort }
        val s = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        servidor = s
        thread(isDaemon = true, name = "proxy-video") {
            while (!s.isClosed) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { atender(c) }; runCatching { c.close() } }
            }
        }
        return s.localPort
    }

    fun url(id: String) = "http://127.0.0.1:${puerto()}/v/$id"

    private fun linea(e: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = e.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) return null
        }
    }

    private fun atender(c: Socket) {
        val entrada = BufferedInputStream(c.getInputStream())
        val primera = linea(entrada) ?: return
        val partes = primera.split(" ")
        if (partes.size < 2) return
        val metodo = partes[0]
        var rango: String? = null
        while (true) {
            val l = linea(entrada) ?: break
            if (l.isEmpty()) break
            val i = l.indexOf(':')
            if (i > 0 && l.substring(0, i).trim().equals("Range", true)) rango = l.substring(i + 1).trim()
        }
        val salida = c.getOutputStream()
        val id = partes[1].removePrefix("/v/").substringBefore('?').substringBefore('/')
        if (!partes[1].startsWith("/v/") || id.isBlank() || base.isBlank()) {
            salida.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val con = URL("$base/api/assets/$id/original").openConnection() as HttpURLConnection
        con.connectTimeout = 10_000
        con.readTimeout = 60_000
        con.requestMethod = if (metodo == "HEAD") "HEAD" else "GET"
        cabeceras.forEach { (k, v) -> con.setRequestProperty(k, v) }
        rango?.let { con.setRequestProperty("Range", it) }
        try {
            val codigo = con.responseCode
            val sb = StringBuilder("HTTP/1.1 $codigo ${con.responseMessage ?: ""}\r\n")
            for (h in listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag")) {
                con.getHeaderField(h)?.let { sb.append("$h: $it\r\n") }
            }
            if (con.getHeaderField("Accept-Ranges") == null) sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Connection: close\r\n\r\n")
            salida.write(sb.toString().toByteArray())
            if (metodo != "HEAD") {
                val cuerpo = if (codigo >= 400) con.errorStream else con.inputStream
                cuerpo?.use { it.copyTo(salida, 64 * 1024) }
            }
            salida.flush()
        } finally {
            con.disconnect()
        }
    }
}
