package it.casatv.server.core

import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolves rich metadata (synopsis, year, runtime, rating, genres, cast, creator/director,
 * backdrop & poster images) for Movies and TV Series from TVMaze, iTunes Search API, and
 * Wikipedia REST summaries with 7-day SQLite caching and request deduplication.
 */
class VodMetadataResolver(
    private val posterHelper: VodPosterResolver = VodPosterResolver(),
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4000, TimeUnit.MILLISECONDS)
        .callTimeout(6000, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val inFlight = ConcurrentHashMap<String, CompletableFuture<VodMetadataInfo>>()

    fun resolveMetadata(
        db: ServerDatabase,
        channel: IptvChannel,
        showTitle: String? = null,
        language: String = "it",
    ): VodMetadataInfo {
        val isSeries = channel.contentType == "series"
        val clean = posterHelper.normalizeTitleForLookup(channel.name, showTitle)
        val lang = language.take(2).lowercase(Locale.ROOT).let {
            if (it in setOf("it", "es", "en")) it else "it"
        }
        if (clean.title.isBlank()) {
            return VodMetadataInfo(title = showTitle?.ifBlank { null } ?: channel.name)
        }
        val cacheKey = "$lang:${if (isSeries) "series" else "movie"}:${clean.title.lowercase(Locale.ROOT)}:${clean.year.orEmpty()}"
        val cached = db.getVodMetadataCache(cacheKey)
        val now = System.currentTimeMillis()
        if (cached != null) {
            val (payloadJson, updatedAt) = cached
            val parsed = parseCachedInfo(payloadJson, fallbackTitle = showTitle ?: clean.title)
            val isNegative = parsed.overview.isBlank() && parsed.genres.isEmpty() && parsed.cast.isEmpty()
            val ttl = if (isNegative) NEGATIVE_TTL_MS else POSITIVE_TTL_MS
            if (now - updatedAt < ttl) {
                return parsed
            }
        }

        val existingFuture = inFlight[cacheKey]
        if (existingFuture != null) {
            return runCatching { existingFuture.get(6500, TimeUnit.MILLISECONDS) }
                .getOrDefault(VodMetadataInfo(title = showTitle ?: clean.title))
        }

        val future = CompletableFuture<VodMetadataInfo>()
        val prev = inFlight.putIfAbsent(cacheKey, future)
        if (prev != null) {
            return runCatching { prev.get(6500, TimeUnit.MILLISECONDS) }
                .getOrDefault(VodMetadataInfo(title = showTitle ?: clean.title))
        }

        return try {
            val resolved = fetchFreshMetadata(clean.title, clean.year, isSeries, lang)
            db.putVodMetadataCache(cacheKey, serializeInfo(resolved), now)
            future.complete(resolved)
            resolved
        } catch (_: Throwable) {
            val fallback = VodMetadataInfo(title = showTitle ?: clean.title)
            future.complete(fallback)
            fallback
        } finally {
            inFlight.remove(cacheKey, future)
        }
    }

    private fun fetchFreshMetadata(
        title: String,
        year: String?,
        isSeries: Boolean,
        lang: String,
    ): VodMetadataInfo {
        return if (isSeries) {
            fetchSeriesMetadata(title, year, lang)
        } else {
            fetchMovieMetadata(title, year, lang)
        }
    }

    private fun fetchSeriesMetadata(title: String, year: String?, lang: String): VodMetadataInfo {
        var resolvedTitle = title
        var resolvedYear = year.orEmpty()
        var runtimeMin = 0
        var rating = ""
        var overview = ""
        val genres = ArrayList<String>(4)
        val cast = ArrayList<String>(8)
        var creator = ""
        var posterUrl = ""
        var backdropUrl = ""
        var source = ""

        val encoded = URLEncoder.encode(title, "UTF-8")
        val tvJson = httpGetText("https://api.tvmaze.com/singlesearch/shows?q=$encoded&embed=cast")
        if (tvJson != null) {
            runCatching {
                val show = JSONObject(tvJson)
                val showId = show.optInt("id", 0)
                val name = show.optString("name").trim()
                if (name.isNotBlank()) resolvedTitle = name
                val premiered = show.optString("premiered").trim()
                if (premiered.length >= 4 && resolvedYear.isBlank()) {
                    resolvedYear = premiered.take(4)
                }
                val rt = show.optInt("averageRuntime", show.optInt("runtime", 0))
                if (rt > 0) runtimeMin = rt
                val ratingObj = show.optJSONObject("rating")
                val avg = ratingObj?.optDouble("average", Double.NaN) ?: Double.NaN
                if (!avg.isNaN() && avg > 0.0) {
                    rating = String.format(Locale.US, "%.1f", avg)
                }
                val gArr = show.optJSONArray("genres")
                if (gArr != null) {
                    for (i in 0 until minOf(gArr.length(), 4)) {
                        val g = gArr.optString(i).trim()
                        if (g.isNotBlank()) genres += g
                    }
                }
                val netName = show.optJSONObject("network")?.optString("name")?.trim().orEmpty()
                    .ifBlank { show.optJSONObject("webChannel")?.optString("name")?.trim().orEmpty() }
                if (netName.isNotBlank()) creator = netName

                val summaryHtml = show.optString("summary").trim()
                if (summaryHtml.isNotBlank()) {
                    overview = stripHtml(summaryHtml)
                }
                val imgObj = show.optJSONObject("image")
                posterUrl = imgObj?.optString("original")?.trim().orEmpty()
                    .ifBlank { imgObj?.optString("medium")?.trim().orEmpty() }

                val castArr = show.optJSONObject("_embedded")?.optJSONArray("cast")
                if (castArr != null) {
                    val seenCast = HashSet<String>(8)
                    for (i in 0 until minOf(castArr.length(), 10)) {
                        val person = castArr.optJSONObject(i)?.optJSONObject("person") ?: continue
                        val pName = person.optString("name").trim()
                        if (pName.isNotBlank() && seenCast.add(pName)) {
                            cast += pName
                            if (cast.size >= 6) break
                        }
                    }
                }
                source = "tvmaze"

                if (showId > 0) {
                    val imgsJson = httpGetText("https://api.tvmaze.com/shows/$showId/images")
                    if (imgsJson != null) {
                        runCatching {
                            val arr = JSONArray(imgsJson)
                            for (i in 0 until arr.length()) {
                                val item = arr.optJSONObject(i) ?: continue
                                if (item.optString("type").equals("background", ignoreCase = true)) {
                                    val orig = item.optJSONObject("resolutions")
                                        ?.optJSONObject("original")
                                        ?.optString("url")
                                        ?.trim()
                                        .orEmpty()
                                    if (orig.isNotBlank()) {
                                        backdropUrl = orig
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // For Italian/Spanish UI, check Wikipedia localized summary for the resolved title (or query)
        if (lang != "en" || overview.isBlank()) {
            val wiki = fetchWikipediaSummary(resolvedTitle, lang, isSeries = true)
                ?: if (lang != "en") fetchWikipediaSummary(resolvedTitle, "en", isSeries = true) else null
            if (wiki != null) {
                if (wiki.extract.length > 40) {
                    if (lang != "en" || overview.isBlank()) {
                        overview = wiki.extract
                    }
                }
                if (backdropUrl.isBlank() && wiki.imageUrl.isNotBlank()) {
                    backdropUrl = wiki.imageUrl
                }
                if (posterUrl.isBlank() && wiki.imageUrl.isNotBlank()) {
                    posterUrl = wiki.imageUrl
                }
                if (source.isBlank()) source = "wikipedia"
            }
        }

        if (backdropUrl.isBlank() && posterUrl.isNotBlank()) {
            backdropUrl = posterUrl
        }
        return VodMetadataInfo(
            title = resolvedTitle,
            year = resolvedYear,
            runtimeMinutes = runtimeMin,
            rating = rating,
            overview = overview,
            genres = genres,
            cast = cast,
            creatorOrDirector = creator,
            backdropUrl = backdropUrl,
            posterUrl = posterUrl,
            source = source,
        )
    }

    private fun fetchMovieMetadata(title: String, year: String?, lang: String): VodMetadataInfo {
        var resolvedTitle = title
        var resolvedYear = year.orEmpty()
        var runtimeMin = 0
        val rating = ""
        var overview = ""
        val genres = ArrayList<String>(4)
        val cast = ArrayList<String>(6)
        var director = ""
        var posterUrl = ""
        var backdropUrl = ""
        var source = ""

        val countries = listOf(
            when (lang) {
                "it" -> "it"
                "es" -> "es"
                else -> "us"
            },
            "us",
        ).distinct()

        val encoded = URLEncoder.encode(title, "UTF-8")
        val targetSimple = simplifyMatch(title)
        for (c in countries) {
            val body = httpGetText("https://itunes.apple.com/search?term=$encoded&media=movie&entity=movie&limit=6&country=$c")
                ?: continue
            val matched = runCatching {
                val results = JSONObject(body).optJSONArray("results") ?: return@runCatching false
                var best: JSONObject? = null
                var bestScore = Int.MIN_VALUE
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val trackName = item.optString("trackName").trim()
                    if (trackName.isBlank()) continue
                    val simpleTrack = simplifyMatch(trackName)
                    var score = 0
                    if (simpleTrack == targetSimple) score += 100
                    else if (simpleTrack.contains(targetSimple) || targetSimple.contains(simpleTrack)) score += 45
                    val rel = item.optString("releaseDate")
                    if (!year.isNullOrBlank() && rel.startsWith(year)) score += 30
                    if (item.optString("longDescription").isNotBlank()) score += 10
                    if (score > bestScore) {
                        bestScore = score
                        best = item
                    }
                }
                val item = best ?: return@runCatching false
                val tName = item.optString("trackName").trim()
                if (tName.isNotBlank()) resolvedTitle = tName
                val rel = item.optString("releaseDate").trim()
                if (rel.length >= 4 && resolvedYear.isBlank()) resolvedYear = rel.take(4)
                val millis = item.optLong("trackTimeMillis", 0L)
                if (millis > 60_000L) runtimeMin = (millis / 60_000L).toInt()
                val dir = item.optString("artistName").trim()
                if (dir.isNotBlank()) director = dir
                val gName = item.optString("primaryGenreName").trim()
                if (gName.isNotBlank() && gName !in genres) genres += gName
                val desc = item.optString("longDescription").trim()
                    .ifBlank { item.optString("shortDescription").trim() }
                if (desc.isNotBlank()) overview = desc
                val art = item.optString("artworkUrl100").trim()
                if (art.isNotBlank()) {
                    posterUrl = art.replace(Regex("""/\d+x\d+bb\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE), "/900x1350bb.$1")
                }
                source = "itunes-$c"
                true
            }.getOrDefault(false)
            if (matched && overview.isNotBlank()) break
        }

        if (overview.isBlank() || backdropUrl.isBlank()) {
            val wiki = fetchWikipediaSummary(resolvedTitle, lang, isSeries = false)
                ?: if (lang != "en") fetchWikipediaSummary(resolvedTitle, "en", isSeries = false) else null
            if (wiki != null) {
                if (overview.isBlank() && wiki.extract.length > 40) {
                    overview = wiki.extract
                }
                if (backdropUrl.isBlank() && wiki.imageUrl.isNotBlank()) {
                    backdropUrl = wiki.imageUrl
                }
                if (posterUrl.isBlank() && wiki.imageUrl.isNotBlank()) {
                    posterUrl = wiki.imageUrl
                }
                if (source.isBlank()) source = "wikipedia"
            }
        }

        if (backdropUrl.isBlank() && posterUrl.isNotBlank()) {
            backdropUrl = posterUrl
        }
        return VodMetadataInfo(
            title = resolvedTitle,
            year = resolvedYear,
            runtimeMinutes = runtimeMin,
            rating = rating,
            overview = overview,
            genres = genres,
            cast = cast,
            creatorOrDirector = director,
            backdropUrl = backdropUrl,
            posterUrl = posterUrl,
            source = source,
        )
    }

    private data class WikiSummary(val extract: String, val imageUrl: String)

    private fun fetchWikipediaSummary(title: String, lang: String, isSeries: Boolean): WikiSummary? {
        val candidates = listOfNotNull(
            title,
            if (isSeries) "$title (serie televisiva)" else null,
            if (lang == "en" && isSeries) "$title (TV series)" else null,
        )
        for (q in candidates) {
            val slug = URLEncoder.encode(q.replace(' ', '_'), "UTF-8").replace("+", "_")
            val jsonStr = httpGetText("https://$lang.wikipedia.org/api/rest_v1/page/summary/$slug") ?: continue
            val parsed = runCatching {
                val obj = JSONObject(jsonStr)
                if (obj.optString("type") == "disambiguation") return@runCatching null
                val extract = obj.optString("extract").trim()
                if (extract.length < 30) return@runCatching null
                val img = obj.optJSONObject("originalimage")?.optString("source")?.trim().orEmpty()
                    .ifBlank { obj.optJSONObject("thumbnail")?.optString("source")?.trim().orEmpty() }
                WikiSummary(extract, img)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun httpGetText(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "CasaTV/26.12")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            resp.body?.string()?.takeIf { it.isNotBlank() }
        }
    }.getOrNull()

    private fun stripHtml(html: String): String {
        return html
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</p>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<[^>]+>"""), "")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun simplifyMatch(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun serializeInfo(info: VodMetadataInfo): String {
        return JSONObject().apply {
            put("title", info.title)
            put("originalTitle", info.originalTitle)
            put("year", info.year)
            put("runtimeMinutes", info.runtimeMinutes)
            put("rating", info.rating)
            put("overview", info.overview)
            put("genres", JSONArray(info.genres))
            put("cast", JSONArray(info.cast))
            put("creatorOrDirector", info.creatorOrDirector)
            put("backdropUrl", info.backdropUrl)
            put("posterUrl", info.posterUrl)
            put("source", info.source)
        }.toString()
    }

    private fun parseCachedInfo(rawJson: String, fallbackTitle: String): VodMetadataInfo {
        return runCatching {
            val o = JSONObject(rawJson)
            fun arrList(key: String): List<String> {
                val arr = o.optJSONArray(key) ?: return emptyList()
                return buildList {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i).trim()
                        if (s.isNotBlank()) add(s)
                    }
                }
            }
            VodMetadataInfo(
                title = o.optString("title").ifBlank { fallbackTitle },
                originalTitle = o.optString("originalTitle"),
                year = o.optString("year"),
                runtimeMinutes = o.optInt("runtimeMinutes", 0),
                rating = o.optString("rating"),
                overview = o.optString("overview"),
                genres = arrList("genres"),
                cast = arrList("cast"),
                creatorOrDirector = o.optString("creatorOrDirector"),
                backdropUrl = o.optString("backdropUrl"),
                posterUrl = o.optString("posterUrl"),
                source = o.optString("source"),
            )
        }.getOrDefault(VodMetadataInfo(title = fallbackTitle))
    }

    companion object {
        private const val POSITIVE_TTL_MS = 7L * 24L * 3600_000L
        private const val NEGATIVE_TTL_MS = 24L * 3600_000L
    }
}
