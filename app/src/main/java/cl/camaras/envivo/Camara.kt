package cl.camaras.envivo

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer

/** Una fuente concreta que se puede reproducir. */
sealed class Fuente {
    /** Un video en vivo con ID fijo. */
    data class VideoYouTube(val id: String) : Fuente()
    /** Lo que el canal tenga en vivo (útil si el canal transmite una sola cámara). */
    data class CanalYouTube(val id: String) : Fuente()
    /** Busca en el canal la transmisión en vivo cuyo título contiene [palabra]. */
    data class BusquedaCanal(val canal: String, val palabra: String) : Fuente()
    /** Una página web con un reproductor de video (IPCamLive, RTSP.me, etc.). */
    data class Web(val url: String) : Fuente()
    /** Transmisión directa .m3u8 (HLS), por ejemplo de una cámara municipal. */
    data class Hls(val url: String) : Fuente()
}

/** [calidad]: tope de calidad solo para esta cámara ("1080", "720", "480"), para las que se traban. */
/** rotulo: dónde va el recuadro con el nombre ("arriba-izquierda" por defecto, "arriba-derecha", "abajo-izquierda" o "abajo-derecha"). */
data class Camara(val nombre: String, val region: String, val fuentes: List<Fuente>, val calidad: String = "",
                  val rotulo: String = "arriba-izquierda",
                  /** "sin_enlace": true → cámara sin transmisión por ahora: queda en la lista (con su número) pero se salta. */
                  val sinEnlace: Boolean = false,
                  /** Mundo: ciudad y país (código de 2 letras, p. ej. "MX") para la 2ª línea «Ciudad · 🇲🇽 · Continente». */
                  val ciudad: String = "", val pais: String = "")

/** Bandera del país a partir de su código de 2 letras ("MX" → 🇲🇽). */
fun bandera(iso: String): String {
    val c = iso.trim().uppercase()
    if (c.length != 2 || !c.all { it in 'A'..'Z' }) return ""
    return String(Character.toChars(0x1F1E6 + (c[0] - 'A'))) + String(Character.toChars(0x1F1E6 + (c[1] - 'A')))
}

/** Segunda línea de la cámara: en el mundo «Ciudad · 🇲🇽 · Continente»; en Chile, la región. */
fun Camara.lugar(): String =
    if (ciudad.isBlank() && pais.isBlank()) region
    else listOf(ciudad, bandera(pais), region).filter { it.isNotBlank() }.joinToString("  ·  ")

val POSICIONES_ROTULO = listOf("arriba-izquierda", "arriba-derecha", "abajo-izquierda", "abajo-derecha")

data class Radio(val nombre: String, val url: String)

data class Lista(val camaras: List<Camara>, val radios: List<Radio>)

object ListaCamaras {

    private val idRegex = Regex("""(?:v=|youtu\.be/|/live/|/embed/|/shorts/)([A-Za-z0-9_-]{11})""")
    private val idSolo = Regex("""^[A-Za-z0-9_-]{11}$""")

    /** Acepta un ID de 11 caracteres o cualquier enlace de YouTube que lo contenga. */
    fun extraerIdYouTube(texto: String): String? {
        val t = texto.trim()
        if (idSolo.matches(t)) return t
        return idRegex.find(t)?.groupValues?.get(1)
    }

    /**
     * Corrige los errores más comunes al editar la lista a mano:
     * comas faltantes entre cámaras, coma sobrante al final y comillas curvas.
     */
    fun reparar(json: String): String = json
        .replace('“', '"').replace('”', '"')
        .replace(Regex("""([\[,]\s*)"nombre""""), "$1{ \"nombre\"")
        .replace(Regex("""\}(\s*)\{"""), "},$1{")
        .replace(Regex(""",(\s*)([\]}])"""), "$1$2")

    fun parsear(json: String): Lista {
        val raiz = runCatching { JSONObject(json) }.getOrElse { JSONObject(reparar(json)) }
        val arr = raiz.optJSONArray("camaras") ?: JSONArray()
        val camaras = mutableListOf<Camara>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optBoolean("desactivada", false)) continue
            val fuentes = mutableListOf<Fuente>()

            val canal = o.optString("youtube_canal").trim()
            val titulo = o.optString("titulo").trim()
            if (canal.isNotEmpty() && titulo.isNotEmpty()) {
                fuentes += Fuente.BusquedaCanal(canal, titulo)
            }
            when (val yt = o.opt("youtube")) {
                is JSONArray -> for (j in 0 until yt.length()) {
                    extraerIdYouTube(yt.optString(j))?.let { fuentes += Fuente.VideoYouTube(it) }
                }
                is String -> extraerIdYouTube(yt)?.let { fuentes += Fuente.VideoYouTube(it) }
            }
            if (canal.startsWith("UC") && titulo.isEmpty()) fuentes += Fuente.CanalYouTube(canal)
            // Un canal por su @nombre, sin título: se toma la primera transmisión que tenga en vivo.
            if (canal.startsWith("@") && titulo.isEmpty()) fuentes += Fuente.BusquedaCanal(canal, "")
            // Si en "youtube_canal" pusieron el código o enlace de un video, se usa como video.
            if (!canal.startsWith("UC") && !canal.startsWith("@") && titulo.isEmpty()) {
                extraerIdYouTube(canal)?.let { fuentes += Fuente.VideoYouTube(it) }
            }
            o.optString("web").takeIf { it.startsWith("http") }?.let { fuentes += Fuente.Web(it) }
            o.optString("hls").takeIf { it.startsWith("http") }?.let { fuentes += Fuente.Hls(it) }

            val sinEnlace = o.optBoolean("sin_enlace", false)
            if (fuentes.isNotEmpty() || sinEnlace) {
                camaras += Camara(
                    nombre = o.optString("nombre", "Cámara ${i + 1}"),
                    region = o.optString("region", ""),
                    fuentes = fuentes,
                    calidad = o.optString("calidad", "").takeIf { it in listOf("1080", "720", "480") } ?: "",
                    rotulo = o.optString("rotulo", "").trim().lowercase().takeIf { it in POSICIONES_ROTULO } ?: "arriba-izquierda",
                    sinEnlace = sinEnlace,
                    ciudad = o.optString("ciudad", "").trim(),
                    pais = o.optString("pais", "").trim()
                )
            }
        }

        val radios = mutableListOf<Radio>()
        raiz.optJSONArray("radios")?.let { r ->
            for (i in 0 until r.length()) {
                val o = r.optJSONObject(i) ?: continue
                val url = o.optString("url")
                if (url.startsWith("http")) radios += Radio(o.optString("nombre", "Radio ${i + 1}"), url)
            }
        }
        return Lista(camaras, radios)
    }
}

/**
 * Busca, en la página de transmisiones de un canal de YouTube, el video que está EN VIVO
 * y cuyo título contiene una palabra. Así la app sigue funcionando aunque el canal reinicie
 * la transmisión y cambie el ID del video.
 */
object BuscadorEnVivo {

    private val cache = HashMap<String, Pair<String, Long>>()
    private const val VIGENCIA_MS = 20 * 60_000L

    private fun normalizar(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase()

    private fun urlCanal(canal: String): String {
        val c = canal.trim().removePrefix("https://").removePrefix("www.").removePrefix("youtube.com/")
            .removeSuffix("/").removeSuffix("/streams")
        val ruta = when {
            c.startsWith("UC") -> "channel/$c"
            c.startsWith("@") || c.startsWith("channel/") || c.startsWith("c/") -> c
            else -> "@$c"
        }
        return "https://www.youtube.com/$ruta/streams"
    }

    private fun descargar(url: String): String {
        val con = URL(url).openConnection() as HttpURLConnection
        con.connectTimeout = 10_000
        con.readTimeout = 15_000
        con.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
        )
        con.setRequestProperty("Accept-Language", "es-CL,es;q=0.9")
        con.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
        try {
            return con.inputStream.bufferedReader().use { it.readText() }
        } finally {
            con.disconnect()
        }
    }

    private val marcas = listOf("\"videoRenderer\":{\"videoId\":\"", "\"contentId\":\"")
    private val tituloRuns = Regex(""""title":\{"runs":\[\{"text":"((?:[^"\\]|\\.)*)"""")
    private val tituloContent = Regex(""""title":\{"content":"((?:[^"\\]|\\.)*)"""")

    /** Devuelve el ID del video en vivo o null. Hace una conexión de red: llamar fuera del hilo principal. */
    fun buscar(canal: String, palabra: String): String? {
        val clave = "$canal|$palabra"
        synchronized(cache) {
            cache[clave]?.let { (id, cuando) ->
                if (System.currentTimeMillis() - cuando < VIGENCIA_MS) return id
            }
        }
        val html = runCatching { descargar(urlCanal(canal)) }.getOrNull() ?: return null
        val buscada = normalizar(palabra)

        // Cada video aparece como un bloque que empieza con su ID; revisamos título y si dice EN VIVO.
        val posiciones = mutableListOf<Pair<Int, Int>>() // (posición del ID, largo de la marca)
        for (m in marcas) {
            var i = html.indexOf(m)
            while (i >= 0) {
                posiciones += (i + m.length) to m.length
                i = html.indexOf(m, i + m.length)
            }
        }
        posiciones.sortBy { it.first }

        for ((k, p) in posiciones.withIndex()) {
            val inicio = p.first
            if (inicio + 11 > html.length) continue
            val id = html.substring(inicio, inicio + 11)
            if (!Regex("[A-Za-z0-9_-]{11}").matches(id)) continue
            val fin = minOf(
                posiciones.getOrNull(k + 1)?.first ?: html.length,
                inicio + 12_000,
                html.length
            )
            val bloque = html.substring(inicio, fin)
            val titulo = (tituloRuns.find(bloque) ?: tituloContent.find(bloque))?.groupValues?.get(1) ?: continue
            val enVivo = bloque.contains("LIVE_NOW") || bloque.contains("\"style\":\"LIVE\"") ||
                    bloque.contains("BADGE_STYLE_LIVE") || bloque.contains("\"isLive\":true")
            if (enVivo && normalizar(titulo).contains(buscada)) {
                synchronized(cache) { cache[clave] = id to System.currentTimeMillis() }
                return id
            }
        }
        return null
    }

    fun olvidar(canal: String, palabra: String) {
        synchronized(cache) { cache.remove("$canal|$palabra") }
    }
}
