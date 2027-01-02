package cl.srplex.fotos

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

/** Una foto o video de Immich. */
data class Foto(
    val id: String,
    val video: Boolean,
    /** Fecha de captura "aaaa-mm-ddThh:mm…" (hora local de la foto). */
    val fecha: String,
    /** "Ciudad, País" si tiene GPS. */
    val lugar: String,
    /** Tamaño del archivo original en píxeles (0 si no se sabe). */
    val ancho: Int = 0,
    val alto: Int = 0
) {
    companion object {
        fun de(o: JSONObject): Foto {
            val exif = o.optJSONObject("exifInfo")
            val lugar = listOf(exif?.optString("city").orEmpty(), exif?.optString("country").orEmpty())
                .filter { it.isNotBlank() && it != "null" }.joinToString(", ")
            val fecha = o.optString("localDateTime").ifBlank { o.optString("fileCreatedAt") }
            return Foto(o.getString("id"), o.optString("type") == "VIDEO", fecha, lugar,
                exif?.optInt("exifImageWidth") ?: 0, exif?.optInt("exifImageHeight") ?: 0)
        }
    }
}

/** Un grupo para elegir: un año, una persona o un lugar. */
data class Grupo(val titulo: String, val detalle: String, val portada: String?, val filtro: JSONObject, val id: String = "", val cantidad: Int? = null)

/** Conversación con el servidor de Immich del PC de Plex (solo lectura). */
class Immich(val base: String, private val clave: String, private val token: String = "") {

    /** Con sesión (correo y contraseña) va como "Bearer"; si no, la clave API. */
    val cabeceras: Map<String, String> get() =
        if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else mapOf("x-api-key" to clave)

    private fun pedir(metodo: String, ruta: String, cuerpo: JSONObject? = null, espera: Int = 20_000): String {
        val con = URL("$base/api$ruta").openConnection() as HttpURLConnection
        con.requestMethod = metodo
        con.connectTimeout = 8_000
        con.readTimeout = espera
        cabeceras.forEach { (k, v) -> con.setRequestProperty(k, v) }
        con.setRequestProperty("Accept", "application/json")
        try {
            if (cuerpo != null) {
                con.doOutput = true
                con.setRequestProperty("Content-Type", "application/json")
                con.outputStream.use { it.write(cuerpo.toString().toByteArray()) }
            }
            val codigo = con.responseCode
            if (codigo !in 200..299) {
                val error = runCatching { con.errorStream?.bufferedReader()?.readText() }.getOrNull().orEmpty()
                throw ErrorImmich(codigo, error.take(200))
            }
            return con.inputStream.bufferedReader().use { it.readText() }
        } finally {
            con.disconnect()
        }
    }

    class ErrorImmich(val codigo: Int, mensaje: String) : Exception("Immich respondió $codigo $mensaje")

    // ------------------------------------------------------------------ direcciones de imágenes y videos

    fun miniatura(id: String) = "$base/api/assets/$id/thumbnail?size=thumbnail"
    fun grande(id: String) = "$base/api/assets/$id/thumbnail?size=preview"
    /**
     * La foto en calidad completa (el archivo original; la app la achica al tamaño de la pantalla).
     * La "preview" de Immich mide solo 1440 px y en la tele se ve blanda. Los videos usan la preview como imagen.
     */
    fun nitida(f: Foto) = if (f.video) grande(f.id) else "$base/api/assets/${f.id}/original"
    fun video(id: String) = "$base/api/assets/$id/video/playback"
    fun cara(idPersona: String) = "$base/api/people/$idPersona/thumbnail"

    // ------------------------------------------------------------------ consultas

    // ------------------------------------------------------------------ fotos de pareja (solo mirar)

    /**
     * Si está activo, la línea de tiempo, los años y "un día como hoy" incluyen también las fotos de quienes
     * me comparten su biblioteca "como pareja" en Immich. Immich solo las entrega por la línea de tiempo
     * (/timeline), no por la búsqueda: por eso Personas, Lugares y Buscar siguen mostrando solo las mías.
     */
    @Volatile var conPareja = false

    /** ¿Alguien me comparte su biblioteca como pareja, con "mostrar en línea de tiempo"? */
    fun hayPareja(): Boolean = runCatching {
        val arr = JSONArray(pedir("GET", "/partners?direction=shared-with", espera = 8_000))
        (0 until arr.length()).any { arr.getJSONObject(it).optBoolean("inTimeline", false) }
    }.getOrDefault(false)

    /**
     * Ver solo las fotos de una persona de la familia (su id de Immich); vacío = todos.
     * Sirve para la línea de tiempo, los años y "un día como hoy" (Personas, Lugares y Buscar siguen con las mías).
     */
    @Volatile var soloDe: String = ""
        set(v) { if (v != field) { field = v; synchronized(this) { mesesPareja = null; contenidoMes.clear() } } }
    private val porLinea get() = conPareja || soloDe.isNotBlank()

    /** Yo y quienes me comparten sus fotos (id, nombre), para elegir de quién ver. */
    fun familia(): List<Pair<String, String>> {
        val l = mutableListOf<Pair<String, String>>()
        runCatching { JSONObject(pedir("GET", "/users/me", espera = 8_000)).let { l += it.getString("id") to it.optString("name").ifBlank { "Yo" } } }
        runCatching {
            val arr = JSONArray(pedir("GET", "/partners?direction=shared-with", espera = 8_000))
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { l += it.getString("id") to it.optString("name").ifBlank { it.optString("email") } }
        }
        return l
    }

    private val PAREJA get() = if (soloDe.isBlank()) "withPartners=true&visibility=timeline" else "userId=$soloDe&visibility=timeline"
    private var mesesPareja: List<Pair<String, Int>>? = null
    private var mesesPerejaHora = 0L
    private val contenidoMes = java.util.concurrent.ConcurrentHashMap<String, List<Foto>>()

    /** Meses ("aaaa-mm-…", cantidad) de mi línea de tiempo con las fotos de pareja, del más nuevo al más antiguo. */
    @Synchronized private fun mesesConPareja(): List<Pair<String, Int>> {
        val ahora = System.currentTimeMillis()
        mesesPareja?.let { if (ahora - mesesPerejaHora < 10 * 60_000) return it }
        val arr = JSONArray(pedir("GET", "/timeline/buckets?$PAREJA&order=desc"))
        val l = (0 until arr.length()).map { arr.getJSONObject(it) }
            .map { it.getString("timeBucket") to it.optInt("count") }
            .sortedByDescending { it.first }
        contenidoMes.clear()
        mesesPareja = l; mesesPerejaHora = ahora
        return l
    }

    private fun fotosDelMes(tb: String): List<Foto> = contenidoMes.getOrPut(tb) {
        val t = java.net.URLEncoder.encode(tb, "UTF-8")
        val texto = pedir("GET", "/timeline/bucket?timeBucket=$t&$PAREJA&order=desc", espera = 30_000)
        val l = if (texto.trimStart().startsWith("[")) JSONArray(texto).let { a -> (0 until a.length()).map { Foto.de(a.getJSONObject(it)) } }
            else columnas(JSONObject(texto))
        l.sortedByDescending { it.fecha }
    }

    /** El filtro solo pide fechas (y quizás fotos o videos): se puede responder con la línea de tiempo. */
    private fun soloFechas(f: JSONObject): Boolean =
        f.keys().asSequence().all { it in setOf("takenAfter", "takenBefore", "type") }

    private fun mesesDelFiltro(f: JSONObject): List<Pair<String, Int>> {
        val desde = f.optString("takenAfter").take(7)
        val hasta = f.optString("takenBefore").take(7)
        return mesesConPareja().filter { (tb, _) ->
            val mes = tb.take(7)
            (desde.isEmpty() || mes >= desde) && (hasta.isEmpty() || mes <= hasta)
        }
    }

    /** Igual que buscar(), pero desde la línea de tiempo (incluye las fotos de pareja). */
    private fun buscarEnLinea(f: JSONObject, pagina: Int, tamano: Int): Pair<List<Foto>, Boolean> {
        val tipo = f.optString("type").takeIf { it.isNotBlank() }
        val desde = f.optString("takenAfter").take(19)
        val hasta = f.optString("takenBefore").take(19)
        fun sirve(x: Foto) = (tipo == null || (tipo == "VIDEO") == x.video) &&
            (desde.isEmpty() || x.fecha.take(19) >= desde) && (hasta.isEmpty() || x.fecha.take(19) < hasta)
        val inicio = (pagina - 1) * tamano
        val fin = inicio + tamano
        val juntas = mutableListOf<Foto>()
        val meses = mesesDelFiltro(f)
        var i = 0
        while (i < meses.size && juntas.size <= fin) { juntas += fotosDelMes(meses[i].first).filter(::sirve); i++ }
        val pag = if (inicio < juntas.size) juntas.subList(inicio, minOf(fin, juntas.size)).toList() else emptyList()
        return pag to (juntas.size > fin || i < meses.size)
    }

    /** Comprueba que la clave sirve. */
    fun probar() { pedir("GET", "/users/me", espera = 8_000) }

    /** Busca con filtros (año, persona, lugar). Devuelve las fotos de la página y si hay más. */
    fun buscar(filtro: JSONObject, pagina: Int, tamano: Int = 200): Pair<List<Foto>, Boolean> {
        if (porLinea && soloFechas(filtro)) runCatching { return buscarEnLinea(filtro, pagina, tamano) }
        val cuerpo = JSONObject(filtro.toString())
            .put("page", pagina).put("size", tamano).put("order", "desc").put("withExif", true)
        val r = JSONObject(pedir("POST", "/search/metadata", cuerpo)).getJSONObject("assets")
        val items = r.optJSONArray("items") ?: JSONArray()
        val lista = (0 until items.length()).map { Foto.de(items.getJSONObject(it)) }
        val siguiente = r.opt("nextPage")
        return lista to (siguiente != null && siguiente != JSONObject.NULL && siguiente.toString().isNotBlank())
    }

    /**
     * Búsqueda inteligente de Immich (CLIP): describe con palabras lo que se busca ("disfrazada de pollo").
     * Se puede limitar a personas y a fotos o videos. Devuelve los más parecidos primero.
     */
    fun buscarInteligente(texto: String, personas: List<String>, tipo: String?, tamano: Int = 150): List<Foto> {
        fun cuerpo(conIdioma: Boolean) = JSONObject().put("query", texto).put("page", 1).put("size", tamano).put("withExif", true).also { c ->
            if (personas.isNotEmpty()) c.put("personIds", JSONArray(personas))
            tipo?.let { c.put("type", it) }
            if (conIdioma) c.put("language", "es")
        }
        // "language" ayuda a los modelos multilingües; si esta versión de Immich no lo acepta, se repite sin él
        val texto2 = try { pedir("POST", "/search/smart", cuerpo(true), espera = 60_000) }
            catch (e: ErrorImmich) { if (e.codigo == 400) pedir("POST", "/search/smart", cuerpo(false), espera = 60_000) else throw e }
        val items = JSONObject(texto2).getJSONObject("assets").optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).map { Foto.de(items.getJSONObject(it)) }
    }

    /** Ficha completa de una foto o video (con su ubicación: ciudad, región y país). */
    fun detalle(id: String): JSONObject = JSONObject(pedir("GET", "/assets/$id"))

    /** Fotos y videos que se ven parecidos a [id] (misma búsqueda inteligente, pero partiendo de una imagen). */
    fun parecidos(id: String, tipo: String?, tamano: Int = 150): List<Foto> {
        val c = JSONObject().put("queryAssetId", id).put("page", 1).put("size", tamano).put("withExif", true)
        tipo?.let { c.put("type", it) }
        val items = JSONObject(pedir("POST", "/search/smart", c, espera = 60_000)).getJSONObject("assets").optJSONArray("items") ?: JSONArray()
        return (0 until items.length()).map { Foto.de(items.getJSONObject(it)) }.filter { it.id != id }
    }

    /** Fotos al azar (para la presentación tipo marco de fotos). */
    fun azar(cantidad: Int = 200): List<Foto> {
        val cuerpo = JSONObject().put("size", cantidad).put("type", "IMAGE").put("withExif", true)
        val arr = JSONArray(pedir("POST", "/search/random", cuerpo))
        return (0 until arr.length()).map { Foto.de(arr.getJSONObject(it)) }
    }

    /** Años con fotos o videos ([tipo] IMAGE o VIDEO), del más nuevo al más antiguo, con su cantidad. */
    fun anios(tipo: String?): List<Pair<Int, Int>> {
        val todos = aniosMezclados()
        // con pareja, la cuenta por tipo solo sabría de las mías: se muestran los años con el total mezclado
        if (tipo == null || porLinea) return todos
        val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
        try {
            val cuentas = todos.map { (a, n) -> pool.submit<Pair<Int, Int>> { a to (contar(filtroAnio(a).put("type", tipo)) ?: n) } }
            return cuentas.map { it.get() }.filter { it.second > 0 }
        } finally { pool.shutdown() }
    }

    /** Cuenta cuántos hay con ese filtro; null si esta versión de Immich no lo dice. */
    fun contar(filtro: JSONObject): Int? = runCatching {
        val r = JSONObject(pedir("POST", "/search/statistics", JSONObject(filtro.toString())))
        if (r.has("total")) r.getInt("total") else null
    }.getOrNull()

    /**
     * Cuenta, en paralelo, cuántos tiene cada grupo con su filtro (que ya trae el tipo) y deja solo los que
     * tienen alguno. Si Immich no sabe contar, los deja todos.
     */
    fun conCantidades(grupos: List<Grupo>): List<Grupo> {
        if (grupos.isEmpty()) return grupos
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val cuentas = grupos.map { g -> pool.submit<Int?> { contar(g.filtro) } }.map { it.get() }
            if (cuentas.all { it == null }) return grupos
            return grupos.zip(cuentas).filter { (_, n) -> n == null || n > 0 }.map { (g, n) -> g.copy(cantidad = n) }
        } finally { pool.shutdown() }
    }

    private fun aniosMezclados(): List<Pair<Int, Int>> {
        if (porLinea) runCatching {
            val cuenta = java.util.TreeMap<Int, Int>(compareByDescending<Int> { it })
            for ((tb, n) in mesesConPareja()) tb.take(4).toIntOrNull()?.let { cuenta[it] = (cuenta[it] ?: 0) + n }
            return cuenta.map { it.key to it.value }
        }
        val texto = runCatching { pedir("GET", "/timeline/buckets") }
            .recoverCatching { pedir("GET", "/timeline/buckets?size=MONTH") }
            .getOrThrow()
        val arr = JSONArray(texto)
        val cuenta = java.util.TreeMap<Int, Int>(compareByDescending<Int> { it })
        for (i in 0 until arr.length()) {
            val b = arr.getJSONObject(i)
            val anio = b.optString("timeBucket").take(4).toIntOrNull() ?: continue
            cuenta[anio] = (cuenta[anio] ?: 0) + b.optInt("count")
        }
        return cuenta.map { it.key to it.value }
    }

    fun filtroAnio(anio: Int): JSONObject =
        JSONObject().put("takenAfter", "$anio-01-01T00:00:00.000Z").put("takenBefore", "${anio + 1}-01-01T00:00:00.000Z")

    /** Personas con nombre (las sin nombre no sirven para elegir). */
    fun personas(tipo: String? = null): List<Grupo> {
        val r = JSONObject(pedir("GET", "/people?withHidden=false&size=500"))
        val arr = r.optJSONArray("people") ?: JSONArray()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { it.optString("name").isNotBlank() && !it.optBoolean("isHidden") }
            .map { p ->
                val id = p.getString("id")
                val filtro = JSONObject().put("personIds", JSONArray().put(id))
                tipo?.let { filtro.put("type", it) }
                // la versión va en la dirección: si cambias la foto de la persona en Immich, la app no muestra la vieja guardada
                val version = p.optString("updatedAt").ifBlank { p.optString("thumbnailPath") }
                Grupo(p.getString("name"), "", cara(id) + "?v=" + java.net.URLEncoder.encode(version, "UTF-8"), filtro, id)
            }
    }

    /** Ciudades donde hay fotos con GPS, ordenadas por nombre. */
    fun lugares(tipo: String? = null): List<Grupo> {
        // Immich ubica por comuna o localidad, y así quedan muchos lugares con pocas fotos. Se agrupan:
        // el país con más lugares (Chile) por región, y el resto del mundo por país.
        val arr = JSONArray(pedir("GET", "/search/cities"))
        fun limpio(o: JSONObject, k: String) = o.optString(k).takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        val sitios = (0 until arr.length()).mapNotNull { arr.getJSONObject(it).optJSONObject("exifInfo") }
            .map { Triple(limpio(it, "city"), limpio(it, "state"), limpio(it, "country")) }
            .filter { it.third.isNotEmpty() || it.second.isNotEmpty() }
        val casa = sitios.groupingBy { it.third }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
        val grupos = sitios.groupBy { (_, region, pais) ->
            if (pais == casa && region.isNotEmpty()) "R|$region" else "P|$pais"
        }
        return grupos.map { (clave, lista) ->
            val (_, region, pais) = lista.first()
            val filtro = JSONObject()
            val comunas = lista.map { it.first }.filter { it.isNotEmpty() }.distinct().size
            val g = if (clave.startsWith("R|")) {
                filtro.put("state", region).put("country", pais)
                Grupo(region, if (comunas == 1) lista.first().first else "$comunas comunas", null, filtro)
            } else {
                filtro.put("country", pais)
                Grupo(pais.ifEmpty { "Sin país" }, if (comunas == 1) lista.first().first else "$comunas ciudades", null, filtro)
            }
            tipo?.let { filtro.put("type", it) }
            Triple(if (clave.startsWith("R|")) 0 else 1, g.titulo.lowercase(), g)
        }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third } + listOfNotNull(sinLugar(tipo))
    }

    /** Las fotos que Immich no pudo ubicar (sin GPS): van al final de Lugares. */
    private fun sinLugar(tipo: String?): Grupo? {
        val filtro = JSONObject().put("city", JSONObject.NULL)
        tipo?.let { filtro.put("type", it) }
        val sin = contar(filtro) ?: return null
        // si esta versión de Immich no entiende "sin ciudad", contaría todo: en ese caso no se muestra
        val todo = contar(JSONObject().apply { tipo?.let { put("type", it) } })
        if (sin == 0 || (todo != null && sin >= todo)) return null
        return Grupo("Sin lugar", "no se sabe dónde", null, filtro, cantidad = sin)
    }

    /** "Un día como hoy": fotos de esta misma fecha en años anteriores, del más reciente al más antiguo. */
    fun unDiaComoHoy(anios: List<Int>, tipo: String? = null): List<Foto> {
        val hoy = Calendar.getInstance()
        val mes = hoy.get(Calendar.MONTH) + 1
        val dia = hoy.get(Calendar.DAY_OF_MONTH)
        val esteAnio = hoy.get(Calendar.YEAR)
        val todas = mutableListOf<Foto>()
        for (a in anios.filter { it < esteAnio }.sortedDescending()) {
            val desde = "%04d-%02d-%02dT00:00:00.000Z".format(a, mes, dia)
            val c = Calendar.getInstance().apply { set(a, mes - 1, dia); add(Calendar.DAY_OF_MONTH, 1) }
            val hasta = "%04d-%02d-%02dT00:00:00.000Z".format(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))
            runCatching {
                val f = JSONObject().put("takenAfter", desde).put("takenBefore", hasta)
                tipo?.let { f.put("type", it) }
                todas += buscar(f, 1, 300).first
            }
        }
        return todas
    }

    /** Cuántas fotos y videos hay en total con ese filtro (null si Immich no lo dice). */
    fun total(filtro: JSONObject): Int? {
        if (porLinea && soloFechas(filtro)) {
            // los meses mezclan fotos y videos, y "un día" es menos que un mes: ahí no se sabe el total
            val porMes = filtro.optString("takenAfter").isEmpty() ||
                (filtro.optString("takenAfter").drop(5).startsWith("01-01") && filtro.optString("takenBefore").drop(5).startsWith("01-01"))
            if (filtro.has("type") || !porMes) return null
            return runCatching { mesesDelFiltro(filtro).sumOf { it.second } }.getOrNull()
        }
        runCatching {
            val r = JSONObject(pedir("POST", "/search/statistics", JSONObject(filtro.toString())))
            if (r.has("total")) return r.getInt("total")
        }
        val persona = filtro.optJSONArray("personIds")?.optString(0)
        // la estadística de la persona mezcla fotos y videos: solo sirve sin tipo
        if (!persona.isNullOrBlank() && !filtro.has("type")) runCatching {
            return JSONObject(pedir("GET", "/people/$persona/statistics")).getInt("assets")
        }
        return null
    }

    /** Primera foto de un filtro (portada de un año). */
    // ------------------------------------------------------------------ álbumes (propios y compartidos conmigo)

    /** Álbumes que puedo ver: los míos y los que otros compartieron conmigo. "Para borrar" no se muestra. */
    fun albumes(): List<Grupo> {
        val vistos = LinkedHashMap<String, JSONObject>()
        for (ruta in listOf("/albums", "/albums?shared=true")) runCatching {
            val arr = JSONArray(pedir("GET", ruta))
            for (i in 0 until arr.length()) arr.getJSONObject(i).let { vistos.putIfAbsent(it.getString("id"), it) }
        }
        val yo = runCatching { JSONObject(pedir("GET", "/users/me")).optString("id") }.getOrDefault("")
        return vistos.values
            .filter { it.optString("albumName") != "Para borrar" && it.optInt("assetCount") > 0 }
            .sortedByDescending { it.optString("endDate").ifBlank { it.optString("updatedAt") } }
            .map { a ->
                val id = a.getString("id")
                val n = a.optInt("assetCount")
                val dueno = a.optJSONObject("owner")?.optString("name").orEmpty()
                val de = if (a.optString("ownerId") != yo && dueno.isNotBlank()) " · de $dueno" else ""
                val portada = a.optString("albumThumbnailAssetId").takeIf { it.isNotBlank() && it != "null" }?.let { miniatura(it) }
                Grupo(a.optString("albumName").ifBlank { "Sin nombre" }, "$n$de", portada, JSONObject().put("albumIds", JSONArray().put(id)), id, n)
            }
    }

    /** Todo lo que tiene un álbum, de lo más nuevo a lo más antiguo (sirve también con álbumes compartidos). */
    fun fotosAlbum(albumId: String): List<Foto> {
        val buckets = JSONArray(pedir("GET", "/timeline/buckets?albumId=$albumId&order=desc"))
        val todas = mutableListOf<Foto>()
        for (b in 0 until buckets.length()) {
            val tb = java.net.URLEncoder.encode(buckets.getJSONObject(b).getString("timeBucket"), "UTF-8")
            val texto = pedir("GET", "/timeline/bucket?albumId=$albumId&timeBucket=$tb&order=desc", espera = 30_000)
            if (texto.trimStart().startsWith("[")) {
                val arr = JSONArray(texto)
                for (i in 0 until arr.length()) todas += Foto.de(arr.getJSONObject(i))
            } else todas += columnas(JSONObject(texto))
        }
        return todas
    }

    /** Las versiones nuevas de Immich mandan cada mes "por columnas": una lista por dato. */
    private fun columnas(o: JSONObject): List<Foto> {
        val ids = o.optJSONArray("id") ?: return emptyList()
        val imagen = o.optJSONArray("isImage")
        val fechas = o.optJSONArray("fileCreatedAt")
        val desfase = o.optJSONArray("localOffsetHours")
        val ciudad = o.optJSONArray("city")
        val pais = o.optJSONArray("country")
        fun txt(a: JSONArray?, i: Int) = a?.optString(i).orEmpty().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
        return (0 until ids.length()).map { i ->
            var fecha = txt(fechas, i)
            runCatching {
                val horas = desfase?.optDouble(i, 0.0) ?: 0.0
                fecha = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.let { f ->
                    val t = f.parse(fecha.take(19))!!.time + (horas * 3_600_000).toLong()
                    f.format(java.util.Date(t))
                }
            }
            Foto(ids.getString(i), imagen?.optBoolean(i, true) == false, fecha,
                listOf(txt(ciudad, i), txt(pais, i)).filter { it.isNotEmpty() }.joinToString(", "))
        }
    }

    /** Fotos al azar de los álbumes (para quien no tiene fotos propias). */
    fun azarDeAlbumes(cantidad: Int = 120): List<Foto> =
        albumes().shuffled().take(4).flatMap { runCatching { fotosAlbum(it.id) }.getOrDefault(emptyList()) }
            .filter { !it.video }.shuffled().take(cantidad)

    fun portada(filtro: JSONObject): String? =
        runCatching { buscar(filtro, 1, 1).first.firstOrNull()?.let { miniatura(it.id) } }.getOrNull()

    companion object {
        /** Responde rápido si en esa dirección hay un Immich. */
        fun responde(base: String): Boolean = runCatching {
            val con = URL("$base/api/server/ping").openConnection() as HttpURLConnection
            con.connectTimeout = 2_500
            con.readTimeout = 2_500
            try { con.responseCode == 200 } finally { con.disconnect() }
        }.getOrDefault(false)

        /** Entra con correo y contraseña de Immich y devuelve la sesión (accessToken). */
        fun entrar(base: String, correo: String, contrasena: String): String {
            val con = URL("$base/api/auth/login").openConnection() as HttpURLConnection
            con.requestMethod = "POST"
            con.connectTimeout = 8_000
            con.readTimeout = 15_000
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/json")
            try {
                con.outputStream.use {
                    it.write(JSONObject().put("email", correo).put("password", contrasena).toString().toByteArray())
                }
                val codigo = con.responseCode
                if (codigo !in 200..299) throw ErrorImmich(if (codigo == 400) 401 else codigo, "al entrar")
                return JSONObject(con.inputStream.bufferedReader().use { it.readText() }).getString("accessToken")
            } finally {
                con.disconnect()
            }
        }

        /** "192.168.1.50" → "http://192.168.1.50:2283" */
        fun normalizar(texto: String): String {
            val t = texto.trim().trimEnd('/')
            if (t.isEmpty()) return ""
            if (t.startsWith("http://") || t.startsWith("https://")) return t
            return if (t.contains(":")) "http://$t" else "http://$t:2283"
        }
    }
}
