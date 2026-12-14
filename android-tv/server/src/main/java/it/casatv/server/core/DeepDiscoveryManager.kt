package it.casatv.server.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Idle Deep Web Discovery Engine across 4 open-web niche pillars:
 * 1. "peertube"  — Federated PeerTube instances (indie films, docs, sci-tech, niche lives)
 * 2. "archive"   — Internet Archive rare cinema, classic TV & Prelinger collections
 * 3. "open_code" — Public GitHub / GitLab open M3U/M3U8 discovery (credential-free only)
 * 4. "community" — Open community/visual radio/civic HLS & media streams
 *
 * Runs automatically ONLY while the server is idle (no active playback / timeshift / import),
 * verifies stream playability before saving, and stores candidates in isolated `casatv-discovery.db`
 * so users can review, play, approve, or reject them in the dedicated "Scoperte" TV section.
 */
class DeepDiscoveryManager private constructor(context: Context) {

    private val app = context.applicationContext
    private val prefs = Prefs.get(app)
    private val dbFile = File(app.noBackupFilesDir, "casatv-discovery.db")
    private val writeLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val started = AtomicBoolean(false)
    private val scanning = AtomicBoolean(false)
    private val wakeSignal = AtomicBoolean(false)
    private val idleSinceMs = AtomicLong(System.currentTimeMillis())
    private val lastScanAtMs = AtomicLong(0L)
    private val lastCycleAdded = AtomicInteger(0)
    private val cycleCounter = AtomicInteger(prefs.getInt(KEY_CYCLE_COUNT, 0))

    @Volatile
    private var currentPhase: String = "idle"

    @Volatile
    private var lastError: String = ""

    @Volatile
    private var isPlaybackActive: () -> Boolean = { false }

    @Volatile
    private var isImportActive: () -> Boolean = { false }

    private val apiClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(9, TimeUnit.SECONDS)
        .callTimeout(14, TimeUnit.SECONDS)
        .build()

    private val probeClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(9, TimeUnit.SECONDS)
        .build()

    private val discDb: SQLiteDatabase by lazy {
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).apply {
            enableWriteAheadLogging()
            execSQL("PRAGMA synchronous=NORMAL")
            execSQL(
                """
                CREATE TABLE IF NOT EXISTS discovered_items (
                    id TEXT PRIMARY KEY,
                    source_type TEXT NOT NULL,
                    title TEXT NOT NULL,
                    stream_url TEXT NOT NULL UNIQUE,
                    content_type TEXT NOT NULL DEFAULT 'live',
                    category TEXT NOT NULL DEFAULT '',
                    country TEXT NOT NULL DEFAULT '',
                    language TEXT NOT NULL DEFAULT '',
                    logo TEXT NOT NULL DEFAULT '',
                    description TEXT NOT NULL DEFAULT '',
                    origin_label TEXT NOT NULL DEFAULT '',
                    quality TEXT NOT NULL DEFAULT 'HD',
                    status TEXT NOT NULL DEFAULT 'pending',
                    discovered_at INTEGER NOT NULL DEFAULT 0,
                    last_checked_at INTEGER NOT NULL DEFAULT 0,
                    fail_count INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            execSQL("CREATE INDEX IF NOT EXISTS idx_disc_status_source ON discovered_items(status, source_type, discovered_at DESC)")
        }
    }

    fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, true)

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (enabled) wakeSignal.set(true)
    }

    fun start(
        isPlaybackActive: () -> Boolean,
        isImportActive: () -> Boolean,
    ) {
        this.isPlaybackActive = isPlaybackActive
        this.isImportActive = isImportActive
        if (!started.compareAndSet(false, true)) return

        scope.launch {
            delay(45_000L)
            while (true) {
                runCatching {
                    val busy = shouldYield()
                    if (busy) {
                        idleSinceMs.set(System.currentTimeMillis())
                        delay(15_000L)
                        return@runCatching
                    }
                    val manual = wakeSignal.getAndSet(false)
                    val enabled = isEnabled()
                    val now = System.currentTimeMillis()
                    val idleElapsed = now - idleSinceMs.get()
                    val sinceLastScan = now - lastScanAtMs.get()
                    val hasItems = totalItemCount() > 0

                    val autoDue = enabled &&
                        idleElapsed >= AUTO_IDLE_REQUIRED_MS &&
                        (!hasItems || sinceLastScan >= AUTO_INTERVAL_MS)

                    if ((manual || autoDue) && !shouldYield()) {
                        runScanCycle(forceManual = manual)
                    } else {
                        delay(if (wakeSignal.get()) 1_000L else 12_000L)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Discovery loop error: ${err.message}")
                    delay(30_000L)
                }
            }
        }
    }

    fun triggerScanNow(): Boolean {
        if (scanning.get()) return false
        wakeSignal.set(true)
        scope.launch {
            if (!shouldYieldForManual()) {
                runScanCycle(forceManual = true)
            }
        }
        return true
    }

    private fun shouldYield(): Boolean {
        return isPlaybackActive() ||
            isImportActive() ||
            AutonomousSourceManager.get(app).isDiskSpaceGuarded()
    }

    private fun shouldYieldForManual(): Boolean {
        return isPlaybackActive() || AutonomousSourceManager.get(app).isDiskSpaceGuarded()
    }

    private fun runScanCycle(forceManual: Boolean) {
        if (!scanning.compareAndSet(false, true)) return
        val cycle = cycleCounter.incrementAndGet()
        prefs.edit().putInt(KEY_CYCLE_COUNT, cycle).apply()
        var addedTotal = 0
        lastError = ""
        try {
            if ((!forceManual && shouldYield()) || (forceManual && shouldYieldForManual())) return
            currentPhase = "peertube"
            addedTotal += discoverPeerTube(cycle)

            if ((!forceManual && shouldYield()) || (forceManual && shouldYieldForManual())) return
            currentPhase = "archive"
            addedTotal += discoverArchiveOrg(cycle)

            if ((!forceManual && shouldYield()) || (forceManual && shouldYieldForManual())) return
            currentPhase = "open_code"
            addedTotal += discoverOpenCodeRepos(cycle)

            if ((!forceManual && shouldYield()) || (forceManual && shouldYieldForManual())) return
            currentPhase = "community"
            addedTotal += discoverCommunityStreams(cycle)

            pruneExcessItems()
            lastScanAtMs.set(System.currentTimeMillis())
            lastCycleAdded.set(addedTotal)
            Log.i(TAG, "Discovery cycle #$cycle finished: added=$addedTotal total=${totalItemCount()}")
        } catch (err: Exception) {
            lastError = err.message ?: "Errore discovery"
            Log.w(TAG, "Discovery cycle #$cycle failed: $lastError")
        } finally {
            currentPhase = "idle"
            scanning.set(false)
        }
    }

    /* ------------------------------------------------------------------ */
    /* Pillar 1: Federated PeerTube Network                               */
    /* ------------------------------------------------------------------ */

    private fun discoverPeerTube(cycle: Int): Int {
        var added = 0
        val start = ((cycle - 1) % 6) * 8
        val listUrl = "https://instances.joinpeertube.org/api/v1/instances?start=$start&count=10&sort=-totalLocalVideos&healthy=true"
        val json = fetchJsonObject(listUrl) ?: return 0
        val instances = json.optJSONArray("data") ?: return 0

        var probed = 0
        for (i in 0 until instances.length()) {
            if (probed >= 12 || added >= 8) break
            val inst = instances.optJSONObject(i) ?: continue
            val host = inst.optString("host").trim().lowercase(Locale.ROOT)
            if (host.isBlank() || host.contains("localhost") || host.contains(" ")) continue

            // Alternate between live streams and recent niche videos on this federated node
            val urls = listOf(
                "https://$host/api/v1/videos?isLive=true&count=4&nsfw=false",
                "https://$host/api/v1/videos?count=5&sort=-views&nsfw=false",
            )
            for (ep in urls) {
                if (probed >= 12 || added >= 8) break
                val vJson = fetchJsonObject(ep) ?: continue
                val videos = vJson.optJSONArray("data") ?: continue
                for (vIdx in 0 until minOf(videos.length(), 3)) {
                    if (probed >= 12 || added >= 8) break
                    val v = videos.optJSONObject(vIdx) ?: continue
                    val uuid = v.optString("uuid").ifBlank { v.optString("shortUUID") }
                    val name = cleanTitle(v.optString("name"))
                    if (uuid.isBlank() || name.length < 3) continue
                    if (v.optBoolean("nsfw", false)) continue

                    probed++
                    val detail = fetchJsonObject("https://$host/api/v1/videos/$uuid") ?: continue
                    val streamUrl = extractPeerTubePlayableUrl(detail) ?: continue
                    if (existsStreamUrl(streamUrl) || !verifyStreamPlayable(streamUrl)) continue

                    val isLive = detail.optBoolean("isLive", false)
                    val category = detail.optJSONObject("category")?.optString("label").orEmpty().ifBlank { "PeerTube" }
                    val lang = detail.optJSONObject("language")?.optString("id").orEmpty().take(5)
                    val thumbPath = detail.optString("previewPath").ifBlank { detail.optString("thumbnailPath") }
                    val logo = if (thumbPath.startsWith("http")) thumbPath else if (thumbPath.startsWith("/")) "https://$host$thumbPath" else ""
                    val desc = cleanDescription(detail.optString("description").ifBlank { detail.optString("truncatedDescription") })

                    if (insertItem(
                            sourceType = "peertube",
                            title = name,
                            streamUrl = streamUrl,
                            contentType = if (isLive) "live" else "movie",
                            category = category,
                            country = "",
                            language = lang,
                            logo = logo,
                            description = desc,
                            originLabel = "PeerTube · $host",
                            quality = "HD",
                        )
                    ) {
                        added++
                    }
                }
            }
        }
        return added
    }

    private fun extractPeerTubePlayableUrl(detail: JSONObject): String? {
        val hlsArr = detail.optJSONArray("streamingPlaylists")
        if (hlsArr != null) {
            for (i in 0 until hlsArr.length()) {
                val p = hlsArr.optJSONObject(i) ?: continue
                val url = p.optString("playlistUrl").trim()
                if (isPublicCleanStreamUrl(url)) return url
            }
        }
        val files = detail.optJSONArray("files")
        if (files != null) {
            for (i in 0 until files.length()) {
                val f = files.optJSONObject(i) ?: continue
                val url = f.optString("fileUrl").ifBlank { f.optString("fileDownloadUrl") }.trim()
                if (isPublicCleanStreamUrl(url) && !url.contains(".torrent")) return url
            }
        }
        return null
    }

    /* ------------------------------------------------------------------ */
    /* Pillar 2: Internet Archive Rare Cinema, Classic TV & Prelinger     */
    /* ------------------------------------------------------------------ */

    private fun discoverArchiveOrg(cycle: Int): Int {
        var added = 0
        val queries = listOf(
            "mediatype:(movies) AND collection:(prelinger)",
            "mediatype:(movies) AND collection:(classic_tv)",
            "mediatype:(movies) AND collection:(feature_films)",
            "mediatype:(movies) AND collection:(opensource_movies)",
            "mediatype:(movies) AND collection:(scifi_horror)",
        )
        val q = queries[(cycle - 1) % queries.size]
        val page = 1 + ((cycle - 1) % 12)
        val encodedQ = URLEncoder.encode(q, "UTF-8")
        val searchUrl = "https://archive.org/advancedsearch.php?q=$encodedQ" +
            "&fl[]=identifier&fl[]=title&fl[]=description&fl[]=year&fl[]=language" +
            "&sort[]=downloads+desc&rows=18&page=$page&output=json"
        val json = fetchJsonObject(searchUrl) ?: return 0
        val docs = json.optJSONObject("response")?.optJSONArray("docs") ?: return 0

        var probed = 0
        for (i in 0 until docs.length()) {
            if (probed >= 10 || added >= 7) break
            val doc = docs.optJSONObject(i) ?: continue
            val id = doc.optString("identifier").trim()
            val title = cleanTitle(doc.optString("title"))
            if (id.isBlank() || title.length < 2) continue

            probed++
            val meta = fetchJsonObject("https://archive.org/metadata/$id/files") ?: continue
            val files = meta.optJSONArray("result") ?: continue
            val mp4Name = pickBestArchiveMp4(files) ?: continue
            val streamUrl = "https://archive.org/download/$id/${URLEncoder.encode(mp4Name, "UTF-8").replace("+", "%20")}"
            if (existsStreamUrl(streamUrl) || !verifyStreamPlayable(streamUrl)) continue

            val year = doc.optString("year").take(4)
            val lang = doc.optString("language").take(12)
            val desc = cleanDescription(doc.optString("description"))
            val cat = if (year.isNotBlank()) "Archivio Raro · $year" else "Archivio Raro"

            if (insertItem(
                    sourceType = "archive",
                    title = title,
                    streamUrl = streamUrl,
                    contentType = "movie",
                    category = cat,
                    country = "",
                    language = lang,
                    logo = "https://archive.org/services/img/$id",
                    description = desc,
                    originLabel = "Archive.org",
                    quality = "SD/HD",
                )
            ) {
                added++
            }
        }
        return added
    }

    private fun pickBestArchiveMp4(files: JSONArray): String? {
        var fallback: String? = null
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val name = f.optString("name").trim()
            if (!name.endsWith(".mp4", ignoreCase = true)) continue
            val format = f.optString("format")
            val size = f.optString("size").toLongOrNull() ?: 0L
            if (size in 1L..1_500_000_000L) {
                if (format.contains("MPEG4", ignoreCase = true) || format.contains("h.264", ignoreCase = true)) {
                    return name
                }
                if (fallback == null) fallback = name
            }
        }
        return fallback
    }

    /* ------------------------------------------------------------------ */
    /* Pillar 3: Public GitHub / GitLab Open M3U Discovery                */
    /* ------------------------------------------------------------------ */

    private fun discoverOpenCodeRepos(cycle: Int): Int {
        var added = 0
        val queries = listOf(
            "iptv m3u8 public",
            "webcam live m3u8",
            "regional tv m3u8",
            "documentary retro m3u",
            "tdt m3u8 free",
            "visual radio m3u8",
        )
        val q = URLEncoder.encode(queries[(cycle - 1) % queries.size], "UTF-8")
        val ghSearch = "https://api.github.com/search/repositories?q=$q&sort=updated&order=desc&per_page=8"
        val ghJson = fetchJsonObject(ghSearch) ?: return 0
        val repos = ghJson.optJSONArray("items") ?: return 0

        var probed = 0
        for (i in 0 until repos.length()) {
            if (probed >= 15 || added >= 8) break
            val repo = repos.optJSONObject(i) ?: continue
            val fullName = repo.optString("full_name").trim()
            val branch = repo.optString("default_branch").ifBlank { "main" }
            if (fullName.isBlank()) continue

            val contents = fetchJsonArray("https://api.github.com/repos/$fullName/contents") ?: continue
            val m3uFiles = mutableListOf<String>()
            for (cIdx in 0 until contents.length()) {
                val item = contents.optJSONObject(cIdx) ?: continue
                val fileName = item.optString("name")
                val dlUrl = item.optString("download_url")
                if ((fileName.endsWith(".m3u", true) || fileName.endsWith(".m3u8", true)) && dlUrl.startsWith("https://")) {
                    m3uFiles.add(dlUrl)
                }
            }

            for (rawUrl in m3uFiles.take(2)) {
                if (probed >= 15 || added >= 8) break
                val text = fetchTextLimited(rawUrl, 300_000) ?: continue
                val entries = parseSimpleM3uEntries(text).shuffled().take(8)
                for (entry in entries) {
                    if (probed >= 15 || added >= 8) break
                    if (!isPublicCleanStreamUrl(entry.url) || existsStreamUrl(entry.url)) continue
                    probed++
                    if (!verifyStreamPlayable(entry.url)) continue

                    if (insertItem(
                            sourceType = "open_code",
                            title = entry.title,
                            streamUrl = entry.url,
                            contentType = "live",
                            category = entry.group.ifBlank { "Open M3U" },
                            country = entry.country,
                            language = "",
                            logo = entry.logo,
                            description = "Scoperto dal repository pubblico $fullName ($branch)",
                            originLabel = "GitHub · $fullName",
                            quality = "HD",
                        )
                    ) {
                        added++
                    }
                }
            }
        }
        return added
    }

    /* ------------------------------------------------------------------ */
    /* Pillar 4: Open Community, Civic & Visual Radio Streams             */
    /* ------------------------------------------------------------------ */

    private fun discoverCommunityStreams(cycle: Int): Int {
        var added = 0
        val offset = ((cycle - 1) % 10) * 20
        val apiUrl = "https://de1.api.radio-browser.info/json/stations/search?hls=1&hidebroken=true&order=votes&reverse=true&offset=$offset&limit=25"
        val stations = fetchJsonArray(apiUrl) ?: return 0

        var probed = 0
        for (i in 0 until stations.length()) {
            if (probed >= 14 || added >= 8) break
            val st = stations.optJSONObject(i) ?: continue
            val name = cleanTitle(st.optString("name"))
            val url = st.optString("url_resolved").ifBlank { st.optString("url") }.trim()
            if (name.length < 3 || !isPublicCleanStreamUrl(url) || existsStreamUrl(url)) continue

            probed++
            if (!verifyStreamPlayable(url)) continue

            val country = st.optString("countrycode").uppercase(Locale.ROOT).take(2)
            val tags = st.optString("tags").split(',').firstOrNull()?.trim().orEmpty().ifBlank { "Comunità / Radio-TV" }
            val favicon = st.optString("favicon").takeIf { it.startsWith("http") }.orEmpty()
            val lang = st.optString("language").take(20)

            if (insertItem(
                    sourceType = "community",
                    title = name,
                    streamUrl = url,
                    contentType = "live",
                    category = tags,
                    country = country,
                    language = lang,
                    logo = favicon,
                    description = "Stazione aperta comunitaria (${st.optString("country").ifBlank { country.ifBlank { "Web" } }})",
                    originLabel = "Community Index",
                    quality = if (st.optInt("hls", 0) == 1) "HLS" else "Audio/TV",
                )
            ) {
                added++
            }
        }
        return added
    }

    /* ------------------------------------------------------------------ */
    /* HTTP, Validation & SQLite Helpers                                  */
    /* ------------------------------------------------------------------ */

    private data class SimpleM3uEntry(
        val title: String,
        val url: String,
        val group: String,
        val logo: String,
        val country: String,
    )

    private fun parseSimpleM3uEntries(text: String): List<SimpleM3uEntry> {
        val out = mutableListOf<SimpleM3uEntry>()
        val lines = text.lines()
        var pendingTitle = ""
        var pendingGroup = ""
        var pendingLogo = ""
        var pendingCountry = ""
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                pendingTitle = line.substringAfterLast(',', "").trim()
                pendingGroup = extractAttr(line, "group-title")
                pendingLogo = extractAttr(line, "tvg-logo")
                pendingCountry = extractAttr(line, "tvg-country").uppercase(Locale.ROOT).take(2)
            } else if (!line.startsWith("#")) {
                if ((line.startsWith("http://") || line.startsWith("https://")) && pendingTitle.length >= 2) {
                    out.add(SimpleM3uEntry(pendingTitle, line, pendingGroup, pendingLogo, pendingCountry))
                }
                pendingTitle = ""
                pendingGroup = ""
                pendingLogo = ""
                pendingCountry = ""
            }
        }
        return out
    }

    private fun extractAttr(line: String, attr: String): String {
        val marker = "$attr=\""
        val start = line.indexOf(marker, ignoreCase = true)
        if (start < 0) return ""
        val end = line.indexOf('"', start + marker.length)
        return if (end > start) line.substring(start + marker.length, end).trim() else ""
    }

    private fun isPublicCleanStreamUrl(rawUrl: String): Boolean {
        val url = rawUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val lower = url.lowercase(Locale.ROOT)
        // Strictly reject private credentials / leaked Xtream portals
        val forbidden = listOf(
            "username=",
            "password=",
            "&pass=",
            "?pass=",
            "get.php",
            "player_api.php",
            "token=",
            "localhost",
            "127.0.0.1",
            "192.168.",
            "10.0.",
        )
        if (forbidden.any { lower.contains(it) }) return false
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        if (!uri.userInfo.isNullOrBlank()) return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        if (host.isBlank() || !host.contains('.')) return false
        return true
    }

    private fun verifyStreamPlayable(url: String): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 CasaTV-Discovery/1.0")
                .header("Range", "bytes=0-4095")
                .get()
                .build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val ctype = resp.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                if (ctype.contains("text/html")) return@use false
                if (url.contains(".m3u", ignoreCase = true) || ctype.contains("mpegurl")) {
                    val sample = resp.body?.string().orEmpty().take(2048)
                    sample.contains("#EXTM3U", ignoreCase = true)
                } else {
                    true
                }
            }
        }.getOrDefault(false)
    }

    private fun fetchJsonObject(url: String): JSONObject? {
        val text = fetchTextLimited(url, 600_000) ?: return null
        return runCatching { JSONObject(text) }.getOrNull()
    }

    private fun fetchJsonArray(url: String): JSONArray? {
        val text = fetchTextLimited(url, 600_000) ?: return null
        return runCatching { JSONArray(text) }.getOrNull()
    }

    private fun fetchTextLimited(url: String, maxBytes: Int): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "CasaTV-Discovery/1.0")
                .header("Accept", "application/json, text/plain, */*")
                .get()
                .build()
            apiClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body?.bytes() ?: return@use null
                val slice = if (bytes.size > maxBytes) bytes.copyOf(maxBytes) else bytes
                String(slice, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun existsStreamUrl(streamUrl: String): Boolean {
        return runCatching {
            discDb.rawQuery("SELECT 1 FROM discovered_items WHERE stream_url = ? LIMIT 1", arrayOf(streamUrl)).use { c ->
                c.moveToFirst()
            }
        }.getOrDefault(false)
    }

    private fun totalItemCount(): Int {
        return runCatching {
            discDb.rawQuery("SELECT COUNT(*) FROM discovered_items", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }.getOrDefault(0)
    }

    private fun insertItem(
        sourceType: String,
        title: String,
        streamUrl: String,
        contentType: String,
        category: String,
        country: String,
        language: String,
        logo: String,
        description: String,
        originLabel: String,
        quality: String,
    ): Boolean {
        val now = System.currentTimeMillis() / 1000L
        val id = stableId("$sourceType|$streamUrl")
        val cv = ContentValues().apply {
            put("id", id)
            put("source_type", sourceType)
            put("title", title.take(120))
            put("stream_url", streamUrl)
            put("content_type", contentType)
            put("category", category.take(60))
            put("country", country.take(4))
            put("language", language.take(24))
            put("logo", logo)
            put("description", description.take(360))
            put("origin_label", originLabel.take(80))
            put("quality", quality.take(16))
            put("status", "pending")
            put("discovered_at", now)
            put("last_checked_at", now)
            put("fail_count", 0)
        }
        synchronized(writeLock) {
            val rowId = discDb.insertWithOnConflict("discovered_items", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            return rowId > 0L
        }
    }

    private fun pruneExcessItems() {
        synchronized(writeLock) {
            discDb.execSQL(
                """
                DELETE FROM discovered_items
                WHERE status != 'approved'
                  AND id NOT IN (
                      SELECT id FROM discovered_items
                      WHERE status != 'approved'
                      ORDER BY discovered_at DESC
                      LIMIT 400
                  )
                """.trimIndent(),
            )
        }
    }

    fun approveItem(id: String): Boolean {
        synchronized(writeLock) {
            val cv = ContentValues().apply { put("status", "approved") }
            return discDb.update("discovered_items", cv, "id = ?", arrayOf(id)) > 0
        }
    }

    fun rejectItem(id: String): Boolean {
        synchronized(writeLock) {
            val cv = ContentValues().apply { put("status", "rejected") }
            return discDb.update("discovered_items", cv, "id = ?", arrayOf(id)) > 0
        }
    }

    fun statusJson(): JsonObject {
        var total = 0
        var pending = 0
        var approved = 0
        val countsBySource = mutableMapOf<String, Int>()
        runCatching {
            discDb.rawQuery(
                "SELECT source_type, status, COUNT(*) FROM discovered_items WHERE status != 'rejected' GROUP BY source_type, status",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val src = c.getString(0)
                    val st = c.getString(1)
                    val cnt = c.getInt(2)
                    total += cnt
                    countsBySource[src] = (countsBySource[src] ?: 0) + cnt
                    if (st == "approved") approved += cnt else pending += cnt
                }
            }
        }
        return buildJsonObject {
            put("enabled", isEnabled())
            put("scanning", scanning.get())
            put("phase", currentPhase)
            put("total", total)
            put("pending", pending)
            put("approved", approved)
            put("lastScanAt", lastScanAtMs.get() / 1000L)
            put("lastAdded", lastCycleAdded.get())
            put("lastError", lastError)
            put("peertubeCount", countsBySource["peertube"] ?: 0)
            put("archiveCount", countsBySource["archive"] ?: 0)
            put("openCodeCount", countsBySource["open_code"] ?: 0)
            put("communityCount", countsBySource["community"] ?: 0)
        }
    }

    fun listItemsJson(source: String = "all", limit: Int = 80): JsonObject {
        val items = buildJsonArray {
            val filterSource = source.trim().lowercase(Locale.ROOT)
            val sql = buildString {
                append("SELECT id, source_type, title, stream_url, content_type, category, country, language, logo, description, origin_label, quality, status, discovered_at ")
                append("FROM discovered_items WHERE status != 'rejected' ")
                if (filterSource.isNotBlank() && filterSource != "all") {
                    append("AND source_type = ? ")
                }
                append("ORDER BY CASE WHEN status='approved' THEN 0 ELSE 1 END, discovered_at DESC LIMIT ?")
            }
            val args = if (filterSource.isNotBlank() && filterSource != "all") {
                arrayOf(filterSource, limit.coerceIn(1, 200).toString())
            } else {
                arrayOf(limit.coerceIn(1, 200).toString())
            }
            runCatching {
                discDb.rawQuery(sql, args).use { c ->
                    while (c.moveToNext()) {
                        add(
                            buildJsonObject {
                                put("id", c.getString(0))
                                put("sourceType", c.getString(1))
                                put("title", c.getString(2))
                                put("streamUrl", c.getString(3))
                                put("contentType", c.getString(4))
                                put("category", c.getString(5))
                                put("country", c.getString(6))
                                put("language", c.getString(7))
                                put("logo", c.getString(8))
                                put("description", c.getString(9))
                                put("originLabel", c.getString(10))
                                put("quality", c.getString(11))
                                put("status", c.getString(12))
                                put("discoveredAt", c.getLong(13))
                            },
                        )
                    }
                }
            }
        }
        return buildJsonObject {
            put("status", statusJson())
            put("items", items)
        }
    }

    private fun stableId(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray(Charsets.UTF_8))
        return "disc-" + digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun cleanTitle(raw: String): String =
        raw.replace(Regex("\\s+"), " ").trim()

    private fun cleanDescription(raw: String): String =
        raw.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim()

    companion object {
        private const val TAG = "CasaDiscovery"
        private const val KEY_ENABLED = "deep_discovery_enabled"
        private const val KEY_CYCLE_COUNT = "deep_discovery_cycle"
        private const val AUTO_IDLE_REQUIRED_MS = 180_000L // 3 minutes idle
        private const val AUTO_INTERVAL_MS = 6L * 3600L * 1000L // every 6 hours

        @Volatile
        private var instance: DeepDiscoveryManager? = null

        fun get(context: Context): DeepDiscoveryManager =
            instance ?: synchronized(this) {
                instance ?: DeepDiscoveryManager(context).also { instance = it }
            }
    }
}
