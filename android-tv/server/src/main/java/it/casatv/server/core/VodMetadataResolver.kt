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
        val cacheKey = "v2:$lang:${if (isSeries) "series" else "movie"}:${clean.title.lowercase(Locale.ROOT)}:${clean.year.orEmpty()}"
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
            val resolved = fetchFreshMetadata(clean.title, clean.year, isSeries, lang, channel.url)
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
        streamUrl: String,
    ): VodMetadataInfo {
        return if (isSeries) {
            fetchSeriesMetadata(title, year, lang)
        } else {
            fetchMovieMetadata(title, year, lang, streamUrl)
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

        fun applyTvMazeShow(show: JSONObject, fetchSeparateCast: Boolean) {
            val showId = show.optInt("id", 0)
            val name = optCleanString(show, "name")
            if (name.isNotBlank()) resolvedTitle = name
            val premiered = optCleanString(show, "premiered")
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
                    if (g.isNotBlank() && g !in genres) genres += g
                }
            }
            val netName = show.optJSONObject("network")?.let { optCleanString(it, "name") }.orEmpty()
                .ifBlank { show.optJSONObject("webChannel")?.let { optCleanString(it, "name") }.orEmpty() }
            if (netName.isNotBlank()) creator = netName

            val summaryHtml = optCleanString(show, "summary")
            if (summaryHtml.isNotBlank()) {
                overview = stripHtml(summaryHtml)
            }
            val imgObj = show.optJSONObject("image")
            if (imgObj != null) {
                posterUrl = optCleanString(imgObj, "original")
                    .ifBlank { optCleanString(imgObj, "medium") }
            }

            val embeddedCast = show.optJSONObject("_embedded")?.optJSONArray("cast")
            val castArr = embeddedCast ?: if (fetchSeparateCast && showId > 0) {
                httpGetText("https://api.tvmaze.com/shows/$showId/cast")
                    ?.let { runCatching { JSONArray(it) }.getOrNull() }
            } else {
                null
            }
            if (castArr != null) {
                val seenCast = HashSet<String>(8)
                for (i in 0 until minOf(castArr.length(), 10)) {
                    val person = castArr.optJSONObject(i)?.optJSONObject("person") ?: continue
                    val pName = optCleanString(person, "name")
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
                            if (optCleanString(item, "type").equals("background", ignoreCase = true)) {
                                val orig = item.optJSONObject("resolutions")
                                    ?.optJSONObject("original")
                                    ?.let { optCleanString(it, "url") }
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

        val encoded = URLEncoder.encode(title, "UTF-8")
        val tvJson = httpGetText("https://api.tvmaze.com/singlesearch/shows?q=$encoded&embed=cast")
        if (tvJson != null) {
            runCatching { applyTvMazeShow(JSONObject(tvJson), fetchSeparateCast = false) }
        } else {
            val searchJson = httpGetText("https://api.tvmaze.com/search/shows?q=$encoded")
            if (searchJson != null) {
                runCatching {
                    val arr = JSONArray(searchJson)
                    val targetSimple = simplifyMatch(title)
                    val targetYear = year?.toIntOrNull()
                    var bestShow: JSONObject? = null
                    var bestScore = Int.MIN_VALUE
                    for (i in 0 until arr.length()) {
                        val show = arr.optJSONObject(i)?.optJSONObject("show") ?: continue
                        val showName = optCleanString(show, "name")
                        if (showName.isBlank()) continue
                        val simpleShow = simplifyMatch(showName)
                        var score = when {
                            simpleShow == targetSimple -> 100
                            simpleShow.contains(targetSimple) || targetSimple.contains(simpleShow) -> 45
                            else -> 0
                        }
                        val premYear = optCleanString(show, "premiered").take(4).toIntOrNull()
                        if (targetYear != null && premYear != null) {
                            score += when {
                                premYear == targetYear -> 30
                                kotlin.math.abs(premYear - targetYear) > 2 -> -50
                                else -> 0
                            }
                        }
                        if (optCleanString(show, "summary").isNotBlank()) score += 10
                        if (score > bestScore) {
                            bestScore = score
                            bestShow = show
                        }
                    }
                    if (bestShow != null && bestScore >= 45) {
                        applyTvMazeShow(bestShow, fetchSeparateCast = true)
                    }
                }
            }
        }

        // iTunes fallback / localization for TV series
        if (overview.isBlank() || lang != "en") {
            val countries = if (lang == "en") listOf("us") else if (overview.isBlank()) listOf(lang, "us") else listOf(lang)
            val targetSimple = simplifyMatch(resolvedTitle)
            val filterYear = resolvedYear.ifBlank { year.orEmpty() }.toIntOrNull()
            for (c in countries) {
                val body = httpGetText("https://itunes.apple.com/search?term=${URLEncoder.encode(resolvedTitle, "UTF-8")}&media=tvShow&entity=tvSeason&limit=6&country=$c")
                    ?: continue
                val matched = runCatching {
                    val results = JSONObject(body).optJSONArray("results") ?: return@runCatching false
                    var best: JSONObject? = null
                    var bestScore = Int.MIN_VALUE
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        val candName = optCleanString(item, "collectionName").ifBlank { optCleanString(item, "trackName") }
                        if (candName.isBlank()) continue
                        val simpleCand = simplifyMatch(candName.replace(Regex("""(?:,\s*|\s+)(?:Season|Stagione|Temporada)\s*\d+$""", RegexOption.IGNORE_CASE), ""))
                        var score = when {
                            simpleCand == targetSimple -> 100
                            simpleCand.contains(targetSimple) || targetSimple.contains(simpleCand) -> 45
                            else -> 0
                        }
                        val relYear = optCleanString(item, "releaseDate").take(4).toIntOrNull()
                        if (filterYear != null && relYear != null) {
                            score += when {
                                relYear == filterYear -> 30
                                kotlin.math.abs(relYear - filterYear) > 2 -> -50
                                else -> 0
                            }
                        }
                        val desc = optCleanString(item, "longDescription").ifBlank { optCleanString(item, "description") }
                        if (desc.isNotBlank()) score += 10
                        if (score > bestScore) {
                            bestScore = score
                            best = item
                        }
                    }
                    val item = best?.takeIf { bestScore >= 40 } ?: return@runCatching false
                    val desc = optCleanString(item, "longDescription").ifBlank { optCleanString(item, "description") }
                    if (desc.isNotBlank() && (overview.isBlank() || (c == lang && lang != "en" && desc.length > 40))) {
                        overview = stripHtml(desc)
                    }
                    val gName = optCleanString(item, "primaryGenreName")
                    if (gName.isNotBlank() && gName !in genres) genres += gName
                    if (posterUrl.isBlank()) {
                        val art = optCleanString(item, "artworkUrl100")
                        if (art.isNotBlank()) {
                            posterUrl = art.replace(Regex("""/\d+x\d+bb\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE), "/900x1350bb.$1")
                        }
                    }
                    if (source.isBlank()) source = "itunes-$c"
                    true
                }.getOrDefault(false)
                if (matched && overview.isNotBlank()) break
            }
        }

        // For Italian/Spanish UI or missing series info, check Wikipedia summary
        if (overview.isBlank() || backdropUrl.isBlank() || (lang != "en" && source == "tvmaze")) {
            val lookupYear = resolvedYear.ifBlank { year }
            var wikiLang = lang
            var wiki = fetchWikipediaSummary(resolvedTitle, lookupYear, lang, isSeries = true)
            if (wiki == null && lang != "en" && overview.isBlank()) {
                wikiLang = "en"
                wiki = fetchWikipediaSummary(resolvedTitle, lookupYear, "en", isSeries = true)
            }
            if (wiki != null) {
                if (wiki.extract.length > 40 && (overview.isBlank() || (wikiLang == lang && lang != "en"))) {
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
            creatorOrDirector = creator,
            backdropUrl = backdropUrl,
            posterUrl = posterUrl,
            source = source,
        )
    }

    private fun fetchMovieMetadata(title: String, year: String?, lang: String, streamUrl: String): VodMetadataInfo {
        var resolvedTitle = title
        var originalTitle = ""
        var resolvedYear = year.orEmpty()
        var runtimeMin = 0
        var rating = ""
        var overview = ""
        val genres = ArrayList<String>(4)
        val cast = ArrayList<String>(6)
        var director = ""
        var posterUrl = ""
        var backdropUrl = ""
        var source = ""

        val xt = if (streamUrl.isNotBlank()) fetchXtreamVodInfo(streamUrl) else null
        if (xt != null) {
            originalTitle = xt.originalTitle
            if (xt.year.isNotBlank() && resolvedYear.isBlank()) resolvedYear = xt.year
            if (xt.runtimeMinutes > 0) runtimeMin = xt.runtimeMinutes
            if (xt.rating.isNotBlank()) rating = xt.rating
            if (xt.overview.isNotBlank()) overview = xt.overview
            genres.addAll(xt.genres)
            cast.addAll(xt.cast)
            if (xt.creatorOrDirector.isNotBlank()) director = xt.creatorOrDirector
            if (xt.posterUrl.isNotBlank()) posterUrl = xt.posterUrl
            if (xt.backdropUrl.isNotBlank()) backdropUrl = xt.backdropUrl
            source = xt.source
        }

        if (overview.isBlank() || (lang != "en" && source == "xtream") || posterUrl.isBlank()) {
            val countries = when {
                source == "xtream" && overview.isNotBlank() && lang != "en" -> listOf(lang)
                lang == "en" -> listOf("us")
                else -> listOf(lang, "us")
            }
            val encoded = URLEncoder.encode(title, "UTF-8")
            val targetSimple = simplifyMatch(title)
            val filterYear = resolvedYear.ifBlank { year.orEmpty() }.toIntOrNull()
            for (c in countries) {
                val body = httpGetText("https://itunes.apple.com/search?term=$encoded&media=movie&entity=movie&limit=6&country=$c")
                    ?: continue
                val matched = runCatching {
                    val results = JSONObject(body).optJSONArray("results") ?: return@runCatching false
                    var best: JSONObject? = null
                    var bestScore = Int.MIN_VALUE
                    for (i in 0 until results.length()) {
                        val item = results.optJSONObject(i) ?: continue
                        val trackName = optCleanString(item, "trackName")
                        if (trackName.isBlank()) continue
                        val simpleTrack = simplifyMatch(trackName)
                        var score = when {
                            simpleTrack == targetSimple -> 100
                            simpleTrack.contains(targetSimple) || targetSimple.contains(simpleTrack) -> 45
                            else -> 0
                        }
                        val relYear = optCleanString(item, "releaseDate").take(4).toIntOrNull()
                        if (filterYear != null && relYear != null) {
                            score += when {
                                relYear == filterYear -> 30
                                kotlin.math.abs(relYear - filterYear) > 2 -> -50
                                else -> 0
                            }
                        }
                        if (optCleanString(item, "longDescription").isNotBlank()) score += 10
                        if (score > bestScore) {
                            bestScore = score
                            best = item
                        }
                    }
                    val item = best?.takeIf { bestScore >= 40 } ?: return@runCatching false
                    val tName = optCleanString(item, "trackName")
                    if (tName.isNotBlank() && source.isBlank()) resolvedTitle = tName
                    val rel = optCleanString(item, "releaseDate")
                    if (rel.length >= 4 && resolvedYear.isBlank()) resolvedYear = rel.take(4)
                    val millis = item.optLong("trackTimeMillis", 0L)
                    if (millis > 60_000L && runtimeMin == 0) runtimeMin = (millis / 60_000L).toInt()
                    val dir = optCleanString(item, "artistName")
                    if (dir.isNotBlank() && director.isBlank()) director = dir
                    val gName = optCleanString(item, "primaryGenreName")
                    if (gName.isNotBlank() && gName !in genres && genres.size < 4) genres += gName
                    val desc = optCleanString(item, "longDescription")
                        .ifBlank { optCleanString(item, "shortDescription") }
                    if (desc.isNotBlank() && (overview.isBlank() || (c == lang && lang != "en" && desc.length > 40))) {
                        overview = desc
                    }
                    if (posterUrl.isBlank()) {
                        val art = optCleanString(item, "artworkUrl100")
                        if (art.isNotBlank()) {
                            posterUrl = art.replace(Regex("""/\d+x\d+bb\.(jpg|jpeg|png|webp)$""", RegexOption.IGNORE_CASE), "/900x1350bb.$1")
                        }
                    }
                    if (source.isBlank()) source = "itunes-$c"
                    true
                }.getOrDefault(false)
                if (matched && overview.isNotBlank()) break
            }
        }

        if (overview.isBlank() || backdropUrl.isBlank()) {
            val lookupYear = resolvedYear.ifBlank { year }
            var wikiLang = lang
            var wiki = fetchWikipediaSummary(resolvedTitle, lookupYear, lang, isSeries = false)
            if (wiki == null && lang != "en" && overview.isBlank()) {
                wikiLang = "en"
                wiki = fetchWikipediaSummary(resolvedTitle, lookupYear, "en", isSeries = false)
            }
            if (wiki != null) {
                if (wiki.extract.length > 40 && (overview.isBlank() || (wikiLang == lang && lang != "en" && source == "xtream"))) {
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
            originalTitle = originalTitle,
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

    private fun fetchXtreamVodInfo(streamUrl: String): VodMetadataInfo? {
        val m = XTREAM_MOVIE_URL_RE.matchEntire(streamUrl.trim()) ?: return null
        val scheme = m.groupValues[1]
        val host = m.groupValues[2]
        val user = m.groupValues[3]
        val pass = m.groupValues[4]
        val vodId = m.groupValues[5]
        val apiUrl = "$scheme://$host/player_api.php?username=${URLEncoder.encode(user, "UTF-8")}&password=${URLEncoder.encode(pass, "UTF-8")}&action=get_vod_info&vod_id=$vodId"
        val body = httpGetText(apiUrl, userAgent = "IPTVSmartersPro") ?: return null
        return runCatching {
            val root = JSONObject(body)
            val info = root.optJSONObject("info") ?: return@runCatching null
            val plotRaw = optCleanString(info, "plot").ifBlank { optCleanString(info, "description") }
            val overview = if (plotRaw.contains('<')) stripHtml(plotRaw) else plotRaw
            val name = optCleanString(info, "name")
            val originalTitle = optCleanString(info, "o_name")
            val yearSource = listOf(
                optCleanString(info, "releasedate"),
                optCleanString(info, "release_date"),
                optCleanString(info, "year"),
            ).firstOrNull { it.isNotBlank() }.orEmpty()
            val year = YEAR_EXTRACT_RE.find(yearSource)?.value.orEmpty()

            var runtimeMin = 0
            val durSecs = info.optInt("duration_secs", optCleanString(info, "duration_secs").toIntOrNull() ?: 0)
            if (durSecs > 60) {
                runtimeMin = durSecs / 60
            } else {
                val durStr = optCleanString(info, "duration")
                val hms = Regex("""^(\d{1,2}):(\d{2})(?::(\d{2}))?$""").find(durStr)
                if (hms != null) {
                    val h = hms.groupValues[1].toIntOrNull() ?: 0
                    val min = hms.groupValues[2].toIntOrNull() ?: 0
                    val sec = hms.groupValues[3].toIntOrNull() ?: 0
                    val totalMin = h * 60 + min + if (sec >= 30) 1 else 0
                    if (totalMin > 0) runtimeMin = totalMin
                } else {
                    val plainMin = durStr.toIntOrNull() ?: 0
                    if (plainMin > 0) runtimeMin = plainMin
                }
            }

            val rawRating = optCleanString(info, "rating").toDoubleOrNull()
                ?: info.optDouble("rating", Double.NaN).takeIf { !it.isNaN() }
                ?: (optCleanString(info, "rating_5based").toDoubleOrNull()?.times(2.0))
                ?: (info.optDouble("rating_5based", Double.NaN).takeIf { !it.isNaN() }?.times(2.0))
            val rating = if (rawRating != null && rawRating > 0.0) {
                String.format(Locale.US, "%.1f", rawRating)
            } else {
                ""
            }

            val genres = optCleanString(info, "genre")
                .split(',', '/', '|')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(4)

            val cast = optCleanString(info, "cast")
                .ifBlank { optCleanString(info, "actors") }
                .split(',')
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(6)

            val director = optCleanString(info, "director")
            val posterUrl = normalizeTmdbImageUrl(
                optCleanString(info, "movie_image").ifBlank { optCleanString(info, "cover_big") },
                size = "w500",
            )
            val backdropRaw = optCleanString(info, "backdrop").ifBlank {
                when (val bp = info.opt("backdrop_path")) {
                    is JSONArray -> {
                        var first = ""
                        for (i in 0 until bp.length()) {
                            val cand = bp.optString(i).trim()
                            if (cand.isNotBlank() && cand != "null") {
                                first = cand
                                break
                            }
                        }
                        first
                    }
                    is String -> bp.trim().takeIf { it != "null" }.orEmpty()
                    else -> ""
                }
            }
            val backdropUrl = normalizeTmdbImageUrl(backdropRaw, size = "w1280")

            val hasUsefulData = overview.isNotBlank() ||
                cast.isNotEmpty() ||
                director.isNotBlank() ||
                genres.isNotEmpty() ||
                backdropUrl.isNotBlank() ||
                posterUrl.isNotBlank()
            if (!hasUsefulData) return@runCatching null

            VodMetadataInfo(
                title = name,
                originalTitle = originalTitle,
                year = year,
                runtimeMinutes = runtimeMin,
                rating = rating,
                overview = overview,
                genres = genres,
                cast = cast,
                creatorOrDirector = director,
                backdropUrl = backdropUrl,
                posterUrl = posterUrl,
                source = "xtream",
            )
        }.getOrNull()
    }

    private fun normalizeTmdbImageUrl(raw: String, size: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank() || trimmed == "null") return ""
        val expanded = if (trimmed.startsWith("/")) "https://image.tmdb.org/t/p/$size$trimmed" else trimmed
        return if (expanded.startsWith("http://", ignoreCase = true) || expanded.startsWith("https://", ignoreCase = true)) {
            expanded
        } else {
            ""
        }
    }

    private data class WikiSummary(val extract: String, val imageUrl: String)

    private fun fetchWikipediaSummary(title: String, year: String?, lang: String, isSeries: Boolean): WikiSummary? {
        val cleanYear = year?.trim().orEmpty()
        val disambiguated = if (isSeries) {
            when (lang) {
                "it" -> listOf("$title (serie televisiva)", "$title (miniserie televisiva)")
                "es" -> listOf("$title (serie de televisión)")
                else -> listOf("$title (TV series)", "$title (miniseries)")
            }
        } else {
            when (lang) {
                "it" -> listOfNotNull(
                    if (cleanYear.isNotBlank()) "$title (film $cleanYear)" else null,
                    "$title (film)",
                )
                "es" -> listOfNotNull(
                    if (cleanYear.isNotBlank()) "$title (película de $cleanYear)" else null,
                    "$title (película)",
                )
                else -> listOfNotNull(
                    if (cleanYear.isNotBlank()) "$title ($cleanYear film)" else null,
                    "$title (film)",
                )
            }
        }

        for (q in disambiguated) {
            fetchWikiPageSummary(lang, q, requireMediaKeywords = false)?.let { return it }
        }
        fetchWikiPageSummary(lang, title, requireMediaKeywords = true)?.let { return it }

        // Fallback to Wikipedia Search API for titles where exact slug fails (e.g. missing leading "The" or year disambiguation)
        val hint = when {
            isSeries && lang == "it" -> "serie televisiva"
            isSeries && lang == "es" -> "serie"
            isSeries -> "TV series"
            lang == "it" -> "film"
            lang == "es" -> "película"
            else -> "film"
        }
        val searchQuery = listOf(title, hint, cleanYear).filter { it.isNotBlank() }.joinToString(" ")
        val searchBody = httpGetText(
            "https://$lang.wikipedia.org/w/api.php?action=query&list=search&srsearch=${URLEncoder.encode(searchQuery, "UTF-8")}&format=json&srlimit=5",
        ) ?: return null

        val targetSimple = simplifyMatch(title)
        val candidateTitles = runCatching {
            val arr = JSONObject(searchBody).optJSONObject("query")?.optJSONArray("search") ?: return@runCatching emptyList<String>()
            buildList {
                for (i in 0 until arr.length()) {
                    val resTitle = optCleanString(arr.optJSONObject(i) ?: continue, "title")
                    if (resTitle.isBlank()) continue
                    val parenMatch = Regex("""\s*\(([^)]+)\)\s*$""").find(resTitle)
                    val baseTitle = if (parenMatch != null) resTitle.substring(0, parenMatch.range.first).trim() else resTitle
                    if (simplifyMatch(baseTitle) != targetSimple) continue
                    val parenYear = parenMatch?.groupValues?.getOrNull(1)?.let { YEAR_EXTRACT_RE.find(it)?.value }
                    if (cleanYear.isNotBlank() && parenYear != null && parenYear != cleanYear) continue
                    add(resTitle)
                }
            }
        }.getOrDefault(emptyList())

        for (candTitle in candidateTitles) {
            fetchWikiPageSummary(lang, candTitle, requireMediaKeywords = true)?.let { return it }
        }
        return null
    }

    private fun fetchWikiPageSummary(lang: String, pageTitle: String, requireMediaKeywords: Boolean): WikiSummary? {
        val slug = URLEncoder.encode(pageTitle.replace(' ', '_'), "UTF-8").replace("+", "_")
        val jsonStr = httpGetText("https://$lang.wikipedia.org/api/rest_v1/page/summary/$slug") ?: return null
        return runCatching {
            val obj = JSONObject(jsonStr)
            if (optCleanString(obj, "type") == "disambiguation") return@runCatching null
            val extract = optCleanString(obj, "extract")
            if (extract.length < 30) return@runCatching null
            if (requireMediaKeywords) {
                val combined = (optCleanString(obj, "description") + " " + extract).lowercase(Locale.ROOT)
                if (!WIKI_MEDIA_KEYWORD_RE.containsMatchIn(combined)) return@runCatching null
            }
            val img = obj.optJSONObject("originalimage")?.let { optCleanString(it, "source") }.orEmpty()
                .ifBlank { obj.optJSONObject("thumbnail")?.let { optCleanString(it, "source") }.orEmpty() }
            WikiSummary(extract, img)
        }.getOrNull()
    }

    private fun optCleanString(obj: JSONObject, key: String): String {
        if (obj.isNull(key)) return ""
        val v = obj.optString(key).trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    private fun httpGetText(url: String, userAgent: String = "CasaTV/26.12"): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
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
        private val XTREAM_MOVIE_URL_RE = Regex(
            """^(https?)://([^/]+)/movie/([^/]+)/([^/]+)/(\d+)(?:\.[A-Za-z0-9]+)?(?:\?.*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val YEAR_EXTRACT_RE = Regex("""(?:19|20)\d{2}""")
        private val WIKI_MEDIA_KEYWORD_RE = Regex(
            """\b(?:film|movie|series|serie|television|televisiv[aeo]?|pel[ií]cula|miniserie|sitcom|anime|drama|comedy|commedia|thriller|documentar[yio]?|directed|dirett[oa]|dirigid[oa]|starring|interpretat[oa]|protagonizad[oa]|stagion[ei]|season|episod[ei]?)\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}
