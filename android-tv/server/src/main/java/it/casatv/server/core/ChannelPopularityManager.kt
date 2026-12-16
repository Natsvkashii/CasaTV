package it.casatv.server.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Dynamic channel popularity & watch-time analytics manager:
 * - Queries live `watch_history` per profile to compute Top 4 frequent countries
 *   and per-channel user watch duration (`most_watched` sort).
 * - Periodically fetches live public channel fame rankings per country from
 *   Wikidata SPARQL (24h SQLite cache in `casatv-popularity.db`) so every country
 *   stays up to date without static hardcoded channel lists (`famous` sort).
 */
class ChannelPopularityManager private constructor(private val app: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Boolean>()
    private val popularityMemCache = ConcurrentHashMap<String, Pair<Long, Map<String, Int>>>()
    private val writeLock = Any()
    private val dbFile = File(app.noBackupFilesDir, "casatv-popularity.db")

    private val popDb: SQLiteDatabase by lazy {
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).apply {
            enableWriteAheadLogging()
            execSQL("PRAGMA synchronous=NORMAL")
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS popularity_feeds (
                    country TEXT PRIMARY KEY,
                    fetched_at INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'pending'
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS popularity_entries (
                    country TEXT NOT NULL,
                    norm_name TEXT NOT NULL,
                    compact_name TEXT NOT NULL,
                    sitelinks INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (country, norm_name)
                )
                """.trimIndent(),
            )
            execSQL("CREATE INDEX IF NOT EXISTS idx_pop_compact ON popularity_entries(country, compact_name)")
        }
    }

    /**
     * Computes up to 4 most-frequent countries for [profileId] ordered by
     * cumulative watch duration in `watch_history`, padded with [defaultCountry]
     * and common defaults if the user has fewer than 4 watched countries.
     */
    fun topCountriesForProfile(profileId: String, defaultCountry: String, serverDb: ServerDatabase): List<String> {
        val ranked = ArrayList<String>(4)
        val seen = HashSet<String>(8)
        runCatching {
            serverDb.readableDatabase.rawQuery(
                """
                SELECT UPPER(TRIM(country)) AS cc, SUM(CASE WHEN duration_sec > 0 THEN duration_sec ELSE 15 END) AS score
                FROM watch_history
                WHERE profile_id = ? AND TRIM(country) != ''
                GROUP BY cc
                ORDER BY score DESC
                LIMIT 8
                """.trimIndent(),
                arrayOf(profileId),
            ).use { cur ->
                while (cur.moveToNext() && ranked.size < 4) {
                    val cc = normalizeCountry(cur.getString(0))
                    if (cc.length == 2 && seen.add(cc)) ranked.add(cc)
                }
            }
        }
        val def = normalizeCountry(defaultCountry)
        if (def.length == 2 && seen.add(def) && ranked.size < 4) {
            ranked.add(def)
        }
        for (fallback in FALLBACK_COUNTRIES) {
            if (ranked.size >= 4) break
            if (seen.add(fallback)) ranked.add(fallback)
        }
        return ranked.take(4)
    }

    fun ensureCountryFreshAsync(country: String) {
        val cc = normalizeCountry(country)
        if (cc !in COUNTRY_QIDS || !isCountryStale(cc)) return
        if (inFlight.putIfAbsent(cc, true) != null) return
        scope.launch {
            try {
                fetchAndStoreCountryPopularity(cc)
            } finally {
                inFlight.remove(cc)
            }
        }
    }

    private fun ensureCountryFreshBlockingIfEmpty(country: String) {
        val cc = normalizeCountry(country)
        if (cc !in COUNTRY_QIDS) return
        if (hasAnyEntries(cc)) {
            ensureCountryFreshAsync(cc)
            return
        }
        if (inFlight.putIfAbsent(cc, true) != null) return
        try {
            fetchAndStoreCountryPopularity(cc)
        } finally {
            inFlight.remove(cc)
        }
    }

    private data class RankedChannelEntry(
        val channel: IptvChannel,
        val score: Long,
        val lowerName: String,
    )

    private val PLACEHOLDER_CHANNEL_RE = Regex(
        """(?i)\b(no\s*match|no\s*game|no\s*event|no\s*signal|offline|off\s*air|coming\s*soon|evento\s*terminato|nessun\s*evento|test\s*channel|placeholder|banner|separator)\b""",
    )

    fun rankChannels(
        country: String?,
        sortMode: String,
        profileId: String,
        channels: List<IptvChannel>,
        serverDb: ServerDatabase,
    ): List<IptvChannel> {
        if (channels.isEmpty()) return channels
        val cc = normalizeCountry(country.orEmpty())
        if (cc.length == 2) {
            ensureCountryFreshAsync(cc)
        }
        val fameMap = if (cc.length == 2) loadPopularityScores(cc) else emptyMap()
        val watchDurations = if (sortMode == "most_watched") loadUserWatchScores(profileId, serverDb) else emptyMap()

        val scored = ArrayList<RankedChannelEntry>(channels.size)
        for (ch in channels) {
            val norm = normalizeChannelTitle(serverDb, ch)
            val fame = lookupFameScore(fameMap, norm, ch.name)
            val mirrors = ch.sourceCount.coerceAtMost(200).toLong()
            val isPlaceholder = PLACEHOLDER_CHANNEL_RE.containsMatchIn(ch.name)
            val score = if (sortMode == "most_watched") {
                val userSec = watchDurations[ch.id]
                    ?: watchDurations["name:$norm"]
                    ?: 0L
                if (isPlaceholder && userSec == 0L) {
                    -10_000L
                } else {
                    // User's own watch time dominates, then mirror diffusion & Wikidata fame break ties
                    (userSec.coerceAtMost(1_000_000L) * 100L) + (mirrors * 15L) + fame.coerceAtMost(120)
                }
            } else {
                if (isPlaceholder) {
                    -10_000L
                } else {
                    // Real playlist diffusion (mirrors) + Wikidata boost for widely carried national networks
                    val cappedFame = fame.coerceAtMost(120).toLong()
                    val wikidataBonus = if (mirrors >= 3L) cappedFame * 20L else cappedFame * 3L
                    (mirrors * 40L) + wikidataBonus
                }
            }
            scored.add(RankedChannelEntry(ch, score, ch.name.lowercase(Locale.ROOT)))
        }
        scored.sortWith(
            compareByDescending<RankedChannelEntry> { it.score }
                .thenBy { it.lowerName },
        )
        return scored.map { it.channel }
    }

    private fun loadUserWatchScores(profileId: String, serverDb: ServerDatabase): Map<String, Long> {
        val map = HashMap<String, Long>(128)
        runCatching {
            serverDb.readableDatabase.rawQuery(
                """
                SELECT item_id, channel_name, SUM(CASE WHEN duration_sec > 0 THEN duration_sec ELSE 10 END) AS total_sec
                FROM watch_history
                WHERE profile_id = ?
                GROUP BY item_id, channel_name
                """.trimIndent(),
                arrayOf(profileId),
            ).use { cur ->
                while (cur.moveToNext()) {
                    val id = cur.getString(0).orEmpty()
                    val name = normalizeText(cur.getString(1).orEmpty())
                    val sec = cur.getLong(2)
                    if (id.isNotBlank()) map[id] = (map[id] ?: 0L) + sec
                    if (name.isNotBlank()) map["name:$name"] = (map["name:$name"] ?: 0L) + sec
                }
            }
        }
        return map
    }

    private fun lookupFameScore(fameMap: Map<String, Int>, norm: String, rawName: String): Int {
        if (fameMap.isEmpty()) return 0
        fameMap[norm]?.let { return it }
        val compact = norm.replace(" ", "")
        fameMap[compact]?.let { return it }
        val rawNorm = normalizeText(rawName)
        fameMap[rawNorm]?.let { return it }
        fameMap[rawNorm.replace(" ", "")]?.let { return it }
        return 0
    }

    private fun normalizeChannelTitle(serverDb: ServerDatabase, ch: IptvChannel): String {
        val canonical = serverDb.canonicalLiveGroupKeyAndCountry(ch.name, ch.country, ch.tvgId)
            .first.substringAfter('|', "")
        return normalizeText(canonical.ifBlank { ch.name })
    }

    private fun isCountryStale(cc: String): Boolean {
        val nowSec = System.currentTimeMillis() / 1000L
        return runCatching {
            popDb.rawQuery(
                "SELECT fetched_at FROM popularity_feeds WHERE country = ? LIMIT 1",
                arrayOf(cc),
            ).use { cur ->
                if (!cur.moveToFirst()) return@use true
                (nowSec - cur.getLong(0)) >= FEED_TTL_SECONDS
            }
        }.getOrDefault(true)
    }

    private fun hasAnyEntries(cc: String): Boolean {
        return runCatching {
            popDb.rawQuery(
                "SELECT COUNT(*) FROM popularity_entries WHERE country = ?",
                arrayOf(cc),
            ).use { cur -> cur.moveToFirst() && cur.getInt(0) > 0 }
        }.getOrDefault(false)
    }

    private fun loadPopularityScores(cc: String): Map<String, Int> {
        val nowMs = System.currentTimeMillis()
        popularityMemCache[cc]?.let { (ts, cachedMap) ->
            if (nowMs - ts < 600_000L) return cachedMap
        }
        val map = HashMap<String, Int>(256)
        runCatching {
            popDb.rawQuery(
                "SELECT norm_name, compact_name, sitelinks FROM popularity_entries WHERE country = ?",
                arrayOf(cc),
            ).use { cur ->
                while (cur.moveToNext()) {
                    val norm = cur.getString(0)
                    val compact = cur.getString(1)
                    val sl = cur.getInt(2)
                    if (norm.isNotBlank() && (map[norm] ?: 0) < sl) map[norm] = sl
                    if (compact.length >= 2 && (map[compact] ?: 0) < sl) map[compact] = sl
                }
            }
        }
        popularityMemCache[cc] = nowMs to map
        return map
    }

    private fun fetchAndStoreCountryPopularity(cc: String) {
        val qid = COUNTRY_QIDS[cc] ?: return
        val nowSec = System.currentTimeMillis() / 1000L
        val langHint = COUNTRY_LANGS[cc] ?: "en"
        val sparql = """
            SELECT ?itemLabel (MAX(?sl) AS ?sitelinks) WHERE {
              VALUES ?t { wd:Q2001305 wd:Q1616075 wd:Q141683 }
              ?item wdt:P31 ?t .
              ?item wdt:P17 wd:$qid .
              ?item wikibase:sitelinks ?sl .
              SERVICE wikibase:label { bd:serviceParam wikibase:language "$langHint,en". }
            }
            GROUP BY ?itemLabel
            ORDER BY DESC(?sitelinks)
            LIMIT 250
        """.trimIndent()
        val url = "https://query.wikidata.org/sparql?query=" + URLEncoder.encode(sparql, "UTF-8")

        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/sparql-results+json")
                setRequestProperty("User-Agent", "CasaTV-Server/26.12")
            }
            try {
                if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP ${conn.responseCode}")
                val payload = conn.inputStream.bufferedReader().use { it.readText() }
                val bindings = JSONObject(payload).getJSONObject("results").getJSONArray("bindings")
                val entries = ArrayList<Triple<String, String, Int>>(bindings.length())
                val bestPerNorm = HashMap<String, Int>(bindings.length())
                for (i in 0 until bindings.length()) {
                    val row = bindings.getJSONObject(i)
                    val label = row.optJSONObject("itemLabel")?.optString("value").orEmpty()
                    val sl = row.optJSONObject("sitelinks")?.optString("value")?.toIntOrNull() ?: continue
                    val norm = normalizeText(label)
                    if (norm.length < 2 || norm.startsWith("q") && norm.drop(1).all { it.isDigit() }) continue
                    if ((bestPerNorm[norm] ?: 0) < sl) {
                        bestPerNorm[norm] = sl
                    }
                }
                for ((norm, sl) in bestPerNorm) {
                    entries.add(Triple(norm, norm.replace(" ", ""), sl))
                }
                synchronized(writeLock) {
                    popDb.beginTransactionNonExclusive()
                    try {
                        popDb.delete("popularity_entries", "country = ?", arrayOf(cc))
                        popDb.compileStatement(
                            "INSERT OR REPLACE INTO popularity_entries(country, norm_name, compact_name, sitelinks) VALUES(?,?,?,?)",
                        ).use { stmt ->
                            for ((norm, compact, sl) in entries) {
                                stmt.clearBindings()
                                stmt.bindString(1, cc)
                                stmt.bindString(2, norm)
                                stmt.bindString(3, compact)
                                stmt.bindLong(4, sl.toLong())
                                stmt.executeInsert()
                            }
                        }
                        popDb.execSQL(
                            "INSERT OR REPLACE INTO popularity_feeds(country, fetched_at, status) VALUES(?,?,?)",
                            arrayOf(cc, nowSec, "ok"),
                        )
                        popDb.setTransactionSuccessful()
                    } finally {
                        popDb.endTransaction()
                    }
                }
                popularityMemCache.remove(cc)
                Log.i("CasaPopularity", "$cc: caricati ${entries.size} canali famosi live da Wikidata")
            } finally {
                conn.disconnect()
            }
        }.onFailure { err ->
            Log.w("CasaPopularity", "$cc: errore sync popolarità (${err.message})")
            synchronized(writeLock) {
                runCatching {
                    popDb.execSQL(
                        "INSERT OR REPLACE INTO popularity_feeds(country, fetched_at, status) VALUES(?,?,?)",
                        arrayOf(cc, nowSec - FEED_TTL_SECONDS + 900L, "error"),
                    )
                }
            }
        }
    }

    companion object {
        private const val FEED_TTL_SECONDS = 24L * 3600L
        private val FALLBACK_COUNTRIES = listOf("IT", "US", "ES", "GB")
        private val DIACRITICS_RE = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val NOISE_RE = Regex("\\b(fhd|uhd|4k|hd|sd|tv|channel|television)\\b")
        private val NON_ALNUM_RE = Regex("[^a-z0-9]+")

        private val COUNTRY_QIDS = mapOf(
            "IT" to "Q38",
            "US" to "Q30",
            "GB" to "Q145",
            "ES" to "Q29",
            "DE" to "Q183",
            "FR" to "Q142",
            "PT" to "Q45",
            "BR" to "Q155",
            "MX" to "Q96",
            "AR" to "Q414",
            "CA" to "Q16",
            "JP" to "Q17",
            "NL" to "Q55",
            "BE" to "Q31",
            "CH" to "Q39",
            "AT" to "Q40",
            "PL" to "Q36",
            "RO" to "Q218",
            "GR" to "Q41",
            "TR" to "Q43",
            "AU" to "Q408",
            "CO" to "Q739",
            "CL" to "Q298",
            "PE" to "Q419",
            "EC" to "Q736",
            "RU" to "Q159",
            "UA" to "Q212",
            "IN" to "Q668",
        )

        private val COUNTRY_LANGS = mapOf(
            "IT" to "it",
            "ES" to "es",
            "MX" to "es",
            "AR" to "es",
            "CO" to "es",
            "CL" to "es",
            "PE" to "es",
            "EC" to "es",
            "FR" to "fr",
            "BE" to "fr,nl",
            "DE" to "de",
            "AT" to "de",
            "CH" to "de,fr,it",
            "PT" to "pt",
            "BR" to "pt",
            "JP" to "ja",
            "NL" to "nl",
            "PL" to "pl",
            "RO" to "ro",
            "GR" to "el",
            "TR" to "tr",
            "RU" to "ru",
            "UA" to "uk",
        )

        @Volatile
        private var instance: ChannelPopularityManager? = null

        fun get(context: Context): ChannelPopularityManager =
            instance ?: synchronized(this) {
                instance ?: ChannelPopularityManager(context.applicationContext).also { instance = it }
            }

        private fun normalizeCountry(raw: String): String =
            raw.trim().uppercase(Locale.ROOT).let { if (it == "UK") "GB" else it }

        private fun normalizeText(raw: String): String =
            Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .replace(DIACRITICS_RE, "")
                .replace("rai uno", "rai 1")
                .replace("rai due", "rai 2")
                .replace("rai tre", "rai 3")
                .replace("canale cinque", "canale 5")
                .replace("italia uno", "italia 1")
                .replace("rete quattro", "rete 4")
                .replace(NOISE_RE, " ")
                .replace(NON_ALNUM_RE, " ")
                .trim()
    }
}
