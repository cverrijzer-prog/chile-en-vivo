package cl.camaras.envivo

import android.app.Activity
import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * Elegir la música por categoría, igual que la pestaña Radios de Sr. Plex Music.
 * Mismo archivo en Sr. Plex En Vivo, Fotos y Cámaras: si se cambia aquí, cambiarlo en las tres.
 *
 * ⭐ Sr. Plex = nuestras radios de siempre (lista/camaras.json). Las demás categorías se piden
 * directo a Radio Browser (directorio gratis de radios), así funciona sin el PC de Plex.
 */
object RadioDirectorio {

    class Categoria(val nombre: String, val etiqueta: String? = null, val pais: String? = null)

    val SR_PLEX = Categoria("⭐ Sr. Plex")
    val CATEGORIAS = listOf(
        SR_PLEX,
        Categoria("🇨🇱 Chile", pais = "CL"),
        Categoria("🎙 Noticias", etiqueta = "news", pais = "CL"),
        Categoria("💕 Baladas", etiqueta = "ballad"),
        Categoria("🇮🇹 Italiana", etiqueta = "italian"),
        Categoria("🇧🇷 Brasileña", etiqueta = "mpb"),
        Categoria("📼 80s", etiqueta = "80s"),
        Categoria("📀 90s", etiqueta = "90s"),
        Categoria("🎸 Rock", etiqueta = "rock"),
        Categoria("🤘 Heavy metal", etiqueta = "heavy metal"),
        Categoria("🎷 Jazz", etiqueta = "jazz"),
        Categoria("🎻 Clásica", etiqueta = "classical"),
        Categoria("🎄 Festividades", etiqueta = "christmas")
    )

    private val ESPEJOS = listOf("de1", "de2", "nl1", "at1", "fi1")
    private var espejo: String? = null
    private val guardadas = HashMap<String, Pair<Long, List<Pair<String, String>>>>()
    private val principal = Handler(Looper.getMainLooper())

    /** Radios de una categoría (nombre a url), de la más escuchada a la menos. Llamar fuera del hilo principal. */
    fun radiosDe(c: Categoria): List<Pair<String, String>> {
        val clave = "${c.etiqueta}|${c.pais}"
        guardadas[clave]?.let { if (it.first > System.currentTimeMillis()) return it.second }
        val p = StringBuilder("limit=80&hidebroken=true&order=clickcount&reverse=true")
        c.etiqueta?.let { p.append("&tag=").append(URLEncoder.encode(it, "UTF-8")) }
        c.pais?.let { p.append("&countrycode=").append(it) }
        var ultimo: Exception? = null
        for (s in listOfNotNull(espejo) + ESPEJOS.filter { it != espejo }) {
            try {
                val con = URL("https://$s.api.radio-browser.info/json/stations/search?$p").openConnection() as HttpURLConnection
                con.connectTimeout = 8000; con.readTimeout = 12000
                con.setRequestProperty("User-Agent", "SrPlex/1.0 (Android TV)")
                val txt = con.inputStream.bufferedReader().use { it.readText() }
                espejo = s
                val lista = agrupar(JSONArray(txt))
                guardadas[clave] = (System.currentTimeMillis() + 15 * 60_000L) to lista
                return lista
            } catch (e: Exception) { ultimo = e }
        }
        throw ultimo ?: RuntimeException("El directorio de radios no responde")
    }

    /** Una misma radio suele tener varias señales (64, 128, 320 kbps): se deja la más cercana a 128, como en Music. */
    private fun agrupar(arr: JSONArray): List<Pair<String, String>> {
        val grupos = LinkedHashMap<String, MutableList<Triple<String, String, Int>>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url_resolved").ifBlank { o.optString("url") }
            if (!url.startsWith("http")) continue
            val nombre = o.optString("name").trim().ifBlank { "Radio" }
            val k = nombre.lowercase().replace(Regex("\\W+"), "")
            grupos.getOrPut(k) { mutableListOf() }.add(Triple(nombre, url, o.optInt("bitrate", 0)))
        }
        return grupos.values.map { g ->
            val m = g.minByOrNull { kotlin.math.abs((if (it.third > 0) it.third else 128) - 128) }!!
            m.first to m.second
        }
    }

    /**
     * Menú de dos pasos: primero la categoría y después la radio. Atrás en las radios vuelve a las categorías.
     * @param arriba opciones fijas del principio (texto a url), por ejemplo «Sin música».
     * @param probar true: el primer OK hace sonar la radio y un segundo OK sobre la misma la deja y cierra.
     * @param alElegir se llama con (nombre, url) de lo elegido.
     */
    fun elegir(
        act: Activity,
        crear: () -> AlertDialog.Builder,
        mostrar: (AlertDialog.Builder) -> AlertDialog,
        titulo: String,
        arriba: List<Pair<String, String>>,
        srPlex: List<Pair<String, String>>,
        urlActual: String,
        aviso: (String) -> Unit,
        probar: Boolean = false,
        alElegir: (String, String) -> Unit,
        alCerrar: () -> Unit = {}
    ) {
        var siguePaso = false
        val nombres = arriba.map { it.first } + CATEGORIAS.map { it.nombre }
        val marcada = arriba.indexOfFirst { it.second == urlActual }
        mostrar(
            crear().setTitle(titulo)
                .setSingleChoiceItems(nombres.toTypedArray(), marcada) { d, i ->
                    if (i < arriba.size) { d.dismiss(); alElegir(arriba[i].first, arriba[i].second); return@setSingleChoiceItems }
                    val c = CATEGORIAS[i - arriba.size]
                    siguePaso = true
                    d.dismiss()
                    val volver = { elegir(act, crear, mostrar, titulo, arriba, srPlex, urlActual, aviso, probar, alElegir, alCerrar) }
                    if (c === SR_PLEX) { lista(act, crear, mostrar, c.nombre, srPlex, urlActual, probar, alElegir, volver, alCerrar); return@setSingleChoiceItems }
                    aviso("Buscando radios: ${c.nombre}…")
                    thread {
                        val r = runCatching { radiosDe(c) }
                        principal.post {
                            if (act.isFinishing) return@post
                            val l = r.getOrNull()
                            if (l.isNullOrEmpty()) { aviso(if (r.isFailure) "No se pudo cargar el directorio de radios" else "No hay radios en ${c.nombre}"); volver() }
                            else lista(act, crear, mostrar, c.nombre, l, urlActual, probar, alElegir, volver, alCerrar)
                        }
                    }
                }
                .setNegativeButton("Cancelar", null)
                .setOnDismissListener { if (!siguePaso) alCerrar() }
        )
    }

    private fun lista(
        act: Activity, crear: () -> AlertDialog.Builder, mostrar: (AlertDialog.Builder) -> AlertDialog,
        titulo: String, radios: List<Pair<String, String>>, urlActual: String, probar: Boolean,
        alElegir: (String, String) -> Unit, volver: () -> Unit, alCerrar: () -> Unit
    ) {
        var vuelve = false
        var marcada = radios.indexOfFirst { it.second == urlActual }
        mostrar(
            crear().setTitle(if (probar) "$titulo · OK la hace sonar, OK de nuevo la deja" else titulo)
                .setSingleChoiceItems(radios.map { "🎵 " + it.first }.toTypedArray(), marcada) { d, i ->
                    val otraVez = i == marcada
                    marcada = i
                    if (!probar || otraVez) d.dismiss()
                    if (!(probar && otraVez)) alElegir(radios[i].first, radios[i].second)
                }
                .setNegativeButton("← Categorías") { _, _ -> vuelve = true }
                .setOnCancelListener { vuelve = true }
                .setOnDismissListener { if (vuelve) volver() else alCerrar() }
        )
    }
}
