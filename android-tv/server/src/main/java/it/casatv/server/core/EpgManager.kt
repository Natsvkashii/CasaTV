package it.casatv.server.core

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Selective country-filtered XMLTV EPG engine.
 *
 * Downloads and indexes lightweight XMLTV feeds ONLY for the countries
 * selected by the user, maps them to deduplicated live CasaTV channels, and
 * attaches each channel's canonical origin timezone so TV clients render both
 * origin-country times and TV-local times side-by-side.
 */
class EpgManager private constructor(private val app: Context) {

    data class CountryFeed(
        val code: String,
        val name: String,
        val feedCode: String,
        val timezone: String,
    ) {
        val feedUrl: String
            get() = "https://epgshare01.online/epgshare01/epg_ripper_${feedCode}.xml.gz"
    }

    data class EpgFeedStatus(
        val country: String,
        val name: String,
        val timezone: String,
        val feedUrl: String,
        val fetchedAt: Long,
        val channelCount: Int,
        val programCount: Int,
        val status: String,
        val error: String,
    )

    data class EpgProgram(
        val xmltvId: String,
        val title: String,
        val description: String,
        val category: String,
        val startSec: Long,
        val stopSec: Long,
        val iconUrl: String = "",
    )

    data class EpgGuideChannel(
        val channel: IptvChannel,
        val country: String,
        val originTimezone: String,
        val xmltvId: String,
        val programs: List<EpgProgram>,
    )

    data class EpgGuideResult(
        val fromSec: Long,
        val toSec: Long,
        val selectedCountries: List<String>,
        val channels: List<EpgGuideChannel>,
    )

    data class EpgSummary(
        val active: Boolean,
        val refreshing: Boolean,
        val selectedCountries: List<String>,
        val sources: Int,
        val programs: Int,
        val matchedChannels: Int,
        val lastUpdateSec: Long?,
    )

    private data class EpgChannelEntry(
        val xmltvId: String,
        val displayName: String,
        val normName: String,
        val compactName: String,
        val iconUrl: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshingFlag = AtomicBoolean(false)
    private val writeLock = Any()
    private val dbFile = File(app.noBackupFilesDir, "casatv-epg.db")

    private val epgDb: SQLiteDatabase by lazy {
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).apply {
            enableWriteAheadLogging()
            execSQL("PRAGMA synchronous=NORMAL")
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS epg_feeds (
                    country TEXT PRIMARY KEY,
                    feed_url TEXT NOT NULL,
                    timezone TEXT NOT NULL,
                    fetched_at INTEGER NOT NULL DEFAULT 0,
                    channel_count INTEGER NOT NULL DEFAULT 0,
                    program_count INTEGER NOT NULL DEFAULT 0,
                    status TEXT NOT NULL DEFAULT 'pending',
                    error TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS epg_channels (
                    xmltv_id TEXT NOT NULL,
                    country TEXT NOT NULL,
                    display_name TEXT NOT NULL,
                    norm_name TEXT NOT NULL,
                    icon_url TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY (country, xmltv_id)
                )
                """.trimIndent(),
            )
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS epg_programs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    country TEXT NOT NULL,
                    xmltv_id TEXT NOT NULL,
                    start_sec INTEGER NOT NULL,
                    stop_sec INTEGER NOT NULL,
                    title TEXT NOT NULL,
                    description TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL DEFAULT '',
                    icon_url TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent(),
            )
            execSQL("CREATE INDEX IF NOT EXISTS idx_epg_ch_norm ON epg_channels(country, norm_name)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_epg_prog_ch_time ON epg_programs(country, xmltv_id, start_sec, stop_sec)")
            execSQL("CREATE INDEX IF NOT EXISTS idx_epg_prog_time ON epg_programs(country, start_sec, stop_sec)")
        }
    }

    fun isRefreshing(): Boolean = refreshingFlag.get()

    fun selectedCountries(): List<String> =
        Prefs.epgCountries(app).filter { it in SUPPORTED_MAP }.ifEmpty { listOf("IT", "US") }

    fun setSelectedCountries(countries: List<String>, triggerRefresh: Boolean = true): List<String> {
        val clean = countries
            .map { it.trim().uppercase(Locale.ROOT).let { cc -> if (cc == "UK") "GB" else cc } }
            .filter { it in SUPPORTED_MAP }
            .distinct()
            .ifEmpty { listOf("IT", "US") }
        Prefs.setEpgCountries(app, clean)
        pruneUnselectedCountries(clean.toSet())
        if (triggerRefresh) {
            refreshSelectedCountriesAsync(force = false)
        }
        return clean
    }

    fun supportedCountries(): List<CountryFeed> = SUPPORTED_COUNTRIES

    fun feedStatuses(): List<EpgFeedStatus> {
        val selected = selectedCountries().toSet()
        val stored = HashMap<String, EpgFeedStatus>()
        runCatching {
            epgDb.rawQuery(
                "SELECT country, feed_url, timezone, fetched_at, channel_count, program_count, status, error FROM epg_feeds",
                null,
            ).use { cur ->
                while (cur.moveToNext()) {
                    val cc = cur.getString(0)
                    val meta = SUPPORTED_MAP[cc]
                    stored[cc] = EpgFeedStatus(
                        country = cc,
                        name = meta?.name ?: cc,
                        timezone = meta?.timezone ?: cur.getString(2),
                        feedUrl = cur.getString(1),
                        fetchedAt = cur.getLong(3),
                        channelCount = cur.getInt(4),
                        programCount = cur.getInt(5),
                        status = cur.getString(6),
                        error = cur.getString(7),
                    )
                }
            }
        }
        return selected.mapNotNull { cc ->
            stored[cc] ?: SUPPORTED_MAP[cc]?.let { feed ->
                EpgFeedStatus(
                    country = feed.code,
                    name = feed.name,
                    timezone = feed.timezone,
                    feedUrl = feed.feedUrl,
                    fetchedAt = 0L,
                    channelCount = 0,
                    programCount = 0,
                    status = "pending",
                    error = "",
                )
            }
        }
    }

    fun summary(): EpgSummary {
        val selected = selectedCountries()
        val placeholders = selected.joinToString(",") { "?" }
        var totalPrograms = 0
        var sourcesOk = 0
        var lastUpdate = 0L
        var channelCount = 0
        if (selected.isNotEmpty()) {
            val args = selected.toTypedArray()
            val nowSec = System.currentTimeMillis() / 1000
            runCatching {
                epgDb.rawQuery(
                    "SELECT COUNT(*) FROM epg_programs WHERE country IN ($placeholders) AND stop_sec >= ?",
                    args + nowSec.toString(),
                ).use { cur ->
                    if (cur.moveToFirst()) totalPrograms = cur.getInt(0)
                }
                epgDb.rawQuery(
                    "SELECT COUNT(*), MAX(fetched_at) FROM epg_feeds WHERE country IN ($placeholders) AND program_count > 0",
                    args,
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        sourcesOk = cur.getInt(0)
                        lastUpdate = cur.getLong(1)
                    }
                }
                epgDb.rawQuery(
                    "SELECT COUNT(*) FROM epg_channels WHERE country IN ($placeholders)",
                    args,
                ).use { cur ->
                    if (cur.moveToFirst()) channelCount = cur.getInt(0)
                }
            }
        }
        return EpgSummary(
            active = totalPrograms > 0 || refreshingFlag.get(),
            refreshing = refreshingFlag.get(),
            selectedCountries = selected,
            sources = sourcesOk,
            programs = totalPrograms,
            matchedChannels = channelCount,
            lastUpdateSec = lastUpdate.takeIf { it > 0L },
        )
    }

    fun startAutoSync() {
        scope.launch {
            runCatching {
                pruneUnselectedCountries(selectedCountries().toSet())
                refreshSelectedCountriesInternal(force = false)
            }.onFailure {
                Log.w("CasaEPG", "AutoSync init error: ${it.message}")
            }
        }
    }

    fun refreshSelectedCountriesAsync(force: Boolean = false): Boolean {
        if (!refreshingFlag.compareAndSet(false, true)) return false
        scope.launch {
            try {
                refreshSelectedCountriesLocked(force)
            } finally {
                refreshingFlag.set(false)
            }
        }
        return true
    }

    private fun refreshSelectedCountriesInternal(force: Boolean) {
        if (!refreshingFlag.compareAndSet(false, true)) return
        try {
            refreshSelectedCountriesLocked(force)
        } finally {
            refreshingFlag.set(false)
        }
    }

    private fun refreshSelectedCountriesLocked(force: Boolean) {
        val selected = selectedCountries()
        val nowSec = System.currentTimeMillis() / 1000
        pruneExpiredPrograms(nowSec)
        val staleFeeds = selected.mapNotNull { SUPPORTED_MAP[it] }.filter { feed ->
            force || isFeedStale(feed.code, nowSec)
        }
        if (staleFeeds.isEmpty()) return

        ActivityLog.event(
            "EPG",
            "Aggiornamento selettivo guida TV per ${staleFeeds.joinToString(",") { it.code }}",
        )
        for (feed in staleFeeds) {
            runCatching {
                downloadAndStoreFeed(feed, nowSec)
            }.onFailure { err ->
                Log.w("CasaEPG", "Feed ${feed.code} fallito: ${err.message}")
                ActivityLog.failure("EPG", "Download feed ${feed.code}", err)
                recordFeedError(feed, nowSec, err.message ?: err.javaClass.simpleName)
            }
        }
    }

    private fun isFeedStale(country: String, nowSec: Long): Boolean {
        return runCatching {
            epgDb.rawQuery(
                "SELECT fetched_at, program_count FROM epg_feeds WHERE country = ?",
                arrayOf(country),
            ).use { cur ->
                if (!cur.moveToFirst()) return@use true
                val fetchedAt = cur.getLong(0)
                val count = cur.getInt(1)
                count == 0 || (nowSec - fetchedAt) >= FEED_TTL_SECONDS
            }
        }.getOrDefault(true)
    }

    private fun pruneUnselectedCountries(selected: Set<String>) {
        synchronized(writeLock) {
            val allCodes = HashSet<String>()
            runCatching {
                epgDb.rawQuery("SELECT DISTINCT country FROM epg_feeds", null).use { cur ->
                    while (cur.moveToNext()) allCodes.add(cur.getString(0))
                }
            }
            val toDrop = allCodes.filter { it !in selected }
            if (toDrop.isEmpty()) return
            epgDb.beginTransactionNonExclusive()
            try {
                for (cc in toDrop) {
                    epgDb.delete("epg_programs", "country = ?", arrayOf(cc))
                    epgDb.delete("epg_channels", "country = ?", arrayOf(cc))
                    epgDb.delete("epg_feeds", "country = ?", arrayOf(cc))
                }
                epgDb.setTransactionSuccessful()
            } finally {
                epgDb.endTransaction()
            }
        }
    }

    private fun pruneExpiredPrograms(nowSec: Long) {
        val cutoff = nowSec - KEEP_PAST_SECONDS
        synchronized(writeLock) {
            runCatching {
                epgDb.delete("epg_programs", "stop_sec < ?", arrayOf(cutoff.toString()))
            }
        }
    }

    private fun recordFeedError(feed: CountryFeed, nowSec: Long, error: String) {
        synchronized(writeLock) {
            runCatching {
                epgDb.execSQL(
                    """
                    INSERT INTO epg_feeds(country, feed_url, timezone, fetched_at, channel_count, program_count, status, error)
                    VALUES(?,?,?,?,0,0,'error',?)
                    ON CONFLICT(country) DO UPDATE SET
                        status='error',
                        error=excluded.error
                    """.trimIndent(),
                    arrayOf(feed.code, feed.feedUrl, feed.timezone, nowSec, error.take(220)),
                )
            }
        }
    }

    private fun downloadAndStoreFeed(feed: CountryFeed, nowSec: Long) {
        val windowStart = nowSec - KEEP_PAST_SECONDS
        val windowEnd = nowSec + KEEP_FUTURE_SECONDS
        val channels = ArrayList<EpgChannelEntry>(256)
        val programs = ArrayList<EpgProgram>(4096)

        val conn = (URL(feed.feedUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "CasaTV-Server/26.12")
            setRequestProperty("Accept-Encoding", "identity")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            BufferedInputStream(conn.inputStream, 32 * 1024).use { raw ->
                GZIPInputStream(raw, 32 * 1024).use { gz ->
                    InputStreamReader(gz, StandardCharsets.UTF_8).use { rawReader ->
                        java.io.PushbackReader(rawReader, 1).use { reader ->
                            val firstChar = reader.read()
                            if (firstChar != -1 && firstChar != 0xFEFF) {
                                reader.unread(firstChar)
                            }
                            parseXmltvStream(
                                reader = reader,
                                windowStart = windowStart,
                                windowEnd = windowEnd,
                                channelsOut = channels,
                                programsOut = programs,
                            )
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }

        val validIds = channels.asSequence().map { it.xmltvId }.toHashSet()
        synchronized(writeLock) {
            epgDb.beginTransactionNonExclusive()
            try {
                epgDb.delete("epg_programs", "country = ?", arrayOf(feed.code))
                epgDb.delete("epg_channels", "country = ?", arrayOf(feed.code))

                epgDb.compileStatement(
                    "INSERT OR REPLACE INTO epg_channels(xmltv_id, country, display_name, norm_name, icon_url) VALUES(?,?,?,?,?)",
                ).use { stmt ->
                    for (ch in channels) {
                        stmt.clearBindings()
                        stmt.bindString(1, ch.xmltvId)
                        stmt.bindString(2, feed.code)
                        stmt.bindString(3, ch.displayName)
                        stmt.bindString(4, ch.normName)
                        stmt.bindString(5, ch.iconUrl)
                        stmt.executeInsert()
                    }
                }

                var insertedPrograms = 0
                epgDb.compileStatement(
                    "INSERT INTO epg_programs(country, xmltv_id, start_sec, stop_sec, title, description, category, icon_url) VALUES(?,?,?,?,?,?,?,?)",
                ).use { stmt ->
                    for (prog in programs) {
                        if (validIds.isNotEmpty() && prog.xmltvId !in validIds) continue
                        stmt.clearBindings()
                        stmt.bindString(1, feed.code)
                        stmt.bindString(2, prog.xmltvId)
                        stmt.bindLong(3, prog.startSec)
                        stmt.bindLong(4, prog.stopSec)
                        stmt.bindString(5, prog.title)
                        stmt.bindString(6, prog.description)
                        stmt.bindString(7, prog.category)
                        stmt.bindString(8, prog.iconUrl)
                        stmt.executeInsert()
                        insertedPrograms++
                    }
                }

                epgDb.execSQL(
                    """
                    INSERT INTO epg_feeds(country, feed_url, timezone, fetched_at, channel_count, program_count, status, error)
                    VALUES(?,?,?,?,?,?,?,?)
                    ON CONFLICT(country) DO UPDATE SET
                        feed_url=excluded.feed_url,
                        timezone=excluded.timezone,
                        fetched_at=excluded.fetched_at,
                        channel_count=excluded.channel_count,
                        program_count=excluded.program_count,
                        status='ok',
                        error=''
                    """.trimIndent(),
                    arrayOf(
                        feed.code,
                        feed.feedUrl,
                        feed.timezone,
                        nowSec,
                        channels.size,
                        programs.size,
                        "ok",
                        "",
                    ),
                )
                epgDb.setTransactionSuccessful()
            } finally {
                epgDb.endTransaction()
            }
        }
        Log.i("CasaEPG", "${feed.code}: ${channels.size} canali EPG, ${programs.size} programmi")
        ActivityLog.event(
            "EPG",
            "${feed.code}: scaricati ${channels.size} canali e ${programs.size} programmi",
            "OK",
        )
    }

    private fun parseXmltvStream(
        reader: java.io.Reader,
        windowStart: Long,
        windowEnd: Long,
        channelsOut: MutableList<EpgChannelEntry>,
        programsOut: MutableList<EpgProgram>,
    ) {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser().apply { setInput(reader) }

        var curChannelId = ""
        var curDisplayName = ""
        var curChannelIcon = ""

        var curProgChannel = ""
        var curProgStart = 0L
        var curProgStop = 0L
        var curProgTitle = ""
        var curProgDesc = ""
        var curProgCategory = ""
        var curProgIcon = ""
        var curTag = ""
        var insideChannel = false
        var insideProgramme = false

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name?.lowercase(Locale.ROOT).orEmpty()
                    curTag = tag
                    when (tag) {
                        "channel" -> {
                            insideChannel = true
                            curChannelId = parser.getAttributeValue(null, "id")?.trim().orEmpty()
                            curDisplayName = ""
                            curChannelIcon = ""
                        }
                        "programme" -> {
                            insideProgramme = true
                            curProgChannel = parser.getAttributeValue(null, "channel")?.trim().orEmpty()
                            curProgStart = parseXmltvEpoch(parser.getAttributeValue(null, "start"))
                            curProgStop = parseXmltvEpoch(parser.getAttributeValue(null, "stop"))
                            curProgTitle = ""
                            curProgDesc = ""
                            curProgCategory = ""
                            curProgIcon = ""
                        }
                        "icon" -> {
                            val src = parser.getAttributeValue(null, "src")?.trim().orEmpty()
                            if (src.isNotEmpty()) {
                                if (insideChannel && curChannelIcon.isEmpty()) curChannelIcon = src
                                else if (insideProgramme && curProgIcon.isEmpty()) curProgIcon = src
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val txt = parser.text?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        if (insideChannel && curTag == "display-name" && curDisplayName.isEmpty()) {
                            curDisplayName = txt
                        } else if (insideProgramme) {
                            when (curTag) {
                                "title" -> if (curProgTitle.isEmpty()) curProgTitle = txt
                                "desc" -> if (curProgDesc.isEmpty()) curProgDesc = txt.take(420)
                                "category" -> if (curProgCategory.isEmpty()) curProgCategory = txt.take(64)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name?.lowercase(Locale.ROOT)) {
                        "channel" -> {
                            if (curChannelId.isNotEmpty()) {
                                val label = curDisplayName.ifBlank { curChannelId.substringBeforeLast('.') }
                                val norm = normalizeEpgName(label)
                                if (norm.isNotEmpty()) {
                                    channelsOut.add(
                                        EpgChannelEntry(
                                            xmltvId = curChannelId,
                                            displayName = label,
                                            normName = norm,
                                            compactName = norm.replace(" ", ""),
                                            iconUrl = curChannelIcon,
                                        ),
                                    )
                                }
                            }
                            insideChannel = false
                        }
                        "programme" -> {
                            if (curProgChannel.isNotEmpty() && curProgStart > 0L && curProgTitle.isNotEmpty()) {
                                val effectiveStop = if (curProgStop > curProgStart) curProgStop else curProgStart + 1800L
                                if (effectiveStop >= windowStart && curProgStart <= windowEnd) {
                                    programsOut.add(
                                        EpgProgram(
                                            xmltvId = curProgChannel,
                                            title = curProgTitle.take(180),
                                            description = curProgDesc,
                                            category = curProgCategory,
                                            startSec = curProgStart,
                                            stopSec = effectiveStop,
                                            iconUrl = curProgIcon,
                                        ),
                                    )
                                }
                            }
                            insideProgramme = false
                        }
                    }
                    curTag = ""
                }
            }
            event = parser.next()
        }
    }

    /**
     * Returns the EPG timeline guide strictly filtered to the user's selected
     * countries (and optionally narrowed to a subset passed in [requestedCountries]).
     */
    fun buildGuide(
        requestedCountries: List<String>? = null,
        fromSec: Long,
        toSec: Long,
        perCountryLimit: Int = 200,
    ): EpgGuideResult {
        val selected = selectedCountries()
        val effectiveCountries = if (requestedCountries.isNullOrEmpty()) {
            selected
        } else {
            val req = requestedCountries
                .map { it.trim().uppercase(Locale.ROOT).let { cc -> if (cc == "UK") "GB" else cc } }
                .toSet()
            selected.filter { it in req }.ifEmpty { selected }
        }

        val serverDb = ServerDatabase.get(app)
        val out = ArrayList<EpgGuideChannel>()

        for (cc in effectiveCountries) {
            val originTz = SUPPORTED_MAP[cc]?.timezone ?: "UTC"
            val epgChannels = loadEpgChannelsForCountry(cc)
            val programsByXmltv = loadProgramsForCountry(cc, fromSec, toSec)
            val catalogChannels = serverDb.queryChannels(
                country = cc,
                contentType = "live",
                sortByPopularity = true,
                dedupLive = true,
                limit = 1800,
                offset = 0,
            ).first

            val matchIndex = EpgMatchIndex(epgChannels, serverDb)
            val withPrograms = ArrayList<EpgGuideChannel>()
            val withoutPrograms = ArrayList<EpgGuideChannel>()

            for (ch in catalogChannels) {
                val matchedXmltv = matchIndex.findBestMatch(ch)
                val progs = if (matchedXmltv != null) programsByXmltv[matchedXmltv].orEmpty() else emptyList()
                val entry = EpgGuideChannel(
                    channel = ch,
                    country = cc,
                    originTimezone = originTz,
                    xmltvId = matchedXmltv ?: ch.tvgId,
                    programs = progs,
                )
                if (progs.isNotEmpty()) withPrograms.add(entry) else withoutPrograms.add(entry)
            }

            // Put channels with real schedule data first, then top live channels as fallback slots
            var count = 0
            for (item in withPrograms) {
                if (count >= perCountryLimit) break
                out.add(item)
                count++
            }
            if (count < perCountryLimit) {
                val remaining = minOf(perCountryLimit - count, 50)
                for (item in withoutPrograms.take(remaining)) {
                    out.add(item)
                }
            }
        }

        return EpgGuideResult(
            fromSec = fromSec,
            toSec = toSec,
            selectedCountries = selected,
            channels = out,
        )
    }

    fun channelEpg(channel: IptvChannel, nowSec: Long = System.currentTimeMillis() / 1000): Pair<String, List<EpgProgram>>? {
        val cc = channel.country.trim().uppercase(Locale.ROOT).let { if (it == "UK") "GB" else it }
        if (cc !in selectedCountries()) return null
        val originTz = SUPPORTED_MAP[cc]?.timezone ?: "UTC"
        val epgChannels = loadEpgChannelsForCountry(cc)
        if (epgChannels.isEmpty()) return null
        val match = EpgMatchIndex(epgChannels, ServerDatabase.get(app)).findBestMatch(channel) ?: return null
        val list = ArrayList<EpgProgram>()
        runCatching {
            epgDb.rawQuery(
                """
                SELECT xmltv_id, title, description, category, start_sec, stop_sec, icon_url
                FROM epg_programs
                WHERE country = ? AND xmltv_id = ? AND stop_sec >= ?
                ORDER BY start_sec ASC
                LIMIT 12
                """.trimIndent(),
                arrayOf(cc, match, nowSec.toString()),
            ).use { cur ->
                while (cur.moveToNext()) {
                    list.add(
                        EpgProgram(
                            xmltvId = cur.getString(0),
                            title = cur.getString(1),
                            description = cur.getString(2),
                            category = cur.getString(3),
                            startSec = cur.getLong(4),
                            stopSec = cur.getLong(5),
                            iconUrl = cur.getString(6),
                        ),
                    )
                }
            }
        }
        return originTz to list
    }

    private fun loadEpgChannelsForCountry(country: String): List<EpgChannelEntry> {
        val out = ArrayList<EpgChannelEntry>(256)
        runCatching {
            epgDb.rawQuery(
                "SELECT xmltv_id, display_name, norm_name, icon_url FROM epg_channels WHERE country = ?",
                arrayOf(country),
            ).use { cur ->
                while (cur.moveToNext()) {
                    val norm = cur.getString(2)
                    out.add(
                        EpgChannelEntry(
                            xmltvId = cur.getString(0),
                            displayName = cur.getString(1),
                            normName = norm,
                            compactName = norm.replace(" ", ""),
                            iconUrl = cur.getString(3),
                        ),
                    )
                }
            }
        }
        return out
    }

    private fun loadProgramsForCountry(country: String, fromSec: Long, toSec: Long): Map<String, List<EpgProgram>> {
        val out = HashMap<String, MutableList<EpgProgram>>()
        runCatching {
            epgDb.rawQuery(
                """
                SELECT xmltv_id, title, description, category, start_sec, stop_sec, icon_url
                FROM epg_programs
                WHERE country = ? AND stop_sec >= ? AND start_sec <= ?
                ORDER BY start_sec ASC
                """.trimIndent(),
                arrayOf(country, fromSec.toString(), toSec.toString()),
            ).use { cur ->
                while (cur.moveToNext()) {
                    val xmlId = cur.getString(0)
                    out.getOrPut(xmlId) { ArrayList(12) }.add(
                        EpgProgram(
                            xmltvId = xmlId,
                            title = cur.getString(1),
                            description = cur.getString(2),
                            category = cur.getString(3),
                            startSec = cur.getLong(4),
                            stopSec = cur.getLong(5),
                            iconUrl = cur.getString(6),
                        ),
                    )
                }
            }
        }
        return out
    }

    private class EpgMatchIndex(
        entries: List<EpgChannelEntry>,
        private val serverDb: ServerDatabase,
    ) {
        private val byIdLower = HashMap<String, String>(entries.size * 2)
        private val byNormName = HashMap<String, String>(entries.size * 2)
        private val byCompactName = HashMap<String, String>(entries.size * 2)

        init {
            for (e in entries) {
                byIdLower.putIfAbsent(e.xmltvId.lowercase(Locale.ROOT), e.xmltvId)
                byIdLower.putIfAbsent(e.xmltvId.substringBeforeLast('.').lowercase(Locale.ROOT), e.xmltvId)
                byNormName.putIfAbsent(e.normName, e.xmltvId)
                if (e.compactName.length >= 3) {
                    byCompactName.putIfAbsent(e.compactName, e.xmltvId)
                }
            }
        }

        fun findBestMatch(ch: IptvChannel): String? {
            val tvg = ch.tvgId.trim().substringBefore('@')
            if (tvg.isNotEmpty()) {
                val lower = tvg.lowercase(Locale.ROOT)
                byIdLower[lower]?.let { return it }
                byIdLower[lower.substringBeforeLast('.')]?.let { return it }
                val normTvg = normalizeEpgName(tvg.substringBeforeLast('.').replace('.', ' '))
                byNormName[normTvg]?.let { return it }
                byCompactName[normTvg.replace(" ", "")]?.let { return it }
            }

            val canonicalName = serverDb.canonicalLiveGroupKeyAndCountry(ch.name, ch.country, ch.tvgId)
                .first.substringAfter('|', "")
            val normCanon = normalizeEpgName(canonicalName)
            if (normCanon.isNotEmpty()) {
                byNormName[normCanon]?.let { return it }
                byCompactName[normCanon.replace(" ", "")]?.let { return it }
            }

            val normRaw = normalizeEpgName(ch.name)
            if (normRaw.isNotEmpty()) {
                byNormName[normRaw]?.let { return it }
                byCompactName[normRaw.replace(" ", "")]?.let { return it }
            }
            return null
        }
    }

    companion object {
        private const val FEED_TTL_SECONDS = 4L * 3600L
        private const val KEEP_PAST_SECONDS = 2L * 3600L
        private const val KEEP_FUTURE_SECONDS = 48L * 3600L

        val SUPPORTED_COUNTRIES: List<CountryFeed> = listOf(
            CountryFeed("IT", "Italia", "IT1", "Europe/Rome"),
            CountryFeed("US", "Stati Uniti", "US2", "America/New_York"),
            CountryFeed("GB", "Regno Unito", "UK1", "Europe/London"),
            CountryFeed("ES", "Spagna", "ES1", "Europe/Madrid"),
            CountryFeed("DE", "Germania", "DE1", "Europe/Berlin"),
            CountryFeed("FR", "Francia", "FR1", "Europe/Paris"),
            CountryFeed("PT", "Portogallo", "PT1", "Europe/Lisbon"),
            CountryFeed("BR", "Brasile", "BR1", "America/Sao_Paulo"),
            CountryFeed("MX", "Messico", "MX1", "America/Mexico_City"),
            CountryFeed("AR", "Argentina", "AR1", "America/Argentina/Buenos_Aires"),
            CountryFeed("CA", "Canada", "CA2", "America/Toronto"),
            CountryFeed("CO", "Colombia", "CO1", "America/Bogota"),
            CountryFeed("CL", "Cile", "CL1", "America/Santiago"),
            CountryFeed("PE", "Perù", "PE1", "America/Lima"),
            CountryFeed("UY", "Uruguay", "UY1", "America/Montevideo"),
            CountryFeed("CR", "Costa Rica", "CR1", "America/Costa_Rica"),
            CountryFeed("DO", "Rep. Dominicana", "DO1", "America/Santo_Domingo"),
            CountryFeed("IE", "Irlanda", "IE1", "Europe/Dublin"),
            CountryFeed("NL", "Paesi Bassi", "NL1", "Europe/Amsterdam"),
            CountryFeed("BE", "Belgio", "BE2", "Europe/Brussels"),
            CountryFeed("CH", "Svizzera", "CH1", "Europe/Zurich"),
            CountryFeed("AT", "Austria", "AT1", "Europe/Vienna"),
            CountryFeed("SE", "Svezia", "SE1", "Europe/Stockholm"),
            CountryFeed("NO", "Norvegia", "NO1", "Europe/Oslo"),
            CountryFeed("DK", "Danimarca", "DK1", "Europe/Copenhagen"),
            CountryFeed("FI", "Finlandia", "FI1", "Europe/Helsinki"),
            CountryFeed("PL", "Polonia", "PL1", "Europe/Warsaw"),
            CountryFeed("CZ", "Repubblica Ceca", "CZ1", "Europe/Prague"),
            CountryFeed("SK", "Slovacchia", "SK1", "Europe/Bratislava"),
            CountryFeed("HU", "Ungheria", "HU1", "Europe/Budapest"),
            CountryFeed("RO", "Romania", "RO1", "Europe/Bucharest"),
            CountryFeed("HR", "Croazia", "HR1", "Europe/Zagreb"),
            CountryFeed("RS", "Serbia", "RS1", "Europe/Belgrade"),
            CountryFeed("SI", "Slovenia", "SI1", "Europe/Ljubljana"),
            CountryFeed("BG", "Bulgaria", "BG1", "Europe/Sofia"),
            CountryFeed("GR", "Grecia", "GR1", "Europe/Athens"),
            CountryFeed("TR", "Turchia", "TR1", "Europe/Istanbul"),
            CountryFeed("RU", "Russia", "RU1", "Europe/Moscow"),
            CountryFeed("AE", "Emirati Arabi", "AE1", "Asia/Dubai"),
            CountryFeed("IL", "Israele", "IL1", "Asia/Jerusalem"),
            CountryFeed("IN", "India", "IN4", "Asia/Kolkata"),
            CountryFeed("JP", "Giappone", "JP1", "Asia/Tokyo"),
            CountryFeed("AU", "Australia", "AU1", "Australia/Sydney"),
            CountryFeed("NZ", "Nuova Zelanda", "NZ1", "Pacific/Auckland"),
        )

        private val SUPPORTED_MAP: Map<String, CountryFeed> =
            SUPPORTED_COUNTRIES.associateBy { it.code }

        private val XMLTV_BASIC_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT)
        private val DIACRITICS_RE = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val QUALITY_NOISE_RE = Regex("\\b(fhd|uhd|4k|1080p|1080i|720p|50fps|60fps|hd|sd|hevc|h264|h265|vip|raw|backup|alt|it|uk|es|fr|de|pt|us|ita|usa|plus)\\b")
        private val NON_ALNUM_RE = Regex("[^a-z0-9]+")

        @Volatile
        private var instance: EpgManager? = null

        fun get(context: Context): EpgManager =
            instance ?: synchronized(this) {
                instance ?: EpgManager(context.applicationContext).also { instance = it }
            }

        private fun normalizeEpgName(raw: String): String {
            val folded = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
                .replace(DIACRITICS_RE, "")
                .replace("rai uno", "rai 1")
                .replace("rai due", "rai 2")
                .replace("rai tre", "rai 3")
                .replace("canale cinque", "canale 5")
                .replace("italia uno", "italia 1")
                .replace("rete quattro", "rete 4")
                .replace(QUALITY_NOISE_RE, " ")
                .replace(NON_ALNUM_RE, " ")
                .trim()
            return folded
        }

        private fun parseXmltvEpoch(raw: String?): Long {
            val text = raw?.trim().orEmpty()
            if (text.length < 14) return 0L
            return runCatching {
                val base = LocalDateTime.parse(text.substring(0, 14), XMLTV_BASIC_FMT)
                val tail = text.substring(14).trim()
                val offset = if (tail.length >= 5 && (tail[0] == '+' || tail[0] == '-')) {
                    val sign = if (tail[0] == '-') -1 else 1
                    val hh = tail.substring(1, 3).toIntOrNull() ?: 0
                    val mm = tail.substring(3, 5).toIntOrNull() ?: 0
                    ZoneOffset.ofHoursMinutes(sign * hh, sign * mm)
                } else {
                    ZoneOffset.UTC
                }
                base.toEpochSecond(offset)
            }.getOrDefault(0L)
        }
    }
}
