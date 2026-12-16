package it.casatv.server.core

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Single SQLite database of the Android server. Profiles live here (not on the
 * TV), so the same profile can be used by every TV that connects.
 */
class ServerDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val appContext = context.applicationContext
    private val writeLock = Any()

    private inline fun <T> timedWriteLock(op: String, block: () -> T): T {
        val t0 = System.currentTimeMillis()
        return synchronized(writeLock) {
            val waitMs = System.currentTimeMillis() - t0
            if (waitMs >= 1_000L && op != "insertDiagnosticLogs") {
                ServerDiagnosticLogger.get(appContext).log(
                    code = DiagnosticCodes.SRV_LOCK_WAIT,
                    severity = "warn",
                    channelId = op,
                    message = "Attesa writeLock ($op): ${waitMs}ms",
                    details = mapOf("op" to op, "waitMs" to waitMs),
                    throttleMs = 30_000L,
                )
            }
            block()
        }
    }

    private data class CatalogStatsCache(
        val channelCount: Int, // Unique Live TV channels
        val liveStreamCount: Int,
        val movieCount: Int,
        val seriesCount: Int,
        val totalStreamCount: Int,
        val countryCount: Int,
        val byCountry: List<Pair<String, Int>>,
        val byLanguage: List<Pair<String, Int>>,
        val byCategory: List<Pair<String, Int>>,
    )

    @Volatile
    private var statsCache: CatalogStatsCache? = null
    @Volatile
    private var staleStatsCache: CatalogStatsCache? = null
    @Volatile
    private var lastKnownChannelCount: Int = 0
    @Volatile
    private var disabledPlaylistsCache: Boolean? = null
    @Volatile
    private var cachedDefaultProfile: ProfileRow? = null
    @Volatile
    private var ftsSearchReady: Boolean = false
    @Volatile
    private var vodClassifyReady: Boolean = false
    @Volatile
    private var liveCanonReady: Boolean = false
    @Volatile
    private var vodCanonReady: Boolean = false
    @Volatile
    private var vodGlobalIndexesReady: Boolean = false
    private val vodGlobalIndexesLock = Any()
    private val liveCanonLock = Any()
    private val catalogTask = AtomicBoolean(false)
    val catalogBusy: Boolean get() = catalogTask.get()
    val directImport = AtomicBoolean(false)
    private val snapshotLock = Any()
    @Volatile
    private var activeSnapshotId: String? = null
    @Volatile
    private var activeSnapshotStartedAtMs: Long = 0L
    @Volatile
    private var activeSnapshotBytes: Long = 0L
    @Volatile
    private var activeStageId: String? = null

    data class SnapshotManifest(
        val snapshotId: String,
        val dbBytes: Long,
        val pageSize: Long,
        val pageCount: Long,
        val startedAtMs: Long,
    )

    data class StagedVerifyResult(
        val exists: Boolean,
        val dbBytes: Long,
        val quickCheckOk: Boolean,
        val quickCheckMessage: String,
        val channelsCount: Long,
        val playlistsCount: Long,
        val profilesCount: Long,
        val favoritesCount: Long,
        val watchHistoryCount: Long,
        val xtreamAccountsCount: Long,
    )

    fun isCatalogFrozen(): Boolean = Prefs.isCatalogFrozen(appContext)

    fun setCatalogFrozen(frozen: Boolean) {
        Prefs.setCatalogFrozen(appContext, frozen)
        ActivityLog.event(
            "Manutenzione",
            if (frozen) "Modalità freeze catalogo attivata (streaming e preferiti attivi)" else "Modalità freeze catalogo disattivata",
        )
    }

    fun getSnapshotState(): Triple<String?, Long, Long> =
        Triple(activeSnapshotId, activeSnapshotStartedAtMs, activeSnapshotBytes)
    fun incompleteImports(): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM playlists WHERE status='importing' LIMIT 1", null
    ).use { it.moveToFirst() }
    private val vodCategoryCache = ConcurrentHashMap<String, Pair<Long, List<Pair<String, Int>>>>()
    private val vodCountryCountCache = ConcurrentHashMap<String, Pair<Long, Map<String, Int>>>()
    private val vodCategoryComputeLock = Any()
    private val statsComputeLock = Any()
    private val bgAnalyticsLock = Any()
    private val statsRefreshing = AtomicBoolean(false)
    private val vodCatRefreshing = AtomicBoolean(false)
    private val vodCountryRefreshing = AtomicBoolean(false)
    private val liveCanonRebuilding = AtomicBoolean(false)
    private val statsGeneration = AtomicLong(0L)
    @Volatile
    private var lastClientPruneAt: Long = 0L
    @Volatile
    private var lastStatsRefreshCompletedAtMs: Long = 0L
    private val lastClientTouch = ConcurrentHashMap<String, Pair<Long, String>>()
    private val memClients = ConcurrentHashMap<String, ClientRow>()
    private val pendingClientWrites = ConcurrentHashMap<String, ClientRow>()
    private val clientFlushScheduled = AtomicBoolean(false)
    private val clientTouchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "casa-client-touch").apply { isDaemon = true }
    }
    private val vodPageSessionsLock = Any()
    private val vodPageSessions = object : LinkedHashMap<String, VodPageSession>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VodPageSession>?): Boolean = size > 12
    }

    data class PersistedSourceHealth(
        val stallCount: Int,
        val failCount: Int,
        val successCount: Int,
        val avgLatencyMs: Long,
        val lastStallAt: Long,
        val updatedAt: Long,
        val state: String = "active",
        val isIntermittent: Boolean = false,
        val activeHoursMask: Int = 0,
        val activeDowMask: Int = 0,
        val lastHttpCode: Int = 0,
        val failWindows: Int = 0,
        val lastFailWindowAt: Long = 0L,
        val firstFailAt: Long = 0L,
        val lastOkAt: Long = 0L,
        val quarantinedAt: Long = 0L,
    )

    data class ProviderAccountRow(
        val accountKey: String,
        val playlistId: String,
        val host: String,
        val kind: String = "m3u",
        val state: String = "active", // active | suspect | quarantine | purge_ready
        val xtreamStatus: String = "",
        val xtreamExpDate: Long = 0L,
        val failWindows: Int = 0,
        val lastFailWindowAt: Long = 0L,
        val firstFailedAt: Long = 0L,
        val lastOkAt: Long = 0L,
        val lastCheckedAt: Long = 0L,
        val lastError: String = "",
        val quarantinedAt: Long = 0L,
        val updatedAt: Long = 0L,
    )

    data class XtreamAccountRow(
        val id: Long = 0L,
        val host: String,
        val scheme: String = "http",
        val username: String,
        val password: String,
        val playlistId: String = "",
        val xtreamStatus: String = "",
        val expDate: Long = 0L,
        val maxConnections: Int = 0,
        val failCount: Int = 0,
        val cooldownUntil: Long = 0L,
        val lastFailAt: Long = 0L,
        val lastOkAt: Long = 0L,
        val lastCheckedAt: Long = 0L,
        val addedAt: Long = 0L,
    )

    data class XtreamUrlParts(
        val scheme: String,
        val host: String,
        val typeSegment: String,
        val username: String,
        val password: String,
        val tail: String,
    )

    data class DatabaseStorageInfo(
        val autoVacuum: Int,
        val pageCount: Long,
        val freelistCount: Long,
        val pageSize: Long,
        val freelistBytes: Long,
        val dbBytes: Long,
        val walBytes: Long,
        val diskFreeBytes: Long,
        val diskTotalBytes: Long,
    )

    private val xtreamAccountsByHost = ConcurrentHashMap<String, List<XtreamAccountRow>>()
    @Volatile
    private var xtreamAccountsLoaded = false
    private val xtreamAccountsLoadLock = Any()

    private val sourcePrefsCache = ConcurrentHashMap<String, String>()
    private val sourceHealthCache = ConcurrentHashMap<String, PersistedSourceHealth>()
    private val pendingHealthWrites = ConcurrentHashMap<String, PersistedSourceHealth>()
    private val healthFlushScheduled = AtomicBoolean(false)
    private val providerAccountByPlaylistCache = ConcurrentHashMap<String, ProviderAccountRow>()
    private val recentDiagKeysLock = Any()
    private val recentDiagKeys = object : LinkedHashMap<String, Long>(2048, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 2048
    }
    private val recentSegSlowByDevCh = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 256
    }
    @Volatile
    private var sourceMetaLoaded = false
    private val sourceMetaLoadLock = Any()

    fun invalidateCatalogCache() {
        statsGeneration.incrementAndGet()
        statsCache = null
        disabledPlaylistsCache = null
        synchronized(vodPageSessionsLock) {
            vodPageSessions.clear()
        }
        // Mark VOD caches stale instead of wiping them so UI requests always receive instant data
        vodCategoryCache.keys.toList().forEach { k ->
            vodCategoryCache[k]?.let { (_, list) -> vodCategoryCache[k] = 0L to list }
        }
        vodCountryCountCache.keys.toList().forEach { k ->
            vodCountryCountCache[k]?.let { (_, map) -> vodCountryCountCache[k] = 0L to map }
        }
        runCatching {
            synchronized(writeLock) {
                writableDatabase.execSQL("DELETE FROM search_meta WHERE key IN ('catalog_stats_v1', 'catalog_stats_v2')")
            }
        }
    }

    private fun hasDisabledPlaylists(): Boolean {
        disabledPlaylistsCache?.let { return it }
        val disabled = readableDatabase.rawQuery(
            "SELECT 1 FROM playlists WHERE enabled = 0 LIMIT 1",
            null,
        ).use { it.moveToFirst() }
        disabledPlaylistsCache = disabled
        return disabled
    }

    private fun enabledChannelWhere(): String =
        if (hasDisabledPlaylists()) "c.playlist_id NOT IN (SELECT id FROM playlists WHERE enabled = 0)" else "1 = 1"

    private fun computeNativeCacheKbAndMmapBytes(): Pair<Int, Long> {
        val totalMemBytes = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem
        }.getOrDefault(0L)
        return when {
            totalMemBytes >= 6L * 1024L * 1024L * 1024L -> 262_144 to 1_073_741_824L // 256 MiB cache + 1 GiB mmap
            totalMemBytes >= 3L * 1024L * 1024L * 1024L -> 131_072 to 536_870_912L   // 128 MiB cache + 512 MiB mmap
            else -> 32_768 to 268_435_456L                                           // 32 MiB cache + 256 MiB mmap
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        val (cacheKb, mmapBytes) = computeNativeCacheKbAndMmapBytes()
        runCatching { db.enableWriteAheadLogging() }
        runCatching { db.execSQL("PRAGMA synchronous = NORMAL") }
        runCatching { db.execSQL("PRAGMA temp_store = FILE") }
        runCatching { db.execSQL("PRAGMA cache_size = -$cacheKb") }
        runCatching { db.execSQL("PRAGMA mmap_size = $mmapBytes") }
        runCatching { db.execSQL("PRAGMA busy_timeout = 15000") }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE profiles (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                avatar TEXT NOT NULL,
                language TEXT NOT NULL,
                country TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                pin_hash TEXT NOT NULL DEFAULT '',
                pin_prompt_dismissed INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE library (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                title TEXT NOT NULL,
                year INTEGER,
                plot TEXT NOT NULL DEFAULT '',
                genre TEXT NOT NULL DEFAULT '',
                runtime INTEGER,
                rating REAL,
                poster_path TEXT,
                series TEXT NOT NULL DEFAULT '',
                season INTEGER,
                episode INTEGER,
                saga TEXT NOT NULL DEFAULT '',
                collection TEXT NOT NULL DEFAULT '',
                file_name TEXT NOT NULL,
                file_path TEXT NOT NULL,
                mime TEXT NOT NULL,
                size INTEGER NOT NULL,
                quality TEXT NOT NULL DEFAULT '',
                metadata_source TEXT NOT NULL DEFAULT '',
                added_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE profile_library (
                profile_id TEXT NOT NULL,
                item_id TEXT NOT NULL,
                favorite INTEGER NOT NULL DEFAULT 0,
                last_played_at INTEGER,
                PRIMARY KEY (profile_id, item_id)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE clients (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL DEFAULT '',
                platform TEXT NOT NULL DEFAULT '',
                app_version TEXT NOT NULL DEFAULT '',
                profile_id TEXT NOT NULL DEFAULT '',
                state TEXT NOT NULL DEFAULT 'idle',
                channel TEXT NOT NULL DEFAULT '',
                ip TEXT NOT NULL DEFAULT '',
                first_seen INTEGER NOT NULL,
                last_seen INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_library_kind ON library(kind)")
        createChannelsTable(db)
        createSearchIndexTables(db)
        createLiveCanonicalTable(db)
        createDiagnosticLogsTable(db)
        createAutonomousQueueTable(db)
        createExtraTables(db)
    }

    private fun createSearchIndexTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS search_meta (
                key TEXT PRIMARY KEY,
                val TEXT NOT NULL
            )
            """.trimIndent(),
        )
        runCatching {
            db.execSQL(
                "CREATE VIRTUAL TABLE IF NOT EXISTS channels_fts USING fts4(content=\"channels\", name, tokenize=unicode61)",
            )
        }
    }

    private fun createLiveCanonicalTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS live_canonical_map (
                channel_id TEXT PRIMARY KEY,
                group_key TEXT NOT NULL,
                is_primary INTEGER NOT NULL DEFAULT 0,
                source_count INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent(),
        )
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_live_canon_group ON live_canonical_map(group_key)") }
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_live_canon_primary ON live_canonical_map(is_primary, channel_id)") }
    }

    private fun resetSearchIndexLocked(db: SQLiteDatabase) {
        ftsSearchReady = false
        liveCanonReady = false
        runCatching { db.execSQL("DROP TABLE IF EXISTS channels_fts") }
        createSearchIndexTables(db)
        createLiveCanonicalTable(db)
        db.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('fts_last_rowid', '0')")
        db.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('fts_ready', '0')")
        db.execSQL("DELETE FROM search_meta WHERE key IN ('catalog_stats_v1', 'catalog_stats_v2', 'live_canon_version', 'live_canon_max_rowid')")
    }

    fun buildSearchIndexIncrementally() {
        return ActivityLog.trace("Catalogo", "Indice di ricerca") { buildSearchIndexIncrementallyImpl() }
    }

    private fun buildSearchIndexIncrementallyImpl() {
        val t0 = System.currentTimeMillis()
        val ftsAvailable = synchronized(writeLock) {
            val db = writableDatabase
            createSearchIndexTables(db)
            runCatching {
                db.rawQuery("SELECT 1 FROM sqlite_master WHERE name = 'channels_fts' AND type = 'table'", null)
                    .use { it.moveToFirst() }
            }.getOrDefault(false)
        }
        if (!ftsAvailable) return

        val (lastRowId, maxRowId) = readableDatabase.let { db ->
            val last = runCatching {
                db.rawQuery("SELECT val FROM search_meta WHERE key = 'fts_last_rowid'", null)
                    .use { if (it.moveToFirst()) it.getString(0).toLongOrNull() ?: 0L else 0L }
            }.getOrDefault(0L)
            val max = db.rawQuery("SELECT COALESCE(MAX(rowid), 0) FROM channels", null)
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
            last to max
        }

        if (maxRowId <= 0L) {
            ftsSearchReady = false
            return
        }
        if (lastRowId >= maxRowId) {
            ftsSearchReady = true
            android.util.Log.i("CasaImport", "FTS4 search index ready ($maxRowId rowids)")
            return
        }

        var cursor = lastRowId
        var totalIndexed = 0L
        val chunkSize = 5_000L
        while (cursor < maxRowId) {
            val end = (cursor + chunkSize).coerceAtMost(maxRowId)
            ActivityLog.progress("Indice","fts","Ricerca · riga $cursor / $maxRowId")
            val inserted = synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.execSQL(
                        """
                        INSERT INTO channels_fts(docid, name)
                        SELECT rowid, name FROM channels
                        WHERE rowid > ? AND rowid <= ?
                        """.trimIndent(),
                        arrayOf(cursor.toString(), end.toString()),
                    )
                    val changes = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong() }
                    db.execSQL(
                        "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('fts_last_rowid', ?)",
                        arrayOf(end.toString()),
                    )
                    db.execSQL(
                        "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('fts_ready', ?)",
                        arrayOf(if (end >= maxRowId) "1" else "0"),
                    )
                    db.setTransactionSuccessful()
                    changes
                } finally {
                    db.endTransaction()
                }
            }
            totalIndexed += inserted
            cursor = end
            if (cursor < maxRowId && inserted > 0L) {
                try {
                    Thread.sleep(25L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        if (cursor >= maxRowId) {
            ftsSearchReady = true
            val elapsed = System.currentTimeMillis() - t0
            android.util.Log.i("CasaImport", "FTS4 search index built up to rowid $maxRowId ($totalIndexed indexed) in $elapsed ms")
            if (totalIndexed > 0L) checkpointWal(truncate = false)
        }
    }

    fun classifyContentTypesIncrementally() {
        return ActivityLog.trace("Catalogo", "Classificazione contenuti") { classifyContentTypesIncrementallyImpl() }
    }

    private fun classifyContentTypesIncrementallyImpl() {
        val t0 = System.currentTimeMillis()
        val dbRead = readableDatabase
        val m3u8FixDone = runCatching {
            dbRead.rawQuery("SELECT val FROM search_meta WHERE key = 'vod_m3u8_fix_v1'", null)
                .use { if (it.moveToFirst()) it.getString(0) == "1" else false }
        }.getOrDefault(false)
        if (!m3u8FixDone) {
            val brokenIds = runCatching {
                dbRead.rawQuery(
                    "SELECT id FROM channels WHERE content_type IN ('movie', 'series') AND (url LIKE '%.m3u8%' OR url LIKE '%.ts' OR url LIKE '%.ts?%')",
                    null,
                ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            }.getOrDefault(emptyList())
            if (brokenIds.isNotEmpty()) {
                synchronized(writeLock) {
                    val wdb = writableDatabase
                    wdb.beginTransaction()
                    try {
                        brokenIds.chunked(400).forEach { chunk ->
                            val ph = chunk.joinToString(",") { "?" }
                            wdb.execSQL("UPDATE channels SET content_type = 'live' WHERE id IN ($ph)", chunk.toTypedArray())
                        }
                        wdb.setTransactionSuccessful()
                    } finally {
                        wdb.endTransaction()
                    }
                }
                invalidateCatalogCache()
                Log.i("CasaImport", "Reclassified ${brokenIds.size} .m3u8/.ts rows back to live")
            }
            synchronized(writeLock) {
                writableDatabase.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_m3u8_fix_v1', '1')")
            }
        }
        val ready = runCatching {
            dbRead.rawQuery("SELECT val FROM search_meta WHERE key = 'vod_classify_ready'", null)
                .use { if (it.moveToFirst()) it.getString(0) == "1" else false }
        }.getOrDefault(false)
        val lastRowId = runCatching {
            dbRead.rawQuery("SELECT val FROM search_meta WHERE key = 'vod_classify_last_rowid'", null)
                .use { if (it.moveToFirst()) it.getString(0).toLongOrNull() ?: 0L else 0L }
        }.getOrDefault(0L)
        val maxRowId = dbRead.rawQuery("SELECT COALESCE(MAX(rowid), 0) FROM channels", null)
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }

        if (maxRowId <= 0L) return
        if (ready && lastRowId >= maxRowId) {
            vodClassifyReady = true
            synchronized(writeLock) {
                val wdb = writableDatabase
                runCatching { wdb.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_type_country_number ON channels(content_type, country, number)") }
                runCatching { wdb.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_type_cat_number ON channels(content_type, category, number)") }
                runCatching { wdb.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_type_country_cat ON channels(content_type, country, category)") }
            }
            ensureVodGlobalIndexes()
            Log.i("CasaImport", "VOD content_type index ready ($maxRowId rowids)")
            return
        }

        var cursor = lastRowId
        var sinceCheckpoint = 0L
        var sinceLog = 0L
        val chunkSize = 50_000L
        while (cursor < maxRowId) {
            ActivityLog.progress("Indice","classify","Classificazione · riga $cursor / $maxRowId")
            val end = (cursor + chunkSize).coerceAtMost(maxRowId)
            val updated = synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.execSQL(
                        """
                        UPDATE channels
                        SET content_type = CASE
                            WHEN url LIKE '%.m3u8%' OR url LIKE '%.ts' OR url LIKE '%.ts?%' THEN 'live'
                            WHEN url LIKE '%/series/%' THEN 'series'
                            WHEN url LIKE '%/movie/%' THEN 'movie'
                            WHEN url LIKE '%.mkv' OR url LIKE '%.mkv?%'
                              OR url LIKE '%.mp4' OR url LIKE '%.mp4?%'
                              OR url LIKE '%.avi' OR url LIKE '%.avi?%'
                              OR url LIKE '%.m4v' OR url LIKE '%.m4v?%'
                              OR url LIKE '%.mov' OR url LIKE '%.mov?%'
                              OR url LIKE '%.webm' OR url LIKE '%.webm?%' THEN 'movie'
                            ELSE 'live'
                        END
                        WHERE rowid > ? AND rowid <= ? AND (content_type IS NULL OR content_type = '')
                        """.trimIndent(),
                        arrayOf(cursor.toString(), end.toString()),
                    )
                    val changes = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong() }
                    db.execSQL(
                        "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_classify_last_rowid', ?)",
                        arrayOf(end.toString()),
                    )
                    db.setTransactionSuccessful()
                    changes
                } finally {
                    db.endTransaction()
                }
            }
            val step = (end - cursor).coerceAtLeast(0L)
            sinceCheckpoint += step
            sinceLog += step
            cursor = end
            if (sinceLog >= 1_000_000L) {
                sinceLog = 0L
                Log.i("CasaImport", "VOD content_type backfill progress: $cursor/$maxRowId rowids")
            }
            if (sinceCheckpoint >= 250_000L) {
                sinceCheckpoint = 0L
                checkpointWal(truncate = false)
            }
            if (cursor < maxRowId && updated > 0L) {
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        if (cursor >= maxRowId) {
            synchronized(writeLock) {
                val wdb = writableDatabase
                wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_classify_ready', '1')")
                runCatching { wdb.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_type_country_number ON channels(content_type, country, number)") }
                runCatching { wdb.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_type_cat_number ON channels(content_type, category, number)") }
                runCatching { wdb.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_type_country_cat ON channels(content_type, country, category)") }
            }
            ensureVodGlobalIndexes()
            vodClassifyReady = true
            invalidateCatalogCache()
            Log.i("CasaImport", "VOD content_type classification ready ($maxRowId rowids) in ${System.currentTimeMillis() - t0}ms")
            checkpointWal(truncate = true)
        }
    }

    internal fun canonicalLiveGroupKeyAndCountry(name: String, rawCountry: String, tvgId: String): Pair<String, String> {
        var working = name.trim()
        var inferredCountry = rawCountry.trim().uppercase(Locale.ROOT).let {
            if (it == "UK") "GB" else if (it.length == 2 && it.all { ch -> ch in 'A'..'Z' }) it else ""
        }
        // Strip repeated leading provider/playlist prefixes like "UEFA-IT| ", "IT: ", "IT| ", "VIP: "
        for (i in 0 until 4) {
            val match = LIVE_LEADING_TAG_RE.find(working) ?: break
            val tag = (match.groupValues[1].ifBlank { match.groupValues[2] }.ifBlank { match.groupValues[3] }).trim().uppercase(Locale.ROOT)
            if (inferredCountry.isEmpty()) {
                val cc = tag.substringAfterLast('-').let { if (it == "UK") "GB" else it }
                if (cc.length == 2 && cc.all { it in 'A'..'Z' } && cc in VALID_ISO_SET) {
                    inferredCountry = cc
                }
            }
            working = working.substring(match.value.length).trimStart()
        }
        working = working
            .replace(LIVE_BRACKET_RE, " ")
            .replace("Ⓖ", " ")
            .replace("Ⓥ", " ")
            .replace(LIVE_SYMBOL_RE, " ")
            .replace(LIVE_QUALITY_TOKEN_RE, " ")
            .replace(LIVE_PUNCT_RE, " ")
            .replace(LIVE_SPACE_RE, " ")
            .trim()
            .lowercase(Locale.ROOT)

        // Strip trailing 2-letter country suffix when redundant (e.g. "channel 1 it" -> "channel 1")
        if (working.length > 4 && working[working.length - 3] == ' ') {
            val suffix = working.takeLast(2).uppercase(Locale.ROOT)
            val normSuffix = if (suffix == "UK") "GB" else suffix
            if (normSuffix in VALID_ISO_SET && (inferredCountry.isEmpty() || inferredCountry == normSuffix)) {
                if (inferredCountry.isEmpty()) inferredCountry = normSuffix
                working = working.dropLast(3).trim()
            }
        }
        if (working.isBlank()) {
            val tvgBase = tvgId.substringBefore('@').trim().lowercase(Locale.ROOT)
            working = tvgBase.ifBlank { name.trim().lowercase(Locale.ROOT) }
        }
        val effectiveCountry = inferredCountry.ifBlank { "XX" }
        return "$effectiveCountry|$working" to effectiveCountry
    }

    internal fun livePrimaryScore(
        name: String,
        url: String,
        logo: String?,
        quality: String,
        number: Int,
    ): Int {
        val lowName = name.lowercase(Locale.ROOT)
        val lowUrl = url.trim().lowercase(Locale.ROOT)
        var score = 0
        if (lowUrl.startsWith("https://")) score -= 25 else if (lowUrl.startsWith("http://")) score += 20
        if ("geo-blocked" in lowName || "Ⓖ" in name || "not 24/7" in lowName) score += 120
        if (':' !in name && '|' !in name && "vip" !in lowName && '[' !in name) score -= 18
        if (!logo.isNullOrBlank()) score -= 10
        when {
            "1080" in lowName || quality.equals("1080p", true) || quality.equals("FHD", true) -> score -= 6
            "720" in lowName || "hd" in lowName || quality.equals("HD", true) -> score -= 4
            "4k" in lowName || "uhd" in lowName || "2160" in lowName || quality.equals("4K", true) -> score += 8
            quality.equals("SD", true) -> score += 4
        }
        if (number in 1..999) score -= 2
        return score
    }

    private fun triggerBackgroundLiveCanonicalRebuild() {
        if (!liveCanonRebuilding.compareAndSet(false, true)) return
        Thread(
            {
                try {
                    rebuildLiveCanonicalMapSync()
                } catch (err: Throwable) {
                    Log.w("CasaDB", "Background live canonical rebuild failed: ${err.message}")
                } finally {
                    liveCanonRebuilding.set(false)
                }
            },
            "CasaLiveCanonicalRebuild",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun rebuildLiveCanonicalMapSync(force: Boolean = false) {
        if (!catalogTask.compareAndSet(false, true)) return
        try {
            if (directImport.get() || (liveCanonReady && incompleteImports())) return
            ActivityLog.trace("Catalogo","Mappa canali live") { rebuildLiveMap(force) }
        } finally {
            catalogTask.set(false)
        }
    }

    private fun rebuildLiveMap(force: Boolean) {
        synchronized(liveCanonLock) {
            val t0 = System.currentTimeMillis()
            val dbRead = readableDatabase
            val maxRowId = dbRead.rawQuery("SELECT COALESCE(MAX(rowid), 0) FROM channels", null).use {
                if (it.moveToFirst()) it.getLong(0) else 0L
            }
            if (maxRowId <= 0L) {
                liveCanonReady = false
                return
            }
            if (!force) {
                val ver = runCatching {
                    dbRead.rawQuery("SELECT val FROM search_meta WHERE key = 'live_canon_version'", null)
                        .use { if (it.moveToFirst()) it.getString(0) else "" }
                }.getOrDefault("")
                val savedMax = runCatching {
                    dbRead.rawQuery("SELECT val FROM search_meta WHERE key = 'live_canon_max_rowid'", null)
                        .use { if (it.moveToFirst()) it.getString(0).toLongOrNull() ?: -1L else -1L }
                }.getOrDefault(-1L)
                val hasRows = runCatching {
                    dbRead.rawQuery("SELECT 1 FROM live_canonical_map LIMIT 1", null).use { it.moveToFirst() }
                }.getOrDefault(false)
                if (ver == LIVE_CANON_VERSION && savedMax == maxRowId && hasRows) {
                    liveCanonReady = true
                    return
                }
            }

            // Do not hold a read snapshot or a list of every source for the entire rebuild.
            val enabledWhere = enabledChannelWhere()
            val liveWhere = if (vodClassifyReady) "c.content_type = 'live'" else
                "(c.content_type NOT IN ('movie', 'series') AND c.url NOT LIKE '%/movie/%' AND c.url NOT LIKE '%/series/%')"
            val wdb = writableDatabase
            val generation = statsGeneration.get()
            if (appContext.filesDir.usableSpace < 12L * 1024 * 1024 * 1024 + maxRowId * 192L) {
                ActivityLog.event("Catalogo","Mappa rinviata per spazio insufficiente","WARN")
                Log.w("CasaDB", "Mappa live rinviata per spazio di lavoro insufficiente")
                return
            }
            fun writeBatch(block: () -> Unit) = synchronized(writeLock) {
                check(generation == statsGeneration.get()) { "Catalogo modificato durante la ricostruzione" }
                wdb.beginTransaction()
                try {
                    block()
                    wdb.setTransactionSuccessful()
                } finally {
                    wdb.endTransaction()
                }
            }
            data class Candidate(val id: String, val key: String, val score: Int, val number: Int)
            val scratch = File(appContext.noBackupFilesDir, "live-winners.db")
            SQLiteDatabase.deleteDatabase(scratch)
            var total = 0L
            try {
                SQLiteDatabase.openOrCreateDatabase(scratch, null).use { winners ->
                    winners.execSQL("CREATE TABLE best(k TEXT PRIMARY KEY, id TEXT, score INTEGER, num INTEGER, n INTEGER) WITHOUT ROWID")
                    writeBatch {
                        wdb.execSQL("DROP TABLE IF EXISTS live_canonical_map_tmp")
                        wdb.execSQL("""CREATE TABLE live_canonical_map_tmp(
                            channel_id TEXT PRIMARY KEY, group_key TEXT NOT NULL,
                            is_primary INTEGER NOT NULL DEFAULT 0, source_count INTEGER NOT NULL DEFAULT 1)""")
                    }
                    var row = 0L
                    while (row < maxRowId) {
                        checkDedupeStorage()
                        val end = minOf(row + 5000L, maxRowId)
                        val batch = ArrayList<Candidate>()
                        dbRead.rawQuery(
                            """SELECT c.id,c.name,c.url,c.logo,c.country,c.tvg_id,c.quality,c.number
                               FROM channels c WHERE c.rowid > ? AND c.rowid <= ? AND $liveWhere AND $enabledWhere
                               ORDER BY c.rowid""", arrayOf(row.toString(), end.toString()),
                        ).use { c ->
                            while (c.moveToNext()) {
                                val name = c.getString(1).orEmpty()
                                val number = c.getInt(7)
                                val key = canonicalLiveGroupKeyAndCountry(name, c.getString(4).orEmpty(), c.getString(5).orEmpty()).first
                                val score = livePrimaryScore(name, c.getString(2).orEmpty(), c.getString(3), c.getString(6).orEmpty(), number)
                                batch.add(Candidate(c.getString(0), key, score, number))
                            }
                        }
                        row = end
                        if (batch.isEmpty()) continue
                        winners.beginTransaction()
                        try {
                            // Compatible with older Android SQLite versions without UPSERT.
                            winners.compileStatement("INSERT OR IGNORE INTO best VALUES(?,?,?,?,0)").use { insert ->
                                winners.compileStatement("""UPDATE best SET n=n+1,
                                    id=CASE WHEN ?2<score OR (?2=score AND ?3<num) THEN ?1 ELSE id END,
                                    num=CASE WHEN ?2<score OR (?2=score AND ?3<num) THEN ?3 ELSE num END,
                                    score=min(score,?2) WHERE k=?4""").use { update ->
                                    for (v in batch) {
                                        insert.bindString(1,v.key)
                                        insert.bindString(2,v.id)
                                        insert.bindLong(3,v.score.toLong())
                                        insert.bindLong(4,v.number.toLong())
                                        insert.execute()
                                        update.bindString(1,v.id)
                                        update.bindLong(2,v.score.toLong())
                                        update.bindLong(3,v.number.toLong())
                                        update.bindString(4,v.key)
                                        update.execute()
                                    }
                                }
                            }
                            winners.setTransactionSuccessful()
                        } finally {
                            winners.endTransaction()
                        }
                        writeBatch {
                            wdb.compileStatement("INSERT INTO live_canonical_map_tmp(channel_id,group_key) VALUES(?,?)").use { stmt ->
                                for (v in batch) {
                                    stmt.bindString(1,v.id)
                                    stmt.bindString(2,v.key)
                                    stmt.execute()
                                }
                            }
                        }
                        ActivityLog.progress("Catalogo","live","Raggruppamento live · riga $row / $maxRowId")
                        total += batch.size
                    }
                    var offset = 0L
                    while (offset < total) {
                        checkDedupeStorage()
                        val end = minOf(offset + 5000, total)
                        val best = HashMap<String, Pair<String,Long>>()
                        dbRead.rawQuery("SELECT DISTINCT group_key FROM live_canonical_map_tmp WHERE rowid>? AND rowid<=?",
                            arrayOf(offset.toString(),end.toString())).use { c ->
                            val keys = buildList { while (c.moveToNext()) add(c.getString(0)) }
                            for (part in keys.chunked(400)) {
                                val marks = part.joinToString(",") { "?" }
                                winners.rawQuery("SELECT k,id,n FROM best WHERE k IN ($marks)",part.toTypedArray()).use { b ->
                                    while (b.moveToNext()) best[b.getString(0)] = b.getString(1) to b.getLong(2)
                                }
                            }
                        }
                        val rows = dbRead.rawQuery("SELECT rowid,group_key FROM live_canonical_map_tmp WHERE rowid>? AND rowid<=?",
                            arrayOf(offset.toString(),end.toString())).use { c ->
                            buildList { while (c.moveToNext()) add(c.getLong(0) to best.getValue(c.getString(1))) }
                        }
                        writeBatch {
                            wdb.compileStatement("UPDATE live_canonical_map_tmp SET is_primary=(channel_id=?),source_count=? WHERE rowid=?").use { stmt ->
                                for ((id, win) in rows) {
                                    stmt.bindString(1,win.first)
                                    stmt.bindLong(2,win.second)
                                    stmt.bindLong(3,id)
                                    stmt.execute()
                                }
                            }
                        }
                        ActivityLog.progress("Catalogo","winner","Scelta canali principali · $end / $total")
                        offset = end
                    }
                }
                checkDedupeStorage()
                writeBatch {
                    wdb.execSQL("DROP TABLE IF EXISTS live_canonical_map")
                    wdb.execSQL("ALTER TABLE live_canonical_map_tmp RENAME TO live_canonical_map")
                    wdb.execSQL("CREATE INDEX idx_live_canon_group ON live_canonical_map(group_key)")
                    wdb.execSQL("CREATE INDEX idx_live_canon_primary ON live_canonical_map(is_primary, channel_id)")
                    wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('live_canon_version', ?)", arrayOf(LIVE_CANON_VERSION))
                    wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('live_canon_max_rowid', ?)", arrayOf(maxRowId.toString()))
                }
            } finally {
                SQLiteDatabase.deleteDatabase(scratch)
                synchronized(writeLock) { wdb.execSQL("DROP TABLE IF EXISTS live_canonical_map_tmp") }
            }
            liveCanonReady = true
            invalidateCatalogCache()
            Log.i("CasaDB", "Live canonical map rebuilt: $total live streams in ${System.currentTimeMillis() - t0}ms")
            runCatching { refreshCatalogStatsSync() }
        }
    }

    @Volatile var lastWalCheckpoint = ""
        private set

    fun checkpointWal(truncate: Boolean = false) {
        if (activeSnapshotId != null) return
        runCatching {
            val mode = if (truncate) "TRUNCATE" else "PASSIVE"
            val t0 = System.currentTimeMillis()
            val (busy, logPages, checkpointed) = synchronized(writeLock) {
                writableDatabase.rawQuery("PRAGMA wal_checkpoint($mode)", null).use { cursor ->
                    if (cursor.moveToFirst()) {
                        Triple(cursor.getInt(0), cursor.getInt(1), cursor.getInt(2))
                    } else {
                        Triple(0, 0, 0)
                    }
                }
            }
            val elapsed = System.currentTimeMillis() - t0
            lastWalCheckpoint = "$mode busy=$busy log=$logPages checkpointed=$checkpointed elapsedMs=$elapsed"
            ActivityLog.event("SQLite",lastWalCheckpoint,if(busy==0) "INFO" else "WARN")
            if (truncate || logPages > 1000) {
                Log.i(
                    "CasaDB",
                    "WAL checkpoint($mode) in ${elapsed}ms (busy=$busy, log=$logPages, checkpointed=$checkpointed)",
                )
            }
        }.onFailure {
            ActivityLog.failure("SQLite","Checkpoint WAL",it)
            Log.w("CasaDB", "WAL checkpoint failed: ${it.message}")
        }
    }

    private fun createChannelsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS channels (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                url TEXT NOT NULL,
                logo TEXT,
                category TEXT NOT NULL DEFAULT 'general',
                language TEXT NOT NULL DEFAULT '',
                country TEXT NOT NULL DEFAULT '',
                tvg_id TEXT NOT NULL DEFAULT '',
                quality TEXT NOT NULL DEFAULT '',
                number INTEGER NOT NULL,
                added_at INTEGER NOT NULL,
                content_type TEXT NOT NULL DEFAULT 'live'
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_number ON channels(number)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_tvg_id ON channels(tvg_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_name_nocase ON channels(name COLLATE NOCASE)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_country_number ON channels(country, number)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_category_number ON channels(category, number)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_clients_last_seen ON clients(last_seen)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_profile_library_fav ON profile_library(profile_id, favorite)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_profile_library_fav_item ON profile_library(profile_id, favorite, item_id)")
        createPlaylistsTable(db)
        createPlaylistChannelsTable(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pc_playlist_position ON playlist_channels(playlist_id, position, channel_id)")
    }

    /**
     * Creates heavy multi-million-row covering indexes on a background thread
     * instead of blocking SQLiteOpenHelper.onOpen() during Main Thread startup.
     */
    fun ensurePerformanceIndexes() = synchronized(writeLock) {
        val t0 = System.currentTimeMillis()
        val db = writableDatabase
        runCatching {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_pc_playlist_position ON playlist_channels(playlist_id, position, channel_id)")
        }
        runCatching {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_profile_library_fav_item ON profile_library(profile_id, favorite, item_id)")
        }
        android.util.Log.i("CasaImport", "Performance indexes verified in ${System.currentTimeMillis() - t0} ms")
    }

    /**
     * Ensures global and partial VOD covering indexes exist without blocking callers on a single long lock.
     */
    fun ensureVodGlobalIndexes() {
        if (vodGlobalIndexesReady) return
        synchronized(vodGlobalIndexesLock) {
            if (vodGlobalIndexesReady) return
            val targetIndexes = listOf(
                "idx_channels_type_number" to "CREATE INDEX IF NOT EXISTS idx_channels_type_number ON channels(content_type, number)",
                "idx_channels_type_name_number" to "CREATE INDEX IF NOT EXISTS idx_channels_type_name_number ON channels(content_type, name COLLATE NOCASE, number)",
                "idx_channels_vod_name_number" to "CREATE INDEX IF NOT EXISTS idx_channels_vod_name_number ON channels(name COLLATE NOCASE, number) WHERE content_type IN ('movie', 'series')",
                "idx_channels_vod_number" to "CREATE INDEX IF NOT EXISTS idx_channels_vod_number ON channels(number) WHERE content_type IN ('movie', 'series')",
            )
            val existing = runCatching {
                readableDatabase.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND name IN ('idx_channels_type_number','idx_channels_type_name_number','idx_channels_vod_name_number','idx_channels_vod_number')",
                    null,
                ).use { c ->
                    buildSet {
                        while (c.moveToNext()) add(c.getString(0))
                    }
                }
            }.getOrDefault(emptySet())
            if (existing.size == targetIndexes.size) {
                vodGlobalIndexesReady = true
                return
            }
            val started = System.currentTimeMillis()
            for ((name, sql) in targetIndexes) {
                if (name in existing) continue
                val tIndex = System.currentTimeMillis()
                synchronized(writeLock) {
                    runCatching { writableDatabase.execSQL(sql) }
                        .onFailure { Log.w("CasaImport", "Failed creating index $name: ${it.message}") }
                }
                Log.i("CasaImport", "Created VOD index $name in ${System.currentTimeMillis() - tIndex} ms")
            }
            val finalCount = runCatching {
                readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name IN ('idx_channels_type_number','idx_channels_type_name_number','idx_channels_vod_name_number','idx_channels_vod_number')",
                    null,
                ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            }.getOrDefault(0)
            if (finalCount == targetIndexes.size) {
                vodGlobalIndexesReady = true
                Log.i("CasaImport", "All global VOD indexes ready in ${System.currentTimeMillis() - started} ms")
            }
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createChannelsTable(db)
    }

    private fun ensureColumn(db: SQLiteDatabase, table: String, column: String, alterSql: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            var found = false
            while (cursor.moveToNext()) {
                if (nameIdx >= 0 && cursor.getString(nameIdx).equals(column, ignoreCase = true)) {
                    found = true
                    break
                }
            }
            found
        }
        if (!exists) {
            runCatching { db.execSQL(alterSql) }
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        ensureColumn(
            db,
            "profile_library",
            "watch_count",
            "ALTER TABLE profile_library ADD COLUMN watch_count INTEGER NOT NULL DEFAULT 0",
        )
        ensureColumn(
            db,
            "profile_library",
            "position_ms",
            "ALTER TABLE profile_library ADD COLUMN position_ms INTEGER NOT NULL DEFAULT 0",
        )
        ensureColumn(
            db,
            "profile_library",
            "duration_ms",
            "ALTER TABLE profile_library ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0",
        )
        ensureColumn(
            db,
            "profile_library",
            "watched",
            "ALTER TABLE profile_library ADD COLUMN watched INTEGER NOT NULL DEFAULT 0",
        )
        ensureColumn(
            db,
            "channels",
            "playlist_id",
            "ALTER TABLE channels ADD COLUMN playlist_id TEXT NOT NULL DEFAULT 'default'",
        )
        ensureColumn(
            db,
            "channels",
            "content_type",
            "ALTER TABLE channels ADD COLUMN content_type TEXT NOT NULL DEFAULT ''",
        )
        createPlaylistsTable(db)
        ensureColumn(
            db,
            "playlists",
            "status",
            "ALTER TABLE playlists ADD COLUMN status TEXT NOT NULL DEFAULT 'ok'",
        )
        ensureColumn(
            db,
            "playlists",
            "last_error",
            "ALTER TABLE playlists ADD COLUMN last_error TEXT NOT NULL DEFAULT ''",
        )
        ensureColumn(
            db,
            "playlists",
            "content_hash",
            "ALTER TABLE playlists ADD COLUMN content_hash TEXT NOT NULL DEFAULT ''",
        )
        ensureColumn(
            db,
            "profiles",
            "pin_hash",
            "ALTER TABLE profiles ADD COLUMN pin_hash TEXT NOT NULL DEFAULT ''",
        )
        ensureColumn(
            db,
            "profiles",
            "pin_prompt_dismissed",
            "ALTER TABLE profiles ADD COLUMN pin_prompt_dismissed INTEGER NOT NULL DEFAULT 0",
        )
        createPlaylistChannelsTable(db)
        createSearchIndexTables(db)
        createLiveCanonicalTable(db)
        createDiagnosticLogsTable(db)
        createAutonomousQueueTable(db)
        createExtraTables(db)
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_tvg_id ON channels(tvg_id)") }
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_name_nocase ON channels(name COLLATE NOCASE)") }
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_country_number ON channels(country, number)") }
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_category_number ON channels(category, number)") }
        runCatching {
            val idxCount = db.rawQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name IN ('idx_channels_type_number','idx_channels_type_name_number','idx_channels_vod_name_number','idx_channels_vod_number')",
                null,
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            if (idxCount == 4) vodGlobalIndexesReady = true
        }
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_clients_last_seen ON clients(last_seen)") }
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_profile_library_fav ON profile_library(profile_id, favorite)") }
        statsCache = null
        disabledPlaylistsCache = null
        vodClassifyReady = runCatching {
            db.rawQuery("SELECT val FROM search_meta WHERE key = 'vod_classify_ready'", null)
                .use { if (it.moveToFirst()) it.getString(0) == "1" else false }
        }.getOrDefault(false)
        liveCanonReady = runCatching {
            val ver = db.rawQuery("SELECT val FROM search_meta WHERE key = 'live_canon_version'", null)
                .use { if (it.moveToFirst()) it.getString(0) else "" }
            ver == LIVE_CANON_VERSION && db.rawQuery("SELECT 1 FROM live_canonical_map LIMIT 1", null).use { it.moveToFirst() }
        }.getOrDefault(false)
        vodCanonReady = runCatching {
            db.rawQuery("SELECT val FROM search_meta WHERE key = 'vod_canon_ready'", null)
                .use { if (it.moveToFirst()) it.getString(0) == "1" else false }
        }.getOrDefault(false)
        runCatching {
            val hasLinks = db.rawQuery("SELECT 1 FROM playlist_channels LIMIT 1", null).use {
                it.moveToFirst()
            }
            if (!hasLinks) {
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO playlist_channels(playlist_id, channel_id, position)
                    SELECT playlist_id, id, number FROM channels
                    WHERE playlist_id IS NOT NULL AND playlist_id != ''
                    """.trimIndent(),
                )
            }
        }
    }

    private fun createPlaylistsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlists (
                id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                url TEXT NOT NULL,
                enabled INTEGER NOT NULL DEFAULT 1,
                channel_count INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                status TEXT NOT NULL DEFAULT 'ok',
                last_error TEXT NOT NULL DEFAULT '',
                content_hash TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
    }

    private fun createPlaylistChannelsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS playlist_channels (
                playlist_id TEXT NOT NULL,
                channel_id TEXT NOT NULL,
                position INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (playlist_id, channel_id)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_playlist_channels_channel ON playlist_channels(channel_id)")
        runCatching { db.execSQL("CREATE INDEX IF NOT EXISTS idx_channels_playlist_id ON channels(playlist_id)") }
    }

    private fun createDiagnosticLogsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS diagnostic_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts_ms INTEGER NOT NULL,
                source TEXT NOT NULL DEFAULT 'tv',
                severity TEXT NOT NULL DEFAULT 'warn',
                code TEXT NOT NULL,
                device_id TEXT NOT NULL DEFAULT '',
                device_name TEXT NOT NULL DEFAULT '',
                app_version TEXT NOT NULL DEFAULT '',
                client_ip TEXT NOT NULL DEFAULT '',
                channel_id TEXT NOT NULL DEFAULT '',
                channel_name TEXT NOT NULL DEFAULT '',
                playback_mode TEXT NOT NULL DEFAULT '',
                relay_key TEXT NOT NULL DEFAULT '',
                stream_url TEXT NOT NULL DEFAULT '',
                message TEXT NOT NULL DEFAULT '',
                details_json TEXT NOT NULL DEFAULT '{}'
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_ts ON diagnostic_logs(ts_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_code_ts ON diagnostic_logs(code, ts_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_channel_ts ON diagnostic_logs(channel_id, ts_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_diag_device_ts ON diagnostic_logs(device_id, ts_ms)")
    }

    private fun createAutonomousQueueTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS autonomous_link_queue (
                id TEXT PRIMARY KEY,
                url TEXT NOT NULL,
                normalized_url TEXT NOT NULL UNIQUE,
                host TEXT NOT NULL DEFAULT '',
                label TEXT NOT NULL DEFAULT '',
                source_kind TEXT NOT NULL DEFAULT 'paste',
                status TEXT NOT NULL DEFAULT 'pending',
                attempts INTEGER NOT NULL DEFAULT 0,
                distinct_days TEXT NOT NULL DEFAULT '',
                time_slots TEXT NOT NULL DEFAULT '',
                next_attempt_at INTEGER NOT NULL DEFAULT 0,
                last_attempt_at INTEGER NOT NULL DEFAULT 0,
                first_failed_at INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                playlist_id TEXT NOT NULL DEFAULT '',
                content_hash TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_auto_queue_status_next ON autonomous_link_queue(status, next_attempt_at)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_auto_queue_host ON autonomous_link_queue(host)")
    }

    private fun createExtraTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS channel_source_prefs (
                group_key TEXT PRIMARY KEY,
                preferred_url TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS source_health (
                url TEXT PRIMARY KEY,
                stall_count INTEGER NOT NULL DEFAULT 0,
                fail_count INTEGER NOT NULL DEFAULT 0,
                success_count INTEGER NOT NULL DEFAULT 0,
                avg_latency_ms INTEGER NOT NULL DEFAULT 0,
                last_stall_at INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0,
                state TEXT NOT NULL DEFAULT 'active',
                is_intermittent INTEGER NOT NULL DEFAULT 0,
                active_hours_mask INTEGER NOT NULL DEFAULT 0,
                active_dow_mask INTEGER NOT NULL DEFAULT 0,
                last_http_code INTEGER NOT NULL DEFAULT 0,
                fail_windows INTEGER NOT NULL DEFAULT 0,
                last_fail_window_at INTEGER NOT NULL DEFAULT 0,
                first_fail_at INTEGER NOT NULL DEFAULT 0,
                last_ok_at INTEGER NOT NULL DEFAULT 0,
                quarantined_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        val extraHealthCols = listOf(
            "state" to "ALTER TABLE source_health ADD COLUMN state TEXT NOT NULL DEFAULT 'active'",
            "is_intermittent" to "ALTER TABLE source_health ADD COLUMN is_intermittent INTEGER NOT NULL DEFAULT 0",
            "active_hours_mask" to "ALTER TABLE source_health ADD COLUMN active_hours_mask INTEGER NOT NULL DEFAULT 0",
            "active_dow_mask" to "ALTER TABLE source_health ADD COLUMN active_dow_mask INTEGER NOT NULL DEFAULT 0",
            "last_http_code" to "ALTER TABLE source_health ADD COLUMN last_http_code INTEGER NOT NULL DEFAULT 0",
            "fail_windows" to "ALTER TABLE source_health ADD COLUMN fail_windows INTEGER NOT NULL DEFAULT 0",
            "last_fail_window_at" to "ALTER TABLE source_health ADD COLUMN last_fail_window_at INTEGER NOT NULL DEFAULT 0",
            "first_fail_at" to "ALTER TABLE source_health ADD COLUMN first_fail_at INTEGER NOT NULL DEFAULT 0",
            "last_ok_at" to "ALTER TABLE source_health ADD COLUMN last_ok_at INTEGER NOT NULL DEFAULT 0",
            "quarantined_at" to "ALTER TABLE source_health ADD COLUMN quarantined_at INTEGER NOT NULL DEFAULT 0",
        )
        for ((col, sql) in extraHealthCols) {
            ensureColumn(db, "source_health", col, sql)
        }
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS provider_accounts (
                account_key TEXT PRIMARY KEY,
                playlist_id TEXT NOT NULL,
                host TEXT NOT NULL,
                kind TEXT NOT NULL DEFAULT 'm3u',
                state TEXT NOT NULL DEFAULT 'active',
                xtream_status TEXT NOT NULL DEFAULT '',
                xtream_exp_date INTEGER NOT NULL DEFAULT 0,
                fail_windows INTEGER NOT NULL DEFAULT 0,
                last_fail_window_at INTEGER NOT NULL DEFAULT 0,
                first_failed_at INTEGER NOT NULL DEFAULT 0,
                last_ok_at INTEGER NOT NULL DEFAULT 0,
                last_checked_at INTEGER NOT NULL DEFAULT 0,
                last_error TEXT NOT NULL DEFAULT '',
                quarantined_at INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_provider_accounts_playlist ON provider_accounts(playlist_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_provider_accounts_state ON provider_accounts(state)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS xtream_accounts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                host TEXT NOT NULL,
                scheme TEXT NOT NULL DEFAULT 'http',
                username TEXT NOT NULL,
                password TEXT NOT NULL,
                playlist_id TEXT NOT NULL DEFAULT '',
                xtream_status TEXT NOT NULL DEFAULT '',
                exp_date INTEGER NOT NULL DEFAULT 0,
                max_connections INTEGER NOT NULL DEFAULT 0,
                fail_count INTEGER NOT NULL DEFAULT 0,
                cooldown_until INTEGER NOT NULL DEFAULT 0,
                last_fail_at INTEGER NOT NULL DEFAULT 0,
                last_ok_at INTEGER NOT NULL DEFAULT 0,
                last_checked_at INTEGER NOT NULL DEFAULT 0,
                added_at INTEGER NOT NULL DEFAULT 0,
                UNIQUE(host, username, password)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_xtream_accounts_host ON xtream_accounts(host, fail_count, last_ok_at DESC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vod_canonical_catalog (
                dedup_key TEXT PRIMARY KEY,
                channel_id TEXT NOT NULL,
                content_type TEXT NOT NULL,
                name_norm TEXT NOT NULL,
                display_name TEXT NOT NULL,
                country TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT '',
                lang_flags TEXT NOT NULL DEFAULT '',
                source_count INTEGER NOT NULL DEFAULT 1,
                number INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vod_canon_type_name ON vod_canonical_catalog(content_type, name_norm, number)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_vod_canon_name ON vod_canonical_catalog(name_norm, number)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vod_posters (
                norm_title TEXT PRIMARY KEY,
                poster_url TEXT NOT NULL,
                checked_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS watch_history (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                profile_id TEXT NOT NULL,
                item_id TEXT NOT NULL,
                channel_name TEXT NOT NULL,
                content_type TEXT NOT NULL DEFAULT 'live',
                country TEXT NOT NULL DEFAULT '',
                logo TEXT NOT NULL DEFAULT '',
                started_at INTEGER NOT NULL,
                ended_at INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL DEFAULT 0,
                device_name TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_watch_history_prof_time ON watch_history(profile_id, started_at DESC, id DESC)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS vod_metadata_cache (
                cache_key TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun ensureSourceMetaLoaded() {
        if (sourceMetaLoaded) return
        synchronized(sourceMetaLoadLock) {
            if (sourceMetaLoaded) return
            runCatching {
                val db = readableDatabase
                db.rawQuery("SELECT group_key, preferred_url FROM channel_source_prefs", null).use { c ->
                    while (c.moveToNext()) {
                        val g = c.getString(0)?.trim().orEmpty()
                        val u = c.getString(1)?.trim().orEmpty()
                        if (g.isNotBlank() && u.isNotBlank()) sourcePrefsCache[g] = u
                    }
                }
                db.rawQuery(
                    """
                    SELECT url, stall_count, fail_count, success_count, avg_latency_ms, last_stall_at, updated_at,
                           state, is_intermittent, active_hours_mask, active_dow_mask, last_http_code,
                           fail_windows, last_fail_window_at, first_fail_at, last_ok_at, quarantined_at
                    FROM source_health
                    """.trimIndent(),
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val u = c.getString(0)?.trim().orEmpty()
                        if (u.isNotBlank()) {
                            sourceHealthCache[u] = PersistedSourceHealth(
                                stallCount = c.getInt(1),
                                failCount = c.getInt(2),
                                successCount = c.getInt(3),
                                avgLatencyMs = c.getLong(4),
                                lastStallAt = c.getLong(5),
                                updatedAt = c.getLong(6),
                                state = c.getString(7)?.ifBlank { "active" } ?: "active",
                                isIntermittent = c.getInt(8) != 0,
                                activeHoursMask = c.getInt(9),
                                activeDowMask = c.getInt(10),
                                lastHttpCode = c.getInt(11),
                                failWindows = c.getInt(12),
                                lastFailWindowAt = c.getLong(13),
                                firstFailAt = c.getLong(14),
                                lastOkAt = c.getLong(15),
                                quarantinedAt = c.getLong(16),
                            )
                        }
                    }
                }
                runCatching {
                    db.rawQuery(
                        """
                        SELECT account_key, playlist_id, host, kind, state, xtream_status, xtream_exp_date,
                               fail_windows, last_fail_window_at, first_failed_at, last_ok_at,
                               last_checked_at, last_error, quarantined_at, updated_at
                        FROM provider_accounts
                        """.trimIndent(),
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val row = readProviderAccount(c)
                            if (row.playlistId.isNotBlank()) {
                                providerAccountByPlaylistCache[row.playlistId] = row
                            }
                        }
                    }
                }
            }
            sourceMetaLoaded = true
        }
    }

    private fun readProviderAccount(c: Cursor): ProviderAccountRow = ProviderAccountRow(
        accountKey = c.getString(0).orEmpty(),
        playlistId = c.getString(1).orEmpty(),
        host = c.getString(2).orEmpty(),
        kind = c.getString(3).orEmpty(),
        state = c.getString(4).orEmpty().ifBlank { "active" },
        xtreamStatus = c.getString(5).orEmpty(),
        xtreamExpDate = c.getLong(6),
        failWindows = c.getInt(7),
        lastFailWindowAt = c.getLong(8),
        firstFailedAt = c.getLong(9),
        lastOkAt = c.getLong(10),
        lastCheckedAt = c.getLong(11),
        lastError = c.getString(12).orEmpty(),
        quarantinedAt = c.getLong(13),
        updatedAt = c.getLong(14),
    )

    fun canonicalGroupKeyForChannel(channel: IptvChannel): String {
        if (channel.isVod) return "vod:${channel.id}"
        if (liveCanonReady) {
            val fromMap = runCatching {
                readableDatabase.rawQuery(
                    "SELECT group_key FROM live_canonical_map WHERE channel_id = ? LIMIT 1",
                    arrayOf(channel.id),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            if (!fromMap.isNullOrBlank()) return fromMap
        }
        return canonicalLiveGroupKeyAndCountry(channel.name, channel.country, channel.tvgId).first
            .ifBlank { channel.id }
    }

    fun canonicalGroupKeyForChannelId(channelId: String): String? {
        if (channelId.isBlank()) return null
        if (liveCanonReady) {
            val fromMap = runCatching {
                readableDatabase.rawQuery(
                    "SELECT group_key FROM live_canonical_map WHERE channel_id = ? LIMIT 1",
                    arrayOf(channelId),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            if (!fromMap.isNullOrBlank()) return fromMap
        }
        val ch = getChannel(channelId) ?: return null
        return canonicalGroupKeyForChannel(ch)
    }

    fun getPreferredSource(groupKey: String): String? {
        if (groupKey.isBlank()) return null
        ensureSourceMetaLoaded()
        return sourcePrefsCache[groupKey]
    }

    fun setPreferredSource(groupKey: String, url: String) {
        val cleanGroup = groupKey.trim()
        val cleanUrl = url.trim()
        if (cleanGroup.isBlank() || cleanUrl.isBlank()) return
        ensureSourceMetaLoaded()
        val now = System.currentTimeMillis()
        sourcePrefsCache[cleanGroup] = cleanUrl
        synchronized(writeLock) {
            runCatching {
                val db = writableDatabase
                createExtraTables(db)
                val cv = ContentValues().apply {
                    put("group_key", cleanGroup)
                    put("preferred_url", cleanUrl)
                    put("updated_at", now)
                }
                db.insertWithOnConflict("channel_source_prefs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    fun clearPreferredSource(groupKey: String) {
        val cleanGroup = groupKey.trim()
        if (cleanGroup.isBlank()) return
        ensureSourceMetaLoaded()
        sourcePrefsCache.remove(cleanGroup)
        synchronized(writeLock) {
            runCatching {
                writableDatabase.delete("channel_source_prefs", "group_key = ?", arrayOf(cleanGroup))
            }
        }
    }

    private val INTERMITTENT_NAME_RE = Regex(
        """\[not\s*24/7\]|\bppv\b|\blive\s*event|\bevent\s*\d|\bmatch\b|\bpart[- ]?time\b|\bweekend\b""",
        RegexOption.IGNORE_CASE,
    )

    fun recordSourceFeedback(
        groupKey: String?,
        url: String,
        event: String,
        latencyMs: Long = -1L,
        httpStatus: Int = 0,
        channelName: String = "",
    ) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) return
        ensureSourceMetaLoaded()
        val now = System.currentTimeMillis()
        val cleanEvent = event.trim().lowercase(Locale.ROOT)
        val prev = sourceHealthCache[cleanUrl] ?: PersistedSourceHealth(0, 0, 0, 0L, 0L, 0L)
        val cal = java.util.Calendar.getInstance()
        val hourBit = 1 shl cal.get(java.util.Calendar.HOUR_OF_DAY).coerceIn(0, 23)
        val dowBit = 1 shl ((cal.get(java.util.Calendar.DAY_OF_WEEK) - 1).coerceIn(0, 6))
        val nameIntermittent = channelName.isNotBlank() && INTERMITTENT_NAME_RE.containsMatchIn(channelName)

        val next = when (cleanEvent) {
            "manual_select" -> {
                if (!groupKey.isNullOrBlank()) setPreferredSource(groupKey, cleanUrl)
                prev.copy(
                    stallCount = 0,
                    failCount = 0,
                    successCount = (prev.successCount + 1).coerceAtMost(50),
                    avgLatencyMs = if (latencyMs > 0L) latencyMs else prev.avgLatencyMs,
                    lastStallAt = 0L,
                    updatedAt = now,
                    state = "active",
                    isIntermittent = prev.isIntermittent || nameIntermittent || prev.state != "active",
                    activeHoursMask = prev.activeHoursMask or hourBit,
                    activeDowMask = prev.activeDowMask or dowBit,
                    lastHttpCode = 200,
                    failWindows = 0,
                    lastFailWindowAt = 0L,
                    firstFailAt = 0L,
                    lastOkAt = now,
                    quarantinedAt = 0L,
                )
            }
            "stall", "buffering" -> {
                val recentStall = prev.lastStallAt > 0L && (now - prev.lastStallAt) < 15 * 60_000L
                val newStalls = if (recentStall) (prev.stallCount + 1).coerceAtMost(20) else 1
                if (!groupKey.isNullOrBlank() && newStalls >= 2 && sourcePrefsCache[groupKey] == cleanUrl) {
                    clearPreferredSource(groupKey)
                }
                prev.copy(
                    stallCount = newStalls,
                    lastStallAt = now,
                    avgLatencyMs = if (latencyMs > 0L) latencyMs else prev.avgLatencyMs,
                    updatedAt = now,
                    state = if (prev.state == "active" && newStalls >= 2) "cooldown" else prev.state,
                    isIntermittent = prev.isIntermittent || nameIntermittent,
                )
            }
            "error" -> {
                val newFails = (prev.failCount + 1).coerceAtMost(20)
                if (!groupKey.isNullOrBlank() && newFails >= 2 && sourcePrefsCache[groupKey] == cleanUrl) {
                    clearPreferredSource(groupKey)
                }
                val isInterm = prev.isIntermittent || nameIntermittent
                val newWindow = prev.lastFailWindowAt == 0L || (now - prev.lastFailWindowAt) >= 6L * 3600_000L
                val failWindows = if (newWindow) (prev.failWindows + 1).coerceAtMost(50) else prev.failWindows
                val lastWinAt = if (newWindow) now else prev.lastFailWindowAt
                val firstFailAt = if (prev.firstFailAt > 0L) prev.firstFailAt else now
                val ageMs = now - firstFailAt
                val shouldQuarantine = if (isInterm) {
                    failWindows >= 6 && ageMs >= 21L * 86_400_000L
                } else {
                    (httpStatus == 410 && failWindows >= 2) ||
                        (failWindows >= 4 && ageMs >= 7L * 86_400_000L)
                }
                val nextState = when {
                    prev.state == "purge_ready" -> "purge_ready"
                    prev.state == "quarantine" || shouldQuarantine -> "quarantine"
                    else -> "cooldown"
                }
                val qAt = when {
                    nextState == "quarantine" && prev.quarantinedAt <= 0L -> now
                    else -> prev.quarantinedAt
                }
                prev.copy(
                    failCount = newFails,
                    updatedAt = now,
                    state = nextState,
                    isIntermittent = isInterm,
                    lastHttpCode = if (httpStatus > 0) httpStatus else prev.lastHttpCode,
                    failWindows = failWindows,
                    lastFailWindowAt = lastWinAt,
                    firstFailAt = firstFailAt,
                    quarantinedAt = qAt,
                )
            }
            "healthy" -> {
                val emaLatency = when {
                    latencyMs <= 0L -> prev.avgLatencyMs
                    prev.avgLatencyMs <= 0L -> latencyMs
                    else -> ((prev.avgLatencyMs * 7L) + (latencyMs * 3L)) / 10L
                }
                // Positive flapping: if it recovered from cooldown/quarantine/error, mark as intermittent so we never prematurely purge it!
                val flappedBack = prev.failCount > 0 || prev.failWindows > 0 || prev.state != "active"
                prev.copy(
                    stallCount = (prev.stallCount - 1).coerceAtLeast(0),
                    failCount = 0,
                    successCount = (prev.successCount + 1).coerceAtMost(50),
                    avgLatencyMs = emaLatency,
                    updatedAt = now,
                    state = "active",
                    isIntermittent = prev.isIntermittent || nameIntermittent || flappedBack,
                    activeHoursMask = prev.activeHoursMask or hourBit,
                    activeDowMask = prev.activeDowMask or dowBit,
                    lastHttpCode = 200,
                    failWindows = 0,
                    lastFailWindowAt = 0L,
                    firstFailAt = 0L,
                    lastOkAt = now,
                    quarantinedAt = 0L,
                )
            }
            else -> prev.copy(updatedAt = now)
        }
        sourceHealthCache[cleanUrl] = next
        pendingHealthWrites[cleanUrl] = next
        if (healthFlushScheduled.compareAndSet(false, true)) {
            runCatching { clientTouchExecutor.execute { flushPendingSourceHealth() } }
                .onFailure { healthFlushScheduled.set(false) }
        }
    }

    private fun flushPendingSourceHealth() {
        try {
            val batch = ArrayList<Pair<String, PersistedSourceHealth>>()
            val it = pendingHealthWrites.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                batch += entry.key to entry.value
                pendingHealthWrites.remove(entry.key, entry.value)
            }
            if (batch.isEmpty()) return
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.compileStatement(
                        """
                        INSERT OR REPLACE INTO source_health(
                            url, stall_count, fail_count, success_count, avg_latency_ms, last_stall_at, updated_at,
                            state, is_intermittent, active_hours_mask, active_dow_mask, last_http_code,
                            fail_windows, last_fail_window_at, first_fail_at, last_ok_at, quarantined_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { stmt ->
                        for ((u, h) in batch) {
                            stmt.clearBindings()
                            stmt.bindString(1, u)
                            stmt.bindLong(2, h.stallCount.toLong())
                            stmt.bindLong(3, h.failCount.toLong())
                            stmt.bindLong(4, h.successCount.toLong())
                            stmt.bindLong(5, h.avgLatencyMs)
                            stmt.bindLong(6, h.lastStallAt)
                            stmt.bindLong(7, h.updatedAt)
                            stmt.bindString(8, h.state)
                            stmt.bindLong(9, if (h.isIntermittent) 1L else 0L)
                            stmt.bindLong(10, h.activeHoursMask.toLong())
                            stmt.bindLong(11, h.activeDowMask.toLong())
                            stmt.bindLong(12, h.lastHttpCode.toLong())
                            stmt.bindLong(13, h.failWindows.toLong())
                            stmt.bindLong(14, h.lastFailWindowAt)
                            stmt.bindLong(15, h.firstFailAt)
                            stmt.bindLong(16, h.lastOkAt)
                            stmt.bindLong(17, h.quarantinedAt)
                            stmt.executeInsert()
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        } catch (err: Throwable) {
            Log.w("CasaDB", "flushPendingSourceHealth failed: ${err.message}")
        } finally {
            healthFlushScheduled.set(false)
            if (pendingHealthWrites.isNotEmpty() && healthFlushScheduled.compareAndSet(false, true)) {
                runCatching { clientTouchExecutor.execute { flushPendingSourceHealth() } }
                    .onFailure { healthFlushScheduled.set(false) }
            }
        }
    }

    fun updateSourceHealthState(url: String, newState: String) {
        val clean = url.trim()
        if (clean.isBlank()) return
        ensureSourceMetaLoaded()
        val prev = sourceHealthCache[clean] ?: return
        val next = prev.copy(state = newState, updatedAt = System.currentTimeMillis())
        sourceHealthCache[clean] = next
        pendingHealthWrites[clean] = next
        if (healthFlushScheduled.compareAndSet(false, true)) {
            runCatching { clientTouchExecutor.execute { flushPendingSourceHealth() } }
                .onFailure { healthFlushScheduled.set(false) }
        }
    }

    fun snapshotSourceHealth(): Map<String, PersistedSourceHealth> {
        ensureSourceMetaLoaded()
        return LinkedHashMap(sourceHealthCache)
    }

    fun persistentSourceScoreAdjustment(
        groupKey: String?,
        url: String,
        playlistId: String? = null,
    ): Int {
        ensureSourceMetaLoaded()
        val cleanUrl = url.trim()
        val entry = sourceHealthCache[cleanUrl]
        val now = System.currentTimeMillis()
        val recentStall = entry != null && entry.lastStallAt > 0L && (now - entry.lastStallAt) < 24L * 3600_000L
        var adj = 0
        if (!playlistId.isNullOrBlank()) {
            val accState = providerAccountByPlaylistCache[playlistId]?.state
            if (accState == "quarantine" || accState == "purge_ready") {
                adj += 1500
            } else if (accState == "suspect") {
                adj += 450
            }
        }
        val prefUrl = if (!groupKey.isNullOrBlank()) sourcePrefsCache[groupKey] else null
        if (prefUrl == cleanUrl && (!recentStall || (entry?.stallCount ?: 0) == 0) && entry?.state != "quarantine" && entry?.state != "purge_ready") {
            adj -= 250
        }
        if (entry != null) {
            when (entry.state) {
                "purge_ready", "quarantine" -> adj += 1200
                "cooldown" -> adj += 280
            }
            if (entry.lastHttpCode in setOf(401, 458)) {
                adj += 900
            } else if (entry.lastHttpCode in setOf(403, 404, 410)) {
                adj += 450
            }
            if (recentStall && entry.stallCount > 0) {
                adj += (entry.stallCount * 80).coerceAtMost(400)
            }
            if (entry.failCount > 0 && (now - entry.updatedAt) < 12L * 3600_000L) {
                adj += (entry.failCount * 60).coerceAtMost(300)
            }
            when {
                entry.avgLatencyMs > 2500L -> adj += 45
                entry.avgLatencyMs > 1800L -> adj += 25
                entry.avgLatencyMs > 1200L -> adj += 10
            }
            if (entry.successCount > 0 && (!recentStall || entry.stallCount == 0) && entry.failCount == 0 && entry.state == "active") {
                adj -= (15 + entry.successCount * 8).coerceAtMost(60)
            }
        }
        return adj
    }

    fun sourceStallCount(url: String): Int {
        ensureSourceMetaLoaded()
        return sourceHealthCache[url.trim()]?.stallCount ?: 0
    }

    fun sourceHealthSummary(url: String): PersistedSourceHealth? {
        ensureSourceMetaLoaded()
        return sourceHealthCache[url.trim()]
    }

    fun sourceHealthColor(url: String): String {
        val h = sourceHealthSummary(url) ?: return "green"
        val now = System.currentTimeMillis()
        val recentIssue = (now - maxOf(h.updatedAt, h.lastStallAt)) < 24L * 3600_000L
        val recoveredRecently = h.lastOkAt > h.updatedAt && h.lastOkAt > h.lastStallAt && h.successCount >= 1
        if (h.state in setOf("purge_ready", "quarantine")) return "black"
        if (!recoveredRecently && h.lastHttpCode in setOf(401, 403, 404, 406, 410, 451, 458) && recentIssue) return "black"
        if (!recoveredRecently && h.failCount >= 4 && recentIssue) return "black"
        if (!recoveredRecently && (h.stallCount >= 3 || h.failCount >= 2 || h.state == "cooldown") && recentIssue) return "red"
        if (!recoveredRecently && (h.stallCount in 1..2 || h.failCount == 1) && recentIssue) return "yellow"
        return "green"
    }

    fun healthColorRank(color: String): Int = when (color) {
        "green" -> 0
        "yellow" -> 1
        "red" -> 2
        else -> 3
    }

    private fun ftsTokensForLookup(raw: String): List<String> =
        Regex("""[\p{L}\p{N}]+""")
            .findAll(raw.lowercase(Locale.ROOT))
            .map { it.value }
            .filter { it.length >= 2 }
            .distinct()
            .take(5)
            .toList()

    fun findSiblingVodLogo(channel: IptvChannel): String? {
        if (!channel.isVod || !ftsSearchReady) return null
        val baseTitle = if (channel.contentType == "series") {
            M3uParser.extractSeriesBaseTitle(channel.name)?.takeIf { it.isNotBlank() }
        } else null
        val lookup = (baseTitle ?: channel.name).trim()
        if (lookup.length < 2) return null
        val tokens = ftsTokensForLookup(lookup)
        if (tokens.isEmpty()) return null
        val ftsMatch = tokens.joinToString(" ") { "$it*" }
        val db = readableDatabase
        return runCatching {
            db.rawQuery(
                """
                SELECT c.name, c.logo FROM channels_fts f
                CROSS JOIN channels c ON c.rowid = f.docid
                WHERE channels_fts MATCH ? AND c.content_type = ? AND c.logo IS NOT NULL AND c.logo != ''
                LIMIT 24
                """.trimIndent(),
                arrayOf(ftsMatch, channel.contentType),
            ).use { c ->
                var fallbackMatch: String? = null
                while (c.moveToNext()) {
                    val rowName = c.getString(0).orEmpty()
                    val rowLogo = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    if (rowName.startsWith(lookup, ignoreCase = true) || rowName.equals(lookup, ignoreCase = true)) {
                        return@use rowLogo
                    }
                    if (fallbackMatch == null && channel.contentType == "series") {
                        val rowBase = M3uParser.extractSeriesBaseTitle(rowName)
                        if (rowBase != null && rowBase.equals(lookup, ignoreCase = true)) {
                            fallbackMatch = rowLogo
                        }
                    }
                }
                fallbackMatch
            }
        }.getOrNull()
    }

    fun getVodPosterCache(normTitle: String): Pair<String, Long>? {
        val cleanKey = normTitle.trim()
        if (cleanKey.isBlank()) return null
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT poster_url, checked_at FROM vod_posters WHERE norm_title = ? LIMIT 1",
                arrayOf(cleanKey),
            ).use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() to c.getLong(1) else null
            }
        }.getOrNull()
    }

    fun putVodPosterCache(normTitle: String, posterUrl: String) {
        val cleanKey = normTitle.trim()
        if (cleanKey.isBlank()) return
        val now = System.currentTimeMillis()
        synchronized(writeLock) {
            runCatching {
                val db = writableDatabase
                createExtraTables(db)
                val cv = ContentValues().apply {
                    put("norm_title", cleanKey)
                    put("poster_url", posterUrl.trim())
                    put("checked_at", now)
                }
                db.insertWithOnConflict("vod_posters", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
    }

    fun updateChannelLogo(channelId: String, logoUrl: String, seriesBaseTitle: String = "") {
        val cleanUrl = logoUrl.trim()
        if (channelId.isBlank() || cleanUrl.isBlank()) return
        val cleanBase = seriesBaseTitle.trim()
        val siblingRowIds = if (cleanBase.length >= 3 && ftsSearchReady) {
            val tokens = ftsTokensForLookup(cleanBase)
            if (tokens.isNotEmpty()) {
                val ftsMatch = tokens.joinToString(" ") { "$it*" }
                runCatching {
                    val out = ArrayList<Long>(32)
                    readableDatabase.rawQuery(
                        """
                        SELECT c.rowid, c.name FROM channels_fts f
                        CROSS JOIN channels c ON c.rowid = f.docid
                        WHERE channels_fts MATCH ? AND c.content_type = 'series' AND (c.logo IS NULL OR c.logo = '')
                        LIMIT 250
                        """.trimIndent(),
                        arrayOf(ftsMatch),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val rowId = c.getLong(0)
                            val rowName = c.getString(1).orEmpty()
                            if (rowName.startsWith(cleanBase, ignoreCase = true) ||
                                M3uParser.extractSeriesBaseTitle(rowName).equals(cleanBase, ignoreCase = true)
                            ) {
                                out += rowId
                            }
                        }
                    }
                    out
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        synchronized(writeLock) {
            runCatching {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    val cv = ContentValues().apply { put("logo", cleanUrl) }
                    db.update("channels", cv, "id = ?", arrayOf(channelId))
                    if (siblingRowIds.isNotEmpty()) {
                        db.compileStatement("UPDATE channels SET logo = ? WHERE rowid = ?").use { stmt ->
                            for (rid in siblingRowIds) {
                                stmt.clearBindings()
                                stmt.bindString(1, cleanUrl)
                                stmt.bindLong(2, rid)
                                stmt.executeUpdateDelete()
                            }
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        }
    }

    /* ------------------------------------------------------------------ */
    /* Profiles                                                            */
    /* ------------------------------------------------------------------ */

    fun listProfiles(): List<ProfileRow> {
        return readableDatabase.rawQuery(
            "SELECT * FROM profiles ORDER BY CASE WHEN id = 'guest' THEN 1 ELSE 0 END ASC, created_at ASC, name COLLATE NOCASE ASC",
            null,
        ).use { cursor -> cursor.mapAll(::readProfile) }
    }

    fun getProfile(id: String?): ProfileRow? {
        if (id.isNullOrBlank()) return null
        return readableDatabase.rawQuery(
            "SELECT * FROM profiles WHERE id = ? LIMIT 1",
            arrayOf(id),
        ).use { cursor -> if (cursor.moveToFirst()) readProfile(cursor) else null }
    }

    fun defaultProfile(language: String = "it"): ProfileRow {
        cachedDefaultProfile?.let { return it }
        listProfiles().firstOrNull { it.id != "guest" }?.let { found ->
            cachedDefaultProfile = found
            return found
        }
        return synchronized(writeLock) {
            cachedDefaultProfile?.let { return@synchronized it }
            val created = listProfiles().firstOrNull { it.id != "guest" } ?: createProfile(
                name = if (language.take(2) == "en") "Main" else if (language.take(2) == "es") "Principal" else "Principale",
                avatar = PROFILE_AVATARS.first(),
                language = language.take(2),
                country = "IT",
            )
            cachedDefaultProfile = created
            created
        }
    }

    fun createProfile(name: String, avatar: String, language: String, country: String): ProfileRow =
        synchronized(writeLock) {
            val now = System.currentTimeMillis() / 1000
            val base = name.lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifBlank { "profilo" }
                .take(22)
            val id = "$base-${UUID.randomUUID().toString().take(8)}"
            val values = ContentValues().apply {
                put("id", id)
                put("name", name.trim().ifBlank { "Profilo" }.take(28))
                put("avatar", avatar.ifBlank { PROFILE_AVATARS.first() })
                put("language", normalizeLanguage(language))
                put("country", normalizeCountry(country))
                put("created_at", now)
                put("updated_at", now)
            }
            writableDatabase.insertOrThrow("profiles", null, values)
            cachedDefaultProfile = null
            getProfile(id)!!
        }

    fun updateProfile(
        id: String,
        name: String,
        avatar: String,
        language: String,
        country: String,
    ): ProfileRow? = synchronized(writeLock) {
        val existing = getProfile(id) ?: return null
        val values = ContentValues().apply {
            put("name", name.trim().ifBlank { existing.name }.take(28))
            put("avatar", avatar.ifBlank { existing.avatar })
            put("language", normalizeLanguage(language))
            put("country", normalizeCountry(country))
            put("updated_at", System.currentTimeMillis() / 1000)
        }
        writableDatabase.update("profiles", values, "id = ?", arrayOf(id))
        cachedDefaultProfile = null
        getProfile(id)
    }

    fun deleteProfile(id: String): Boolean = synchronized(writeLock) {
        if (id == "guest") return false
        val count = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM profiles WHERE id <> 'guest'",
            null,
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        if (count <= 1) return false
        val removed = writableDatabase.delete("profiles", "id = ?", arrayOf(id)) > 0
        writableDatabase.delete("profile_library", "profile_id = ?", arrayOf(id))
        if (removed) cachedDefaultProfile = null
        removed
    }

    fun ensureGuestProfile() = synchronized(writeLock) {
        val exists = readableDatabase.rawQuery(
            "SELECT id FROM profiles WHERE id = 'guest' LIMIT 1",
            null,
        ).use { it.moveToFirst() }
        if (!exists) {
            val now = System.currentTimeMillis() / 1000
            writableDatabase.execSQL(
                """
                INSERT INTO profiles(id, name, avatar, language, country, created_at, updated_at)
                VALUES ('guest', 'Ospite', 'slate', 'it', 'IT', ?, ?)
                """.trimIndent(),
                arrayOf(now, now),
            )
        }
    }

    fun clearGuestProfile() = synchronized(writeLock) {
        writableDatabase.delete("profile_library", "profile_id = ?", arrayOf("guest"))
    }

    private fun hashProfilePin(profileId: String, pin: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest("casatv-pin:$profileId:${pin.trim()}".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun verifyProfilePin(id: String, pin: String): Boolean {
        val profile = getProfile(id) ?: return false
        if (profile.pinHash.isBlank()) return true
        return profile.pinHash == hashProfilePin(id, pin)
    }

    fun setProfilePin(
        id: String,
        newPin: String?,
        currentPin: String? = null,
    ): Result<ProfileRow> = synchronized(writeLock) {
        if (id == "guest") return Result.failure(IllegalArgumentException("Il profilo ospite non supporta il PIN"))
        val existing = getProfile(id)
            ?: return Result.failure(NoSuchElementException("Profilo non trovato"))
        if (existing.pinHash.isNotBlank()) {
            val cur = currentPin.orEmpty().trim()
            if (existing.pinHash != hashProfilePin(id, cur)) {
                return Result.failure(IllegalAccessException("PIN attuale errato"))
            }
        }
        val cleaned = newPin.orEmpty().trim()
        if (cleaned.isNotEmpty() && (cleaned.length != 4 || !cleaned.all { it.isDigit() })) {
            return Result.failure(IllegalArgumentException("Il PIN deve avere 4 cifre"))
        }
        val values = ContentValues().apply {
            put("pin_hash", if (cleaned.isEmpty()) "" else hashProfilePin(id, cleaned))
            put("pin_prompt_dismissed", 1)
            put("updated_at", System.currentTimeMillis() / 1000)
        }
        writableDatabase.update("profiles", values, "id = ?", arrayOf(id))
        cachedDefaultProfile = null
        Result.success(getProfile(id)!!)
    }

    fun dismissProfilePinPrompt(id: String): ProfileRow? = synchronized(writeLock) {
        val existing = getProfile(id) ?: return null
        if (existing.pinPromptDismissed) return existing
        val values = ContentValues().apply {
            put("pin_prompt_dismissed", 1)
            put("updated_at", System.currentTimeMillis() / 1000)
        }
        writableDatabase.update("profiles", values, "id = ?", arrayOf(id))
        cachedDefaultProfile = null
        getProfile(id)
    }

    fun setFavorite(profileId: String, itemId: String, favorite: Boolean) {
        synchronized(writeLock) {
            val db = writableDatabase
            db.execSQL(
                """
                INSERT INTO profile_library(profile_id, item_id, favorite)
                VALUES (?, ?, ?)
                ON CONFLICT(profile_id, item_id) DO UPDATE SET favorite = excluded.favorite
                """.trimIndent(),
                arrayOf(profileId, itemId, if (favorite) 1 else 0),
            )
        }
        ActivityLog.event("Preferiti","${if(favorite) "Aggiunto" else "Rimosso"} ${ActivityLog.ref(itemId)} · profilo ${ActivityLog.ref(profileId)}")
    }

    fun favoriteIds(profileId: String): Set<String> {
        return readableDatabase.rawQuery(
            "SELECT item_id FROM profile_library WHERE profile_id = ? AND favorite = 1",
            arrayOf(profileId),
        ).use { cursor ->
            buildSet {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
    }

    fun markPlayed(profileId: String, itemId: String) {
        synchronized(writeLock) {
            writableDatabase.execSQL(
                """
                INSERT INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count)
                VALUES (?, ?, 0, ?, 1)
                ON CONFLICT(profile_id, item_id)
                DO UPDATE SET last_played_at = excluded.last_played_at,
                              watch_count = COALESCE(profile_library.watch_count, 0) + 1
                """.trimIndent(),
                arrayOf(profileId, itemId, System.currentTimeMillis() / 1000),
            )
        }
    }

    fun mostWatchedIds(profileId: String, limit: Int = 16): List<String> {
        return readableDatabase.rawQuery(
            """
            SELECT item_id FROM profile_library
            WHERE profile_id = ? AND (watch_count > 0 OR last_played_at IS NOT NULL)
            ORDER BY COALESCE(watch_count, 0) DESC, last_played_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(profileId, limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
    }

    fun recentIds(profileId: String, limit: Int = 20): List<String> {
        return readableDatabase.rawQuery(
            """
            SELECT item_id FROM profile_library
            WHERE profile_id = ? AND last_played_at IS NOT NULL AND last_played_at > 0
            ORDER BY last_played_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(profileId, limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
    }

    /* ------------------------------------------------------------------ */
    /* IPTV channels (M3U playlists)                                       */
    /* ------------------------------------------------------------------ */

    fun warmCatalogStats() {
        runCatching { computeCatalogStats() }
            .onFailure { Log.w("CasaDB", "warmCatalogStats failed: ${it.message}") }
    }

    /** Fast non-blocking warmup from persisted catalog_stats_v2 without running a full-table scan. */
    fun warmPersistedCatalogStatsOnly() {
        if (statsCache != null || staleStatsCache != null) return
        runCatching {
            loadPersistedCatalogStats()?.let { persisted ->
                statsCache = persisted
                staleStatsCache = persisted
                lastKnownChannelCount = persisted.channelCount
                lastStatsRefreshCompletedAtMs = System.currentTimeMillis()
            }
        }
    }

    private fun triggerBackgroundStatsRefresh() {
        if (staleStatsCache != null && System.currentTimeMillis() - lastStatsRefreshCompletedAtMs < 180_000L) {
            return
        }
        if (!statsRefreshing.compareAndSet(false, true)) return
        Thread(
            {
                try {
                    refreshCatalogStatsSync()
                } catch (err: Throwable) {
                    Log.w("CasaDB", "Background catalog stats refresh failed: ${err.message}")
                } finally {
                    statsRefreshing.set(false)
                }
            },
            "CasaCatalogStatsRefresh",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun computeCatalogStats(): CatalogStatsCache {
        statsCache?.let { return it }
        staleStatsCache?.let { stale ->
            triggerBackgroundStatsRefresh()
            return stale
        }
        loadPersistedCatalogStats()?.let { persisted ->
            statsCache = persisted
            staleStatsCache = persisted
            lastKnownChannelCount = persisted.channelCount
            lastStatsRefreshCompletedAtMs = System.currentTimeMillis()
            return persisted
        }
        return refreshCatalogStatsSync()
    }

    private fun refreshCatalogStatsSync(): CatalogStatsCache {
        return synchronized(statsComputeLock) {
            statsCache?.let { return it }
            val startedMs = System.currentTimeMillis()
            val db = readableDatabase
            var freshStats: CatalogStatsCache? = null
            for (attempt in 0..1) {
                val genBefore = statsGeneration.get()
                val hasDisabled = hasDisabledPlaylists()
                val useCanon = liveCanonReady
                val disabledFilter = if (hasDisabled) {
                    "AND c.playlist_id NOT IN (SELECT id FROM playlists WHERE enabled = 0)"
                } else {
                    ""
                }
                val liveFilterWhere = if (vodClassifyReady) {
                    "c.content_type = 'live'"
                } else {
                    "(c.content_type NOT IN ('movie', 'series') AND c.url NOT LIKE '%/movie/%' AND c.url NOT LIKE '%/series/%')"
                }

                // Phase 1 (<1s when liveCanonReady): populate live channels, countries, languages, categories immediately
                val playlistTotalSum = runCatching {
                    db.rawQuery("SELECT COALESCE(SUM(channel_count), 0) FROM playlists WHERE enabled = 1", null).use {
                        if (it.moveToFirst()) it.getInt(0) else 0
                    }
                }.getOrDefault(0)

                val uniqueLiveCount = if (useCanon) {
                    val q = if (hasDisabled) {
                        "SELECT COUNT(*) FROM live_canonical_map m INNER JOIN channels c ON c.id = m.channel_id WHERE m.is_primary = 1 $disabledFilter"
                    } else {
                        "SELECT COUNT(*) FROM live_canonical_map WHERE is_primary = 1"
                    }
                    db.rawQuery(q, null).use {
                        if (it.moveToFirst()) it.getInt(0) else 0
                    }.let { if (it > 0) it else playlistTotalSum }
                } else {
                    if (playlistTotalSum > 0) triggerBackgroundLiveCanonicalRebuild()
                    playlistTotalSum
                }

                val countryCounts = LinkedHashMap<String, Int>()
                val countrySql = if (useCanon) {
                    "SELECT c.country, COUNT(*) FROM live_canonical_map m INNER JOIN channels c ON c.id = m.channel_id WHERE m.is_primary = 1 AND c.country != '' $disabledFilter GROUP BY c.country"
                } else {
                    "SELECT c.country, COUNT(*) FROM channels c WHERE c.country != '' AND $liveFilterWhere $disabledFilter GROUP BY c.country"
                }
                db.rawQuery(countrySql, null).use { cursor ->
                    while (cursor.moveToNext()) {
                        val code = cursor.getString(0)?.trim()?.uppercase(Locale.US).orEmpty()
                        if (code.isNotEmpty()) {
                            countryCounts[code] = (countryCounts[code] ?: 0) + cursor.getInt(1)
                        }
                    }
                }
                val byCountry = countryCounts.entries
                    .sortedByDescending { it.value }
                    .map { it.key to it.value }

                val langSql = if (useCanon) {
                    "SELECT c.language, COUNT(*) FROM live_canonical_map m INNER JOIN channels c ON c.id = m.channel_id WHERE m.is_primary = 1 AND c.language != '' $disabledFilter GROUP BY c.language"
                } else {
                    "SELECT c.language, COUNT(*) FROM channels c WHERE c.language != '' AND $liveFilterWhere $disabledFilter GROUP BY c.language"
                }
                val byLang = db.rawQuery(langSql, null).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            val lang = cursor.getString(0).orEmpty()
                            if (lang.isNotEmpty()) add(lang to cursor.getInt(1))
                        }
                    }.sortedByDescending { it.second }.take(120)
                }

                val catSql = if (useCanon) {
                    "SELECT c.category, COUNT(*) FROM live_canonical_map m INNER JOIN channels c ON c.id = m.channel_id WHERE m.is_primary = 1 $disabledFilter GROUP BY c.category"
                } else {
                    "SELECT c.category, COUNT(*) FROM channels c WHERE $liveFilterWhere $disabledFilter GROUP BY c.category"
                }
                val byCategory = db.rawQuery(catSql, null).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            add((cursor.getString(0) ?: "") to cursor.getInt(1))
                        }
                    }.sortedByDescending { it.second }
                }

                val phase1Ms = System.currentTimeMillis() - startedMs
                if (staleStatsCache == null && uniqueLiveCount > 0) {
                    staleStatsCache = CatalogStatsCache(
                        channelCount = uniqueLiveCount,
                        liveStreamCount = maxOf(uniqueLiveCount, playlistTotalSum),
                        movieCount = 0,
                        seriesCount = 0,
                        totalStreamCount = maxOf(uniqueLiveCount, playlistTotalSum),
                        countryCount = byCountry.size,
                        byCountry = byCountry,
                        byLanguage = byLang,
                        byCategory = byCategory,
                    )
                    lastKnownChannelCount = uniqueLiveCount
                }
                Log.i(
                    "CasaDB",
                    "Catalog stats phase 1 in ${phase1Ms}ms (liveChannels=$uniqueLiveCount, countries=${byCountry.size}, vodCanonReady=$vodCanonReady, vodGlobalIndexesReady=$vodGlobalIndexesReady)",
                )

                // Phase 2: movies, series, and live streams without full 19M-row live scan
                var movies = 0
                var series = 0

                // Source A (<50ms): vod_canonical_catalog (even while incremental)
                runCatching {
                    db.rawQuery("SELECT content_type, COUNT(*) FROM vod_canonical_catalog GROUP BY content_type", null).use { c ->
                        while (c.moveToNext()) {
                            val ct = c.getString(0).orEmpty().trim().lowercase(Locale.ROOT)
                            val cnt = c.getInt(1)
                            when (ct) {
                                "movie" -> movies += cnt
                                "series" -> series += cnt
                            }
                        }
                    }
                }

                // Source B (<5ms fallback): persisted VOD category / country sums
                if (movies == 0) {
                    movies = maxOf(
                        loadVodMetaPairs("vod_cats_movie").sumOf { it.second },
                        loadVodMetaPairs("vod_countries_movie").sumOf { it.second },
                    )
                }
                if (series == 0) {
                    series = maxOf(
                        loadVodMetaPairs("vod_cats_series").sumOf { it.second },
                        loadVodMetaPairs("vod_countries_series").sumOf { it.second },
                    )
                }

                // Source C: targeted indexed counts for movie/series only if global VOD indexes are ready
                if (movies == 0 && series == 0 && vodGlobalIndexesReady) {
                    runCatching {
                        db.rawQuery("SELECT COUNT(*) FROM channels WHERE content_type = 'movie'", null).use {
                            if (it.moveToFirst()) movies = it.getInt(0)
                        }
                        db.rawQuery("SELECT COUNT(*) FROM channels WHERE content_type = 'series'", null).use {
                            if (it.moveToFirst()) series = it.getInt(0)
                        }
                    }
                }

                val rawLiveMap = if (useCanon) {
                    runCatching {
                        db.rawQuery("SELECT COUNT(*) FROM live_canonical_map", null).use {
                            if (it.moveToFirst()) it.getInt(0) else 0
                        }
                    }.getOrDefault(0)
                } else {
                    0
                }
                val liveStreams = maxOf(
                    uniqueLiveCount,
                    rawLiveMap,
                    (playlistTotalSum - movies - series).coerceAtLeast(0),
                )
                val totalStreams = maxOf(liveStreams + movies + series, playlistTotalSum, uniqueLiveCount)

                val candidate = CatalogStatsCache(
                    channelCount = uniqueLiveCount,
                    liveStreamCount = maxOf(liveStreams, uniqueLiveCount),
                    movieCount = movies,
                    seriesCount = series,
                    totalStreamCount = totalStreams,
                    countryCount = byCountry.size,
                    byCountry = byCountry,
                    byLanguage = byLang,
                    byCategory = byCategory,
                )
                freshStats = candidate
                if (statsGeneration.get() == genBefore || attempt == 1) {
                    lastKnownChannelCount = uniqueLiveCount
                    if (statsGeneration.get() == genBefore) {
                        statsCache = candidate
                    }
                    staleStatsCache = candidate
                    lastStatsRefreshCompletedAtMs = System.currentTimeMillis()
                    if (totalStreams > 0 || uniqueLiveCount > 0) {
                        savePersistedCatalogStats(candidate)
                    }
                    val elapsedMs = System.currentTimeMillis() - startedMs
                    Log.i(
                        "CasaDB",
                        "Catalog stats refreshed in ${elapsedMs}ms (phase1=${phase1Ms}ms, liveChannels=$uniqueLiveCount, liveStreams=${candidate.liveStreamCount}, movies=$movies, series=$series, countries=${byCountry.size})",
                    )
                    break
                }
            }
            freshStats!!
        }
    }

    private fun loadPersistedCatalogStats(): CatalogStatsCache? = runCatching {
        val raw = readableDatabase.rawQuery(
            "SELECT val FROM search_meta WHERE key = ?",
            arrayOf("catalog_stats_v2"),
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: return null
        val root = JSONObject(raw)
        val count = root.optInt("channelCount", 0)
        if (count <= 0) return null
        fun readPairs(arrName: String): List<Pair<String, Int>> {
            val arr = root.optJSONArray(arrName) ?: return emptyList()
            return buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONArray(i) ?: continue
                    add(item.optString(0, "") to item.optInt(1, 0))
                }
            }
        }
        val byCountry = readPairs("byCountry")
        val byLanguage = readPairs("byLanguage")
        val byCategory = readPairs("byCategory")
        CatalogStatsCache(
            channelCount = count,
            liveStreamCount = root.optInt("liveStreamCount", count),
            movieCount = root.optInt("movieCount", 0),
            seriesCount = root.optInt("seriesCount", 0),
            totalStreamCount = root.optInt("totalStreamCount", count),
            countryCount = byCountry.size,
            byCountry = byCountry,
            byLanguage = byLanguage,
            byCategory = byCategory,
        )
    }.getOrNull()

    private fun savePersistedCatalogStats(stats: CatalogStatsCache) {
        runCatching {
            fun encodePairs(pairs: List<Pair<String, Int>>): JSONArray = JSONArray().apply {
                for ((k, v) in pairs) {
                    put(JSONArray().apply {
                        put(k)
                        put(v)
                    })
                }
            }
            val payload = JSONObject().apply {
                put("channelCount", stats.channelCount)
                put("liveStreamCount", stats.liveStreamCount)
                put("movieCount", stats.movieCount)
                put("seriesCount", stats.seriesCount)
                put("totalStreamCount", stats.totalStreamCount)
                put("byCountry", encodePairs(stats.byCountry))
                put("byLanguage", encodePairs(stats.byLanguage))
                put("byCategory", encodePairs(stats.byCategory))
            }.toString()
            synchronized(writeLock) {
                val db = writableDatabase
                createSearchIndexTables(db)
                db.execSQL(
                    "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('catalog_stats_v2', ?)",
                    arrayOf(payload),
                )
            }
        }.onFailure {
            Log.w("CasaDB", "savePersistedCatalogStats failed: ${it.message}")
        }
    }

    fun catalogStatsSummary(): CatalogStatsSummary {
        val s = computeCatalogStats()
        return CatalogStatsSummary(
            liveChannels = s.channelCount,
            liveStreams = s.liveStreamCount,
            movies = s.movieCount,
            series = s.seriesCount,
            totalItems = s.totalStreamCount,
            countries = s.countryCount,
            byCountry = s.byCountry,
            byLanguage = s.byLanguage,
            byCategory = s.byCategory,
        )
    }

    /** Non-blocking summary for /healthz, /api/config, and /api/system probes during large DB transactions. */
    fun fastCatalogStatsSummary(): CatalogStatsSummary {
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            runCatching { return book.fastCatalogStatsSummary() }
        }
        val s = statsCache
            ?: staleStatsCache?.also { triggerBackgroundStatsRefresh() }
            ?: loadPersistedCatalogStats()?.also { persisted ->
                staleStatsCache = persisted
                lastKnownChannelCount = persisted.channelCount
                triggerBackgroundStatsRefresh()
            }
        if (s != null) {
            return CatalogStatsSummary(
                liveChannels = s.channelCount,
                liveStreams = s.liveStreamCount,
                movies = s.movieCount,
                series = s.seriesCount,
                totalItems = s.totalStreamCount,
                countries = s.countryCount,
                byCountry = s.byCountry,
                byLanguage = s.byLanguage,
                byCategory = s.byCategory,
            )
        }
        triggerBackgroundStatsRefresh()
        val quickLive = if (liveCanonReady) {
            runCatching {
                readableDatabase.rawQuery("SELECT COUNT(*) FROM live_canonical_map WHERE is_primary = 1", null).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }
            }.getOrDefault(0)
        } else {
            0
        }
        val playlistSum = runCatching {
            readableDatabase.rawQuery("SELECT COALESCE(SUM(channel_count), 0) FROM playlists WHERE enabled = 1", null).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
        }.getOrDefault(0)
        val liveFallback = quickLive.takeIf { it > 0 } ?: lastKnownChannelCount
        val totalFallback = maxOf(liveFallback, playlistSum)
        return CatalogStatsSummary(
            liveChannels = liveFallback,
            liveStreams = maxOf(liveFallback, playlistSum),
            movies = 0,
            series = 0,
            totalItems = totalFallback,
            countries = 0,
            byCountry = emptyList(),
            byLanguage = emptyList(),
            byCategory = emptyList(),
        )
    }

    fun listChannels(): List<IptvChannel> {
        val enabledWhere = enabledChannelWhere()
        return readableDatabase.rawQuery(
            "SELECT c.* FROM channels c WHERE $enabledWhere ORDER BY c.number ASC",
            null,
        ).use { cursor -> cursor.mapAll(::readChannel) }
    }

    fun getChannelsByIds(ids: Collection<String>): Map<String, IptvChannel> {
        val unique = ids.asSequence().filter { it.isNotBlank() }.distinct().toList()
        if (unique.isEmpty()) return emptyMap()
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            runCatching { return book.getChannelsByIds(unique) }
        }
        val out = LinkedHashMap<String, IptvChannel>(unique.size)
        val db = readableDatabase
        for (chunk in unique.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT c.* FROM channels c WHERE c.id IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    out[ch.id] = ch
                }
            }
        }
        return out
    }

    fun exportChannelsToFile(dest: java.io.File) {
        val enabledWhere = enabledChannelWhere()
        val db = readableDatabase
        dest.bufferedWriter(Charsets.UTF_8, 65_536).use { out ->
            out.write("#EXTM3U\n")
            var lastRowId = 0L
            while (true) {
                var batchMaxRowId = lastRowId
                val batch = db.rawQuery(
                    "SELECT c.rowid AS _rid, c.* FROM channels c WHERE c.rowid > ? AND $enabledWhere ORDER BY c.rowid ASC LIMIT 5000",
                    arrayOf(lastRowId.toString()),
                ).use { cursor ->
                    val ridIdx = cursor.getColumnIndex("_rid")
                    buildList {
                        while (cursor.moveToNext()) {
                            if (ridIdx >= 0) batchMaxRowId = maxOf(batchMaxRowId, cursor.getLong(ridIdx))
                            add(readChannel(cursor))
                        }
                    }
                }
                if (batch.isEmpty()) break
                lastRowId = batchMaxRowId
                for (ch in batch) {
                    out.write("#EXTINF:-1")
                    out.write(""" tvg-name="${ch.name.replace("\"", "'")}"""")
                    if (!ch.logo.isNullOrBlank()) out.write(""" tvg-logo="${ch.logo}"""")
                    if (ch.country.isNotBlank()) out.write(""" tvg-country="${ch.country}"""")
                    if (ch.language.isNotBlank()) out.write(""" tvg-language="${ch.language}"""")
                    if (ch.number > 0) out.write(""" tvg-chno="${ch.number}"""")
                    if (ch.category.isNotBlank()) out.write(""" group-title="${ch.category.replace("\"", "'")}"""")
                    out.write(",${ch.name}\n")
                    out.write("${ch.url}\n")
                }
            }
        }
    }

    private fun contentTypeClause(contentType: String?): String? {
        return when (contentType?.trim()?.lowercase(java.util.Locale.ROOT)) {
            null, "", "all" -> null
            "live" -> if (vodClassifyReady) {
                "c.content_type = 'live'"
            } else {
                "(c.content_type NOT IN ('movie', 'series') AND c.url NOT LIKE '%/movie/%' AND c.url NOT LIKE '%/series/%')"
            }
            "vod" -> if (vodClassifyReady) {
                "c.content_type IN ('movie', 'series')"
            } else {
                "(c.content_type IN ('movie', 'series') OR c.url LIKE '%/movie/%' OR c.url LIKE '%/series/%')"
            }
            "movie" -> if (vodClassifyReady) {
                "c.content_type = 'movie'"
            } else {
                "(c.content_type = 'movie' OR c.url LIKE '%/movie/%')"
            }
            "series" -> if (vodClassifyReady) {
                "c.content_type = 'series'"
            } else {
                "(c.content_type = 'series' OR c.url LIKE '%/series/%')"
            }
            else -> null
        }
    }

    fun queryChannels(
        country: String? = null,
        category: String? = null,
        categories: Collection<String> = emptyList(),
        languageCodes: Set<String> = emptySet(),
        vodLangCountries: Collection<String> = emptyList(),
        vodLangCategories: Collection<String> = emptyList(),
        query: String? = null,
        favoriteOnlyProfileId: String? = null,
        contentType: String? = null,
        sortByName: Boolean = false,
        sortByPopularity: Boolean = false,
        dedupVod: Boolean = false,
        dedupLive: Boolean = false,
        limit: Int = 100,
        offset: Int = 0,
    ): Pair<List<IptvChannel>, Int> {
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            runCatching {
                return book.queryChannels(
                    country = country,
                    category = category,
                    categories = categories,
                    languageCodes = languageCodes,
                    vodLangCountries = vodLangCountries,
                    vodLangCategories = vodLangCategories,
                    query = query,
                    favoriteOnlyProfileId = favoriteOnlyProfileId,
                    contentType = contentType,
                    sortByName = sortByName,
                    sortByPopularity = sortByPopularity,
                    dedupVod = dedupVod,
                    limit = limit,
                    offset = offset,
                )
            }
        }
        if (!query.isNullOrBlank()) {
            return searchChannelsFast(
                country = country,
                category = category,
                languageCodes = languageCodes,
                vodLangCountries = vodLangCountries,
                vodLangCategories = vodLangCategories,
                query = query.trim(),
                favoriteOnlyProfileId = favoriteOnlyProfileId,
                contentType = contentType,
                sortByName = sortByName,
                dedupLive = dedupLive,
                limit = limit,
                offset = offset,
            )
        }
        val joinArgs = ArrayList<String>(2)
        val useLiveCanonJoin = dedupLive &&
            liveCanonReady &&
            favoriteOnlyProfileId.isNullOrBlank() &&
            (contentType.equals("live", ignoreCase = true) || contentType.isNullOrBlank() || contentType.equals("all", ignoreCase = true))
        val joinSql = buildString {
            if (!favoriteOnlyProfileId.isNullOrBlank()) {
                joinArgs += favoriteOnlyProfileId
                append("INNER JOIN profile_library pl ON pl.item_id = c.id AND pl.profile_id = ? AND pl.favorite = 1 ")
            }
            if (useLiveCanonJoin) {
                append("INNER JOIN live_canonical_map lcm ON lcm.channel_id = c.id AND lcm.is_primary = 1 ")
            }
        }.trim()
        val selectCols = if (useLiveCanonJoin) "c.*, lcm.source_count AS source_count" else "c.*"
        val clauses = ArrayList<String>(8)
        val args = ArrayList<String>(32)
        clauses += enabledChannelWhere()
        contentTypeClause(contentType)?.let { clauses += it }
        if (!category.isNullOrBlank()) {
            clauses += "c.category = ?"
            args += category
        } else if (categories.isNotEmpty()) {
            val cleanCats = categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(60)
            if (cleanCats.isNotEmpty()) {
                val ph = cleanCats.joinToString(",") { "?" }
                clauses += "c.category IN ($ph)"
                args.addAll(cleanCats)
            }
        }
        if (!country.isNullOrBlank()) {
            clauses += "c.country = ?"
            args += country.trim().uppercase(java.util.Locale.ROOT)
        }
        val cleanLangCountries = vodLangCountries.map { it.trim().uppercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().take(40)
        val cleanLangCats = vodLangCategories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(80)
        if (cleanLangCountries.isNotEmpty() || cleanLangCats.isNotEmpty()) {
            val parts = ArrayList<String>(2)
            if (cleanLangCountries.isNotEmpty()) {
                val ph = cleanLangCountries.joinToString(",") { "?" }
                parts += "c.country IN ($ph)"
                args.addAll(cleanLangCountries)
            }
            if (cleanLangCats.isNotEmpty()) {
                val ph = cleanLangCats.joinToString(",") { "?" }
                parts += "c.category IN ($ph)"
                args.addAll(cleanLangCats)
            }
            clauses += "(${parts.joinToString(" OR ")})"
        }
        val whereSql = clauses.joinToString(" AND ")
        val isVodType = contentType.equals("vod", ignoreCase = true) ||
            contentType.equals("movie", ignoreCase = true) ||
            contentType.equals("series", ignoreCase = true)
        val hasMultiBranchFilter = cleanLangCountries.isNotEmpty() || cleanLangCats.isNotEmpty() || categories.size > 1
        val canStreamOrderFromIndex = !isVodType || (
            !hasMultiBranchFilter && (
                !country.isNullOrBlank() ||
                    !category.isNullOrBlank() ||
                    vodGlobalIndexesReady
                )
            )
        val orderSql = when {
            !canStreamOrderFromIndex -> ""
            sortByName -> "ORDER BY c.name COLLATE NOCASE ASC, c.number ASC"
            sortByPopularity && useLiveCanonJoin -> "ORDER BY lcm.source_count DESC, c.number ASC"
            else -> "ORDER BY c.number ASC"
        }
        val allArgs = joinArgs + args
        val db = readableDatabase

        if (languageCodes.isNotEmpty()) {
            val matched = ArrayList<IptvChannel>(minOf(offset + limit + 1, 256))
            var hasMoreLang = false
            val scanSql = "SELECT $selectCols FROM channels c $joinSql WHERE $whereSql ${if (orderSql.isNotEmpty()) orderSql else "ORDER BY c.number ASC"}"
            db.rawQuery(scanSql, allArgs.toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    if (M3uParser.normalizeLanguage(ch.language) in languageCodes) {
                        if (matched.size < offset + limit) {
                            matched.add(ch)
                        } else {
                            hasMoreLang = true
                            break
                        }
                    }
                }
            }
            val items = matched.drop(offset).take(limit)
            val totalHint = if (hasMoreLang) offset + items.size + 1 else matched.size
            return items to totalHint
        }

        val skipFullCount = (
            !vodClassifyReady ||
                (isVodType && favoriteOnlyProfileId.isNullOrBlank() && (country.isNullOrBlank() || hasMultiBranchFilter))
            ) &&
            !contentType.isNullOrBlank() &&
            !contentType.equals("all", ignoreCase = true)

        if (dedupVod) {
            // Single-type queries ("movie" / "series") hit idx_channels_type_name_number directly in <400ms.
            // Combined "vod" requests (IN ('movie','series')) force SQLite into slow scans when sorting by name,
            // so merge two indexed single-type cursors on demand when global VOD filters aren't bypassed.
            if (contentType.equals("vod", ignoreCase = true) && favoriteOnlyProfileId.isNullOrBlank()) {
                return queryVodMergedTwoCursors(
                    country = country,
                    category = category,
                    categories = categories,
                    vodLangCountries = vodLangCountries,
                    vodLangCategories = vodLangCategories,
                    sortByName = sortByName,
                    canStreamOrderFromIndex = canStreamOrderFromIndex,
                    orderSql = orderSql,
                    limit = limit,
                    offset = offset,
                )
            }
            if (favoriteOnlyProfileId.isNullOrBlank()) {
                val singleCategoryList = when {
                    !category.isNullOrBlank() -> listOf(category)
                    else -> categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().take(60)
                }
                val useSingleNameOrder = sortByName && canStreamOrderFromIndex && singleCategoryList.isEmpty()
                val singleWhereSql: String
                val singleBaseArgs: List<String>
                if (singleCategoryList.isNotEmpty()) {
                    val sClauses = ArrayList<String>(6)
                    val sArgs = ArrayList<String>(24)
                    sClauses += enabledChannelWhere()
                    contentTypeClause(contentType)?.let { sClauses += it }
                    if (!country.isNullOrBlank()) {
                        sClauses += "c.country = ?"
                        sArgs += country.trim().uppercase(java.util.Locale.ROOT)
                    }
                    if (cleanLangCountries.isNotEmpty() || cleanLangCats.isNotEmpty()) {
                        val parts = ArrayList<String>(2)
                        if (cleanLangCountries.isNotEmpty()) {
                            val ph = cleanLangCountries.joinToString(",") { "?" }
                            parts += "c.country IN ($ph)"
                            sArgs.addAll(cleanLangCountries)
                        }
                        if (cleanLangCats.isNotEmpty()) {
                            val ph = cleanLangCats.joinToString(",") { "?" }
                            parts += "c.category IN ($ph)"
                            sArgs.addAll(cleanLangCats)
                        }
                        sClauses += "(${parts.joinToString(" OR ")})"
                    }
                    singleWhereSql = sClauses.joinToString(" AND ")
                    singleBaseArgs = joinArgs + sArgs
                } else {
                    singleWhereSql = whereSql
                    singleBaseArgs = allArgs
                }
                val sessionKey = buildString {
                    append("single|ct=").append(contentType.orEmpty())
                    append("|c=").append(country.orEmpty())
                    append("|cat=").append(category.orEmpty())
                    append("|cats=").append(categories.sorted().joinToString(","))
                    append("|lc=").append(cleanLangCountries.joinToString(","))
                    append("|lg=").append(cleanLangCats.joinToString(","))
                    append("|s=").append(if (useSingleNameOrder) "name" else if (singleCategoryList.isNotEmpty()) "cat" else "num")
                }
                val session = getOrCreateVodPageSession(sessionKey) {
                    VodPageSession(
                        generation = statsGeneration.get(),
                        sortByName = useSingleNameOrder,
                        canStreamOrderFromIndex = useSingleNameOrder,
                        singleCur = VodKeysetCursor(
                            db = db,
                            selectPrefix = "SELECT $selectCols FROM channels c $joinSql",
                            whereSql = singleWhereSql,
                            baseArgs = singleBaseArgs,
                            sortByName = useSingleNameOrder,
                            categoryList = singleCategoryList,
                        ),
                    )
                }
                return session.fetchPage(offset = offset, limit = limit)
            }
            val rawTotal = if (skipFullCount) {
                0
            } else {
                db.rawQuery("SELECT COUNT(*) FROM channels c $joinSql WHERE $whereSql", allArgs.toTypedArray()).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }
            }
            val neededUnique = offset + limit + 1
            val scanCap = maxOf((offset + limit) * 14, 4800).coerceAtMost(14_000)
            val batchSize = 600
            val uniqueMap = LinkedHashMap<String, IptvChannel>(neededUnique.coerceAtMost(2000))
            val langsByKey = HashMap<String, LinkedHashSet<String>>(neededUnique.coerceAtMost(2000))
            var rawOffset = 0
            var rawExhausted = false
            while (uniqueMap.size < neededUnique && rawOffset < scanCap) {
                val pagedArgs = (allArgs + batchSize.toString() + rawOffset.toString()).toTypedArray()
                val batch = db.rawQuery(
                    "SELECT $selectCols FROM channels c $joinSql WHERE $whereSql $orderSql LIMIT ? OFFSET ?",
                    pagedArgs,
                ).use { cursor -> cursor.mapAll(::readChannel) }
                rawOffset += batch.size
                for (ch in batch) {
                    val key = VodTaxonomy.normalizeVodDedupKey(ch)
                    val flagSet = langsByKey.getOrPut(key) { LinkedHashSet(3) }
                    if (flagSet.size < 5) {
                        flagSet.addAll(VodTaxonomy.detectVodFlagCodes(ch))
                    }
                    val prev = uniqueMap[key]
                    if (prev == null || VodTaxonomy.vodCandidateScore(ch) > VodTaxonomy.vodCandidateScore(prev)) {
                        uniqueMap[key] = ch
                    }
                }
                if (batch.size < batchSize) {
                    rawExhausted = true
                    break
                }
            }
            val allUnique = uniqueMap.entries.map { (key, ch) ->
                val flags = langsByKey[key]?.take(5).orEmpty()
                if (flags.isNotEmpty()) ch.copy(availableLanguageFlags = flags) else ch
            }
            val items = allUnique.drop(offset).take(limit)
            val hasMore = allUnique.size > offset + items.size || !rawExhausted
            val estimatedTotal = if (rawExhausted) {
                allUnique.size
            } else if (rawTotal > 0 && rawOffset > 0) {
                val ratio = allUnique.size.toDouble() / rawOffset.toDouble()
                (rawTotal.toDouble() * ratio).toInt().coerceAtLeast(offset + items.size + if (hasMore) 1 else 0)
            } else {
                offset + items.size + if (hasMore) 1 else 0
            }
            return items to estimatedTotal
        }

        if (skipFullCount) {
            val pagedArgs = (allArgs + (limit + 1).toString() + offset.toString()).toTypedArray()
            val items = db.rawQuery(
                "SELECT $selectCols FROM channels c $joinSql WHERE $whereSql $orderSql LIMIT ? OFFSET ?",
                pagedArgs,
            ).use { cursor -> cursor.mapAll(::readChannel) }
            val totalHint = if (items.size > limit) offset + limit + 1 else offset + items.size
            return items.take(limit) to totalHint
        }

        val cachedCountryCount = if (
            useLiveCanonJoin &&
            !country.isNullOrBlank() &&
            category.isNullOrBlank() &&
            categories.isEmpty() &&
            languageCodes.isEmpty() &&
            vodLangCountries.isEmpty() &&
            vodLangCategories.isEmpty() &&
            favoriteOnlyProfileId.isNullOrBlank()
        ) {
            val cc = country.trim().uppercase(Locale.ROOT)
            (statsCache ?: staleStatsCache)?.byCountry?.firstOrNull { it.first.equals(cc, ignoreCase = true) }?.second
        } else {
            null
        }
        val total = if (cachedCountryCount != null && cachedCountryCount > 0) {
            cachedCountryCount
        } else {
            db.rawQuery("SELECT COUNT(*) FROM channels c $joinSql WHERE $whereSql", allArgs.toTypedArray()).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
        }
        val pagedArgs = (allArgs + limit.toString() + offset.toString()).toTypedArray()
        val items = db.rawQuery(
            "SELECT $selectCols FROM channels c $joinSql WHERE $whereSql $orderSql LIMIT ? OFFSET ?",
            pagedArgs,
        ).use { cursor -> cursor.mapAll(::readChannel) }
        return items to total
    }

    private fun searchChannelsFast(
        country: String? = null,
        category: String? = null,
        languageCodes: Set<String> = emptySet(),
        vodLangCountries: Collection<String> = emptyList(),
        vodLangCategories: Collection<String> = emptyList(),
        query: String,
        favoriteOnlyProfileId: String? = null,
        contentType: String? = null,
        sortByName: Boolean = false,
        dedupLive: Boolean = false,
        limit: Int = 100,
        offset: Int = 0,
    ): Pair<List<IptvChannel>, Int> {
        val db = readableDatabase
        val lowerQuery = query.lowercase(java.util.Locale.ROOT)
        val joinArgs = ArrayList<String>(2)
        val joinSql = if (!favoriteOnlyProfileId.isNullOrBlank()) {
            joinArgs += favoriteOnlyProfileId
            "INNER JOIN profile_library pl ON pl.item_id = c.id AND pl.profile_id = ? AND pl.favorite = 1"
        } else {
            ""
        }
        val extraClauses = ArrayList<String>(6)
        val extraArgs = ArrayList<String>(24)
        extraClauses += enabledChannelWhere()
        contentTypeClause(contentType)?.let { extraClauses += it }
        if (!category.isNullOrBlank()) {
            extraClauses += "c.category = ?"
            extraArgs += category
        }
        if (!country.isNullOrBlank()) {
            extraClauses += "c.country = ?"
            extraArgs += country.trim().uppercase(java.util.Locale.ROOT)
        }
        val cleanLangCountries = vodLangCountries.map { it.trim().uppercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().take(40)
        val cleanLangCats = vodLangCategories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(80)
        if (cleanLangCountries.isNotEmpty() || cleanLangCats.isNotEmpty()) {
            val parts = ArrayList<String>(2)
            if (cleanLangCountries.isNotEmpty()) {
                val ph = cleanLangCountries.joinToString(",") { "?" }
                parts += "c.country IN ($ph)"
                extraArgs.addAll(cleanLangCountries)
            }
            if (cleanLangCats.isNotEmpty()) {
                val ph = cleanLangCats.joinToString(",") { "?" }
                parts += "c.category IN ($ph)"
                extraArgs.addAll(cleanLangCats)
            }
            extraClauses += "(${parts.joinToString(" OR ")})"
        }
        val extraWhereSql = extraClauses.joinToString(" AND ")

        val dedupVodSearch = contentType.equals("vod", ignoreCase = true) ||
            contentType.equals("movie", ignoreCase = true) ||
            contentType.equals("series", ignoreCase = true)

        fun dedupSearchList(items: List<IptvChannel>): List<IptvChannel> {
            if (items.size <= 1) return items
            if (dedupVodSearch) {
                val map = LinkedHashMap<String, IptvChannel>(items.size)
                for (ch in items) {
                    val key = VodTaxonomy.normalizeVodDedupKey(ch)
                    val prev = map[key]
                    if (prev == null || VodTaxonomy.vodCandidateScore(ch) > VodTaxonomy.vodCandidateScore(prev)) {
                        map[key] = ch
                    }
                }
                return map.values.toList()
            }
            val orderSlots = LinkedHashMap<String, IptvChannel>(items.size)
            val liveGroups = LinkedHashMap<String, MutableList<IptvChannel>>(items.size)
            for (ch in items) {
                if (ch.isVod) {
                    val vKey = "vod:" + VodTaxonomy.normalizeVodDedupKey(ch)
                    val prev = orderSlots[vKey]
                    if (prev == null || VodTaxonomy.vodCandidateScore(ch) > VodTaxonomy.vodCandidateScore(prev)) {
                        orderSlots[vKey] = ch
                    }
                } else if (dedupLive) {
                    val (gKey, _) = canonicalLiveGroupKeyAndCountry(ch.name, ch.country, ch.tvgId)
                    val slotKey = "live:$gKey"
                    if (!orderSlots.containsKey(slotKey)) {
                        orderSlots[slotKey] = ch
                    }
                    liveGroups.getOrPut(slotKey) { ArrayList(2) }.add(ch)
                } else {
                    orderSlots["raw:${ch.id}"] = ch
                }
            }
            return orderSlots.entries.map { (slotKey, ch) ->
                if (!dedupLive || ch.isVod) {
                    ch
                } else {
                    val group = liveGroups[slotKey] ?: listOf(ch)
                    val best = group.minWith(
                        compareBy<IptvChannel>(
                            { livePrimaryScore(it.name, it.url, it.logo, it.quality, it.number) },
                            { it.number },
                        ),
                    )
                    if (group.size > best.sourceCount) best.copy(sourceCount = group.size) else best
                }
            }
        }

        val unscopedSearch = country.isNullOrBlank() &&
            category.isNullOrBlank() &&
            cleanLangCountries.isEmpty() &&
            cleanLangCats.isEmpty() &&
            favoriteOnlyProfileId.isNullOrBlank() &&
            languageCodes.isEmpty()

        val tokens = SEARCH_TOKEN_REGEX.findAll(lowerQuery).map { it.value }.toList()
        if (ftsSearchReady && unscopedSearch && tokens.isNotEmpty() && tokens.any { it.length >= 2 }) {
            val ftsMatch = tokens.joinToString(" ") { "$it*" }
            val fetchCap = if (offset == 0) maxOf(limit * 6, 500).coerceAtMost(1000) else offset + limit * 4 + 1
            val ftsArgs = (joinArgs + ftsMatch + extraArgs + fetchCap.toString()).toTypedArray()
            val ftsAttempt = runCatching {
                val rawRows = db.rawQuery(
                    """
                    SELECT c.* FROM channels_fts f
                    CROSS JOIN channels c ON c.rowid = f.docid
                    WHERE channels_fts MATCH ? AND $extraWhereSql
                    LIMIT ?
                    """.trimIndent(),
                    ftsArgs,
                ).use { cursor -> cursor.mapAll(::readChannel) }

                val dedup = LinkedHashMap<String, IptvChannel>(rawRows.size)
                for (ch in rawRows) {
                    val lname = ch.name.lowercase(java.util.Locale.ROOT)
                    if (tokens.all { tok -> tok in lname }) {
                        dedup.putIfAbsent(ch.id, ch)
                    }
                }
                val rankedRaw = dedup.values.sortedWith { a, b ->
                    val la = a.name.lowercase(java.util.Locale.ROOT)
                    val lb = b.name.lowercase(java.util.Locale.ROOT)
                    val pA = la.startsWith(lowerQuery)
                    val pB = lb.startsWith(lowerQuery)
                    if (pA != pB) return@sortedWith if (pA) -1 else 1
                    val eA = lowerQuery in la
                    val eB = lowerQuery in lb
                    if (eA != eB) return@sortedWith if (eA) -1 else 1
                    if (sortByName) {
                        la.compareTo(lb).let { if (it != 0) it else a.number.compareTo(b.number) }
                    } else {
                        a.number.compareTo(b.number)
                    }
                }
                val ranked = dedupSearchList(rankedRaw)
                val slice = ranked.drop(offset).take(limit)
                val hasMore = rawRows.size >= fetchCap || ranked.size > offset + slice.size
                rawRows.size to (slice to (if (hasMore) offset + slice.size + 1 else offset + slice.size))
            }.getOrNull()

            if (ftsAttempt != null) {
                val (_, pair) = ftsAttempt
                if (pair.first.isNotEmpty() || offset > 0 || tokens.size > 1 || lowerQuery.length < 3) {
                    return pair
                }
            }
        }

        // B-tree prefix fast path for single-word prefix searches when FTS is warming up or single-token fallback needed.
        if (offset == 0 && unscopedSearch && lowerQuery.length >= 2) {
            val upper = nocasePrefixUpperBound(lowerQuery)
            val prefixCap = maxOf(limit * 6, 160).coerceAtMost(600)
            val prefixArgs = (joinArgs + extraArgs + lowerQuery + upper + prefixCap.toString()).toTypedArray()
            val rawPrefix = db.rawQuery(
                """
                SELECT c.* FROM channels c $joinSql
                WHERE $extraWhereSql AND c.name >= ? COLLATE NOCASE AND c.name < ? COLLATE NOCASE
                LIMIT ?
                """.trimIndent(),
                prefixArgs,
            ).use { cursor -> cursor.mapAll(::readChannel) }
            val filtered = dedupSearchList(rawPrefix.filter { it.name.lowercase(java.util.Locale.ROOT).startsWith(lowerQuery) })
            if (filtered.size >= limit) {
                val sorted = if (sortByName) {
                    filtered.sortedWith(compareBy<IptvChannel>({ it.name.lowercase(java.util.Locale.ROOT) }, { it.number }))
                } else {
                    filtered.sortedBy { it.number }
                }
                val items = sorted.take(limit)
                val totalHint = if (rawPrefix.size >= prefixCap || filtered.size > limit) limit + 1 else items.size
                return items to totalHint
            }
        }

        // Bounded LIKE fallback without SELECT COUNT(*) or full-table ORDER BY.
        val escaped = escapeSqlLikeLiteral(query)
        val likeArgs = joinArgs + extraArgs + "%$escaped%"
        val likeWhere = "$extraWhereSql AND c.name LIKE ? ESCAPE '\\' COLLATE NOCASE"
        val fetchLimit = when {
            languageCodes.isNotEmpty() -> (limit * 4).coerceAtMost(2000)
            else -> (limit * 6).coerceAtMost(800)
        }
        val queryArgs = (likeArgs + fetchLimit.toString() + offset.toString()).toTypedArray()
        val raw = db.rawQuery(
            "SELECT c.* FROM channels c $joinSql WHERE $likeWhere LIMIT ? OFFSET ?",
            queryArgs,
        ).use { cursor -> cursor.mapAll(::readChannel) }
        val filtered = dedupSearchList(
            if (languageCodes.isNotEmpty()) {
                raw.filter { M3uParser.normalizeLanguage(it.language) in languageCodes }
            } else {
                raw
            },
        )
        val sorted = if (sortByName) {
            filtered.sortedWith(compareBy<IptvChannel>({ it.name.lowercase(java.util.Locale.ROOT) }, { it.number }))
        } else {
            filtered.sortedBy { it.number }
        }
        val items = sorted.take(limit)
        val hasMore = when {
            languageCodes.isNotEmpty() || dedupLive || dedupVodSearch -> filtered.size > limit || raw.size >= fetchLimit
            else -> raw.size > limit
        }
        val totalHint = if (hasMore) offset + items.size + 1 else offset + items.size
        return items to totalHint
    }

    fun channelCount(): Int = computeCatalogStats().channelCount

    /** Non-blocking count for /healthz watchdog probes during large DB transactions. */
    fun fastChannelCount(): Int {
        statsCache?.let { return it.channelCount }
        staleStatsCache?.let {
            triggerBackgroundStatsRefresh()
            return it.channelCount
        }
        triggerBackgroundStatsRefresh()
        return lastKnownChannelCount
    }

    fun getChannel(id: String?): IptvChannel? {
        if (id.isNullOrBlank()) return null
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            runCatching { return book.getChannel(id) }
        }
        return readableDatabase.rawQuery(
            "SELECT c.* FROM channels c WHERE c.id = ? LIMIT 1",
            arrayOf(id),
        ).use { cursor -> if (cursor.moveToFirst()) readChannel(cursor) else null }
    }

    fun getChannelByNumber(number: Int): IptvChannel? {
        if (number <= 0) return null
        val enabledWhere = enabledChannelWhere()
        return readableDatabase.rawQuery(
            "SELECT c.* FROM channels c WHERE c.number = ? AND $enabledWhere LIMIT 1",
            arrayOf(number.toString()),
        ).use { cursor -> if (cursor.moveToFirst()) readChannel(cursor) else null }
    }

    private fun normalizeAlternativeName(name: String): String {
        return name.lowercase(java.util.Locale.ROOT)
            .replace(Regex("""\([^)]*\)|\[[^\]]*]"""), " ")
            .replace("Ⓖ", " ")
            .replace("Ⓥ", " ")
            .replace(Regex("""\b(?:uhd|fhd|hd|sd)\b"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun alternativeReliabilityScore(candidate: IptvChannel, targetKey: String): Int {
        val lowerName = candidate.name.lowercase(java.util.Locale.ROOT)
        val lowerUrl = candidate.url.trim().lowercase(java.util.Locale.ROOT)
        var score = 0
        if (lowerUrl.startsWith("https://")) score -= 20 else if (lowerUrl.startsWith("http://")) score += 20
        if (targetKey.isNotBlank() && normalizeAlternativeName(candidate.name) == targetKey) score -= 15
        if ("geo-blocked" in lowerName || "Ⓖ" in candidate.name) {
            score += 100
        }
        return score
    }

    private fun escapeSqlLikeLiteral(value: String): String =
        value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private fun nocasePrefixUpperBound(lowerPrefix: String): String =
        lowerPrefix.dropLast(1) + (lowerPrefix.last().code + 1).toChar()

    fun listAlternativeChannels(
        channel: IptvChannel,
        limit: Int = 12,
        sortSelfByScore: Boolean = true,
        dynamicScoreAdjustment: ((String) -> Int)? = null,
    ): List<IptvChannel> {
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            val bookList = runCatching { book.listAlternativeChannels(channel, (limit * 2).coerceAtLeast(limit)) }.getOrNull()
            if (!bookList.isNullOrEmpty()) {
                val groupKey = runCatching { canonicalLiveGroupKeyAndCountry(channel.name, channel.country, channel.tvgId).first }.getOrNull()
                return if (!sortSelfByScore && dynamicScoreAdjustment == null) {
                    bookList.take(limit)
                } else {
                    bookList.sortedBy { alt ->
                        val colorRank = healthColorRank(sourceHealthColor(alt.url)) * 10_000
                        val dbScore = persistentSourceScoreAdjustment(groupKey, alt.url, alt.playlistId)
                        val dynScore = dynamicScoreAdjustment?.invoke(alt.url) ?: 0
                        val httpsBonus = if (alt.url.startsWith("https://", ignoreCase = true)) -25 else 0
                        colorRank + dbScore + dynScore + httpsBonus
                    }.take(limit)
                }
            }
        }
        val targetKey = normalizeAlternativeName(channel.name)
        val (canonKey, _) = canonicalLiveGroupKeyAndCountry(channel.name, channel.country, channel.tvgId)
        val baseTvgId = channel.tvgId.substringBefore('@').trim()
        val db = readableDatabase
        val candidateMap = LinkedHashMap<String, IptvChannel>(48)
        candidateMap[channel.id] = channel

        if (liveCanonReady && !channel.isVod) {
            val dbGroupKey = runCatching {
                db.rawQuery(
                    "SELECT group_key FROM live_canonical_map WHERE channel_id = ? LIMIT 1",
                    arrayOf(channel.id),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: canonKey
            db.rawQuery(
                "SELECT c.* FROM live_canonical_map m INNER JOIN channels c ON c.id = m.channel_id WHERE m.group_key = ? LIMIT 40",
                arrayOf(dbGroupKey),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    candidateMap.putIfAbsent(ch.id, ch)
                }
            }
        }
        if (channel.tvgId.isNotBlank()) {
            db.rawQuery(
                "SELECT c.* FROM channels c WHERE c.tvg_id = ? LIMIT 25",
                arrayOf(channel.tvgId),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    candidateMap.putIfAbsent(ch.id, ch)
                }
            }
        }
        if (baseTvgId.isNotBlank() && !baseTvgId.equals(channel.tvgId, ignoreCase = false)) {
            db.rawQuery(
                "SELECT c.* FROM channels c WHERE c.tvg_id = ? LIMIT 25",
                arrayOf(baseTvgId),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    candidateMap.putIfAbsent(ch.id, ch)
                }
            }
        }
        if (candidateMap.size < limit && targetKey.length >= 3) {
            val lowerPrefix = targetKey.lowercase(java.util.Locale.ROOT)
            val upperBound = nocasePrefixUpperBound(lowerPrefix)
            db.rawQuery(
                "SELECT c.* FROM channels c WHERE c.name >= ? COLLATE NOCASE AND c.name < ? COLLATE NOCASE LIMIT 40",
                arrayOf(lowerPrefix, upperBound),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    candidateMap.putIfAbsent(ch.id, ch)
                }
            }
        }

        val checkEnabled = hasDisabledPlaylists()
        val effectiveGroupKey = if (!channel.isVod) {
            if (liveCanonReady) {
                runCatching {
                    db.rawQuery(
                        "SELECT group_key FROM live_canonical_map WHERE channel_id = ? LIMIT 1",
                        arrayOf(channel.id),
                    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull() ?: canonKey
            } else {
                canonKey
            }
        } else {
            "vod:${channel.id}"
        }
        val filtered = candidateMap.values
            .asSequence()
            .filter { cand ->
                if (cand.id == channel.id) return@filter true
                val (candCanon, _) = canonicalLiveGroupKeyAndCountry(cand.name, cand.country, cand.tvgId)
                val sameCanon = candCanon == canonKey
                if (!sameCanon && channel.country.isNotBlank() && cand.country.isNotBlank() &&
                    !cand.country.equals(channel.country, ignoreCase = true)
                ) {
                    return@filter false
                }
                val candTvgBase = cand.tvgId.substringBefore('@').trim()
                val sameBaseTvg = baseTvgId.isNotBlank() && candTvgBase.equals(baseTvgId, ignoreCase = true)
                val sameNormName = targetKey.isNotBlank() && normalizeAlternativeName(cand.name) == targetKey
                if (!sameCanon && !sameBaseTvg && !sameNormName) return@filter false
                if (!checkEnabled) return@filter true
                db.rawQuery(
                    """
                    SELECT 1 FROM playlist_channels pc
                    JOIN playlists p ON p.id = pc.playlist_id
                    WHERE pc.channel_id = ? AND p.enabled = 1
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(cand.id),
                ).use { it.moveToFirst() }
            }
            .sortedWith(
                compareBy<IptvChannel>(
                    { cand ->
                        if (!sortSelfByScore && cand.id == channel.id) Int.MIN_VALUE / 2
                        else alternativeReliabilityScore(cand, targetKey) +
                            persistentSourceScoreAdjustment(effectiveGroupKey, cand.url, cand.playlistId) +
                            (dynamicScoreAdjustment?.invoke(cand.url) ?: 0)
                    },
                    { it.number },
                ),
            )

        val seenUrls = LinkedHashSet<String>()
        val result = mutableListOf<IptvChannel>()
        for (alt in filtered) {
            if (result.size >= limit) break
            val u = alt.url.trim()
            if (u.isNotBlank() && seenUrls.add(u)) {
                result.add(alt)
            }
        }
        val expanded = expandXtreamCredentialAlts(result, limit)
        return expanded.ifEmpty { listOf(channel) }
    }

    fun channelCountryCount(): Int = computeCatalogStats().countryCount

    fun channelCountsByCountry(): List<Pair<String, Int>> = fastCatalogStatsSummary().byCountry

    fun channelCountsByLanguage(): List<Pair<String, Int>> = fastCatalogStatsSummary().byLanguage

    /** Replaces the whole playlist: channels removed upstream disappear here too. */
    fun replaceChannels(channels: List<IptvChannel>) {
        return ActivityLog.trace("Catalogo", "Sostituzione ${channels.size} canali") { replaceChannelsImpl(channels) }
    }

    private fun replaceChannelsImpl(channels: List<IptvChannel>) {
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("channels", null, null)
                resetSearchIndexLocked(db)
                channels.forEachIndexed { index, channel ->
                    val values = ContentValues().apply {
                        put("id", channel.id)
                        put("name", channel.name)
                        put("url", channel.url)
                        put("logo", channel.logo)
                        put("category", channel.category)
                        put("language", channel.language)
                        put("country", channel.country)
                        put("tvg_id", channel.tvgId)
                        put("quality", channel.quality)
                        put("number", index + 1)
                        put("added_at", channel.addedAt)
                    }
                    db.insertWithOnConflict("channels", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                invalidateCatalogCache()
            }
        }
    }

    fun clearChannels() {
        return ActivityLog.trace("Catalogo", "Svuotamento canali") { clearChannelsImpl() }
    }

    private fun clearChannelsImpl() {
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("channels", null, null)
                resetSearchIndexLocked(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                staleStatsCache = null
                invalidateCatalogCache()
            }
        }
    }

    fun clearChannelsAndPlaylists() {
        return ActivityLog.trace("Catalogo", "Svuotamento catalogo e playlist") { clearChannelsAndPlaylistsImpl() }
    }

    private fun clearChannelsAndPlaylistsImpl() {
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("playlist_channels", null, null)
                db.delete("playlists", null, null)
                db.delete("channels", null, null)
                resetSearchIndexLocked(db)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                staleStatsCache = null
                invalidateCatalogCache()
            }
        }
    }

    fun channelCountsByCategory(): List<Pair<String, Int>> = fastCatalogStatsSummary().byCategory

    /* ------------------------------------------------------------------ */
    /* Connected devices                                                   */
    /* ------------------------------------------------------------------ */

    fun touchClient(
        id: String,
        name: String,
        platform: String,
        appVersion: String,
        profileId: String,
        state: String,
        channel: String,
        ip: String,
    ) {
        val now = System.currentTimeMillis() / 1000
        val prevMem = memClients[id]
        val row = ClientRow(
            id = id,
            name = name,
            platform = platform,
            appVersion = appVersion,
            profileId = profileId,
            state = state,
            channel = channel,
            ip = ip,
            firstSeen = prevMem?.firstSeen ?: now,
            lastSeen = now,
        )
        memClients[id] = row
        val sig = "$state|$channel|$profileId|$ip"
        val prev = lastClientTouch[id]
        if (prev != null && now - prev.first < 30L && prev.second == sig) {
            return
        }
        lastClientTouch[id] = now to sig
        pendingClientWrites[id] = row
        if (clientFlushScheduled.compareAndSet(false, true)) {
            runCatching { clientTouchExecutor.execute { flushPendingClients() } }
                .onFailure { clientFlushScheduled.set(false) }
        }
    }

    private fun flushPendingClients() {
        try {
            val batch = ArrayList<ClientRow>()
            val it = pendingClientWrites.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                batch += entry.value
                pendingClientWrites.remove(entry.key, entry.value)
            }
            if (batch.isEmpty()) return
            val now = System.currentTimeMillis() / 1000
            timedWriteLock("flushPendingClients") {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.compileStatement(
                        """
                        INSERT INTO clients(id, name, platform, app_version, profile_id, state, channel, ip, first_seen, last_seen)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(id) DO UPDATE SET
                            name = excluded.name,
                            platform = excluded.platform,
                            app_version = excluded.app_version,
                            profile_id = excluded.profile_id,
                            state = excluded.state,
                            channel = excluded.channel,
                            ip = excluded.ip,
                            last_seen = excluded.last_seen
                        """.trimIndent(),
                    ).use { stmt ->
                        for (c in batch) {
                            stmt.clearBindings()
                            stmt.bindString(1, c.id)
                            stmt.bindString(2, c.name)
                            stmt.bindString(3, c.platform)
                            stmt.bindString(4, c.appVersion)
                            stmt.bindString(5, c.profileId)
                            stmt.bindString(6, c.state)
                            stmt.bindString(7, c.channel)
                            stmt.bindString(8, c.ip)
                            stmt.bindLong(9, c.firstSeen)
                            stmt.bindLong(10, c.lastSeen)
                            stmt.execute()
                        }
                    }
                    // Entries older than the TTL are not "connected" any more.
                    if (now - lastClientPruneAt >= 60L) {
                        lastClientPruneAt = now
                        db.delete("clients", "last_seen < ?", arrayOf((now - CLIENT_TTL_SECONDS).toString()))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
        } catch (err: Throwable) {
            Log.w("CasaDB", "flushPendingClients failed: ${err.message}")
        } finally {
            clientFlushScheduled.set(false)
            if (pendingClientWrites.isNotEmpty() && clientFlushScheduled.compareAndSet(false, true)) {
                runCatching { clientTouchExecutor.execute { flushPendingClients() } }
                    .onFailure { clientFlushScheduled.set(false) }
            }
        }
    }

    fun listClients(): List<ClientRow> {
        val now = System.currentTimeMillis() / 1000
        val cutoff = now - CLIENT_TTL_SECONDS
        val dbRows = readableDatabase.rawQuery(
            "SELECT * FROM clients WHERE last_seen >= ? ORDER BY last_seen DESC",
            arrayOf(cutoff.toString()),
        ).use { cursor -> cursor.mapAll(::readClient) }
        val merged = LinkedHashMap<String, ClientRow>(dbRows.size + memClients.size)
        for (r in dbRows) merged[r.id] = r
        val expiredMemIds = ArrayList<String>()
        for ((id, m) in memClients) {
            if (m.lastSeen < cutoff) {
                expiredMemIds += id
            } else {
                val cur = merged[id]
                if (cur == null || m.lastSeen >= cur.lastSeen) {
                    merged[id] = m.copy(firstSeen = minOf(m.firstSeen, cur?.firstSeen ?: m.firstSeen))
                }
            }
        }
        expiredMemIds.forEach { memClients.remove(it) }
        return merged.values.sortedByDescending { it.lastSeen }
    }

    fun removeClient(id: String) {
        memClients.remove(id)
        pendingClientWrites.remove(id)
        lastClientTouch.remove(id)
        synchronized(writeLock) {
            writableDatabase.delete("clients", "id = ?", arrayOf(id))
        }
    }

    /* ------------------------------------------------------------------ */
    /* Mapping                                                             */
    /* ------------------------------------------------------------------ */

    private fun readProfile(cursor: Cursor): ProfileRow {
        val pinIdx = cursor.getColumnIndex("pin_hash")
        val dismissedIdx = cursor.getColumnIndex("pin_prompt_dismissed")
        return ProfileRow(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
            avatar = cursor.getString(cursor.getColumnIndexOrThrow("avatar")),
            language = cursor.getString(cursor.getColumnIndexOrThrow("language")),
            country = cursor.getString(cursor.getColumnIndexOrThrow("country")),
            createdAt = cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at")),
            pinHash = if (pinIdx >= 0 && !cursor.isNull(pinIdx)) cursor.getString(pinIdx).orEmpty() else "",
            pinPromptDismissed = if (dismissedIdx >= 0 && !cursor.isNull(dismissedIdx)) cursor.getInt(dismissedIdx) != 0 else false,
        )
    }

    private fun readClient(cursor: Cursor): ClientRow = ClientRow(
        id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
        name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
        platform = cursor.getString(cursor.getColumnIndexOrThrow("platform")),
        appVersion = cursor.getString(cursor.getColumnIndexOrThrow("app_version")),
        profileId = cursor.getString(cursor.getColumnIndexOrThrow("profile_id")),
        state = cursor.getString(cursor.getColumnIndexOrThrow("state")),
        channel = cursor.getString(cursor.getColumnIndexOrThrow("channel")),
        ip = cursor.getString(cursor.getColumnIndexOrThrow("ip")),
        firstSeen = cursor.getLong(cursor.getColumnIndexOrThrow("first_seen")),
        lastSeen = cursor.getLong(cursor.getColumnIndexOrThrow("last_seen")),
    )

    private fun normalizeLanguage(value: String): String =
        when (value.take(2).lowercase()) {
            "en" -> "en"
            "es" -> "es"
            else -> "it"
        }

    private fun normalizeCountry(value: String): String {
        val code = value.trim().uppercase()
        return if (code.length == 2 && code.all { it.isLetter() }) code else "IT"
    }

    private fun readChannel(cursor: Cursor): IptvChannel {
        val pCol = cursor.getColumnIndex("playlist_id")
        val playlistId = if (pCol >= 0) cursor.getString(pCol) ?: "default" else "default"
        val ctCol = cursor.getColumnIndex("content_type")
        val scCol = cursor.getColumnIndex("source_count")
        val name = cursor.getString(cursor.getColumnIndexOrThrow("name"))
        val url = cursor.getString(cursor.getColumnIndexOrThrow("url"))
        val category = cursor.getString(cursor.getColumnIndexOrThrow("category"))
        val rawCt = if (ctCol >= 0) cursor.getString(ctCol).orEmpty().trim() else ""
        val contentType = rawCt.ifBlank { M3uParser.inferContentType(url, name, category) }
        val sourceCount = if (scCol >= 0) cursor.getInt(scCol).coerceAtLeast(1) else 1
        return IptvChannel(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            name = name,
            url = url,
            logo = cursor.getString(cursor.getColumnIndexOrThrow("logo")),
            category = category,
            language = cursor.getString(cursor.getColumnIndexOrThrow("language")),
            country = cursor.getString(cursor.getColumnIndexOrThrow("country")),
            tvgId = cursor.getString(cursor.getColumnIndexOrThrow("tvg_id")),
            quality = cursor.getString(cursor.getColumnIndexOrThrow("quality")),
            number = cursor.getInt(cursor.getColumnIndexOrThrow("number")),
            addedAt = cursor.getLong(cursor.getColumnIndexOrThrow("added_at")),
            playlistId = playlistId,
            contentType = contentType,
            sourceCount = sourceCount,
        )
    }

    data class SeriesDetailResult(
        val showTitle: String,
        val representative: IptvChannel,
        val seasons: Map<Int, List<IptvChannel>>,
        val resumeEpisodeId: String?,
        val totalEpisodes: Int,
    )

    fun saveVodProgress(profileId: String, itemId: String, positionMs: Long, durationMs: Long) {
        val isCompleted = durationMs > 0L && positionMs >= (durationMs * 92L) / 100L
        val normalizedPos = if (isCompleted) 0L else positionMs.coerceAtLeast(0L)
        val normalizedDur = durationMs.coerceAtLeast(0L)
        val nowSec = System.currentTimeMillis() / 1000
        val currentChannel = getChannel(itemId)
        val isSeries = currentChannel?.contentType == "series"
        val nextEpisode = if (isCompleted && isSeries && currentChannel != null) {
            findNextSeriesEpisode(currentChannel)
        } else {
            null
        }
        val hasUpNextMarkers = if (isSeries && currentChannel != null && (isCompleted || normalizedPos >= 15_000L)) {
            readableDatabase.rawQuery(
                "SELECT 1 FROM profile_library WHERE profile_id = ? AND position_ms = 1 LIMIT 1",
                arrayOf(profileId),
            ).use { it.moveToFirst() }
        } else {
            false
        }
        val staleSeriesEpisodeIds = if (hasUpNextMarkers && currentChannel != null) {
            listSeriesEpisodes(currentChannel, limit = 600)
                .map { it.id }
                .filter { it != itemId && it != nextEpisode?.id }
        } else {
            emptyList()
        }

        synchronized(writeLock) {
            writableDatabase.beginTransaction()
            try {
                writableDatabase.execSQL(
                    """
                    INSERT INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count, position_ms, duration_ms, watched)
                    VALUES (?, ?, 0, ?, 1, ?, ?, ?)
                    ON CONFLICT(profile_id, item_id)
                    DO UPDATE SET last_played_at = excluded.last_played_at,
                                  position_ms = excluded.position_ms,
                                  duration_ms = CASE WHEN excluded.duration_ms > 0 THEN excluded.duration_ms ELSE profile_library.duration_ms END,
                                  watched = CASE WHEN excluded.watched = 1 THEN 1 ELSE COALESCE(profile_library.watched, 0) END
                    """.trimIndent(),
                    arrayOf(profileId, itemId, nowSec, normalizedPos, normalizedDur, if (isCompleted) 1 else 0),
                )
                if (staleSeriesEpisodeIds.isNotEmpty()) {
                    staleSeriesEpisodeIds.chunked(300).forEach { chunk ->
                        val ph = chunk.joinToString(",") { "?" }
                        writableDatabase.execSQL(
                            "UPDATE profile_library SET position_ms = 0 WHERE profile_id = ? AND position_ms = 1 AND item_id IN ($ph)",
                            (listOf(profileId) + chunk).toTypedArray(),
                        )
                    }
                }
                if (nextEpisode != null) {
                    // Sentinel position_ms = 1 marks the next episode as "Up Next" in Continue Watching.
                    writableDatabase.execSQL(
                        """
                        INSERT INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count, position_ms, duration_ms)
                        VALUES (?, ?, 0, ?, 1, 1, 0)
                        ON CONFLICT(profile_id, item_id)
                        DO UPDATE SET last_played_at = excluded.last_played_at,
                                      position_ms = CASE WHEN profile_library.position_ms >= 15000 THEN profile_library.position_ms ELSE 1 END
                        """.trimIndent(),
                        arrayOf(profileId, nextEpisode.id, nowSec + 1L),
                    )
                }
                writableDatabase.setTransactionSuccessful()
            } finally {
                writableDatabase.endTransaction()
            }
        }
    }

    fun clearVodProgress(profileId: String, itemId: String) {
        synchronized(writeLock) {
            writableDatabase.execSQL(
                "UPDATE profile_library SET position_ms = 0, duration_ms = 0 WHERE profile_id = ? AND item_id = ?",
                arrayOf(profileId, itemId),
            )
        }
    }

    fun getVodProgressMap(profileId: String, itemIds: Collection<String>, includeUpNext: Boolean = false): Map<String, Pair<Long, Long>> {
        if (itemIds.isEmpty()) return emptyMap()
        val result = HashMap<String, Pair<Long, Long>>(itemIds.size)
        val db = readableDatabase
        val posCond = if (includeUpNext) "(position_ms >= 15000 OR position_ms = 1)" else "position_ms > 0"
        itemIds.distinct().chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = (listOf(profileId) + chunk).toTypedArray()
            db.rawQuery(
                "SELECT item_id, position_ms, duration_ms FROM profile_library WHERE profile_id = ? AND $posCond AND item_id IN ($placeholders)",
                args,
            ).use { c ->
                while (c.moveToNext()) {
                    result[c.getString(0)] = c.getLong(1) to c.getLong(2)
                }
            }
        }
        return result
    }

    fun listContinueWatching(profileId: String, limit: Int = 24): List<Triple<IptvChannel, Long, Long>> {
        val db = readableDatabase
        val enabledWhere = enabledChannelWhere()
        val vodWhere = contentTypeClause("vod") ?: "1 = 1"
        return db.rawQuery(
            """
            SELECT c.*, pl.position_ms, pl.duration_ms
            FROM profile_library pl
            INNER JOIN channels c ON c.id = pl.item_id
            WHERE pl.profile_id = ? AND (pl.position_ms >= 15000 OR pl.position_ms = 1) AND $vodWhere AND $enabledWhere
            ORDER BY pl.last_played_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(profileId, limit.toString()),
        ).use { c ->
            val posIdx = c.getColumnIndex("position_ms")
            val durIdx = c.getColumnIndex("duration_ms")
            buildList {
                while (c.moveToNext()) {
                    add(
                        Triple(
                            readChannel(c),
                            if (posIdx >= 0) c.getLong(posIdx) else 0L,
                            if (durIdx >= 0) c.getLong(durIdx) else 0L,
                        ),
                    )
                }
            }
        }
    }

    private fun compareSqlNoCase(a: String, b: String): Int {
        val len = minOf(a.length, b.length)
        for (i in 0 until len) {
            var ca = a[i]
            var cb = b[i]
            if (ca in 'A'..'Z') ca = (ca.code + 32).toChar()
            if (cb in 'A'..'Z') cb = (cb.code + 32).toChar()
            if (ca != cb) return ca.code - cb.code
        }
        return a.length - b.length
    }

    private fun computeSafePrefixSkipBound(recentNames: List<String>): String? {
        if (recentNames.size < 6) return null
        val first = recentNames.first()
        val last = recentNames.last()
        if (compareSqlNoCase(first, last) == 0) {
            return last
        }
        var lcpLen = minOf(first.length, last.length)
        for (name in recentNames) {
            val maxLen = minOf(lcpLen, name.length)
            var i = 0
            while (i < maxLen) {
                var ca = first[i]
                var cb = name[i]
                if (ca in 'A'..'Z') ca = (ca.code + 32).toChar()
                if (cb in 'A'..'Z') cb = (cb.code + 32).toChar()
                if (ca != cb) break
                i++
            }
            lcpLen = i
            if (lcpLen == 0) break
        }
        if (lcpLen > 0) {
            val lcp = last.substring(0, lcpLen)
            val stripped = lcp.replace(Regex("""^\s*(?:[A-Za-z]{2,3}\s*[\|\-:]\s*)+"""), "").trim()
            val alnumCount = stripped.count { it.isLetterOrDigit() }
            val lastChar = lcp.last()
            val hasEpisodeMarker = Regex("""(?:\bs\d|\bseason\b|\bep\.?\b|\[|-\s*$)""", RegexOption.IGNORE_CASE).containsMatchIn(stripped)
            if (alnumCount >= 3 && (lastChar.isWhitespace() || lastChar == '[' || lastChar == '(' || lastChar == '-' || lastChar == '_' || lastChar == ':' || hasEpisodeMarker || alnumCount >= 8)) {
                val bound = lcp + "\uFFFF"
                if (compareSqlNoCase(bound, last) > 0) {
                    return bound
                }
            }
        }
        return if (compareSqlNoCase(last, first) > 0) last else null
    }

    private inner class VodKeysetCursor(
        private val db: SQLiteDatabase,
        private val selectPrefix: String,
        private val whereSql: String,
        private val baseArgs: List<String>,
        private val sortByName: Boolean,
        private val batchSize: Int = 250,
        private val categoryList: List<String> = emptyList(),
    ) {
        private var buf: List<IptvChannel> = emptyList()
        private var idx: Int = 0
        var exhausted: Boolean = false
            private set
        private var hasPos: Boolean = false
        private var lastName: String = ""
        private var lastNumber: Int = 0
        private var catIdx: Int = 0
        private var currentCatDone: Boolean = false
        private var skipAfterName: String? = null
        var streakKey: String = ""
        val streakNames = ArrayList<String>(8)

        fun peek(deadlineMs: Long = Long.MAX_VALUE): IptvChannel? {
            if (categoryList.isNotEmpty()) {
                while (idx >= buf.size && !exhausted) {
                    if (currentCatDone) {
                        catIdx++
                        currentCatDone = false
                        hasPos = false
                        lastNumber = 0
                    }
                    if (System.currentTimeMillis() >= deadlineMs) return null
                    if (catIdx >= categoryList.size) {
                        exhausted = true
                        break
                    }
                    val currentCat = categoryList[catIdx]
                    val args = ArrayList<String>(baseArgs.size + 3)
                    args.addAll(baseArgs)
                    args += currentCat
                    val sql = if (hasPos) {
                        args += lastNumber.toString()
                        args += batchSize.toString()
                        "$selectPrefix WHERE ($whereSql) AND c.category = ? AND c.number > ? ORDER BY c.number ASC LIMIT ?"
                    } else {
                        args += batchSize.toString()
                        "$selectPrefix WHERE ($whereSql) AND c.category = ? ORDER BY c.number ASC LIMIT ?"
                    }
                    val rows = db.rawQuery(sql, args.toTypedArray()).use { c -> c.mapAll(::readChannel) }
                    if (rows.size < batchSize) {
                        currentCatDone = true
                    }
                    if (rows.isNotEmpty()) {
                        buf = rows
                        idx = 0
                        break
                    }
                }
                return if (idx < buf.size) buf[idx] else null
            }
            if (idx >= buf.size && !exhausted) {
                val args = ArrayList<String>(baseArgs.size + 4)
                args.addAll(baseArgs)
                val sql = if (sortByName) {
                    val skip = skipAfterName
                    if (skip != null) {
                        skipAfterName = null
                        args += skip
                        args += batchSize.toString()
                        "$selectPrefix WHERE ($whereSql) AND c.name > ? COLLATE NOCASE ORDER BY c.name COLLATE NOCASE ASC, c.number ASC LIMIT ?"
                    } else if (hasPos) {
                        args += lastName
                        args += lastName
                        args += lastNumber.toString()
                        args += batchSize.toString()
                        "$selectPrefix WHERE ($whereSql) AND c.name >= ? COLLATE NOCASE AND (c.name > ? COLLATE NOCASE OR c.number > ?) ORDER BY c.name COLLATE NOCASE ASC, c.number ASC LIMIT ?"
                    } else {
                        args += batchSize.toString()
                        "$selectPrefix WHERE $whereSql ORDER BY c.name COLLATE NOCASE ASC, c.number ASC LIMIT ?"
                    }
                } else {
                    if (hasPos) {
                        args += lastNumber.toString()
                        args += batchSize.toString()
                        "$selectPrefix WHERE ($whereSql) AND c.number > ? ORDER BY c.number ASC LIMIT ?"
                    } else {
                        args += batchSize.toString()
                        "$selectPrefix WHERE $whereSql ORDER BY c.number ASC LIMIT ?"
                    }
                }
                val rows = db.rawQuery(sql, args.toTypedArray()).use { c -> c.mapAll(::readChannel) }
                buf = rows
                idx = 0
                if (rows.size < batchSize) exhausted = true
            }
            return if (idx < buf.size) buf[idx] else null
        }

        fun pop(deadlineMs: Long = Long.MAX_VALUE): IptvChannel? {
            val v = peek(deadlineMs) ?: return null
            idx++
            hasPos = true
            lastName = v.name
            lastNumber = v.number
            return v
        }

        fun skipPastName(bound: String) {
            if (!sortByName) return
            if (hasPos && compareSqlNoCase(bound, lastName) < 0) return
            skipAfterName = bound
            buf = emptyList()
            idx = 0
            hasPos = true
            lastName = bound
            lastNumber = Int.MAX_VALUE
        }
    }

    private inner class VodPageSession(
        val createdAtMs: Long = System.currentTimeMillis(),
        val generation: Long,
        private val sortByName: Boolean,
        private val canStreamOrderFromIndex: Boolean,
        private val movieCur: VodKeysetCursor? = null,
        private val seriesCur: VodKeysetCursor? = null,
        private val singleCur: VodKeysetCursor? = null,
    ) {
        val items = ArrayList<IptvChannel>(256)
        private val keyToIndex = HashMap<String, Int>(256)
        private val langsByKey = HashMap<String, LinkedHashSet<String>>(256)
        @Volatile
        var exhausted: Boolean = false
            private set

        @Synchronized
        fun fetchPage(offset: Int, limit: Int): Pair<List<IptvChannel>, Int> {
            val safeOffset = offset.coerceAtLeast(0)
            val safeLimit = limit.coerceAtLeast(1)
            val targetCount = safeOffset + safeLimit + 1
            if (items.size < targetCount && !exhausted) {
                val maxRowsThisCall = 24_000
                val timeBudgetMs = 4_000L
                val startedMs = System.currentTimeMillis()
                val deadlineMs = startedMs + timeBudgetMs
                var scannedThisCall = 0
                val useNameOrder = sortByName && canStreamOrderFromIndex
                while (items.size < targetCount && !exhausted && scannedThisCall < maxRowsThisCall) {
                    if (System.currentTimeMillis() >= deadlineMs) {
                        break
                    }
                    val chosenCur: VodKeysetCursor?
                    val next: IptvChannel?
                    if (singleCur != null) {
                        chosenCur = singleCur
                        next = singleCur.pop(deadlineMs)
                    } else if (movieCur != null && seriesCur != null) {
                        val m = movieCur.peek(deadlineMs)
                        val s = seriesCur.peek(deadlineMs)
                        if (System.currentTimeMillis() >= deadlineMs && (m == null || s == null)) {
                            break
                        }
                        if (m == null && s == null) {
                            chosenCur = null
                            next = null
                        } else {
                            val takeMovie = when {
                                m == null -> false
                                s == null -> true
                                useNameOrder -> {
                                    val cmp = compareSqlNoCase(m.name, s.name)
                                    if (cmp != 0) cmp <= 0 else m.number <= s.number
                                }
                                else -> m.number <= s.number
                            }
                            chosenCur = if (takeMovie) movieCur else seriesCur
                            next = chosenCur.pop(deadlineMs)
                        }
                    } else {
                        chosenCur = null
                        next = null
                    }
                    if (next == null || chosenCur == null) {
                        if (System.currentTimeMillis() < deadlineMs) {
                            exhausted = true
                        }
                        break
                    }
                    scannedThisCall++
                    val key = VodTaxonomy.normalizeVodDedupKey(next)
                    val flagSet = langsByKey.getOrPut(key) { LinkedHashSet(3) }
                    val prevFlagCount = flagSet.size
                    if (flagSet.size < 5) {
                        flagSet.addAll(VodTaxonomy.detectVodFlagCodes(next))
                    }
                    val flagsChanged = flagSet.size != prevFlagCount
                    val existingIdx = keyToIndex[key]
                    if (existingIdx == null) {
                        val finalCh = if (flagSet.isNotEmpty()) next.copy(availableLanguageFlags = flagSet.take(5)) else next
                        keyToIndex[key] = items.size
                        items.add(finalCh)
                    } else {
                        val prevCh = items[existingIdx]
                        val winner = if (VodTaxonomy.vodCandidateScore(next) > VodTaxonomy.vodCandidateScore(prevCh)) next else prevCh
                        if (winner !== prevCh || flagsChanged) {
                            items[existingIdx] = if (flagSet.isNotEmpty()) winner.copy(availableLanguageFlags = flagSet.take(5)) else winner
                        }
                    }
                    if (useNameOrder) {
                        if (chosenCur.streakKey == key) {
                            chosenCur.streakNames.add(next.name)
                            if (chosenCur.streakNames.size >= 6) {
                                val bound = computeSafePrefixSkipBound(chosenCur.streakNames)
                                if (bound != null) {
                                    chosenCur.skipPastName(bound)
                                }
                                chosenCur.streakNames.clear()
                            }
                        } else {
                            chosenCur.streakKey = key
                            chosenCur.streakNames.clear()
                            chosenCur.streakNames.add(next.name)
                        }
                    }
                }
            }
            val pageItems = if (safeOffset < items.size) {
                items.subList(safeOffset, minOf(safeOffset + safeLimit, items.size)).toList()
            } else {
                emptyList()
            }
            val totalHint = if (exhausted) {
                items.size
            } else {
                maxOf(items.size, safeOffset + pageItems.size + 1)
            }
            return pageItems to totalHint
        }
    }

    private fun getOrCreateVodPageSession(
        key: String,
        factory: () -> VodPageSession,
    ): VodPageSession {
        val now = System.currentTimeMillis()
        val gen = statsGeneration.get()
        synchronized(vodPageSessionsLock) {
            val existing = vodPageSessions[key]
            if (existing != null && existing.generation == gen && (now - existing.createdAtMs) < 900_000L) {
                return existing
            }
            val created = factory()
            vodPageSessions[key] = created
            return created
        }
    }

    private fun queryVodMergedTwoCursors(
        country: String? = null,
        category: String? = null,
        categories: Collection<String> = emptyList(),
        vodLangCountries: Collection<String> = emptyList(),
        vodLangCategories: Collection<String> = emptyList(),
        sortByName: Boolean,
        canStreamOrderFromIndex: Boolean,
        orderSql: String,
        limit: Int,
        offset: Int,
    ): Pair<List<IptvChannel>, Int> {
        val db = readableDatabase
        val baseClauses = ArrayList<String>(6)
        val baseArgs = ArrayList<String>(24)
        baseClauses += enabledChannelWhere()
        val categoryList = when {
            !category.isNullOrBlank() -> listOf(category)
            else -> categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().take(60)
        }
        if (!country.isNullOrBlank()) {
            baseClauses += "c.country = ?"
            baseArgs += country.trim().uppercase(java.util.Locale.ROOT)
        }
        val cleanLangCountries = vodLangCountries.map { it.trim().uppercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().sorted().take(40)
        val cleanLangCats = vodLangCategories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().take(80)
        if (cleanLangCountries.isNotEmpty() || cleanLangCats.isNotEmpty()) {
            val parts = ArrayList<String>(2)
            if (cleanLangCountries.isNotEmpty()) {
                val ph = cleanLangCountries.joinToString(",") { "?" }
                parts += "c.country IN ($ph)"
                baseArgs.addAll(cleanLangCountries)
            }
            if (cleanLangCats.isNotEmpty()) {
                val ph = cleanLangCats.joinToString(",") { "?" }
                parts += "c.category IN ($ph)"
                baseArgs.addAll(cleanLangCats)
            }
            baseClauses += "(${parts.joinToString(" OR ")})"
        }
        val useNameOrder = sortByName && canStreamOrderFromIndex && orderSql.isNotBlank() && categoryList.isEmpty()
        val movieWhere = (listOfNotNull(contentTypeClause("movie")) + baseClauses).joinToString(" AND ")
        val seriesWhere = (listOfNotNull(contentTypeClause("series")) + baseClauses).joinToString(" AND ")
        val sessionKey = buildString {
            append("merged|c=").append(country.orEmpty())
            append("|cat=").append(category.orEmpty())
            append("|cats=").append(categoryList.joinToString(","))
            append("|lc=").append(cleanLangCountries.joinToString(","))
            append("|lg=").append(cleanLangCats.joinToString(","))
            append("|s=").append(if (useNameOrder) "name" else if (categoryList.isNotEmpty()) "cat" else "num")
        }
        val session = getOrCreateVodPageSession(sessionKey) {
            VodPageSession(
                generation = statsGeneration.get(),
                sortByName = useNameOrder,
                canStreamOrderFromIndex = useNameOrder,
                movieCur = VodKeysetCursor(db, "SELECT c.* FROM channels c", movieWhere, baseArgs, useNameOrder, categoryList = categoryList),
                seriesCur = VodKeysetCursor(db, "SELECT c.* FROM channels c", seriesWhere, baseArgs, useNameOrder, categoryList = categoryList),
            )
        }
        return session.fetchPage(offset = offset, limit = limit)
    }

    private fun saveVodMetaPairs(metaKey: String, pairs: List<Pair<String, Int>>) {
        runCatching {
            val arr = JSONArray()
            pairs.forEach { (k, v) ->
                arr.put(JSONArray().put(k).put(v))
            }
            synchronized(writeLock) {
                writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO search_meta(key, val) VALUES (?, ?)",
                    arrayOf(metaKey, arr.toString()),
                )
            }
        }
    }

    private fun loadVodMetaPairs(metaKey: String): List<Pair<String, Int>> {
        return runCatching {
            val raw = readableDatabase.rawQuery(
                "SELECT val FROM search_meta WHERE key = ? LIMIT 1",
                arrayOf(metaKey),
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: return emptyList()
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val row = arr.optJSONArray(i) ?: continue
                    val k = row.optString(0).trim()
                    val v = row.optInt(1, 0)
                    if (k.isNotEmpty() && v > 0) add(k to v)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun computeVodCountryCountsSql(normType: String): Map<String, Int> {
        val db = readableDatabase
        val clauses = ArrayList<String>(3)
        if (hasDisabledPlaylists()) clauses += "c.playlist_id NOT IN (SELECT id FROM playlists WHERE enabled = 0)"
        contentTypeClause(normType)?.let { clauses += it }
        val whereSql = clauses.joinToString(" AND ")
        val map = LinkedHashMap<String, Int>()
        db.rawQuery(
            "SELECT c.country, COUNT(*) FROM channels c WHERE c.country != '' AND $whereSql GROUP BY c.country",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val code = c.getString(0)?.trim()?.uppercase(java.util.Locale.ROOT).orEmpty()
                if (code.isNotEmpty()) {
                    map[code] = (map[code] ?: 0) + c.getInt(1)
                }
            }
        }
        return map
    }

    private fun triggerVodCountryRefreshAsync(normType: String) {
        if (!vodCountryRefreshing.compareAndSet(false, true)) return
        Thread(
            {
                try {
                    synchronized(bgAnalyticsLock) {
                        val targets = if (normType == "vod") listOf("movie", "series") else listOf(normType)
                        for (t in targets) {
                            val map = computeVodCountryCountsSql(t)
                            if (map.isNotEmpty()) {
                                vodCountryCountCache[t] = System.currentTimeMillis() to map
                                saveVodMetaPairs("vod_countries_$t", map.entries.map { it.key to it.value })
                            }
                        }
                        if (normType == "vod" || (vodCountryCountCache["movie"] != null && vodCountryCountCache["series"] != null)) {
                            val merged = LinkedHashMap<String, Int>()
                            vodCountryCountCache["movie"]?.second?.forEach { (k, v) -> merged[k] = (merged[k] ?: 0) + v }
                            vodCountryCountCache["series"]?.second?.forEach { (k, v) -> merged[k] = (merged[k] ?: 0) + v }
                            if (merged.isNotEmpty()) {
                                vodCountryCountCache["vod"] = System.currentTimeMillis() to merged
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    vodCountryRefreshing.set(false)
                }
            },
            "CasaVodCountries",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun listVodCountryCounts(contentType: String = "vod"): Map<String, Int> {
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            runCatching { return book.listVodCountryCounts(contentType) }
        }
        val normType = contentType.trim().lowercase(java.util.Locale.ROOT).ifBlank { "vod" }
        val now = System.currentTimeMillis()
        val existing = vodCountryCountCache[normType]
        if (existing != null) {
            val (ts, cached) = existing
            if (ts > 0L && now - ts < 900_000L) return cached
            if (cached.isNotEmpty()) {
                triggerVodCountryRefreshAsync(normType)
                return cached
            }
        }
        if (normType == "vod") {
            val merged = LinkedHashMap<String, Int>()
            listVodCountryCounts("movie").forEach { (k, v) -> merged[k] = (merged[k] ?: 0) + v }
            listVodCountryCounts("series").forEach { (k, v) -> merged[k] = (merged[k] ?: 0) + v }
            if (merged.isNotEmpty()) {
                vodCountryCountCache["vod"] = System.currentTimeMillis() to merged
            }
            return merged
        }
        val persisted = loadVodMetaPairs("vod_countries_$normType").toMap()
        if (persisted.isNotEmpty()) {
            vodCountryCountCache[normType] = now to persisted
            return persisted
        }
        val fallbackStats = (statsCache ?: staleStatsCache)?.byCountry?.filter { it.first.isNotBlank() }?.toMap().orEmpty()
        if (fallbackStats.isNotEmpty()) {
            vodCountryCountCache[normType] = 0L to fallbackStats
            triggerVodCountryRefreshAsync(normType)
            return fallbackStats
        }
        synchronized(vodCategoryComputeLock) {
            val nowLocked = System.currentTimeMillis()
            vodCountryCountCache[normType]?.let { (ts, cached) ->
                if (ts > 0L && nowLocked - ts < 900_000L) return cached
            }
            val map = computeVodCountryCountsSql(normType)
            vodCountryCountCache[normType] = nowLocked to map
            saveVodMetaPairs("vod_countries_$normType", map.entries.map { it.key to it.value })
            return map
        }
    }

    private fun computeVodCategoriesSql(normType: String): List<Pair<String, Int>> {
        val db = readableDatabase
        val clauses = ArrayList<String>(3)
        if (hasDisabledPlaylists()) clauses += "c.playlist_id NOT IN (SELECT id FROM playlists WHERE enabled = 0)"
        contentTypeClause(normType)?.let { clauses += it }
        val whereSql = clauses.joinToString(" AND ")
        return db.rawQuery(
            "SELECT c.category, COUNT(*) FROM channels c WHERE c.category != '' AND $whereSql GROUP BY c.category",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val cat = c.getString(0).orEmpty().trim()
                    if (cat.isNotEmpty()) add(cat to c.getInt(1))
                }
            }.sortedByDescending { it.second }.take(300)
        }
    }

    private fun triggerVodCategoriesRefreshAsync(normType: String) {
        if (!vodCatRefreshing.compareAndSet(false, true)) return
        Thread(
            {
                try {
                    synchronized(bgAnalyticsLock) {
                        val targets = if (normType == "vod") listOf("movie", "series") else listOf(normType)
                        for (t in targets) {
                            val rows = computeVodCategoriesSql(t)
                            if (rows.isNotEmpty()) {
                                vodCategoryCache["$t||0|300"] = System.currentTimeMillis() to rows
                                saveVodMetaPairs("vod_cats_$t", rows)
                            }
                        }
                        if (normType == "vod" || (vodCategoryCache["movie||0|300"] != null && vodCategoryCache["series||0|300"] != null)) {
                            val merged = LinkedHashMap<String, Int>()
                            vodCategoryCache["movie||0|300"]?.second?.forEach { (cat, cnt) -> merged[cat] = (merged[cat] ?: 0) + cnt }
                            vodCategoryCache["series||0|300"]?.second?.forEach { (cat, cnt) -> merged[cat] = (merged[cat] ?: 0) + cnt }
                            if (merged.isNotEmpty()) {
                                val sorted = merged.entries.sortedByDescending { it.value }.take(300).map { it.key to it.value }
                                vodCategoryCache["vod||0|300"] = System.currentTimeMillis() to sorted
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    vodCatRefreshing.set(false)
                }
            },
            "CasaVodCategories",
        ).apply {
            isDaemon = true
            start()
        }
    }

    fun listVodCategories(
        country: String? = null,
        contentType: String = "vod",
        limit: Int = 60,
        countriesFilter: Collection<String> = emptyList(),
        rawCategoriesMatch: Collection<String> = emptyList(),
    ): List<Pair<String, Int>> {
        val normCountry = country?.trim()?.uppercase(java.util.Locale.ROOT).orEmpty()
        val normType = contentType.trim().lowercase(java.util.Locale.ROOT).ifBlank { "vod" }
        val cleanCountries = countriesFilter.map { it.trim().uppercase(java.util.Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().sorted().take(40)
        val cleanLangCats = rawCategoriesMatch.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted().take(80)

        // Language-scoped categories are filtered instantaneously in memory from the cached global list
        // instead of executing an unindexed OR-scan across 18M+ rows.
        if (normCountry.isEmpty() && cleanCountries.isEmpty() && cleanLangCats.isEmpty()) {
            val book = UnifiedBookStore.get(appContext)
            if (book.isActive()) {
                runCatching { return book.listVodCategories(null, normType, limit) }
            }
        }
        val global = if (normCountry.isEmpty() && (cleanCountries.isNotEmpty() || cleanLangCats.isNotEmpty())) listVodCategories(null, normType, 300) else emptyList()
        if (normCountry.isEmpty() && (cleanCountries.isNotEmpty() || cleanLangCats.isNotEmpty())) {
            if (cleanLangCats.isNotEmpty()) {
                val catSet = cleanLangCats.toHashSet()
                val matched = global.filter { it.first in catSet }
                if (matched.isNotEmpty()) return matched.take(limit)
            }
            return global.take(limit)
        }

        val langCatsHash = cleanLangCats.joinToString("\u0001").hashCode()
        val key = "$normType|$normCountry|${cleanCountries.joinToString(",")}|$langCatsHash|$limit"
        val globalKey = "$normType||0|300"
        val now = System.currentTimeMillis()
        vodCategoryCache[key]?.let { (ts, cached) ->
            if (ts > 0L && now - ts < 900_000L) return cached
            if (cached.isNotEmpty()) {
                if (normCountry.isEmpty()) triggerVodCategoriesRefreshAsync(normType)
                return cached
            }
        }
        if (normCountry.isEmpty()) {
            vodCategoryCache[globalKey]?.let { (ts, cached) ->
                if (cached.isNotEmpty()) {
                    if (ts == 0L || now - ts >= 900_000L) triggerVodCategoriesRefreshAsync(normType)
                    return cached.take(limit)
                }
            }
        }
        if (!vodClassifyReady && normCountry.isEmpty() && cleanCountries.isEmpty() && cleanLangCats.isEmpty()) {
            return computeCatalogStats().byCategory.filter { it.first.isNotBlank() }.take(limit)
        }
        if (normType == "vod" && normCountry.isEmpty()) {
            val merged = LinkedHashMap<String, Int>()
            listVodCategories(null, "movie", maxOf(limit, 240))
                .forEach { (cat, cnt) -> merged[cat] = (merged[cat] ?: 0) + cnt }
            listVodCategories(null, "series", maxOf(limit, 240))
                .forEach { (cat, cnt) -> merged[cat] = (merged[cat] ?: 0) + cnt }
            val sorted = merged.entries.sortedByDescending { it.value }.take(limit).map { it.key to it.value }
            if (sorted.isNotEmpty()) {
                vodCategoryCache[globalKey] = System.currentTimeMillis() to sorted
            }
            return sorted
        }
        if (normCountry.isEmpty()) {
            val persisted = loadVodMetaPairs("vod_cats_$normType")
            if (persisted.isNotEmpty()) {
                vodCategoryCache[globalKey] = now to persisted
                return persisted.take(limit)
            }
            val fallbackStats = (statsCache ?: staleStatsCache)?.byCategory?.filter { it.first.isNotBlank() }.orEmpty()
            if (fallbackStats.isNotEmpty()) {
                vodCategoryCache[globalKey] = 0L to fallbackStats
                triggerVodCategoriesRefreshAsync(normType)
                return fallbackStats.take(limit)
            }
        }
        synchronized(vodCategoryComputeLock) {
            val nowLocked = System.currentTimeMillis()
            vodCategoryCache[key]?.let { (ts, cached) ->
                if (ts > 0L && nowLocked - ts < 900_000L) return cached
            }
            val db = readableDatabase
            val clauses = ArrayList<String>(4)
            val args = ArrayList<String>(20)
            clauses += enabledChannelWhere()
            contentTypeClause(normType)?.let { clauses += it }
            if (normCountry.isNotEmpty()) {
                clauses += "c.country = ?"
                args += normCountry
            }
            val whereSql = clauses.joinToString(" AND ")
            val list = db.rawQuery(
                "SELECT c.category, COUNT(*) FROM channels c WHERE c.category != '' AND $whereSql GROUP BY c.category",
                args.toTypedArray(),
            ).use { c ->
                buildList {
                    while (c.moveToNext()) {
                        val cat = c.getString(0).orEmpty().trim()
                        if (cat.isNotEmpty()) add(cat to c.getInt(1))
                    }
                }.sortedByDescending { it.second }.take(300)
            }
            if (normCountry.isEmpty()) {
                vodCategoryCache[globalKey] = nowLocked to list
                saveVodMetaPairs("vod_cats_$normType", list)
            } else {
                vodCategoryCache[key] = nowLocked to list
            }
            return list.take(limit)
        }
    }

    fun listSeriesEpisodes(channel: IptvChannel, limit: Int = 600): List<IptvChannel> {
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive()) {
            runCatching { return book.listSeriesEpisodes(channel, limit) }
        }
        val db = readableDatabase
        val enabledWhere = enabledChannelWhere()
        val parsedTarget = M3uParser.parseSeriesEpisode(channel.name)
        val targetShowNorm = VodTaxonomy.normalizeShowKey(parsedTarget?.showTitle ?: channel.name)
        val rawBase = M3uParser.extractSeriesBaseTitle(channel.name)
        val cleanShowTitle = parsedTarget?.showTitle?.takeIf { it.length >= 2 }

        val candidates = ArrayList<IptvChannel>()
        fun runPrefixQuery(prefix: String) {
            val clauses = ArrayList<String>(4)
            val args = ArrayList<String>(6)
            clauses += enabledWhere
            contentTypeClause("series")?.let { clauses += it }
            val low = prefix.trim().lowercase(java.util.Locale.ROOT)
            val upper = low.takeIf { it.isNotEmpty() && it.last() != Char.MAX_VALUE }
                ?.let { it.dropLast(1) + (it.last().code + 1).toChar() }
            if (upper != null) {
                clauses += "c.name >= ? COLLATE NOCASE AND c.name < ? COLLATE NOCASE"
                args += low
                args += upper
            } else {
                val escaped = escapeSqlLikeLiteral(prefix)
                clauses += "c.name LIKE ? ESCAPE '\\' COLLATE NOCASE"
                args += "$escaped%"
            }
            args += (limit * 2).coerceAtLeast(300).toString()
            db.rawQuery(
                "SELECT c.* FROM channels c WHERE ${clauses.joinToString(" AND ")} ORDER BY c.name COLLATE NOCASE ASC LIMIT ?",
                args.toTypedArray(),
            ).use { candidates.addAll(it.mapAll(::readChannel)) }
        }

        if (!rawBase.isNullOrBlank()) {
            runPrefixQuery(rawBase)
        }
        if (candidates.size <= 1 && !cleanShowTitle.isNullOrBlank() && cleanShowTitle != rawBase) {
            runPrefixQuery(cleanShowTitle)
        }
        if (candidates.isEmpty()) {
            return listOf(channel)
        }

        val unique = LinkedHashMap<String, IptvChannel>()
        val scoredList = candidates.filter { ep ->
            val info = M3uParser.parseSeriesEpisode(ep.name)
            val norm = VodTaxonomy.normalizeShowKey(info?.showTitle ?: ep.name)
            norm == targetShowNorm || ep.id == channel.id
        }
        for (ep in scoredList.ifEmpty { listOf(channel) }) {
            val k = VodTaxonomy.normalizeSeriesEpisodeKey(ep)
            val prev = unique[k]
            if (prev == null || VodTaxonomy.vodCandidateScore(ep) > VodTaxonomy.vodCandidateScore(prev)) {
                unique[k] = ep
            }
        }
        return unique.values
            .sortedWith(
                compareBy<IptvChannel>(
                    { M3uParser.parseSeriesEpisode(it.name)?.season ?: 1 },
                    { M3uParser.parseSeriesEpisode(it.name)?.episode ?: Int.MAX_VALUE },
                    { it.name.lowercase(Locale.ROOT) },
                ),
            )
            .take(limit)
    }

    fun findNextSeriesEpisode(channel: IptvChannel): IptvChannel? {
        val episodes = listSeriesEpisodes(channel, limit = 600)
        if (episodes.size <= 1) return null
        val curKey = VodTaxonomy.normalizeSeriesEpisodeKey(channel)
        val idx = episodes.indexOfFirst { it.id == channel.id || VodTaxonomy.normalizeSeriesEpisodeKey(it) == curKey }
        if (idx < 0 || idx + 1 >= episodes.size) return null
        return episodes[idx + 1]
    }

    fun getSeriesDetail(profileId: String, channelId: String): Pair<SeriesDetailResult, Map<String, Pair<Long, Long>>>? {
        val rep = getChannel(channelId) ?: return null
        val parsed = M3uParser.parseSeriesEpisode(rep.name)
        val showTitle = parsed?.showTitle?.takeIf { it.isNotBlank() } ?: rep.name
        val episodes = listSeriesEpisodes(rep, limit = 600)
        val progMap = getVodProgressMap(profileId, episodes.map { it.id }, includeUpNext = true)
        val seasons = java.util.TreeMap<Int, MutableList<IptvChannel>>()
        for (ep in episodes) {
            val s = M3uParser.parseSeriesEpisode(ep.name)?.season ?: 1
            seasons.getOrPut(s) { ArrayList() }.add(ep)
        }
        val inProgOrUpNext = episodes.firstOrNull { ep ->
            val pos = progMap[ep.id]?.first ?: 0L
            pos >= 15_000L || pos == 1L
        }
        val resumeId = inProgOrUpNext?.id ?: episodes.firstOrNull()?.id
        return SeriesDetailResult(
            showTitle = showTitle,
            representative = rep,
            seasons = seasons,
            resumeEpisodeId = resumeId,
            totalEpisodes = episodes.size,
        ) to progMap
    }

    fun listRelatedVodOrChannels(
        channel: IptvChannel,
        limit: Int = 36,
        skipSeriesEpisodes: Boolean = false,
    ): Pair<String, List<IptvChannel>> {
        val db = readableDatabase
        val enabledWhere = enabledChannelWhere()
        fun dedupVodList(raw: List<IptvChannel>): List<IptvChannel> {
            val map = LinkedHashMap<String, IptvChannel>(raw.size)
            for (item in raw) {
                val k = VodTaxonomy.normalizeVodDedupKey(item)
                val prev = map[k]
                if (prev == null || VodTaxonomy.vodCandidateScore(item) > VodTaxonomy.vodCandidateScore(prev)) {
                    map[k] = item
                }
            }
            return map.values.take(limit)
        }
        if (!skipSeriesEpisodes && channel.contentType == "series") {
            val episodes = listSeriesEpisodes(channel, limit = maxOf(limit, 240))
            if (episodes.size > 1) return "episodes" to episodes.take(limit)
        }
        val clauses = ArrayList<String>(4)
        val args = ArrayList<String>(4)
        clauses += enabledWhere
        if (channel.isVod) {
            contentTypeClause(channel.contentType)?.let { clauses += it }
        } else {
            contentTypeClause("live")?.let { clauses += it }
        }
        if (channel.category.isNotBlank()) {
            clauses += "c.category = ?"
            args += channel.category
        } else if (channel.country.isNotBlank()) {
            clauses += "c.country = ?"
            args += channel.country.uppercase(java.util.Locale.ROOT)
        }
        val fetchLim = if (channel.isVod) limit * 3 else limit
        args += fetchLim.toString()
        val items = db.rawQuery(
            "SELECT c.* FROM channels c WHERE ${clauses.joinToString(" AND ")} ORDER BY c.number ASC LIMIT ?",
            args.toTypedArray(),
        ).use { it.mapAll(::readChannel) }
        val finalItems = if (channel.isVod) dedupVodList(items) else items
        return (if (channel.isVod) "similar" else "channels") to finalItems
    }

    fun sampleLiveChannelsForMix(countries: Set<String>? = null, limit: Int = 80): List<IptvChannel> {
        val db = readableDatabase
        val liveWhere = contentTypeClause("live") ?: "1 = 1"
        val enabledWhere = enabledChannelWhere()
        val statsCountries = computeCatalogStats().byCountry
        val candidateCountries = if (!countries.isNullOrEmpty()) {
            val normSet = countries.mapTo(HashSet()) { it.trim().uppercase(Locale.ROOT) }
            val matched = statsCountries.filter { it.first in normSet && it.second > 0 }
            if (matched.isNotEmpty()) matched else normSet.map { it to 50 }
        } else {
            statsCountries.filter { it.second >= 1 }
        }.shuffled().take(16)

        if (candidateCountries.isEmpty()) return emptyList()
        val perCountry = (limit / candidateCountries.size).coerceIn(3, 12)
        val rng = java.util.Random()
        val out = ArrayList<IptvChannel>(limit)
        for ((code, cnt) in candidateCountries) {
            val maxOff = (cnt - perCountry).coerceAtLeast(0)
            val off = if (maxOff > 0) rng.nextInt(maxOff + 1) else 0
            val batch = if (liveCanonReady && !hasDisabledPlaylists()) {
                db.rawQuery(
                    "SELECT c.*, lcm.source_count AS source_count FROM live_canonical_map lcm INNER JOIN channels c ON c.id = lcm.channel_id WHERE lcm.is_primary = 1 AND c.country = ? AND $enabledWhere LIMIT ? OFFSET ?",
                    arrayOf(code, perCountry.toString(), off.toString()),
                ).use { it.mapAll(::readChannel) }
            } else {
                db.rawQuery(
                    "SELECT c.* FROM channels c WHERE $liveWhere AND c.country = ? AND $enabledWhere LIMIT ? OFFSET ?",
                    arrayOf(code, perCountry.toString(), off.toString()),
                ).use { it.mapAll(::readChannel) }
            }
            out.addAll(batch)
        }
        return out.shuffled().take(limit)
    }

    fun listPlaylists(): List<PlaylistEntry> {
        return readableDatabase.rawQuery("SELECT * FROM playlists ORDER BY added_at ASC", null).use { cursor ->
            cursor.mapAll(::readPlaylist)
        }
    }

    private fun readPlaylist(cursor: Cursor): PlaylistEntry {
        val statusCol = cursor.getColumnIndex("status")
        val errCol = cursor.getColumnIndex("last_error")
        val hashCol = cursor.getColumnIndex("content_hash")
        return PlaylistEntry(
            id = cursor.getString(cursor.getColumnIndexOrThrow("id")),
            name = cursor.getString(cursor.getColumnIndexOrThrow("name")),
            url = cursor.getString(cursor.getColumnIndexOrThrow("url")),
            enabled = cursor.getInt(cursor.getColumnIndexOrThrow("enabled")) == 1,
            channelCount = cursor.getInt(cursor.getColumnIndexOrThrow("channel_count")),
            addedAt = cursor.getLong(cursor.getColumnIndexOrThrow("added_at")),
            updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at")),
            status = if (statusCol >= 0) cursor.getString(statusCol).orEmpty().ifBlank { "ok" } else "ok",
            lastError = if (errCol >= 0) cursor.getString(errCol).orEmpty() else "",
            contentHash = if (hashCol >= 0) cursor.getString(hashCol).orEmpty() else "",
        )
    }

    fun getPlaylist(id: String): PlaylistEntry? {
        return readableDatabase.rawQuery("SELECT * FROM playlists WHERE id = ? LIMIT 1", arrayOf(id)).use { cursor ->
            if (cursor.moveToFirst()) readPlaylist(cursor) else null
        }
    }

    private fun normalizePlaylistUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        return runCatching {
            val u = java.net.URI(trimmed)
            val scheme = u.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
            val host = u.host?.lowercase(java.util.Locale.ROOT).orEmpty()
            val port = if (u.port > 0) ":${u.port}" else ""
            val path = (u.rawPath ?: "").trimEnd('/').ifEmpty { "" }
            val query = u.rawQuery?.let { "?$it" }.orEmpty()
            if (scheme.isNotBlank() && host.isNotBlank()) "$scheme://$host$port$path$query" else trimmed
        }.getOrElse { trimmed }
    }

    fun findPlaylistByUrl(rawUrl: String): PlaylistEntry? {
        val norm = normalizePlaylistUrl(rawUrl)
        if (norm.isBlank()) return null
        return listPlaylists().firstOrNull { p ->
            p.url.isNotBlank() && normalizePlaylistUrl(p.url) == norm
        }
    }

    fun findPlaylistByContentHash(hash: String): PlaylistEntry? {
        val clean = hash.trim()
        if (clean.isBlank()) return null
        return listPlaylists().firstOrNull { p ->
            p.contentHash == clean && p.channelCount > 0 && p.status != "error"
        }
    }

    fun findUploadedPlaylistByName(name: String): PlaylistEntry? {
        val clean = name.trim()
        if (clean.isBlank()) return null
        return listPlaylists().firstOrNull { p ->
            p.url.isBlank() && p.name.equals(clean, ignoreCase = true)
        }
    }

    fun savePlaylistRecord(playlist: PlaylistEntry) = synchronized(writeLock) {
        val cv = ContentValues().apply {
            put("id", playlist.id)
            put("name", playlist.name)
            put("url", playlist.url)
            put("enabled", if (playlist.enabled) 1 else 0)
            put("channel_count", playlist.channelCount)
            put("added_at", playlist.addedAt)
            put("updated_at", playlist.updatedAt)
            put("status", playlist.status)
            put("last_error", playlist.lastError)
            put("content_hash", playlist.contentHash)
        }
        writableDatabase.insertWithOnConflict("playlists", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        if (playlist.status == "error") ActivityLog.playlistStatus(playlist.id,playlist.status)
        ActivityLog.event("Playlist","Salvataggio ${ActivityLog.ref(playlist.id)} · ${playlist.channelCount} canali")
        invalidateCatalogCache()
    }

    fun updatePlaylistStatus(id: String, status: String, lastError: String) = synchronized(writeLock) {
        ActivityLog.playlistStatus(id,status)
        val cv = ContentValues().apply {
            put("status", status)
            put("last_error", lastError)
            put("updated_at", System.currentTimeMillis() / 1000)
        }
        writableDatabase.update("playlists", cv, "id = ?", arrayOf(id))
    }

    fun clearPlaylistWarnForChannel(channelId: String) {
        val warnIds = readableDatabase.rawQuery(
            """
            SELECT DISTINCT p.id FROM playlists p
            WHERE p.status = 'warn' AND (
                p.id IN (SELECT pc.playlist_id FROM playlist_channels pc WHERE pc.channel_id = ?)
                OR p.id IN (SELECT c.playlist_id FROM channels c WHERE c.id = ?)
            )
            """.trimIndent(),
            arrayOf(channelId, channelId),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getString(0))
            }
        }
        if (warnIds.isEmpty()) return
        val now = System.currentTimeMillis() / 1000
        synchronized(writeLock) {
            val db = writableDatabase
            for (plId in warnIds) {
                db.execSQL(
                    "UPDATE playlists SET status = 'ok', last_error = '', updated_at = ? WHERE id = ? AND status = 'warn'",
                    arrayOf(now, plId),
                )
            }
        }
    }

    fun countPlaylistChannelLinks(playlistId: String): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM playlist_channels WHERE playlist_id = ?",
            arrayOf(playlistId),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun sampleChannelsForPlaylist(playlistId: String, limit: Int = 20): List<IptvChannel> {
        val db = readableDatabase
        val bounds = db.rawQuery(
            "SELECT MIN(position), MAX(position) FROM playlist_channels WHERE playlist_id = ?",
            arrayOf(playlistId),
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0) && !c.isNull(1)) {
                c.getLong(0) to c.getLong(1)
            } else {
                null
            }
        }

        val target = limit.coerceIn(1, 24)
        val sampleCount = (target * 2).coerceAtMost(40)
        val out = ArrayList<IptvChannel>(sampleCount)
        val seenIds = HashSet<String>()
        if (bounds != null) {
            val (minPos, maxPos) = bounds
            val span = (maxPos - minPos).coerceAtLeast(0L)
            val positions = LinkedHashSet<Long>(sampleCount)
            for (d in listOf(0L, 1L, 2L, 5L, 15L)) {
                positions += (minPos + d).coerceAtMost(maxPos)
            }
            for (i in 0 until sampleCount) {
                val pos = if (sampleCount <= 1 || span == 0L) minPos else minPos + (i.toLong() * span / (sampleCount - 1).toLong())
                positions += pos
            }
            for (pos in positions) {
                db.rawQuery(
                    """
                    SELECT c.* FROM playlist_channels pc
                    JOIN channels c ON c.id = pc.channel_id
                    WHERE pc.playlist_id = ? AND pc.position >= ?
                    ORDER BY pc.position ASC
                    LIMIT 1
                    """.trimIndent(),
                    arrayOf(playlistId, pos.toString()),
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        val ch = readChannel(cursor)
                        if (seenIds.add(ch.id)) out += ch
                    }
                }
            }
        } else {
            db.rawQuery(
                "SELECT * FROM channels WHERE playlist_id = ? LIMIT ?",
                arrayOf(playlistId, sampleCount.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val ch = readChannel(cursor)
                    if (seenIds.add(ch.id)) out += ch
                }
            }
        }
        if (out.isEmpty()) return emptyList()
        fun isVodLike(ch: IptvChannel): Boolean {
            val raw = ch.url.lowercase(java.util.Locale.ROOT)
            val path = raw.substringBefore('?')
            return ch.isVod ||
                path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".avi") ||
                path.endsWith(".mov") || path.endsWith(".m4v") ||
                raw.contains("/movie/") || raw.contains("/series/")
        }
        fun isImageAsset(ch: IptvChannel): Boolean {
            val path = ch.url.lowercase(java.util.Locale.ROOT).substringBefore('?')
            return path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp")
        }
        val cleanLive = out.filter { ch ->
            !isImageAsset(ch) && !isVodLike(ch) &&
                !ch.name.contains("[Not 24/7]", ignoreCase = true) &&
                !ch.name.contains("[Geo-blocked]", ignoreCase = true)
        }
        val flaggedLive = out.filter { ch ->
            !isImageAsset(ch) && !isVodLike(ch) &&
                (ch.name.contains("[Not 24/7]", ignoreCase = true) || ch.name.contains("[Geo-blocked]", ignoreCase = true))
        }
        val vodSamples = out.filter { !isImageAsset(it) && isVodLike(it) }
        val pool = ArrayList<IptvChannel>(target)
        pool.addAll(cleanLive.take((target - minOf(4, vodSamples.size)).coerceAtLeast(1)))
        pool.addAll(vodSamples.take(4))
        if (pool.size < target) {
            for (ch in cleanLive + flaggedLive + vodSamples) {
                if (pool.size >= target) break
                if (ch !in pool) pool += ch
            }
        }
        if (pool.isEmpty()) pool.addAll(out)
        val distinctHostFirst = ArrayList<IptvChannel>(pool.size)
        val remainder = ArrayList<IptvChannel>(pool.size)
        val seenHosts = HashSet<String>()
        for (ch in pool) {
            val host = runCatching { java.net.URI(ch.url.trim()).host?.lowercase(java.util.Locale.ROOT) }.getOrNull().orEmpty()
            if (host.isNotBlank() && seenHosts.add(host)) {
                distinctHostFirst += ch
            } else {
                remainder += ch
            }
        }
        return (distinctHostFirst + remainder).take(target)
    }

    private fun computeSampleOffsets(total: Int, count: Int): List<Int> {
        if (total <= 0) return emptyList()
        val desired = count.coerceAtMost(total)
        if (desired <= 1) return listOf(0)
        val step = (total - 1).coerceAtLeast(1)
        val offsets = LinkedHashSet<Int>(desired)
        for (i in 0 until desired) {
            offsets += (i.toLong() * step.toLong() / (desired - 1).toLong()).toInt()
        }
        return offsets.toList()
    }

    fun togglePlaylist(id: String, enabled: Boolean) = synchronized(writeLock) {
        val cv = ContentValues().apply {
            put("enabled", if (enabled) 1 else 0)
            put("updated_at", System.currentTimeMillis() / 1000)
        }
        val changed = writableDatabase.update("playlists", cv, "id = ?", arrayOf(id))
        ActivityLog.event("Playlist","${if(enabled) "Attivazione" else "Disattivazione"} ${ActivityLog.ref(id)} · $changed modificate",if(changed>0) "OK" else "WARN")
        invalidateCatalogCache()
    }

    data class DeduplicateResult(
        val removedCount: Int,
        val removedNames: List<String>,
        val remainingCount: Int,
    )

    fun deletePlaylist(id: String, skipOrphanScan: Boolean = false) {
        return ActivityLog.trace("Catalogo", "Eliminazione playlist ${ActivityLog.ref(id)}") { deletePlaylistImpl(id,skipOrphanScan) }
    }

    private fun deletePlaylistImpl(id: String, skipOrphanScan: Boolean = false) {
        while (true) {
            val deleted = synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.execSQL(
                        """
                        DELETE FROM playlist_channels
                        WHERE rowid IN (
                            SELECT rowid FROM playlist_channels
                            WHERE playlist_id = ?
                            LIMIT 25000
                        )
                        """.trimIndent(),
                        arrayOf(id),
                    )
                    val changes = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong().toInt() }
                    db.setTransactionSuccessful()
                    changes
                } finally {
                    db.endTransaction()
                }
            }
            if (deleted < 25_000) break
            try {
                Thread.sleep(5L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("playlists", "id = ?", arrayOf(id))
                db.delete("provider_accounts", "playlist_id = ?", arrayOf(id))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        providerAccountByPlaylistCache.remove(id)
        if (!skipOrphanScan) {
            var anyDeleted = false
            while (true) {
                val deletedChunk = synchronized(writeLock) {
                    val db = writableDatabase
                    db.beginTransaction()
                    try {
                        db.execSQL(
                            """
                            DELETE FROM channels
                            WHERE id IN (
                                SELECT c.id FROM channels c
                                WHERE c.playlist_id = ?
                                  AND NOT EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = c.id)
                                  AND NOT EXISTS (SELECT 1 FROM profile_library pl WHERE pl.item_id = c.id AND pl.favorite = 1)
                                LIMIT 2000
                            )
                            """.trimIndent(),
                            arrayOf(id),
                        )
                        val changes = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong().toInt() }
                        db.setTransactionSuccessful()
                        changes
                    } finally {
                        db.endTransaction()
                    }
                }
                if (deletedChunk > 0) anyDeleted = true
                if (deletedChunk < 2_000) break
                runCatching { Thread.sleep(15L) }
            }
            while (true) {
                val updatedChunk = synchronized(writeLock) {
                    val db = writableDatabase
                    db.beginTransaction()
                    try {
                        db.execSQL(
                            """
                            UPDATE channels
                            SET playlist_id = (SELECT pc.playlist_id FROM playlist_channels pc WHERE pc.channel_id = channels.id LIMIT 1)
                            WHERE id IN (
                                SELECT c.id FROM channels c
                                WHERE c.playlist_id = ?
                                  AND EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = c.id)
                                LIMIT 2000
                            )
                            """.trimIndent(),
                            arrayOf(id),
                        )
                        val changes = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong().toInt() }
                        db.setTransactionSuccessful()
                        changes
                    } finally {
                        db.endTransaction()
                    }
                }
                if (updatedChunk > 0) ActivityLog.event("Spostamento","Riassegnati $updatedChunk canali da ${ActivityLog.ref(id)}")
                if (updatedChunk < 2_000) break
                runCatching { Thread.sleep(15L) }
            }
            if (anyDeleted) {
                synchronized(writeLock) {
                    resetSearchIndexLocked(writableDatabase)
                }
            }
        }
        invalidateCatalogCache()
    }

    private fun samplePlaylistChannelIds(playlistId: String): List<String> {
        val db = readableDatabase
        val out = LinkedHashSet<String>(120)
        db.rawQuery(
            "SELECT channel_id FROM playlist_channels WHERE playlist_id = ? ORDER BY position ASC LIMIT 60",
            arrayOf(playlistId),
        ).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        db.rawQuery(
            "SELECT channel_id FROM playlist_channels WHERE playlist_id = ? ORDER BY position DESC LIMIT 60",
            arrayOf(playlistId),
        ).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out.toList()
    }

    private fun countSharedChannelIds(playlistId: String, channelIds: List<String>): Int {
        if (channelIds.isEmpty()) return 0
        val db = readableDatabase
        var total = 0
        for (chunk in channelIds.chunked(120)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = (listOf(playlistId) + chunk).toTypedArray()
            total += db.rawQuery(
                "SELECT COUNT(*) FROM playlist_channels WHERE playlist_id = ? AND channel_id IN ($placeholders)",
                args,
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }
        return total
    }

    fun deduplicatePlaylists(fastOnly: Boolean = false): DeduplicateResult {
        return ActivityLog.trace("Catalogo", "Confronto playlist") { deduplicatePlaylistsImpl(fastOnly) }
    }

    private fun deduplicatePlaylistsImpl(fastOnly: Boolean = false): DeduplicateResult {
        val all = listPlaylists().filter { it.status != "importing" }
        val rankComparator = compareByDescending<PlaylistEntry> { it.enabled }
            .thenByDescending { it.status == "ok" }
            .thenByDescending { it.channelCount }
            .thenBy { it.addedAt }

        val toRemove = LinkedHashMap<String, PlaylistEntry>()

        // Pass 1: exact normalized remote URL duplicates
        all.filter { it.url.isNotBlank() }
            .groupBy { normalizePlaylistUrl(it.url) }
            .values
            .forEach { group ->
                if (group.size > 1) {
                    val sorted = group.sortedWith(rankComparator)
                    sorted.drop(1).forEach { toRemove[it.id] = it }
                }
            }

        // Pass 2: exact file contentHash duplicates
        all.filter { it.id !in toRemove && it.contentHash.isNotBlank() && it.channelCount > 0 }
            .groupBy { it.contentHash }
            .values
            .forEach { group ->
                if (group.size > 1) {
                    val sorted = group.sortedWith(rankComparator)
                    sorted.drop(1).forEach { toRemove[it.id] = it }
                }
            }

        // Pass 3: uploaded files without contentHash whose channels are >= 98% covered by a kept playlist
        if (!fastOnly) {
            val keptUploaded = mutableListOf<PlaylistEntry>()
            val candidates = all
                .filter { it.id !in toRemove && it.url.isBlank() && it.contentHash.isBlank() && it.channelCount > 0 }
                .sortedWith(rankComparator)
            var overlapChecks = 0
            for (cand in candidates) {
                if (overlapChecks >= 2_000) break
                var isDup = false
                val eligibleParents = keptUploaded.filter { it.channelCount >= cand.channelCount }
                if (eligibleParents.isNotEmpty()) {
                    val sample = samplePlaylistChannelIds(cand.id)
                    if (sample.size >= 10) {
                        val threshold = (sample.size * 0.98).toInt().coerceAtLeast(1)
                        for (parent in eligibleParents) {
                            overlapChecks++
                            if (countSharedChannelIds(parent.id, sample) >= threshold) {
                                isDup = true
                                break
                            }
                            if (overlapChecks >= 2_000) break
                        }
                    }
                }
                if (isDup) {
                    toRemove[cand.id] = cand
                } else {
                    keptUploaded += cand
                }
            }
        }

        val removedNames = mutableListOf<String>()
        for (dup in toRemove.values) {
            deletePlaylist(dup.id, skipOrphanScan = true)
            removedNames += dup.name.ifBlank { dup.id }
        }
        return DeduplicateResult(
            removedCount = removedNames.size,
            removedNames = removedNames,
            remainingCount = listPlaylists().size,
        )
    }

    fun reclassifyChannelCountries(): Int {
        return ActivityLog.trace("Catalogo", "Riorganizzazione paesi") { reclassifyChannelCountriesImpl() }
    }

    private fun reclassifyChannelCountriesImpl(): Int {
        var cursorRowId = 0L
        var totalUpdated = 0
        while (true) {
            val (nextRowId, updated) = reclassifyBatchAfterRowId(cursorRowId, limit = 5000)
            totalUpdated += updated
            if (nextRowId <= cursorRowId) break
            cursorRowId = nextRowId
        }
        invalidateCatalogCache()
        return totalUpdated
    }

    /**
     * Keyset-paginated country classification in small transactions so multi-million-row
     * imports categorize smoothly with bounded memory and without locking readers.
     */
    fun reclassifyBatchAfterRowId(afterRowId: Long, limit: Int = 5000): Pair<Long, Int> = synchronized(writeLock) {
        var maxSeenRowId = afterRowId
        val updates = ArrayList<Pair<String, String>>(256)
        readableDatabase.rawQuery(
            "SELECT rowid, id, name, category, country, url, tvg_id FROM channels WHERE rowid > ? ORDER BY rowid ASC LIMIT ?",
            arrayOf(afterRowId.toString(), limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val rid = c.getLong(0)
                if (rid > maxSeenRowId) maxSeenRowId = rid
                val id = c.getString(1) ?: continue
                val name = c.getString(2).orEmpty()
                val category = c.getString(3).orEmpty()
                val existingCountry = c.getString(4).orEmpty().trim()
                val url = c.getString(5).orEmpty()
                val tvgId = c.getString(6).orEmpty()
                val inferred = M3uParser.inferCountryForExisting(
                    tvgId = tvgId,
                    group = category,
                    name = name,
                    url = url,
                )
                val nextCountry = when {
                    inferred.isNotBlank() -> inferred
                    existingCountry.isNotBlank() &&
                        M3uParser.isTypedStreamPathUrl(url) &&
                        M3uParser.extractHostCcTldRaw(url) == existingCountry -> ""
                    else -> existingCountry
                }
                if (nextCountry != existingCountry) {
                    updates += id to nextCountry
                }
            }
        }
        if (updates.isNotEmpty()) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.compileStatement("UPDATE channels SET country = ? WHERE id = ?").use { stmt ->
                    updates.forEach { (id, country) ->
                        stmt.clearBindings()
                        stmt.bindString(1, country)
                        stmt.bindString(2, id)
                        stmt.executeUpdateDelete()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        return@synchronized maxSeenRowId to updates.size
    }

    fun preparePlaylistImport(playlist: PlaylistEntry): Pair<Long, Int> {
        synchronized(writeLock) {
            savePlaylistRecord(
                playlist.copy(
                    status = "importing",
                    lastError = "Preparazione importazione…",
                    updatedAt = System.currentTimeMillis() / 1000,
                ),
            )
        }
        // Delete existing links in bounded 5k-row chunks so concurrent readers/writers never stall on writeLock.
        var deletedTotal = 0
        while (true) {
            val deleted = synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.execSQL(
                        """
                        DELETE FROM playlist_channels
                        WHERE rowid IN (
                            SELECT rowid FROM playlist_channels
                            WHERE playlist_id = ?
                            LIMIT 5000
                        )
                        """.trimIndent(),
                        arrayOf(playlist.id),
                    )
                    val changes = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong().toInt() }
                    db.setTransactionSuccessful()
                    changes
                } finally {
                    db.endTransaction()
                }
            }
            deletedTotal += deleted
            if (deleted > 0) ActivityLog.progress("Playlist",playlist.id,"Preparazione ${ActivityLog.ref(playlist.id)} · $deletedTotal collegamenti rimossi")
            if (deleted < 5_000) break
            try {
                Thread.sleep(10L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return synchronized(writeLock) {
            val db = writableDatabase
            val maxRowId = db.rawQuery("SELECT COALESCE(MAX(rowid), 0) FROM channels", null).use {
                if (it.moveToFirst()) it.getLong(0) else 0L
            }
            val nextNumber = db.rawQuery("SELECT COALESCE(MAX(number), 0) + 1 FROM channels", null).use {
                if (it.moveToFirst()) it.getInt(0).coerceAtLeast(1) else 1
            }
            maxRowId to nextNumber
        }
    }

    // A direct refresh keeps the existing associations until the new set is complete.
    fun beginRefresh(): Int = synchronized(writeLock) {
        val db = writableDatabase
        db.execSQL("DROP TABLE IF EXISTS refresh_links")
        db.execSQL("""CREATE TABLE refresh_links(playlist_id TEXT NOT NULL, channel_id TEXT PRIMARY KEY,
            position INTEGER NOT NULL) WITHOUT ROWID""")
        db.compileStatement("SELECT COALESCE(MAX(number),0)+1 FROM channels").use { it.simpleQueryForLong().toInt() }
    }

    fun publishRefresh(old: PlaylistEntry, fingerprint: String): Int = synchronized(writeLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            check(getPlaylist(old.id) == old) { "Playlist modificata durante il refresh" }
            val n = db.compileStatement("SELECT COUNT(*) FROM refresh_links").use { it.simpleQueryForLong().toInt() }
            check(n > 0)
            if (old.status != "importing") db.execSQL("""DELETE FROM playlist_channels WHERE playlist_id=? AND NOT EXISTS
                (SELECT 1 FROM refresh_links r WHERE r.channel_id=playlist_channels.channel_id)""",arrayOf(old.id))
            db.execSQL("""INSERT OR REPLACE INTO playlist_channels(playlist_id,channel_id,position)
                SELECT r.playlist_id,r.channel_id,r.position FROM refresh_links r
                LEFT JOIN playlist_channels p ON p.playlist_id=r.playlist_id AND p.channel_id=r.channel_id
                WHERE p.position IS NULL OR p.position!=r.position""")
            val published = if (old.status == "importing") countPlaylistChannelLinks(old.id) else n
            check(published >= n)
            ActivityLog.event("Spostamento","Pubblicazione ${ActivityLog.ref(old.id)} · ${old.channelCount} → $published collegamenti")
            db.execSQL("UPDATE playlists SET channel_count=?,content_hash=? WHERE id=?", arrayOf(published,fingerprint,old.id))
            db.setTransactionSuccessful()
            published
        } finally {
            db.endTransaction()
        }
    }

    fun endRefresh() = synchronized(writeLock) { writableDatabase.execSQL("DROP TABLE IF EXISTS refresh_links") }

    fun upsertChannelBatch(
        playlistId: String,
        batch: List<IptvChannel>,
        startPosition: Int,
        startNumber: Int,
        fastMode: Boolean = false,
        stageRefresh: Boolean = false,
    ): Pair<Int, Int> {
        if (batch.isEmpty()) return 0 to startNumber
        var nextNumber = startNumber.coerceAtLeast(1)
        var linked = 0
        var chunkStartPos = startPosition
        val linkTable = if (stageRefresh) "refresh_links" else "playlist_channels"
        val chunks = batch.chunked(if (fastMode) 500 else 300)
        for ((chunkIndex, chunk) in chunks.withIndex()) {
            timedWriteLock("upsertChannelBatch") {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    db.compileStatement(
                        """
                        INSERT OR IGNORE INTO channels
                        (id, name, url, logo, category, language, country, tvg_id, quality, number, added_at, playlist_id, content_type)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { insertCh ->
                        db.compileStatement(
                            """
                            UPDATE channels SET
                                logo = CASE WHEN (logo IS NULL OR logo = '') AND ? IS NOT NULL THEN ? ELSE logo END,
                                category = CASE WHEN (category = '' OR LOWER(category) = 'general') AND ? != '' AND LOWER(?) != 'general' THEN ? ELSE category END,
                                language = CASE WHEN language = '' AND ? != '' THEN ? ELSE language END,
                                country = CASE WHEN country = '' AND ? != '' THEN ? ELSE country END,
                                tvg_id = CASE WHEN tvg_id = '' AND ? != '' THEN ? ELSE tvg_id END,
                                quality = CASE WHEN quality = '' AND ? != '' THEN ? ELSE quality END
                            WHERE id = ?
                              AND ((logo IS NULL OR logo = '') OR country = '' OR tvg_id = '' OR category = '' OR LOWER(category) = 'general' OR language = '' OR quality = '')
                            """.trimIndent(),
                        ).use { updateExisting ->
                            db.compileStatement(
                                "INSERT OR IGNORE INTO $linkTable(playlist_id, channel_id, position) VALUES (?, ?, ?)",
                            ).use { insertLink ->
                                chunk.forEachIndexed { idx, channel ->
                                    if (vodCanonReady && channel.isVod) {
                                        val vodKey = VodTaxonomy.normalizeVodDedupKey(channel)
                                        val existingCnt = vodCanonicalSourceCountCached(db, vodKey)
                                        if (existingCnt >= MAX_VOD_SOURCES_PER_TITLE) {
                                            return@forEachIndexed
                                        }
                                    }
                                    val cleanLogo = channel.logo?.takeIf { it.isNotBlank() }
                                    insertCh.clearBindings()
                                    insertCh.bindString(1, channel.id)
                                    insertCh.bindString(2, channel.name)
                                    insertCh.bindString(3, channel.url)
                                    if (cleanLogo != null) insertCh.bindString(4, cleanLogo) else insertCh.bindNull(4)
                                    insertCh.bindString(5, channel.category)
                                    insertCh.bindString(6, channel.language)
                                    insertCh.bindString(7, channel.country)
                                    insertCh.bindString(8, channel.tvgId)
                                    insertCh.bindString(9, channel.quality)
                                    insertCh.bindLong(10, nextNumber.toLong())
                                    insertCh.bindLong(11, channel.addedAt)
                                    insertCh.bindString(12, playlistId)
                                    insertCh.bindString(13, channel.contentType.ifBlank { "live" })
                                    val rowId = insertCh.executeInsert()
                                    if (rowId != -1L) {
                                        nextNumber++
                                    } else if (
                                        cleanLogo != null ||
                                        channel.country.isNotBlank() ||
                                        channel.tvgId.isNotBlank() ||
                                        (channel.category.isNotBlank() && !channel.category.equals(M3uParser.GENERAL_CATEGORY, true))
                                    ) {
                                        updateExisting.clearBindings()
                                        if (cleanLogo != null) {
                                            updateExisting.bindString(1, cleanLogo)
                                            updateExisting.bindString(2, cleanLogo)
                                        } else {
                                            updateExisting.bindNull(1)
                                            updateExisting.bindNull(2)
                                        }
                                        updateExisting.bindString(3, channel.category)
                                        updateExisting.bindString(4, channel.category)
                                        updateExisting.bindString(5, channel.category)
                                        updateExisting.bindString(6, channel.language)
                                        updateExisting.bindString(7, channel.language)
                                        updateExisting.bindString(8, channel.country)
                                        updateExisting.bindString(9, channel.country)
                                        updateExisting.bindString(10, channel.tvgId)
                                        updateExisting.bindString(11, channel.tvgId)
                                        updateExisting.bindString(12, channel.quality)
                                        updateExisting.bindString(13, channel.quality)
                                        updateExisting.bindString(14, channel.id)
                                        updateExisting.executeUpdateDelete()
                                    }

                                    insertLink.clearBindings()
                                    insertLink.bindString(1, playlistId)
                                    insertLink.bindString(2, channel.id)
                                    insertLink.bindLong(3, (chunkStartPos + idx).toLong())
                                    insertLink.execute()
                                    linked++
                                }
                            }
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            chunkStartPos += chunk.size
            if (chunkIndex < chunks.lastIndex) {
                try {
                    Thread.sleep(15L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        ActivityLog.progress("Import",playlistId,"${ActivityLog.ref(playlistId)} · ${startPosition + linked} canali · ${if(stageRefresh) "preparazione collegamenti" else "integrazione"}")
        harvestXtreamAccountsFromChannels(batch, playlistId)
        val book = UnifiedBookStore.get(appContext)
        if (book.isActive() || book.isReady()) {
            runCatching { book.ingestChannelsBatch(batch, playlistId) }
        }
        return linked to nextNumber
    }

    fun updatePlaylistImportProgress(playlistId: String, importedCount: Int, statusMessage: String) = synchronized(writeLock) {
        val cv = ContentValues().apply {
            put("channel_count", importedCount)
            put("status", "importing")
            put("last_error", statusMessage)
            put("updated_at", System.currentTimeMillis() / 1000)
        }
        writableDatabase.update("playlists", cv, "id = ?", arrayOf(playlistId))
    }

    fun finalizePlaylistImport(
        playlistId: String,
        totalChannels: Int,
        status: String,
        lastError: String,
        cleanupOrphans: Boolean = false,
    ) = synchronized(writeLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (cleanupOrphans) {
                val deletedOrphans = db.delete(
                    "channels",
                    "playlist_id = ? AND NOT EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = channels.id)",
                    arrayOf(playlistId),
                )
                if (deletedOrphans > 0) resetSearchIndexLocked(db)
                db.execSQL(
                    """
                    UPDATE channels
                    SET playlist_id = (
                        SELECT pc.playlist_id FROM playlist_channels pc WHERE pc.channel_id = channels.id LIMIT 1
                    )
                    WHERE playlist_id = ?
                      AND EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = channels.id)
                      AND NOT EXISTS (
                          SELECT 1 FROM playlist_channels pc2
                          WHERE pc2.channel_id = channels.id AND pc2.playlist_id = ?
                      )
                    """.trimIndent(),
                    arrayOf(playlistId, playlistId),
                )
            }
            val cv = ContentValues().apply {
                put("channel_count", totalChannels)
                put("status", status)
                put("last_error", lastError)
                put("updated_at", System.currentTimeMillis() / 1000)
            }
            db.update("playlists", cv, "id = ?", arrayOf(playlistId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateCatalogCache()
        }
        ActivityLog.playlistStatus(playlistId,status,totalChannels)
    }

    private data class ExistingChannelMeta(
        val number: Int,
        val logo: String?,
        val category: String,
        val language: String,
        val country: String,
        val tvgId: String,
        val quality: String,
        val playlistId: String,
        val contentType: String,
    )

    fun addChannelsForPlaylist(playlist: PlaylistEntry, channels: List<IptvChannel>) = synchronized(writeLock) {
        ActivityLog.event("Playlist","Aggiunta ${channels.size} canali · ${ActivityLog.ref(playlist.id)}")
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingMeta = HashMap<String, ExistingChannelMeta>(16_384)
            db.rawQuery(
                "SELECT id, number, logo, category, language, country, tvg_id, quality, playlist_id, content_type FROM channels",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    existingMeta[c.getString(0)] = ExistingChannelMeta(
                        number = c.getInt(1),
                        logo = c.getString(2),
                        category = c.getString(3).orEmpty(),
                        language = c.getString(4).orEmpty(),
                        country = c.getString(5).orEmpty(),
                        tvgId = c.getString(6).orEmpty(),
                        quality = c.getString(7).orEmpty(),
                        playlistId = c.getString(8).orEmpty(),
                        contentType = c.getString(9).orEmpty(),
                    )
                }
            }

            db.delete("playlist_channels", "playlist_id = ?", arrayOf(playlist.id))

            db.compileStatement(
                """
                INSERT OR REPLACE INTO channels
                (id, name, url, logo, category, language, country, tvg_id, quality, number, added_at, playlist_id, content_type)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { upsertChannel ->
                db.compileStatement(
                    "INSERT OR REPLACE INTO playlist_channels(playlist_id, channel_id, position) VALUES (?, ?, ?)",
                ).use { insertLink ->
                    channels.forEachIndexed { idx, channel ->
                        val prev = existingMeta[channel.id]
                        val resolvedLogo = channel.logo?.takeIf { it.isNotBlank() } ?: prev?.logo
                        val resolvedCategory =
                            if (channel.category != M3uParser.GENERAL_CATEGORY && channel.category.isNotBlank()) {
                                channel.category
                            } else {
                                prev?.category?.takeIf { it.isNotBlank() } ?: channel.category
                            }
                        val resolvedLang = channel.language.ifBlank { prev?.language.orEmpty() }
                        val resolvedCountry = channel.country.ifBlank { prev?.country.orEmpty() }
                        val resolvedTvgId = channel.tvgId.ifBlank { prev?.tvgId.orEmpty() }
                        val resolvedQuality = channel.quality.ifBlank { prev?.quality.orEmpty() }
                        val resolvedNumber = prev?.number ?: 0
                        val resolvedType = prev?.contentType?.takeIf { it.isNotBlank() }
                            ?: channel.contentType.takeIf { it.isNotBlank() }
                            ?: M3uParser.inferContentType(channel.url, channel.name)

                        upsertChannel.clearBindings()
                        upsertChannel.bindString(1, channel.id)
                        upsertChannel.bindString(2, channel.name)
                        upsertChannel.bindString(3, channel.url)
                        if (resolvedLogo != null) upsertChannel.bindString(4, resolvedLogo) else upsertChannel.bindNull(4)
                        upsertChannel.bindString(5, resolvedCategory)
                        upsertChannel.bindString(6, resolvedLang)
                        upsertChannel.bindString(7, resolvedCountry)
                        upsertChannel.bindString(8, resolvedTvgId)
                        upsertChannel.bindString(9, resolvedQuality)
                        upsertChannel.bindLong(10, resolvedNumber.toLong())
                        upsertChannel.bindLong(11, channel.addedAt)
                        upsertChannel.bindString(12, playlist.id)
                        upsertChannel.bindString(13, resolvedType)
                        upsertChannel.executeInsert()

                        insertLink.clearBindings()
                        insertLink.bindString(1, playlist.id)
                        insertLink.bindString(2, channel.id)
                        insertLink.bindLong(3, idx.toLong())
                        insertLink.executeInsert()
                    }
                }
            }

            db.delete(
                "channels",
                "playlist_id = ? AND NOT EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = channels.id)",
                arrayOf(playlist.id),
            )
            db.execSQL(
                """
                UPDATE channels
                SET playlist_id = (
                    SELECT pc.playlist_id FROM playlist_channels pc WHERE pc.channel_id = channels.id LIMIT 1
                )
                WHERE playlist_id = ?
                  AND EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = channels.id)
                  AND NOT EXISTS (
                      SELECT 1 FROM playlist_channels pc2
                      WHERE pc2.channel_id = channels.id AND pc2.playlist_id = ?
                  )
                """.trimIndent(),
                arrayOf(playlist.id, playlist.id),
            )

            savePlaylistRecord(playlist.copy(channelCount = channels.size, updatedAt = System.currentTimeMillis() / 1000))
            reindexChannels(db)
            resetSearchIndexLocked(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateCatalogCache()
        }
    }

    private fun reindexChannels(db: SQLiteDatabase) {
        ActivityLog.event("Catalogo","Rinumerazione canali")
        val cursor = db.rawQuery(
            """
            SELECT id FROM channels
            ORDER BY CASE WHEN number > 0 THEN 0 ELSE 1 END ASC, number ASC, added_at ASC, rowid ASC
            """.trimIndent(),
            null,
        )
        val ids = ArrayList<String>(cursor.count.coerceAtLeast(16))
        cursor.use {
            while (it.moveToNext()) ids.add(it.getString(0))
        }
        db.compileStatement("UPDATE channels SET number = ? WHERE id = ?").use { stmt ->
            ids.forEachIndexed { index, id ->
                stmt.clearBindings()
                stmt.bindLong(1, (index + 1).toLong())
                stmt.bindString(2, id)
                stmt.executeUpdateDelete()
            }
        }
    }

    /* ------------------------------------------------------------------ */
    /* Diagnostics (14-day retention)                                      */
    /* ------------------------------------------------------------------ */

    fun insertDiagnosticLogs(events: List<DiagnosticLogInput>): Int {
        if (events.isEmpty()) return 0
        synchronized(writeLock) {
            val db = writableDatabase
            var inserted = 0
            db.beginTransaction()
            try {
                db.compileStatement(
                    """
                    SELECT 1 FROM diagnostic_logs
                    WHERE ts_ms = ? AND code = ? AND device_id = ? AND channel_id = ?
                    LIMIT 1
                    """.trimIndent(),
                ).use { checkDup ->
                    db.compileStatement(
                        """
                        INSERT INTO diagnostic_logs(
                            ts_ms, source, severity, code, device_id, device_name, app_version,
                            client_ip, channel_id, channel_name, playback_mode, relay_key,
                            stream_url, message, details_json
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """.trimIndent(),
                    ).use { stmt ->
                        for (ev in events) {
                            val codeClean = ev.code.trim().take(64)
                            if (codeClean.isEmpty()) continue
                            val devClean = ev.deviceId.trim().take(96)
                            val chClean = ev.channelId.trim().take(96)
                            val dedupKey = "${ev.tsMs}|$devClean|$codeClean|$chClean"
                            val seenInMem = synchronized(recentDiagKeysLock) {
                                val isSlowDup = if (codeClean == "TV_SEG_SLOW") {
                                    val slowKey = "$devClean|$chClean"
                                    val prevTs = recentSegSlowByDevCh[slowKey]
                                    if (prevTs != null && (ev.tsMs - prevTs) in 0L..89_999L) {
                                        true
                                    } else {
                                        recentSegSlowByDevCh[slowKey] = ev.tsMs
                                        false
                                    }
                                } else {
                                    false
                                }
                                if (isSlowDup || recentDiagKeys.containsKey(dedupKey)) {
                                    true
                                } else {
                                    recentDiagKeys[dedupKey] = ev.tsMs
                                    false
                                }
                            }
                            if (seenInMem) continue
                            val dupInDb = runCatching {
                                checkDup.clearBindings()
                                checkDup.bindLong(1, ev.tsMs)
                                checkDup.bindString(2, codeClean)
                                checkDup.bindString(3, devClean)
                                checkDup.bindString(4, chClean)
                                checkDup.simpleQueryForString()
                                true
                            }.getOrDefault(false)
                            if (dupInDb) continue

                            stmt.clearBindings()
                            stmt.bindLong(1, ev.tsMs)
                            stmt.bindString(2, ev.source.trim().ifBlank { "tv" }.take(24))
                            stmt.bindString(3, ev.severity.trim().ifBlank { "warn" }.lowercase().take(16))
                            stmt.bindString(4, codeClean)
                            stmt.bindString(5, devClean)
                            stmt.bindString(6, ev.deviceName.trim().take(96))
                            stmt.bindString(7, ev.appVersion.trim().take(32))
                            stmt.bindString(8, ev.clientIp.trim().take(64))
                            stmt.bindString(9, chClean)
                            stmt.bindString(10, ev.channelName.trim().take(160))
                            stmt.bindString(11, ev.playbackMode.trim().take(24))
                            stmt.bindString(12, ev.relayKey.trim().take(64))
                            stmt.bindString(13, ev.streamUrl.trim().take(512))
                            stmt.bindString(14, ev.message.trim().take(500))
                            stmt.bindString(15, ev.detailsJson.ifBlank { "{}" }.take(4096))
                            stmt.executeInsert()
                            inserted += 1
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return inserted
        }
    }

    fun pruneOldDiagnosticLogs(retentionDays: Int = DIAGNOSTIC_RETENTION_DAYS): Int {
        val safeDays = retentionDays.coerceAtLeast(1).toLong()
        val cutoffMs = System.currentTimeMillis() - safeDays * 86_400_000L
        synchronized(writeLock) {
            val db = writableDatabase
            var deleted = db.delete("diagnostic_logs", "ts_ms < ?", arrayOf(cutoffMs.toString()))
            val total = db.rawQuery("SELECT COUNT(*) FROM diagnostic_logs", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (total > DIAGNOSTIC_MAX_ROWS) {
                val excess = total - DIAGNOSTIC_MAX_ROWS
                db.execSQL(
                    """
                    DELETE FROM diagnostic_logs
                    WHERE id IN (SELECT id FROM diagnostic_logs ORDER BY ts_ms ASC, id ASC LIMIT ?)
                    """.trimIndent(),
                    arrayOf(excess),
                )
                deleted += excess
            }
            return deleted
        }
    }

    fun deleteDiagnosticLogsForDevice(deviceId: String): Int {
        val clean = deviceId.trim()
        if (clean.isBlank()) return 0
        synchronized(writeLock) {
            return writableDatabase.delete("diagnostic_logs", "device_id = ?", arrayOf(clean))
        }
    }

    fun deleteAllDiagnosticLogs(): Int = synchronized(writeLock) {
        writableDatabase.delete("diagnostic_logs", null, null)
    }

    fun queryDiagnosticLogs(
        sinceMs: Long,
        untilMs: Long? = null,
        code: String? = null,
        channel: String? = null,
        device: String? = null,
        severity: String? = null,
        source: String? = null,
        limit: Int = 100,
        offset: Int = 0,
    ): List<DiagnosticLogRow> {
        val db = readableDatabase
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        clauses.add("ts_ms >= ?")
        args.add(sinceMs.toString())
        if (untilMs != null && untilMs > 0L) {
            clauses.add("ts_ms <= ?")
            args.add(untilMs.toString())
        }
        code?.trim()?.takeIf { it.isNotEmpty() }?.let { c ->
            val clean = c.uppercase()
            if (clean.endsWith("*")) {
                clauses.add("UPPER(code) LIKE ?")
                args.add("${clean.dropLast(1)}%")
            } else {
                clauses.add("(UPPER(code) = ? OR UPPER(code) LIKE ?)")
                args.add(clean)
                args.add("${clean}_%")
            }
        }
        channel?.trim()?.takeIf { it.isNotEmpty() }?.let { ch ->
            clauses.add("(channel_id = ? OR LOWER(channel_name) LIKE ?)")
            args.add(ch)
            args.add("%${ch.lowercase()}%")
        }
        device?.trim()?.takeIf { it.isNotEmpty() }?.let { dev ->
            clauses.add("(device_id = ? OR LOWER(device_name) LIKE ?)")
            args.add(dev)
            args.add("%${dev.lowercase()}%")
        }
        severity?.trim()?.takeIf { it.isNotEmpty() }?.let { sev ->
            clauses.add("LOWER(severity) = ?")
            args.add(sev.lowercase())
        }
        source?.trim()?.takeIf { it.isNotEmpty() }?.let { src ->
            clauses.add("LOWER(source) = ?")
            args.add(src.lowercase())
        }
        val safeLimit = limit.coerceIn(1, 1000)
        val safeOffset = offset.coerceAtLeast(0)
        args.add(safeLimit.toString())
        args.add(safeOffset.toString())
        val sql = """
            SELECT id, ts_ms, source, severity, code, device_id, device_name, app_version,
                   client_ip, channel_id, channel_name, playback_mode, relay_key, stream_url,
                   message, details_json
            FROM diagnostic_logs
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY ts_ms DESC, id DESC
            LIMIT ? OFFSET ?
        """.trimIndent()
        return db.rawQuery(sql, args.toTypedArray()).use { c ->
            c.mapAll { cur ->
                DiagnosticLogRow(
                    id = cur.getLong(0),
                    tsMs = cur.getLong(1),
                    source = cur.getString(2),
                    severity = cur.getString(3),
                    code = cur.getString(4),
                    deviceId = cur.getString(5),
                    deviceName = cur.getString(6),
                    appVersion = cur.getString(7),
                    clientIp = cur.getString(8),
                    channelId = cur.getString(9),
                    channelName = cur.getString(10),
                    playbackMode = cur.getString(11),
                    relayKey = cur.getString(12),
                    streamUrl = cur.getString(13),
                    message = cur.getString(14),
                    detailsJson = cur.getString(15),
                )
            }
        }
    }

    fun diagnosticSummary(sinceMs: Long): DiagnosticSummary {
        val db = readableDatabase
        val sinceStr = sinceMs.toString()
        var total = 0
        var oldest: Long? = null
        var newest: Long? = null
        db.rawQuery(
            "SELECT COUNT(*), MIN(ts_ms), MAX(ts_ms) FROM diagnostic_logs WHERE ts_ms >= ?",
            arrayOf(sinceStr),
        ).use { c ->
            if (c.moveToFirst()) {
                total = c.getInt(0)
                if (!c.isNull(1)) oldest = c.getLong(1)
                if (!c.isNull(2)) newest = c.getLong(2)
            }
        }
        val bySeverity = LinkedHashMap<String, Int>()
        db.rawQuery(
            "SELECT severity, COUNT(*) FROM diagnostic_logs WHERE ts_ms >= ? GROUP BY severity",
            arrayOf(sinceStr),
        ).use { c ->
            while (c.moveToNext()) {
                bySeverity[c.getString(0)] = c.getInt(1)
            }
        }
        val topCodes = db.rawQuery(
            """
            SELECT code, COUNT(*) AS cnt, MAX(ts_ms) AS last_ts
            FROM diagnostic_logs
            WHERE ts_ms >= ?
            GROUP BY code
            ORDER BY cnt DESC, last_ts DESC
            LIMIT 20
            """.trimIndent(),
            arrayOf(sinceStr),
        ).use { c ->
            c.mapAll { cur ->
                DiagnosticCodeStat(
                    code = cur.getString(0),
                    count = cur.getInt(1),
                    lastTsMs = cur.getLong(2),
                )
            }
        }
        val rawChannels = db.rawQuery(
            """
            SELECT channel_id, MAX(channel_name) AS ch_name,
                   SUM(CASE WHEN severity IN ('error','fatal') THEN 1 ELSE 0 END) AS err_cnt,
                   SUM(CASE WHEN severity = 'warn' THEN 1 ELSE 0 END) AS warn_cnt,
                   COUNT(*) AS tot_cnt,
                   MAX(ts_ms) AS last_ts
            FROM diagnostic_logs
            WHERE ts_ms >= ? AND channel_id != ''
            GROUP BY channel_id
            ORDER BY err_cnt DESC, tot_cnt DESC, last_ts DESC
            LIMIT 20
            """.trimIndent(),
            arrayOf(sinceStr),
        ).use { c ->
            c.mapAll { cur ->
                DiagnosticChannelStat(
                    channelId = cur.getString(0),
                    channelName = cur.getString(1),
                    errorCount = cur.getInt(2),
                    warnCount = cur.getInt(3),
                    totalCount = cur.getInt(4),
                    topCode = "",
                    lastTsMs = cur.getLong(5),
                )
            }
        }
        val topChannels = rawChannels.map { item ->
            val bestCode = db.rawQuery(
                """
                SELECT code, COUNT(*) AS cnt
                FROM diagnostic_logs
                WHERE ts_ms >= ? AND channel_id = ?
                GROUP BY code
                ORDER BY cnt DESC
                LIMIT 1
                """.trimIndent(),
                arrayOf(sinceStr, item.channelId),
            ).use { c -> if (c.moveToFirst()) c.getString(0) else "" }
            item.copy(topCode = bestCode)
        }
        val byDevice = db.rawQuery(
            """
            SELECT device_id, MAX(device_name) AS dev_name, MAX(app_version) AS app_ver,
                   SUM(CASE WHEN severity IN ('error','fatal') THEN 1 ELSE 0 END) AS err_cnt,
                   SUM(CASE WHEN severity = 'warn' THEN 1 ELSE 0 END) AS warn_cnt,
                   COUNT(*) AS tot_cnt,
                   MAX(ts_ms) AS last_ts
            FROM diagnostic_logs
            WHERE ts_ms >= ?
            GROUP BY device_id
            ORDER BY tot_cnt DESC, last_ts DESC
            LIMIT 20
            """.trimIndent(),
            arrayOf(sinceStr),
        ).use { c ->
            c.mapAll { cur ->
                DiagnosticDeviceStat(
                    deviceId = cur.getString(0),
                    deviceName = cur.getString(1),
                    appVersion = cur.getString(2),
                    errorCount = cur.getInt(3),
                    warnCount = cur.getInt(4),
                    totalCount = cur.getInt(5),
                    lastTsMs = cur.getLong(6),
                )
            }
        }
        val slowAgg = LinkedHashMap<String, Triple<Int, Long, Long>>()
        db.rawQuery(
            """
            SELECT details_json FROM diagnostic_logs
            WHERE ts_ms >= ? AND code IN ('SRV_SLOW_HTTP', 'WEB_API_SLOW')
            ORDER BY ts_ms DESC
            LIMIT 300
            """.trimIndent(),
            arrayOf(sinceStr),
        ).use { c ->
            while (c.moveToNext()) {
                val obj = runCatching { JSONObject(c.getString(0).orEmpty()) }.getOrNull() ?: continue
                val ep = obj.optString("path").ifBlank { obj.optString("endpoint") }.trim()
                if (ep.isBlank()) continue
                val ms = obj.optLong("elapsedMs", obj.optLong("ms", 0L)).coerceAtLeast(0L)
                val prev = slowAgg[ep]
                slowAgg[ep] = if (prev == null) {
                    Triple(1, ms, ms)
                } else {
                    Triple(prev.first + 1, prev.second + ms, maxOf(prev.third, ms))
                }
            }
        }
        val slowEndpoints = slowAgg.entries
            .map { (ep, tr) ->
                DiagnosticSlowEndpointStat(
                    endpoint = ep,
                    count = tr.first,
                    avgMs = if (tr.first > 0) tr.second / tr.first else 0L,
                    maxMs = tr.third,
                )
            }
            .sortedWith(compareByDescending<DiagnosticSlowEndpointStat> { it.maxMs }.thenByDescending { it.count })
            .take(8)

        data class HostAgg(var errors: Int = 0, var warns: Int = 0, val codeCounts: HashMap<String, Int> = HashMap())
        val hostAggMap = HashMap<String, HostAgg>()
        db.rawQuery(
            """
            SELECT severity, code, stream_url FROM diagnostic_logs
            WHERE ts_ms >= ? AND severity IN ('error', 'fatal', 'warn') AND stream_url != ''
            ORDER BY ts_ms DESC
            LIMIT 500
            """.trimIndent(),
            arrayOf(sinceStr),
        ).use { c ->
            while (c.moveToNext()) {
                val sev = c.getString(0).orEmpty().lowercase(Locale.ROOT)
                val code = c.getString(1).orEmpty()
                val rawUrl = c.getString(2).orEmpty()
                val host = runCatching {
                    val u = URI(rawUrl)
                    val h = u.host?.lowercase(Locale.ROOT).orEmpty()
                    if (h.isNotEmpty() && u.port > 0) "$h:${u.port}" else h
                }.getOrNull().orEmpty()
                if (host.isBlank() || host.startsWith("192.168.") || host.startsWith("127.")) continue
                val agg = hostAggMap.getOrPut(host) { HostAgg() }
                if (sev == "warn") agg.warns++ else agg.errors++
                if (code.isNotBlank()) agg.codeCounts[code] = (agg.codeCounts[code] ?: 0) + 1
            }
        }
        val unstableHosts = hostAggMap.entries
            .map { (h, agg) ->
                DiagnosticHostStat(
                    host = h,
                    errorCount = agg.errors,
                    warnCount = agg.warns,
                    topCode = agg.codeCounts.maxByOrNull { it.value }?.key.orEmpty(),
                )
            }
            .sortedByDescending { it.errorCount * 2 + it.warnCount }
            .take(8)

        val metricsHistory = db.rawQuery(
            """
            SELECT ts_ms, details_json FROM diagnostic_logs
            WHERE code = 'SRV_METRICS_SNAP'
            ORDER BY ts_ms DESC
            LIMIT 24
            """.trimIndent(),
            null,
        ).use { c ->
            val pts = ArrayList<DiagnosticMetricsPoint>(24)
            while (c.moveToNext()) {
                val ts = c.getLong(0)
                val obj = runCatching { JSONObject(c.getString(1).orEmpty()) }.getOrNull() ?: continue
                pts.add(
                    DiagnosticMetricsPoint(
                        tsMs = ts,
                        diskFreeGb = obj.optDouble("diskFreeGb", 0.0),
                        dbGb = obj.optDouble("dbGb", 0.0),
                        walMb = obj.optDouble("walMb", 0.0),
                        rssMb = obj.optDouble("rssMb", 0.0),
                    ),
                )
            }
            pts.asReversed()
        }

        return DiagnosticSummary(
            retentionDays = DIAGNOSTIC_RETENTION_DAYS,
            totalCount = total,
            oldestTsMs = oldest,
            newestTsMs = newest,
            bySeverity = bySeverity,
            topCodes = topCodes,
            topChannels = topChannels,
            byDevice = byDevice,
            slowEndpoints = slowEndpoints,
            unstableHosts = unstableHosts,
            metricsHistory = metricsHistory,
        )
    }

    /* ------------------------------------------------------------------ */
    /* Provider Accounts, VOD Canonical Catalog & Safe Auto-Pruning       */
    /* ------------------------------------------------------------------ */

    fun isVodCanonReady(): Boolean = vodCanonReady

    fun hasActivePlayingClient(): Boolean {
        val now = System.currentTimeMillis() / 1000
        return memClients.values.any { c ->
            c.state.equals("playing", ignoreCase = true) && (now - c.lastSeen) <= CLIENT_TTL_SECONDS
        }
    }

    fun listFavoriteChannelIds(): Set<String> = runCatching {
        readableDatabase.rawQuery(
            "SELECT DISTINCT item_id FROM profile_library WHERE favorite = 1",
            null,
        ).use { c ->
            buildSet {
                while (c.moveToNext()) add(c.getString(0))
            }
        }
    }.getOrDefault(emptySet())

    fun isFavoriteChannelId(channelId: String): Boolean = runCatching {
        readableDatabase.rawQuery(
            "SELECT 1 FROM profile_library WHERE item_id = ? AND favorite = 1 LIMIT 1",
            arrayOf(channelId),
        ).use { it.moveToFirst() }
    }.getOrDefault(false)

    fun upsertProviderAccount(row: ProviderAccountRow) {
        ensureSourceMetaLoaded()
        providerAccountByPlaylistCache[row.playlistId] = row
        synchronized(writeLock) {
            runCatching {
                val db = writableDatabase
                createExtraTables(db)
                val cv = ContentValues().apply {
                    put("account_key", row.accountKey)
                    put("playlist_id", row.playlistId)
                    put("host", row.host)
                    put("kind", row.kind)
                    put("state", row.state)
                    put("xtream_status", row.xtreamStatus)
                    put("xtream_exp_date", row.xtreamExpDate)
                    put("fail_windows", row.failWindows)
                    put("last_fail_window_at", row.lastFailWindowAt)
                    put("first_failed_at", row.firstFailedAt)
                    put("last_ok_at", row.lastOkAt)
                    put("last_checked_at", row.lastCheckedAt)
                    put("last_error", row.lastError)
                    put("quarantined_at", row.quarantinedAt)
                    put("updated_at", row.updatedAt)
                }
                db.insertWithOnConflict("provider_accounts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }.onFailure { ActivityLog.failure("Account","Modifica ${ActivityLog.ref(row.playlistId)}",it) }
            .onSuccess { ActivityLog.event("Account","Verifica ${ActivityLog.ref(row.playlistId)} · ${row.failWindows} finestre di errore") }
        }
    }

    fun getProviderAccountByPlaylist(playlistId: String): ProviderAccountRow? {
        ensureSourceMetaLoaded()
        providerAccountByPlaylistCache[playlistId]?.let { return it }
        return runCatching {
            readableDatabase.rawQuery(
                """
                SELECT account_key, playlist_id, host, kind, state, xtream_status, xtream_exp_date,
                       fail_windows, last_fail_window_at, first_failed_at, last_ok_at,
                       last_checked_at, last_error, quarantined_at, updated_at
                FROM provider_accounts WHERE playlist_id = ? LIMIT 1
                """.trimIndent(),
                arrayOf(playlistId),
            ).use { c -> if (c.moveToFirst()) readProviderAccount(c) else null }
        }.getOrNull()?.also { providerAccountByPlaylistCache[playlistId] = it }
    }

    fun listProviderAccounts(limit: Int = 200): List<ProviderAccountRow> = runCatching {
        readableDatabase.rawQuery(
            """
            SELECT account_key, playlist_id, host, kind, state, xtream_status, xtream_exp_date,
                   fail_windows, last_fail_window_at, first_failed_at, last_ok_at,
                   last_checked_at, last_error, quarantined_at, updated_at
            FROM provider_accounts
            ORDER BY CASE state WHEN 'purge_ready' THEN 0 WHEN 'quarantine' THEN 1 WHEN 'suspect' THEN 2 ELSE 3 END, updated_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.coerceIn(1, 1000).toString()),
        ).use { c -> c.mapAll(::readProviderAccount) }
    }.getOrDefault(emptyList())

    fun findChannelByUrl(url: String): IptvChannel? = runCatching {
        readableDatabase.rawQuery(
            "SELECT * FROM channels WHERE id = ? AND url = ? LIMIT 1",
            arrayOf(M3uParser.idFor(url.trim()), url.trim()),
        ).use { c -> if (c.moveToFirst()) readChannel(c) else null }
    }.getOrNull()

    fun countActiveAlternativeSourcesForUrl(url: String, sample: IptvChannel): Int {
        val alternatives = listAlternativeChannels(sample, limit = 8, sortSelfByScore = false)
        ensureSourceMetaLoaded()
        return alternatives.count { alt ->
            val u = alt.url.trim()
            if (u == url.trim()) return@count false
            val h = sourceHealthCache[u]
            val accState = providerAccountByPlaylistCache[alt.playlistId]?.state
            accState != "quarantine" && accState != "purge_ready" &&
                (h == null || h.state == "active" || h.state == "cooldown")
        }
    }

    fun deleteChannelsByUrlsChunked(urls: List<String>): Int {
        if (urls.isEmpty()) return 0
        var deletedTotal = 0
        // Only purge exact M3U identities. Unresolved legacy IDs are retained.
        for (part in urls.distinct().chunked(100)) {
            val removed = mutableListOf<String>()
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    for (url in part) {
                        val id = M3uParser.idFor(url)
                        val count = db.delete("channels", """id=? AND url=? AND NOT EXISTS
                            (SELECT 1 FROM profile_library WHERE item_id=? AND favorite=1)""", arrayOf(id,url,id))
                        if (count == 0) continue
                        db.delete("playlist_channels","channel_id=?",arrayOf(id))
                        db.delete("live_canonical_map","channel_id=?",arrayOf(id))
                        db.delete("source_health","url=?",arrayOf(url))
                        removed.add(url)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            removed.forEach { sourceHealthCache.remove(it); pendingHealthWrites.remove(it) }
            deletedTotal += removed.size
        }
        if (deletedTotal > 0) invalidateCatalogCache()
        return deletedTotal
    }

    private val vodSourceCountCache = object : LinkedHashMap<String, Int>(4096, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > 4096
    }

    private fun vodCanonicalSourceCountCached(db: SQLiteDatabase, dedupKey: String): Int {
        synchronized(vodSourceCountCache) {
            vodSourceCountCache[dedupKey]?.let { return it }
        }
        val count = runCatching {
            db.rawQuery(
                "SELECT source_count FROM vod_canonical_catalog WHERE dedup_key = ? LIMIT 1",
                arrayOf(dedupKey),
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        }.getOrDefault(0)
        synchronized(vodSourceCountCache) {
            vodSourceCountCache[dedupKey] = count
        }
        return count
    }

    fun incrementalPopulateVodCanonicalCatalog(stopCheck: () -> Boolean, maxBatches: Int = 25): Int {
        return ActivityLog.trace("Catalogo", "Analisi VOD") { incrementalPopulateVodCanonicalCatalogImpl(stopCheck,maxBatches) }
    }

    private fun incrementalPopulateVodCanonicalCatalogImpl(stopCheck: () -> Boolean, maxBatches: Int = 25): Int {
        var totalProcessed = 0
        synchronized(bgAnalyticsLock) {
            var lastRowId = runCatching {
                readableDatabase.rawQuery(
                    "SELECT val FROM search_meta WHERE key = 'vod_canon_cursor_rowid'",
                    null,
                ).use { c -> if (c.moveToFirst()) c.getString(0)?.toLongOrNull() ?: 0L else 0L }
            }.getOrDefault(0L)
            var reachedEnd = false
            for (b in 0 until maxBatches) {
                if (stopCheck()) break
                val batch = ArrayList<Pair<Long, IptvChannel>>(2000)
                readableDatabase.rawQuery(
                    """
                    SELECT rowid, id, name, url, logo, category, language, country, tvg_id, quality, number, added_at, playlist_id, content_type
                    FROM channels
                    WHERE rowid > ?
                    ORDER BY rowid ASC
                    LIMIT 2000
                    """.trimIndent(),
                    arrayOf(lastRowId.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        val rid = c.getLong(0)
                        if (rid > lastRowId) lastRowId = rid
                        val ct = c.getString(13).orEmpty()
                        if (ct == "movie" || ct == "series") {
                            batch += rid to readChannel(c)
                        }
                        totalProcessed++
                    }
                    if (c.count < 2000) reachedEnd = true
                }
                if (batch.isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    synchronized(writeLock) {
                        val wdb = writableDatabase
                        createExtraTables(wdb)
                        wdb.beginTransaction()
                        try {
                            wdb.compileStatement(
                                """
                                INSERT INTO vod_canonical_catalog(
                                    dedup_key, channel_id, content_type, name_norm, display_name,
                                    country, category, lang_flags, source_count, number, updated_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                                ON CONFLICT(dedup_key) DO UPDATE SET
                                    source_count = vod_canonical_catalog.source_count + 1,
                                    updated_at = excluded.updated_at
                                """.trimIndent(),
                            ).use { stmt ->
                                for ((_, ch) in batch) {
                                    val key = VodTaxonomy.normalizeVodDedupKey(ch)
                                    val normName = key.substringAfter(':', ch.name.lowercase(Locale.ROOT))
                                    val flags = VodTaxonomy.detectVodFlagCodes(ch).take(5).joinToString(",")
                                    stmt.clearBindings()
                                    stmt.bindString(1, key)
                                    stmt.bindString(2, ch.id)
                                    stmt.bindString(3, ch.contentType)
                                    stmt.bindString(4, normName)
                                    stmt.bindString(5, ch.name)
                                    stmt.bindString(6, ch.country)
                                    stmt.bindString(7, ch.category)
                                    stmt.bindString(8, flags)
                                    stmt.bindLong(9, ch.number.toLong())
                                    stmt.bindLong(10, now)
                                    stmt.executeInsert()
                                }
                            }
                            wdb.execSQL(
                                "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_canon_cursor_rowid', ?)",
                                arrayOf(lastRowId.toString()),
                            )
                            if (reachedEnd) {
                                wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_canon_ready', '1')")
                                vodCanonReady = true
                            }
                            wdb.setTransactionSuccessful()
                        } finally {
                            wdb.endTransaction()
                        }
                    }
                } else if (reachedEnd) {
                    synchronized(writeLock) {
                        val wdb = writableDatabase
                        wdb.execSQL(
                            "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_canon_cursor_rowid', ?)",
                            arrayOf(lastRowId.toString()),
                        )
                        wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_canon_ready', '1')")
                        vodCanonReady = true
                    }
                } else {
                    synchronized(writeLock) {
                        writableDatabase.execSQL(
                            "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('vod_canon_cursor_rowid', ?)",
                            arrayOf(lastRowId.toString()),
                        )
                    }
                }
                if (reachedEnd) break
                runCatching { Thread.sleep(20L) }
            }
        }
        ActivityLog.event("Catalogo","$totalProcessed elementi VOD elaborati")
        return totalProcessed
    }

    fun runIncrementalMaintenance(pages: Int = 8_192) {
        if (activeSnapshotId != null) return
        synchronized(writeLock) {
            runCatching {
                writableDatabase.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null).use { it.moveToFirst() }
            }
            runCatching {
                if (writableDatabase.compileStatement("PRAGMA auto_vacuum").use { it.simpleQueryForLong() } == 2L)
                    incrementalVacuumLocked(pages.coerceIn(256, 131_072))
            }
        }
    }

    private fun incrementalVacuumLocked(pages: Int) {
        writableDatabase.rawQuery("PRAGMA incremental_vacuum($pages)", null).use { cursor ->
            // SQLite releases pages as the statement advances. Run it to completion.
            while (cursor.moveToNext()) {
                // The result rows carry no data.
            }
        }
    }

    fun getDatabaseStorageInfo(context: Context = appContext): DatabaseStorageInfo {
        val db = readableDatabase
        fun pragmaLong(name: String, defaultVal: Long = 0L): Long = runCatching {
            db.rawQuery("PRAGMA $name", null).use { c -> if (c.moveToFirst()) c.getLong(0) else defaultVal }
        }.getOrDefault(defaultVal)
        val autoVacuum = pragmaLong("auto_vacuum").toInt()
        val pageCount = pragmaLong("page_count")
        val freelistCount = pragmaLong("freelist_count")
        val pageSize = pragmaLong("page_size", 4096L).coerceAtLeast(512L)
        val dbFile = context.getDatabasePath(DB_NAME)
        val walFile = File("${dbFile.absolutePath}-wal")
        val dbBytes = dbFile.length().coerceAtLeast(pageCount * pageSize)
        val walBytes = walFile.length().coerceAtLeast(0L)
        val statFs = runCatching { android.os.StatFs(context.filesDir.absolutePath) }.getOrNull()
        val diskFree = statFs?.availableBytes ?: 0L
        val diskTotal = statFs?.totalBytes ?: 0L
        return DatabaseStorageInfo(
            autoVacuum = autoVacuum,
            pageCount = pageCount,
            freelistCount = freelistCount,
            pageSize = pageSize,
            freelistBytes = freelistCount * pageSize,
            dbBytes = dbBytes,
            walBytes = walBytes,
            diskFreeBytes = diskFree,
            diskTotalBytes = diskTotal,
        )
    }

    fun compactDatabaseSafe(context: Context = appContext): String =
        ActivityLog.trace("SQLite","Manutenzione spazio") { compactImpl(context) }

    private fun compactImpl(context: Context): String {
        val info = getDatabaseStorageInfo(context)
        if (info.autoVacuum == 1) {
            checkpointWal(truncate = false)
            return "SQLite FULL attivo. Le pagine libere vengono recuperate al commit. Nessuna riscrittura."
        }
        if (info.autoVacuum == 2) {
            synchronized(writeLock) {
                runCatching {
                    writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                }
                incrementalVacuumLocked(65_536)
                writableDatabase.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
            val after = getDatabaseStorageInfo(context)
            val freedMb = ((info.dbBytes - after.dbBytes) / (1024.0 * 1024.0)).coerceAtLeast(0.0)
            return "Incremental vacuum eseguito: liberati ${String.format(Locale.US, "%.1f", freedMb)} MB (freelist residuo: ${String.format(Locale.US, "%.2f", after.freelistBytes / (1024.0 * 1024.0 * 1024.0))} GB)"
        }
        val estimatedCompactedBytes = ((info.pageCount - info.freelistCount).coerceAtLeast(1L)) * info.pageSize
        val safetyMarginBytes = 10L * 1024L * 1024L * 1024L
        if (info.diskFreeBytes <= estimatedCompactedBytes + safetyMarginBytes) {
            val neededGb = (estimatedCompactedBytes + safetyMarginBytes) / (1024.0 * 1024.0 * 1024.0)
            val freeGb = info.diskFreeBytes / (1024.0 * 1024.0 * 1024.0)
            return "Compattazione rimandata per sicurezza: servono ${String.format(Locale.US, "%.1f", neededGb)} GB liberi per riscrivere il DB (disponibili ${String.format(Locale.US, "%.1f", freeGb)} GB). Completa prima la deduplicazione/pulizia credenziali."
        }
        synchronized(writeLock) {
            val wdb = writableDatabase
            runCatching { wdb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
            wdb.execSQL("PRAGMA auto_vacuum = INCREMENTAL")
            wdb.execSQL("VACUUM")
        }
        val after = getDatabaseStorageInfo(context)
        val beforeGb = info.dbBytes / (1024.0 * 1024.0 * 1024.0)
        val afterGb = after.dbBytes / (1024.0 * 1024.0 * 1024.0)
        return "Compattazione + auto_vacuum=INCREMENTAL completata: DB ${String.format(Locale.US, "%.2f", beforeGb)} GB -> ${String.format(Locale.US, "%.2f", afterGb)} GB"
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = CharArray(digest.size * 2)
        val digits = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    fun beginConsistentSnapshot(): SnapshotManifest {
        check(isCatalogFrozen()) { "Attiva prima il freeze del catalogo (/api/system/mac-sync/freeze)" }
        check(!catalogBusy && !directImport.get()) { "Manutenzione o importazione diretta ancora in corso" }
        synchronized(snapshotLock) {
            var dbLen = 0L
            var pageSize = 4096L
            var pageCount = 0L
            synchronized(writeLock) {
                val wdb = writableDatabase
                var busy = 1
                for (attempt in 0 until 3) {
                    busy = wdb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                        if (c.moveToFirst()) c.getInt(0) else 1
                    }
                    if (busy == 0) break
                    Thread.sleep(400L)
                }
                check(busy == 0) { "Impossibile svuotare il WAL per snapshot coerente (busy=$busy)" }
                wdb.rawQuery("PRAGMA wal_autocheckpoint = 0", null).use { it.moveToFirst() }
                pageSize = wdb.rawQuery("PRAGMA page_size", null).use { if (it.moveToFirst()) it.getLong(0) else 4096L }
                pageCount = wdb.rawQuery("PRAGMA page_count", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
                val dbFile = appContext.getDatabasePath(DB_NAME)
                dbLen = dbFile.length()
            }
            val snapId = "snap_" + UUID.randomUUID().toString().replace("-", "").take(16)
            val nowMs = System.currentTimeMillis()
            activeSnapshotId = snapId
            activeSnapshotStartedAtMs = nowMs
            activeSnapshotBytes = dbLen
            ActivityLog.event("MacSync", "Snapshot coerente avviato: $snapId (${dbLen / (1024L * 1024L)} MiB)")
            return SnapshotManifest(
                snapshotId = snapId,
                dbBytes = dbLen,
                pageSize = pageSize,
                pageCount = pageCount,
                startedAtMs = nowMs,
            )
        }
    }

    fun readSnapshotChunk(snapshotId: String, offset: Long, length: Int): Pair<ByteArray, String>? {
        val currentId = activeSnapshotId ?: return null
        if (snapshotId != currentId) return null
        if (offset < 0L) return null
        val dbFile = appContext.getDatabasePath(DB_NAME)
        val totalLen = dbFile.length()
        if (offset >= totalLen) return ByteArray(0) to sha256Hex(ByteArray(0))
        val clamped = length.coerceIn(1, 16 * 1024 * 1024)
        val toRead = minOf(clamped.toLong(), totalLen - offset).toInt()
        val buf = ByteArray(toRead)
        RandomAccessFile(dbFile, "r").use { raf ->
            raf.seek(offset)
            var readTotal = 0
            while (readTotal < toRead) {
                val n = raf.read(buf, readTotal, toRead - readTotal)
                if (n < 0) break
                readTotal += n
            }
            val actual = if (readTotal == toRead) buf else buf.copyOf(readTotal)
            return actual to sha256Hex(actual)
        }
    }

    fun endConsistentSnapshot(snapshotId: String? = null): Boolean {
        synchronized(snapshotLock) {
            val cur = activeSnapshotId ?: return false
            if (!snapshotId.isNullOrBlank() && snapshotId != cur) return false
            synchronized(writeLock) {
                runCatching {
                    writableDatabase.rawQuery("PRAGMA wal_autocheckpoint = 1000", null).use { it.moveToFirst() }
                }
            }
            activeSnapshotId = null
            activeSnapshotStartedAtMs = 0L
            activeSnapshotBytes = 0L
            ActivityLog.event("MacSync", "Snapshot terminato: $cur (autocheckpoint ripristinato)")
            return true
        }
    }

    fun exportUserStateJson(): JSONObject {
        val db = readableDatabase
        val root = JSONObject()
        root.put("exportedAtMs", System.currentTimeMillis())

        val profilesArr = JSONArray()
        db.rawQuery(
            "SELECT id, name, avatar, language, country, created_at, updated_at, pin_hash, pin_prompt_dismissed FROM profiles",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                profilesArr.put(
                    JSONObject().apply {
                        put("id", c.getString(0))
                        put("name", c.getString(1))
                        put("avatar", c.getString(2))
                        put("language", c.getString(3))
                        put("country", c.getString(4))
                        put("created_at", c.getLong(5))
                        put("updated_at", c.getLong(6))
                        put("pin_hash", c.getString(7) ?: "")
                        put("pin_prompt_dismissed", c.getInt(8))
                    },
                )
            }
        }
        root.put("profiles", profilesArr)

        val libArr = JSONArray()
        db.rawQuery(
            """
            SELECT pl.profile_id, pl.item_id, pl.favorite, COALESCE(pl.last_played_at, 0),
                   COALESCE(pl.watch_count, 0), COALESCE(pl.position_ms, 0),
                   COALESCE(pl.duration_ms, 0), COALESCE(pl.watched, 0),
                   COALESCE(c.url, '')
            FROM profile_library pl
            LEFT JOIN channels c ON c.id = pl.item_id
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                libArr.put(
                    JSONObject().apply {
                        put("profile_id", c.getString(0))
                        put("item_id", c.getString(1))
                        put("favorite", c.getInt(2))
                        put("last_played_at", c.getLong(3))
                        put("watch_count", c.getInt(4))
                        put("position_ms", c.getLong(5))
                        put("duration_ms", c.getLong(6))
                        put("watched", c.getInt(7))
                        put("channel_url", c.getString(8) ?: "")
                    },
                )
            }
        }
        root.put("profile_library", libArr)

        val histArr = JSONArray()
        db.rawQuery(
            """
            SELECT wh.id, wh.profile_id, wh.item_id, wh.channel_name, wh.content_type,
                   wh.country, wh.logo, wh.started_at, wh.ended_at, wh.duration_sec,
                   wh.device_name, COALESCE(c.url, '')
            FROM watch_history wh
            LEFT JOIN channels c ON c.id = wh.item_id
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                histArr.put(
                    JSONObject().apply {
                        put("id", c.getLong(0))
                        put("profile_id", c.getString(1))
                        put("item_id", c.getString(2))
                        put("channel_name", c.getString(3))
                        put("content_type", c.getString(4))
                        put("country", c.getString(5))
                        put("logo", c.getString(6))
                        put("started_at", c.getLong(7))
                        put("ended_at", c.getLong(8))
                        put("duration_sec", c.getLong(9))
                        put("device_name", c.getString(10))
                        put("channel_url", c.getString(11) ?: "")
                    },
                )
            }
        }
        root.put("watch_history", histArr)

        val prefsArr = JSONArray()
        db.rawQuery("SELECT group_key, preferred_url, updated_at FROM channel_source_prefs", null).use { c ->
            while (c.moveToNext()) {
                prefsArr.put(
                    JSONObject().apply {
                        put("group_key", c.getString(0))
                        put("preferred_url", c.getString(1))
                        put("updated_at", c.getLong(2))
                    },
                )
            }
        }
        root.put("channel_source_prefs", prefsArr)

        val xtArr = JSONArray()
        db.rawQuery(
            """
            SELECT host, scheme, username, password, playlist_id, xtream_status,
                   exp_date, max_connections, fail_count, cooldown_until,
                   last_fail_at, last_ok_at, last_checked_at, added_at
            FROM xtream_accounts
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                xtArr.put(
                    JSONObject().apply {
                        put("host", c.getString(0))
                        put("scheme", c.getString(1))
                        put("username", c.getString(2))
                        put("password", c.getString(3))
                        put("playlist_id", c.getString(4))
                        put("xtream_status", c.getString(5))
                        put("exp_date", c.getLong(6))
                        put("max_connections", c.getInt(7))
                        put("fail_count", c.getInt(8))
                        put("cooldown_until", c.getLong(9))
                        put("last_fail_at", c.getLong(10))
                        put("last_ok_at", c.getLong(11))
                        put("last_checked_at", c.getLong(12))
                        put("added_at", c.getLong(13))
                    },
                )
            }
        }
        root.put("xtream_accounts", xtArr)

        val plArr = JSONArray()
        db.rawQuery("SELECT id, name, enabled FROM playlists", null).use { c ->
            while (c.moveToNext()) {
                plArr.put(
                    JSONObject().apply {
                        put("id", c.getString(0))
                        put("name", c.getString(1))
                        put("enabled", c.getInt(2))
                    },
                )
            }
        }
        root.put("playlists", plArr)

        return root
    }

    private fun stagedDbFile(): File = File(appContext.getDatabasePath(DB_NAME).parentFile, "$DB_NAME.staged")
    private fun oldBackupDbFile(): File = File(appContext.getDatabasePath(DB_NAME).parentFile, "$DB_NAME.old")
    private fun swapArmedFile(): File = File(appContext.getDatabasePath(DB_NAME).parentFile, "$DB_NAME.swap-armed")

    fun stagedBytes(): Long = stagedDbFile().takeIf { it.exists() }?.length() ?: 0L
    fun oldBackupBytes(): Long = oldBackupDbFile().takeIf { it.exists() }?.length() ?: 0L

    fun armStagedSwap(expectedBytes: Long = 0L): Pair<Long, Long> {
        check(isCatalogFrozen()) { "Attiva prima il freeze del catalogo" }
        check(!catalogBusy && !directImport.get()) { "Manutenzione o importazione ancora in corso" }
        val staged = stagedDbFile()
        check(staged.exists() && staged.length() > 0L) { "File database staged non trovato o vuoto" }
        val stagedLen = staged.length()
        if (expectedBytes > 0L) {
            check(stagedLen == expectedBytes) { "Dimensione file staged diversa dall'attesa ($stagedLen != $expectedBytes)" }
        }
        synchronized(writeLock) {
            val wdb = writableDatabase
            var busy = 1
            for (attempt in 0 until 3) {
                busy = wdb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 1
                }
                if (busy == 0) break
                Thread.sleep(300L)
            }
            if (busy != 0) {
                Log.w("CasaSync", "wal_checkpoint(TRUNCATE) pre-swap ha restituito busy=$busy")
            }
        }
        val armed = swapArmedFile()
        armed.parentFile?.mkdirs()
        armed.writeText(stagedLen.toString(), Charsets.UTF_8)
        ActivityLog.event("MacSync", "Swap armato per riavvio ($stagedLen byte)")
        val curLen = appContext.getDatabasePath(DB_NAME).takeIf { it.exists() }?.length() ?: 0L
        return stagedLen to curLen
    }

    fun cleanupSwappedBackup(): Long {
        val mainDb = appContext.getDatabasePath(DB_NAME)
        check(mainDb.exists() && mainDb.length() > 0L) { "Database principale non valido" }
        val oldBak = oldBackupDbFile()
        var freed = 0L
        for (f in listOf(oldBak, File("${oldBak.path}-wal"), File("${oldBak.path}-shm"))) {
            if (f.exists()) {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        ActivityLog.event("MacSync", "Backup DB precedente rimosso (${freed / (1024L * 1024L * 1024L)} GiB liberati)")
        return freed
    }

    fun stageRestoreChunk(stageId: String, offset: Long, bytes: ByteArray, expectedSha256: String?): Boolean {
        if (stageId.isBlank() || offset < 0L) return false
        if (!expectedSha256.isNullOrBlank()) {
            val actual = sha256Hex(bytes)
            if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                return false
            }
        }
        synchronized(snapshotLock) {
            val target = stagedDbFile()
            target.parentFile?.mkdirs()
            if (offset == 0L && activeStageId != stageId) {
                if (target.exists()) target.delete()
                activeStageId = stageId
            }
            RandomAccessFile(target, "rw").use { raf ->
                raf.seek(offset)
                raf.write(bytes)
            }
            return true
        }
    }

    fun verifyStagedDatabase(): StagedVerifyResult {
        val target = stagedDbFile()
        if (!target.exists() || target.length() == 0L) {
            return StagedVerifyResult(false, 0L, false, "File staged non trovato", 0, 0, 0, 0, 0, 0)
        }
        return SQLiteDatabase.openDatabase(target.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { sdb ->
            val qc = sdb.rawQuery("PRAGMA quick_check", null).use { c ->
                if (c.moveToFirst()) c.getString(0) ?: "" else ""
            }
            fun countQuery(sql: String): Long = runCatching {
                sdb.rawQuery(sql, null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
            }.getOrDefault(0L)
            StagedVerifyResult(
                exists = true,
                dbBytes = target.length(),
                quickCheckOk = qc.equals("ok", ignoreCase = true),
                quickCheckMessage = qc,
                channelsCount = countQuery("SELECT COUNT(*) FROM channels"),
                playlistsCount = countQuery("SELECT COUNT(*) FROM playlists"),
                profilesCount = countQuery("SELECT COUNT(*) FROM profiles"),
                favoritesCount = countQuery("SELECT COUNT(*) FROM profile_library WHERE favorite = 1"),
                watchHistoryCount = countQuery("SELECT COUNT(*) FROM watch_history"),
                xtreamAccountsCount = countQuery("SELECT COUNT(*) FROM xtream_accounts"),
            )
        }
    }

    fun normalizeXtreamHostPort(scheme: String, hostAuthority: String): String {
        val raw = hostAuthority.trim().lowercase(Locale.US)
        val s = scheme.trim().lowercase(Locale.US)
        return when {
            s == "http" && raw.endsWith(":80") -> raw.removeSuffix(":80")
            s == "https" && raw.endsWith(":443") -> raw.removeSuffix(":443")
            else -> raw
        }
    }

    fun parseXtreamUrlParts(rawUrl: String): XtreamUrlParts? {
        val trimmed = rawUrl.trim()
        XTREAM_PATH_TYPED_RE.matchEntire(trimmed)?.let { m ->
            val scheme = m.groupValues[1].lowercase(Locale.US)
            val host = normalizeXtreamHostPort(scheme, m.groupValues[2])
            val typeSeg = m.groupValues[3].lowercase(Locale.US)
            val user = m.groupValues[4]
            val pass = m.groupValues[5]
            val tail = m.groupValues[6]
            if (host.isNotBlank() && user.isNotBlank() && pass.isNotBlank() && tail.isNotBlank()) {
                return XtreamUrlParts(scheme, host, typeSeg, user, pass, tail)
            }
        }
        XTREAM_PATH_BARE_RE.matchEntire(trimmed)?.let { m ->
            val scheme = m.groupValues[1].lowercase(Locale.US)
            val host = normalizeXtreamHostPort(scheme, m.groupValues[2])
            val user = m.groupValues[3]
            val pass = m.groupValues[4]
            val tail = m.groupValues[5]
            if (host.isNotBlank() && user.isNotBlank() && pass.isNotBlank() && tail.isNotBlank()) {
                return XtreamUrlParts(scheme, host, "", user, pass, tail)
            }
        }
        return null
    }

    fun parseXtreamPlaylistUrl(rawUrl: String, playlistId: String = ""): XtreamAccountRow? {
        val trimmed = rawUrl.trim()
        if (!trimmed.contains("get.php", ignoreCase = true)) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US)?.takeIf { it == "http" || it == "https" } ?: return null
        val rawHost = uri.host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } ?: return null
        val hostPort = if (uri.port > 0) normalizeXtreamHostPort(scheme, "$rawHost:${uri.port}") else rawHost
        val params = (uri.rawQuery ?: "").split('&')
        var user = ""
        var pass = ""
        for (p in params) {
            val eq = p.indexOf('=')
            if (eq <= 0) continue
            val k = p.substring(0, eq).lowercase(Locale.US)
            val v = runCatching { java.net.URLDecoder.decode(p.substring(eq + 1), "UTF-8") }.getOrDefault(p.substring(eq + 1)).trim()
            if (k == "username") user = v
            else if (k == "password") pass = v
        }
        if (user.isBlank() || pass.isBlank()) return null
        return XtreamAccountRow(
            host = hostPort,
            scheme = scheme,
            username = user,
            password = pass,
            playlistId = playlistId,
            addedAt = System.currentTimeMillis() / 1000L,
        )
    }

    private fun readXtreamAccountRow(c: Cursor): XtreamAccountRow = XtreamAccountRow(
        id = c.getLong(0),
        host = c.getString(1).orEmpty(),
        scheme = c.getString(2).orEmpty().ifBlank { "http" },
        username = c.getString(3).orEmpty(),
        password = c.getString(4).orEmpty(),
        playlistId = c.getString(5).orEmpty(),
        xtreamStatus = c.getString(6).orEmpty(),
        expDate = c.getLong(7),
        maxConnections = c.getInt(8),
        failCount = c.getInt(9),
        cooldownUntil = c.getLong(10),
        lastFailAt = c.getLong(11),
        lastOkAt = c.getLong(12),
        lastCheckedAt = c.getLong(13),
        addedAt = c.getLong(14),
    )

    private fun ensureXtreamAccountsLoaded() {
        if (xtreamAccountsLoaded) return
        synchronized(xtreamAccountsLoadLock) {
            if (xtreamAccountsLoaded) return
            runCatching {
                val grouped = HashMap<String, MutableList<XtreamAccountRow>>()
                readableDatabase.rawQuery(
                    """
                    SELECT id, host, scheme, username, password, playlist_id, xtream_status,
                           exp_date, max_connections, fail_count, cooldown_until, last_fail_at,
                           last_ok_at, last_checked_at, added_at
                    FROM xtream_accounts
                    ORDER BY fail_count ASC, last_ok_at DESC
                    """.trimIndent(),
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val row = readXtreamAccountRow(c)
                        grouped.getOrPut(row.host) { ArrayList(4) }.add(row)
                    }
                }
                xtreamAccountsByHost.clear()
                grouped.forEach { (h, list) -> xtreamAccountsByHost[h] = list }
            }
            xtreamAccountsLoaded = true
        }
    }

    private fun reloadXtreamHostCache(host: String) {
        val normHost = host.trim().lowercase(Locale.US)
        val rows = runCatching {
            readableDatabase.rawQuery(
                """
                SELECT id, host, scheme, username, password, playlist_id, xtream_status,
                       exp_date, max_connections, fail_count, cooldown_until, last_fail_at,
                       last_ok_at, last_checked_at, added_at
                FROM xtream_accounts
                WHERE host = ?
                ORDER BY fail_count ASC, last_ok_at DESC
                """.trimIndent(),
                arrayOf(normHost),
            ).use { it.mapAll(::readXtreamAccountRow) }
        }.getOrDefault(emptyList())
        if (rows.isEmpty()) xtreamAccountsByHost.remove(normHost) else xtreamAccountsByHost[normHost] = rows
    }

    fun listXtreamAccountsForHost(host: String): List<XtreamAccountRow> {
        ensureXtreamAccountsLoaded()
        return xtreamAccountsByHost[host.trim().lowercase(Locale.US)].orEmpty()
    }

    fun pickBestXtreamUrlForSource(
        scheme: String,
        host: String,
        typeSeg: String,
        streamId: Long,
        ext: String,
        query: String,
    ): String? = listAllXtreamUrlsForSource(scheme, host, typeSeg, streamId, ext, query, limit = 1).firstOrNull()

    fun listAllXtreamUrlsForSource(
        scheme: String,
        host: String,
        typeSeg: String,
        streamId: Long,
        ext: String,
        query: String,
        limit: Int = 4,
    ): List<String> {
        val pool = listXtreamAccountsForHost(host)
        if (pool.isEmpty()) return emptyList()
        val nowSec = System.currentTimeMillis() / 1000L
        val healthy = pool.filter { it.cooldownUntil <= nowSec }
        val candidates = if (healthy.isNotEmpty()) healthy else pool
        val typePart = if (typeSeg.isNotBlank()) "$typeSeg/" else ""
        val queryPart = if (query.isNotEmpty()) "?$query" else ""
        val out = ArrayList<String>(minOf(limit, candidates.size))
        for (acc in candidates) {
            if (out.size >= limit) break
            val effScheme = acc.scheme.ifBlank { scheme }.ifBlank { "http" }
            out.add("$effScheme://$host/$typePart${acc.username}/${acc.password}/$streamId$ext$queryPart")
        }
        return out
    }

    fun upsertXtreamAccountsBatch(accounts: Collection<XtreamAccountRow>): Int {
        if (accounts.isEmpty()) return 0
        val nowSec = System.currentTimeMillis() / 1000L
        var inserted = 0
        val affectedHosts = HashSet<String>()
        synchronized(writeLock) {
            val wdb = writableDatabase
            createExtraTables(wdb)
            wdb.beginTransaction()
            try {
                wdb.compileStatement(
                    """
                    INSERT OR IGNORE INTO xtream_accounts
                    (host, scheme, username, password, playlist_id, xtream_status, exp_date, max_connections, added_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { stmt ->
                    for (acc in accounts) {
                        val h = acc.host.trim().lowercase(Locale.US)
                        val u = acc.username.trim()
                        val p = acc.password.trim()
                        if (h.isBlank() || u.isBlank() || p.isBlank()) continue
                        stmt.clearBindings()
                        stmt.bindString(1, h)
                        stmt.bindString(2, acc.scheme.ifBlank { "http" })
                        stmt.bindString(3, u)
                        stmt.bindString(4, p)
                        stmt.bindString(5, acc.playlistId)
                        stmt.bindString(6, acc.xtreamStatus)
                        stmt.bindLong(7, acc.expDate)
                        stmt.bindLong(8, acc.maxConnections.toLong())
                        stmt.bindLong(9, if (acc.addedAt > 0L) acc.addedAt else nowSec)
                        if (stmt.executeInsert() != -1L) {
                            inserted++
                        }
                        affectedHosts.add(h)
                    }
                }
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
        if (xtreamAccountsLoaded) {
            affectedHosts.forEach { reloadXtreamHostCache(it) }
        }
        if (inserted > 0) ActivityLog.event("Account","Integrate $inserted credenziali alternative")
        return inserted
    }

    private fun harvestXtreamAccountsFromChannels(channels: List<IptvChannel>, playlistId: String) {
        if (channels.isEmpty()) return
        ensureXtreamAccountsLoaded()
        val toInsert = LinkedHashMap<String, XtreamAccountRow>(4)
        for (ch in channels) {
            val parts = parseXtreamUrlParts(ch.url) ?: continue
            val existing = xtreamAccountsByHost[parts.host].orEmpty()
            val alreadyCached = existing.any { it.username == parts.username && it.password == parts.password }
            if (!alreadyCached) {
                val key = "${parts.host}|${parts.username}|${parts.password}"
                if (key !in toInsert) {
                    toInsert[key] = XtreamAccountRow(
                        host = parts.host,
                        scheme = parts.scheme,
                        username = parts.username,
                        password = parts.password,
                        playlistId = playlistId,
                    )
                    if (toInsert.size >= 8) break
                }
            }
        }
        if (toInsert.isNotEmpty()) {
            runCatching { upsertXtreamAccountsBatch(toInsert.values) }
        }
    }

    fun listXtreamAccountsDueForCheck(nowSec: Long, staleSec: Long = 12L * 3600L, limit: Int = 80): List<XtreamAccountRow> {
        val cutoff = nowSec - staleSec
        return runCatching {
            readableDatabase.rawQuery(
                """
                SELECT id, host, scheme, username, password, playlist_id, xtream_status,
                       exp_date, max_connections, fail_count, cooldown_until, last_fail_at,
                       last_ok_at, last_checked_at, added_at
                FROM xtream_accounts
                WHERE (exp_date > 0 AND exp_date <= ?)
                   OR last_checked_at = 0
                   OR last_checked_at < ?
                ORDER BY
                    CASE WHEN exp_date > 0 AND exp_date <= ? THEN 0 WHEN last_checked_at = 0 THEN 1 ELSE 2 END,
                    last_checked_at ASC
                LIMIT ?
                """.trimIndent(),
                arrayOf(nowSec.toString(), cutoff.toString(), nowSec.toString(), limit.coerceIn(1, 300).toString()),
            ).use { it.mapAll(::readXtreamAccountRow) }
        }.getOrDefault(emptyList())
    }

    fun xtreamAccountStats(): Pair<Int, Int> = runCatching {
        readableDatabase.rawQuery(
            "SELECT COUNT(*), COUNT(DISTINCT host) FROM xtream_accounts",
            null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) to c.getInt(1) else 0 to 0 }
    }.getOrDefault(0 to 0)

    fun markXtreamAccountHealthy(
        host: String,
        username: String,
        password: String,
        xtreamStatus: String,
        expDate: Long,
        maxConnections: Int,
    ) {
        val normHost = host.trim().lowercase(Locale.US)
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(writeLock) {
            writableDatabase.execSQL(
                """
                UPDATE xtream_accounts
                SET xtream_status = ?, exp_date = ?, max_connections = ?,
                    fail_count = 0, cooldown_until = 0, last_ok_at = ?, last_checked_at = ?
                WHERE host = ? AND username = ? AND password = ?
                """.trimIndent(),
                arrayOf(xtreamStatus, expDate, maxConnections, nowSec, nowSec, normHost, username, password),
            )
        }
        if (xtreamAccountsLoaded) reloadXtreamHostCache(normHost)
    }

    data class ConsolidationStepResult(
        val merged: Boolean,
        val remainingDuplicates: Int,
        val movedRows: Int,
        val message: String,
    )

    fun invalidateCatalogStatsCache() {
        invalidateCatalogCache()
    }

    fun finalizeStaleImportingPlaylists(): Int {
        var fixed = 0
        timedWriteLock("finalizeStaleImportingPlaylists") {
            val wdb = writableDatabase
            wdb.compileStatement(
                "UPDATE playlists SET status = 'ok', last_error = '' WHERE status = 'importing' AND channel_count > 0",
            ).use { st -> fixed += st.executeUpdateDelete() }
            wdb.compileStatement(
                "UPDATE playlists SET status = 'error', last_error = 'Importazione interrotta' WHERE status = 'importing' AND channel_count = 0",
            ).use { st -> fixed += st.executeUpdateDelete() }
        }
        if (fixed > 0) {
            disabledPlaylistsCache = null
            ActivityLog.event("Catalogo", "Finalizzate $fixed importazioni sospese", "OK")
        }
        return fixed
    }

    fun dropRedundantIndexes(): Boolean {
        return runCatching {
            timedWriteLock("dropRedundantIndexes") {
                writableDatabase.execSQL("DROP INDEX IF EXISTS idx_channels_category")
            }
            ActivityLog.event("Catalogo", "Rimosso indice ridondante idx_channels_category", "OK")
            true
        }.getOrDefault(false)
    }

    fun deletePlaylistIfEmpty(playlistId: String) {
        if (playlistId.isBlank()) return
        timedWriteLock("deletePlaylistIfEmpty") {
            writableDatabase.compileStatement(
                """
                DELETE FROM playlists
                WHERE id = ? AND channel_count = 0
                  AND NOT EXISTS (SELECT 1 FROM playlist_channels WHERE playlist_id = ?)
                """.trimIndent(),
            ).use { st ->
                st.bindString(1, playlistId)
                st.bindString(2, playlistId)
                st.executeUpdateDelete()
            }
        }
        disabledPlaylistsCache = null
    }

    fun tryAbsorbDuplicateXtreamSource(
        sourceUrl: String,
        sampleText: String = "",
        excludePlaylistId: String = "",
    ): String? {
        val harvested = LinkedHashMap<String, XtreamAccountRow>(16)
        val hostCounts = LinkedHashMap<String, Int>(4)

        if (sourceUrl.isNotBlank()) {
            parseXtreamPlaylistUrl(sourceUrl, excludePlaylistId)?.let { acc ->
                harvested["${acc.host}|${acc.username}|${acc.password}"] = acc
                hostCounts[acc.host] = (hostCounts[acc.host] ?: 0) + 10
            }
        }
        if (sampleText.isNotBlank()) {
            var inspected = 0
            for (rawLine in sampleText.lineSequence()) {
                val trimmed = rawLine.trim()
                if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) continue
                parseXtreamUrlParts(trimmed)?.let { parts ->
                    harvested.putIfAbsent(
                        "${parts.host}|${parts.username}|${parts.password}",
                        XtreamAccountRow(
                            host = parts.host,
                            scheme = parts.scheme,
                            username = parts.username,
                            password = parts.password,
                            playlistId = excludePlaylistId,
                            addedAt = System.currentTimeMillis() / 1000L,
                        ),
                    )
                    hostCounts[parts.host] = (hostCounts[parts.host] ?: 0) + 1
                }
                inspected++
                if (inspected >= 40) break
            }
        }
        if (harvested.isNotEmpty()) {
            runCatching { upsertXtreamAccountsBatch(harvested.values) }
        }
        val dominantHost = hostCounts.maxByOrNull { it.value }?.key ?: return null
        return if (countActiveOrImportingPlaylistsForHost(dominantHost, excludePlaylistId) >= 1) {
            dominantHost
        } else {
            null
        }
    }

    private fun dominantXtreamHostForPlaylist(pl: PlaylistEntry, rdb: SQLiteDatabase): String? {
        if (pl.url.isNotBlank()) {
            parseXtreamPlaylistUrl(pl.url, pl.id)?.let { return it.host }
        }
        if (pl.channelCount <= 0) return null
        val counts = LinkedHashMap<String, Int>(2)
        val foundAccounts = LinkedHashMap<String, XtreamAccountRow>(4)
        runCatching {
            rdb.rawQuery(
                """
                SELECT c.url FROM playlist_channels pc
                JOIN channels c ON c.id = pc.channel_id
                WHERE pc.playlist_id = ?
                LIMIT 5
                """.trimIndent(),
                arrayOf(pl.id),
            ).use { cur ->
                while (cur.moveToNext()) {
                    val u = cur.getString(0).orEmpty()
                    parseXtreamUrlParts(u)?.let { parts ->
                        counts[parts.host] = (counts[parts.host] ?: 0) + 1
                        foundAccounts.putIfAbsent(
                            "${parts.host}|${parts.username}|${parts.password}",
                            XtreamAccountRow(
                                host = parts.host,
                                scheme = parts.scheme,
                                username = parts.username,
                                password = parts.password,
                                playlistId = pl.id,
                                addedAt = System.currentTimeMillis() / 1000L,
                            ),
                        )
                    }
                }
            }
        }
        if (foundAccounts.isNotEmpty()) {
            runCatching { upsertXtreamAccountsBatch(foundAccounts.values) }
        }
        return counts.maxByOrNull { it.value }?.key
    }

    fun consolidateOneDuplicateHostPlaylist(shouldPause: () -> Boolean): ConsolidationStepResult {
        if (isCatalogFrozen() || catalogBusy || directImport.get()) {
            return ConsolidationStepResult(false, 0, 0, "busy")
        }
        val rdb = readableDatabase
        val pls = listPlaylists()
        val byHost = LinkedHashMap<String, MutableList<PlaylistEntry>>()
        for (pl in pls) {
            if (shouldPause()) return ConsolidationStepResult(false, 0, 0, "paused")
            val host = dominantXtreamHostForPlaylist(pl, rdb) ?: continue
            byHost.getOrPut(host) { ArrayList() }.add(pl)
        }
        val duplicateGroups = byHost.entries.filter { it.value.size > 1 }
        if (duplicateGroups.isEmpty()) {
            return ConsolidationStepResult(false, 0, 0, "done")
        }
        val totalDuplicatePlaylists = duplicateGroups.sumOf { it.value.size - 1 }
        val targetGroup = duplicateGroups.first()
        val host = targetGroup.key
        val sorted = targetGroup.value.sortedWith(
            compareByDescending<PlaylistEntry> { it.enabled }
                .thenByDescending { it.status == "ok" }
                .thenByDescending { it.channelCount }
                .thenBy { it.id },
        )
        val canonical = sorted.first()
        val dup = sorted[1]
        var moved = 0
        val chunk = ArrayList<Pair<String, Int>>(5_000)

        while (true) {
            if (shouldPause()) {
                return ConsolidationStepResult(false, totalDuplicatePlaylists, moved, "paused")
            }
            chunk.clear()
            rdb.rawQuery(
                "SELECT channel_id, position FROM playlist_channels WHERE playlist_id = ? LIMIT 5000",
                arrayOf(dup.id),
            ).use { cur ->
                while (cur.moveToNext()) {
                    chunk.add(cur.getString(0) to cur.getInt(1))
                }
            }
            if (chunk.isEmpty()) break

            timedWriteLock("consolidateHostPlaylist") {
                val wdb = writableDatabase
                wdb.beginTransaction()
                try {
                    wdb.compileStatement(
                        "INSERT OR IGNORE INTO playlist_channels(playlist_id, channel_id, position) VALUES (?, ?, ?)",
                    ).use { ins ->
                        wdb.compileStatement(
                            "DELETE FROM playlist_channels WHERE playlist_id = ? AND channel_id = ?",
                        ).use { del ->
                            for ((chId, pos) in chunk) {
                                ins.clearBindings()
                                ins.bindString(1, canonical.id)
                                ins.bindString(2, chId)
                                ins.bindLong(3, pos.toLong())
                                ins.execute()

                                del.clearBindings()
                                del.bindString(1, dup.id)
                                del.bindString(2, chId)
                                del.execute()
                            }
                        }
                    }
                    wdb.setTransactionSuccessful()
                } finally {
                    wdb.endTransaction()
                }
            }
            moved += chunk.size
            if (moved % 50_000 == 0) {
                runCatching { checkpointWal(truncate = false) }
            }
            runCatching { Thread.sleep(80L) }
        }

        timedWriteLock("consolidateHostPlaylistFinish") {
            val wdb = writableDatabase
            wdb.beginTransaction()
            try {
                wdb.execSQL("UPDATE channels SET playlist_id = ? WHERE playlist_id = ?", arrayOf(canonical.id, dup.id))
                wdb.execSQL("DELETE FROM playlists WHERE id = ?", arrayOf(dup.id))
                val newCount = wdb.rawQuery(
                    "SELECT COUNT(*) FROM playlist_channels WHERE playlist_id = ?",
                    arrayOf(canonical.id),
                ).use { if (it.moveToFirst()) it.getInt(0) else canonical.channelCount }
                wdb.execSQL("UPDATE playlists SET channel_count = ? WHERE id = ?", arrayOf(newCount, canonical.id))
                wdb.setTransactionSuccessful()
            } finally {
                wdb.endTransaction()
            }
        }
        disabledPlaylistsCache = null
        runCatching { checkpointWal(truncate = false) }
        ActivityLog.event("Catalogo", "Accorpata playlist '${dup.name}' in '${canonical.name}' ($host, $moved collegamenti)", "OK")
        return ConsolidationStepResult(true, totalDuplicatePlaylists - 1, moved, "merged:${dup.id}->${canonical.id}")
    }

    fun deleteXtreamAccount(host: String, username: String, password: String): Int {
        val normHost = host.trim().lowercase(Locale.US)
        val deleted = timedWriteLock("deleteXtreamAccount") {
            writableDatabase.compileStatement(
                "DELETE FROM xtream_accounts WHERE host = ? AND username = ? AND password = ?",
            ).use { st ->
                st.bindString(1, normHost)
                st.bindString(2, username)
                st.bindString(3, password)
                st.executeUpdateDelete()
            }
        }
        if (xtreamAccountsLoaded) reloadXtreamHostCache(normHost)
        return deleted
    }

    fun markXtreamAccountCooldown(
        host: String,
        username: String,
        password: String,
        cooldownSec: Long = 900L,
    ) {
        val normHost = host.trim().lowercase(Locale.US)
        val nowSec = System.currentTimeMillis() / 1000L
        synchronized(writeLock) {
            writableDatabase.execSQL(
                """
                UPDATE xtream_accounts
                SET cooldown_until = ?, last_checked_at = ?
                WHERE host = ? AND username = ? AND password = ?
                """.trimIndent(),
                arrayOf(nowSec + cooldownSec, nowSec, normHost, username, password),
            )
        }
        ActivityLog.event("Account","Sospensione per $cooldownSec s","WARN")
        if (xtreamAccountsLoaded) reloadXtreamHostCache(normHost)
    }

    fun seedXtreamAccountsFromExistingCatalog(maxPlaylists: Int = 1000): Int {
        val harvested = LinkedHashMap<String, XtreamAccountRow>(256)
        val db = readableDatabase
        val pls = listPlaylists().take(maxPlaylists)
        for (pl in pls) {
            if (pl.url.isNotBlank()) {
                parseXtreamPlaylistUrl(pl.url, pl.id)?.let { row ->
                    harvested["${row.host}|${row.username}|${row.password}"] = row
                }
            }
            if (pl.channelCount > 0) {
                runCatching {
                    db.rawQuery(
                        "SELECT url FROM channels WHERE playlist_id = ? LIMIT 5",
                        arrayOf(pl.id),
                    ).use { c ->
                        while (c.moveToNext()) {
                            val parts = parseXtreamUrlParts(c.getString(0).orEmpty()) ?: continue
                            val k = "${parts.host}|${parts.username}|${parts.password}"
                            if (k !in harvested) {
                                harvested[k] = XtreamAccountRow(
                                    host = parts.host,
                                    scheme = parts.scheme,
                                    username = parts.username,
                                    password = parts.password,
                                    playlistId = pl.id,
                                )
                            }
                            break
                        }
                    }
                }
            }
        }
        return if (harvested.isNotEmpty()) upsertXtreamAccountsBatch(harvested.values) else 0
    }

    private fun expandXtreamCredentialAlts(baseAlts: List<IptvChannel>, limit: Int): List<IptvChannel> {
        if (baseAlts.isEmpty()) return baseAlts
        val nowSec = System.currentTimeMillis() / 1000L
        val out = ArrayList<IptvChannel>(limit)
        val seenUrls = LinkedHashSet<String>(limit * 2)
        for (alt in baseAlts) {
            if (out.size >= limit) break
            val u = alt.url.trim()
            if (u.isNotBlank() && seenUrls.add(u)) {
                out.add(alt)
            }
        }
        if (out.size >= limit) return out
        for (alt in baseAlts) {
            if (out.size >= limit) break
            val parts = parseXtreamUrlParts(alt.url) ?: continue
            val pool = listXtreamAccountsForHost(parts.host)
            if (pool.size <= 1) continue
            var addedForHost = 0
            for (acc in pool) {
                if (out.size >= limit || addedForHost >= 3) break
                if (acc.cooldownUntil > nowSec) continue
                val typePart = if (parts.typeSegment.isNotBlank()) "${parts.typeSegment}/" else ""
                val rebuilt = "${acc.scheme}://${parts.host}/$typePart${acc.username}/${acc.password}/${parts.tail}"
                if (seenUrls.add(rebuilt)) {
                    out.add(alt.copy(id = "${alt.id}#xa${acc.id}", url = rebuilt))
                    addedForHost++
                }
            }
        }
        return out
    }

    /* ------------------------------------------------------------------ */
    /* Autonomous Source Queue & Smart Stream Deduplication               */
    /* ------------------------------------------------------------------ */

    fun resetStuckDownloadingAutonomousLinks(): Int = synchronized(writeLock) {
        val db = writableDatabase
        val now = System.currentTimeMillis() / 1000
        db.compileStatement(
            "UPDATE autonomous_link_queue SET status = 'pending', next_attempt_at = 0, updated_at = ? WHERE status = 'downloading'",
        ).use { st ->
            st.bindLong(1, now)
            st.executeUpdateDelete()
        }
    }

    fun upsertAutonomousLinks(seeds: List<AutonomousLinkSeed>): AutonomousIngestDbResult {
        ActivityLog.event("Sorgenti","Integrazione di ${seeds.size} link nella coda")
        if (seeds.isEmpty()) return AutonomousIngestDbResult(0, 0, 0)
        return synchronized(writeLock) {
            val db = writableDatabase
            val importedUrls = HashSet<String>()
            db.rawQuery(
                "SELECT url, status FROM playlists WHERE url IS NOT NULL AND url != ''",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val st = c.getString(1).orEmpty()
                    if (st == "ok" || st == "warn" || st == "importing") {
                        val norm = normalizePlaylistUrl(c.getString(0).orEmpty())
                        if (norm.isNotBlank()) importedUrls.add(norm)
                    }
                }
            }
            val queuedUrls = HashSet<String>()
            db.rawQuery("SELECT normalized_url FROM autonomous_link_queue", null).use { c ->
                while (c.moveToNext()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { queuedUrls.add(it) }
                }
            }
            var inserted = 0
            var alreadyQueued = 0
            var alreadyImported = 0
            val seenBatch = HashSet<String>(seeds.size)
            val now = System.currentTimeMillis() / 1000
            db.beginTransaction()
            try {
                db.compileStatement(
                    """
                    INSERT OR IGNORE INTO autonomous_link_queue
                    (id, url, normalized_url, host, label, source_kind, status, attempts, distinct_days, time_slots,
                     next_attempt_at, last_attempt_at, first_failed_at, last_error, playlist_id, content_hash, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'pending', 0, '', '', 0, 0, 0, '', '', '', ?, ?)
                    """.trimIndent(),
                ).use { ins ->
                    for (seed in seeds) {
                        val norm = seed.normalizedUrl.ifBlank { normalizePlaylistUrl(seed.url) }
                        if (norm.isBlank() || !seenBatch.add(norm)) continue
                        if (norm in importedUrls) {
                            alreadyImported++
                            continue
                        }
                        if (norm in queuedUrls) {
                            alreadyQueued++
                            continue
                        }
                        val id = "alq_" + UUID.randomUUID().toString().replace("-", "").take(12)
                        ins.clearBindings()
                        ins.bindString(1, id)
                        ins.bindString(2, seed.url)
                        ins.bindString(3, norm)
                        ins.bindString(4, seed.host.lowercase(Locale.US))
                        ins.bindString(5, seed.label.take(120))
                        ins.bindString(6, seed.sourceKind.take(32))
                        ins.bindLong(7, now)
                        ins.bindLong(8, now)
                        if (ins.executeInsert() != -1L) {
                            inserted++
                            queuedUrls.add(norm)
                        } else {
                            alreadyQueued++
                        }
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            ActivityLog.event("Sorgenti","Coda · $inserted nuovi · $alreadyQueued già in coda · $alreadyImported importati","OK")
            AutonomousIngestDbResult(
                inserted = inserted,
                alreadyQueued = alreadyQueued,
                alreadyImported = alreadyImported,
            )
        }
    }

    private fun readAutonomousLinkRow(c: Cursor): AutonomousLinkEntry {
        val daysRaw = c.getString(8).orEmpty()
        val slotsRaw = c.getString(9).orEmpty()
        return AutonomousLinkEntry(
            id = c.getString(0),
            url = c.getString(1),
            normalizedUrl = c.getString(2),
            host = c.getString(3).orEmpty(),
            label = c.getString(4).orEmpty(),
            sourceKind = c.getString(5).orEmpty(),
            status = c.getString(6).orEmpty(),
            attempts = c.getInt(7),
            distinctDays = daysRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            timeSlots = slotsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            nextAttemptAt = c.getLong(10),
            lastAttemptAt = c.getLong(11),
            firstFailedAt = c.getLong(12),
            lastError = c.getString(13).orEmpty(),
            playlistId = c.getString(14).orEmpty(),
            contentHash = c.getString(15).orEmpty(),
            createdAt = c.getLong(16),
            updatedAt = c.getLong(17),
        )
    }

    fun countActiveOrImportingPlaylistsForHost(host: String, excludePlaylistId: String = ""): Int {
        val cleanHost = host.trim().lowercase(Locale.US)
        if (cleanHost.isEmpty()) return 0
        val hostNoPort = cleanHost.substringBefore(':')
        var count = 0
        readableDatabase.rawQuery(
            """
            SELECT id, url, name FROM playlists
            WHERE enabled = 1 AND ((status = 'ok' AND channel_count > 0) OR status = 'importing')
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val pid = c.getString(0).orEmpty()
                if (excludePlaylistId.isNotBlank() && pid == excludePlaylistId) continue
                val rawUrl = c.getString(1).orEmpty()
                val rawName = c.getString(2).orEmpty().lowercase(Locale.US)
                val uriHost = if (rawUrl.isNotBlank()) {
                    runCatching {
                        val u = URI(rawUrl)
                        val h = u.host?.lowercase(Locale.US).orEmpty()
                        if (h.isNotEmpty() && u.port > 0) "$h:${u.port}" to h else h to h
                    }.getOrNull()
                } else null
                val urlMatches = uriHost != null && (
                    uriHost.first == cleanHost ||
                        uriHost.second == cleanHost ||
                        uriHost.first == hostNoPort ||
                        uriHost.second == hostNoPort
                    )
                val nameMatches = rawName.startsWith("${hostNoPort}_") || rawName.startsWith("${cleanHost}_")
                if (urlMatches || nameMatches) count++
            }
        }
        return count
    }

    fun skipCappedXtreamHostsInQueue(maxPerHost: Int): Int {
        if (maxPerHost <= 0) return 0
        val candidateHosts = ArrayList<String>()
        readableDatabase.rawQuery(
            """
            SELECT DISTINCT LOWER(host)
            FROM autonomous_link_queue
            WHERE status IN ('pending', 'retry_wait')
              AND host IS NOT NULL AND host != ''
              AND LOWER(url) LIKE '%get.php%'
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val h = c.getString(0).orEmpty().trim()
                if (h.isNotEmpty()) candidateHosts.add(h)
            }
        }
        if (candidateHosts.isEmpty()) return 0

        val capped = ArrayList<Pair<String, Int>>()
        for (h in candidateHosts) {
            val active = countActiveOrImportingPlaylistsForHost(h)
            if (active >= maxPerHost) {
                capped.add(h to active)
            }
        }
        if (capped.isEmpty()) return 0

        val harvested = LinkedHashMap<String, XtreamAccountRow>()
        val hostsPh = capped.joinToString(",") { "?" }
        readableDatabase.rawQuery(
            """
            SELECT url
            FROM autonomous_link_queue
            WHERE status IN ('pending', 'retry_wait')
              AND LOWER(host) IN ($hostsPh)
              AND LOWER(url) LIKE '%get.php%'
            """.trimIndent(),
            capped.map { it.first }.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val url = c.getString(0).orEmpty()
                parseXtreamPlaylistUrl(url)?.let { acc ->
                    harvested["${acc.host}|${acc.username}|${acc.password}"] = acc
                }
            }
        }
        if (harvested.isNotEmpty()) {
            runCatching { upsertXtreamAccountsBatch(harvested.values) }
        }

        val nowSec = System.currentTimeMillis() / 1000L
        var totalUpdated = 0
        synchronized(writeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.compileStatement(
                    """
                    UPDATE autonomous_link_queue
                    SET status = 'duplicate',
                        last_error = ?,
                        next_attempt_at = 0,
                        updated_at = ?
                    WHERE status IN ('pending', 'retry_wait')
                      AND LOWER(host) = ?
                      AND LOWER(url) LIKE '%get.php%'
                    """.trimIndent(),
                ).use { st ->
                    for ((host, activeCount) in capped) {
                        val reason = "Credenziale salvata nel pool Xtream ($host · $activeCount playlist già attive)".take(280)
                        st.clearBindings()
                        st.bindString(1, reason)
                        st.bindLong(2, nowSec)
                        st.bindString(3, host)
                        totalUpdated += st.executeUpdateDelete()
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
        if (totalUpdated > 0) {
            Log.i("CasaAutoSource", "Batch-skipped $totalUpdated redundant Xtream links across ${capped.size} already-covered hosts")
        }
        return totalUpdated
    }

    fun pickNextDueAutonomousLinks(
        nowSec: Long,
        limit: Int,
        excludedHosts: Set<String>,
    ): List<AutonomousLinkEntry> {
        if (limit <= 0) return emptyList()
        val normalizedExcluded = excludedHosts
            .map { it.trim().lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
            .distinct()
        val selected = ArrayList<AutonomousLinkEntry>(limit)
        val pickedHosts = HashSet<String>(normalizedExcluded)

        val hostArgs = ArrayList<String>(normalizedExcluded.size + 2).apply {
            add(nowSec.toString())
            addAll(normalizedExcluded)
            add((limit * 4).coerceAtLeast(16).toString())
        }
        val excludedClause = if (normalizedExcluded.isNotEmpty()) {
            val ph = normalizedExcluded.joinToString(",") { "?" }
            "AND LOWER(host) NOT IN ($ph)"
        } else ""

        val eligibleHosts = ArrayList<String>()
        readableDatabase.rawQuery(
            """
            SELECT DISTINCT LOWER(host)
            FROM autonomous_link_queue
            WHERE status IN ('pending', 'retry_wait')
              AND next_attempt_at <= ?
              $excludedClause
            LIMIT ?
            """.trimIndent(),
            hostArgs.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                eligibleHosts.add(c.getString(0).orEmpty())
            }
        }

        for (h in eligibleHosts) {
            if (selected.size >= limit) break
            if (h.isNotEmpty() && h in pickedHosts) continue
            val rowSql = if (h.isEmpty()) {
                """
                SELECT id, url, normalized_url, host, label, source_kind, status, attempts,
                       distinct_days, time_slots, next_attempt_at, last_attempt_at, first_failed_at,
                       last_error, playlist_id, content_hash, created_at, updated_at
                FROM autonomous_link_queue
                WHERE status IN ('pending', 'retry_wait') AND next_attempt_at <= ? AND (host IS NULL OR host = '')
                ORDER BY CASE WHEN status = 'pending' THEN 0 ELSE 1 END, next_attempt_at ASC, attempts ASC, created_at ASC
                LIMIT 1
                """.trimIndent()
            } else {
                """
                SELECT id, url, normalized_url, host, label, source_kind, status, attempts,
                       distinct_days, time_slots, next_attempt_at, last_attempt_at, first_failed_at,
                       last_error, playlist_id, content_hash, created_at, updated_at
                FROM autonomous_link_queue
                WHERE status IN ('pending', 'retry_wait') AND next_attempt_at <= ? AND LOWER(host) = ?
                ORDER BY CASE WHEN status = 'pending' THEN 0 ELSE 1 END, next_attempt_at ASC, attempts ASC, created_at ASC
                LIMIT 1
                """.trimIndent()
            }
            val rowArgs = if (h.isEmpty()) arrayOf(nowSec.toString()) else arrayOf(nowSec.toString(), h)
            readableDatabase.rawQuery(rowSql, rowArgs).use { c ->
                if (c.moveToFirst()) {
                    val entry = readAutonomousLinkRow(c)
                    val hk = entry.host.lowercase(Locale.US)
                    if (hk.isEmpty() || hk !in pickedHosts) {
                        selected.add(entry)
                        if (hk.isNotEmpty()) pickedHosts.add(hk)
                    }
                }
            }
        }

        return selected
    }

    fun markAutonomousLinkDownloading(id: String, nowSec: Long) = synchronized(writeLock) {
        ActivityLog.event("Sorgenti","Download ${ActivityLog.ref(id)}")
        writableDatabase.compileStatement(
            "UPDATE autonomous_link_queue SET status = 'downloading', last_attempt_at = ?, updated_at = ? WHERE id = ?",
        ).use { st ->
            st.bindLong(1, nowSec)
            st.bindLong(2, nowSec)
            st.bindString(3, id)
            st.executeUpdateDelete()
        }
    }

    fun markAutonomousLinkImported(id: String, playlistId: String, contentHash: String, nowSec: Long) =
        synchronized(writeLock) {
            ActivityLog.event("Sorgenti","In coda ${ActivityLog.ref(id)} → ${ActivityLog.ref(playlistId)}")
            writableDatabase.compileStatement(
                """
                UPDATE autonomous_link_queue
                SET status = 'imported', playlist_id = ?, content_hash = ?, last_error = '',
                    next_attempt_at = 0, updated_at = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { st ->
                st.bindString(1, playlistId)
                st.bindString(2, contentHash)
                st.bindLong(3, nowSec)
                st.bindString(4, id)
                st.executeUpdateDelete()
            }
        }

    fun markAutonomousLinkDuplicate(id: String, reason: String, contentHash: String, nowSec: Long) =
        synchronized(writeLock) {
            writableDatabase.compileStatement(
                """
                UPDATE autonomous_link_queue
                SET status = 'duplicate', content_hash = ?, last_error = ?,
                    next_attempt_at = 0, updated_at = ?
                WHERE id = ?
                """.trimIndent(),
            ).use { st ->
                st.bindString(1, contentHash)
                st.bindString(2, reason.take(280))
                st.bindLong(3, nowSec)
                st.bindString(4, id)
                st.executeUpdateDelete()
            }
        }

    /**
     * Records a failed attempt for an autonomous link.
     * Deletes the link permanently if it failed >= 6 times across >= 4 distinct days
     * and >= 3 distinct time-of-day bands spanning at least 4 days, returning true when pruned.
     */
    fun recordAutonomousLinkFailure(
        id: String,
        error: String,
        nowSec: Long,
        dayKey: String,
        timeSlot: String,
        nextAttemptAt: Long,
    ): Boolean = synchronized(writeLock) {
        val db = writableDatabase
        var curAttempts = 0
        var curDaysRaw = ""
        var curSlotsRaw = ""
        var firstFailed = 0L
        db.rawQuery(
            "SELECT attempts, distinct_days, time_slots, first_failed_at FROM autonomous_link_queue WHERE id = ?",
            arrayOf(id),
        ).use { c ->
            if (!c.moveToFirst()) return@synchronized false
            curAttempts = c.getInt(0)
            curDaysRaw = c.getString(1).orEmpty()
            curSlotsRaw = c.getString(2).orEmpty()
            firstFailed = c.getLong(3)
        }
        val newAttempts = curAttempts + 1
        val newFirstFailed = if (firstFailed > 0L) firstFailed else nowSec
        val days = LinkedHashSet<String>().apply {
            curDaysRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
            if (dayKey.isNotBlank()) add(dayKey.trim())
        }
        val slots = LinkedHashSet<String>().apply {
            curSlotsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { add(it) }
            if (timeSlot.isNotBlank()) add(timeSlot.trim())
        }
        val spanSec = (nowSec - newFirstFailed).coerceAtLeast(0L)
        val shouldPruneDead = newAttempts >= 6 &&
            days.size >= 4 &&
            slots.size >= 3 &&
            spanSec >= 4L * 86_400L

        if (shouldPruneDead) {
            db.beginTransaction()
            try {
                db.delete("autonomous_link_queue", "id = ?", arrayOf(id))
                val prevPruned = db.rawQuery(
                    "SELECT val FROM search_meta WHERE key = 'auto_queue_pruned_count'",
                    null,
                ).use { if (it.moveToFirst()) it.getString(0).toIntOrNull() ?: 0 else 0 }
                db.execSQL(
                    "INSERT OR REPLACE INTO search_meta(key, val) VALUES ('auto_queue_pruned_count', ?)",
                    arrayOf((prevPruned + 1).toString()),
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return@synchronized true
        }

        db.compileStatement(
            """
            UPDATE autonomous_link_queue
            SET status = 'retry_wait',
                attempts = ?,
                distinct_days = ?,
                time_slots = ?,
                next_attempt_at = ?,
                last_attempt_at = ?,
                first_failed_at = ?,
                last_error = ?,
                updated_at = ?
            WHERE id = ?
            """.trimIndent(),
        ).use { st ->
            st.bindLong(1, newAttempts.toLong())
            st.bindString(2, days.joinToString(","))
            st.bindString(3, slots.joinToString(","))
            st.bindLong(4, nextAttemptAt)
            st.bindLong(5, nowSec)
            st.bindLong(6, newFirstFailed)
            st.bindString(7, error.take(280))
            st.bindLong(8, nowSec)
            st.bindString(9, id)
            st.executeUpdateDelete()
        }
        false
    }

    fun listAutonomousLinks(
        statusFilter: String = "",
        query: String = "",
        limit: Int = 100,
        offset: Int = 0,
    ): List<AutonomousLinkEntry> {
        val clauses = ArrayList<String>(2)
        val args = ArrayList<String>(5)
        val st = statusFilter.trim().lowercase(Locale.US)
        if (st.isNotEmpty() && st != "all") {
            clauses.add("status = ?")
            args.add(st)
        }
        val q = query.trim().lowercase(Locale.US)
        if (q.isNotEmpty()) {
            clauses.add("(LOWER(url) LIKE ? OR LOWER(host) LIKE ? OR LOWER(label) LIKE ? OR LOWER(last_error) LIKE ?)")
            val like = "%$q%"
            args.add(like)
            args.add(like)
            args.add(like)
            args.add(like)
        }
        val whereSql = if (clauses.isEmpty()) "" else "WHERE " + clauses.joinToString(" AND ")
        val lim = limit.coerceIn(1, 300)
        val off = offset.coerceAtLeast(0)
        args.add(lim.toString())
        args.add(off.toString())
        return readableDatabase.rawQuery(
            """
            SELECT id, url, normalized_url, host, label, source_kind, status, attempts,
                   distinct_days, time_slots, next_attempt_at, last_attempt_at, first_failed_at,
                   last_error, playlist_id, content_hash, created_at, updated_at
            FROM autonomous_link_queue
            $whereSql
            ORDER BY CASE status
                WHEN 'downloading' THEN 0
                WHEN 'pending' THEN 1
                WHEN 'retry_wait' THEN 2
                WHEN 'imported' THEN 3
                ELSE 4
            END, next_attempt_at ASC, updated_at DESC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            args.toTypedArray(),
        ).use { c -> c.mapAll(::readAutonomousLinkRow) }
    }

    fun autonomousQueueStats(): AutonomousQueueStats {
        val db = readableDatabase
        var pending = 0
        var downloading = 0
        var retryWait = 0
        var imported = 0
        var duplicate = 0
        db.rawQuery(
            "SELECT status, COUNT(*) FROM autonomous_link_queue GROUP BY status",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val st = c.getString(0).orEmpty()
                val cnt = c.getInt(1)
                when (st) {
                    "pending" -> pending += cnt
                    "downloading" -> downloading += cnt
                    "retry_wait" -> retryWait += cnt
                    "imported" -> imported += cnt
                    "duplicate" -> duplicate += cnt
                }
            }
        }
        var prunedDead = 0
        var lastSummary = ""
        var lastDedupeAt = 0L
        runCatching {
            db.rawQuery(
                "SELECT key, val FROM search_meta WHERE key IN ('auto_queue_pruned_count', 'auto_last_dedupe_summary', 'auto_last_dedupe_at')",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    when (c.getString(0)) {
                        "auto_queue_pruned_count" -> prunedDead = c.getString(1).toIntOrNull() ?: 0
                        "auto_last_dedupe_summary" -> lastSummary = c.getString(1).orEmpty()
                        "auto_last_dedupe_at" -> lastDedupeAt = c.getString(1).toLongOrNull() ?: 0L
                    }
                }
            }
        }
        return AutonomousQueueStats(
            pending = pending,
            downloading = downloading,
            retryWait = retryWait,
            imported = imported,
            duplicate = duplicate,
            total = pending + downloading + retryWait + imported + duplicate,
            prunedDead = prunedDead,
            lastDedupeSummary = lastSummary,
            lastDedupeAt = lastDedupeAt,
        )
    }

    fun retryAutonomousLinkNow(id: String): Boolean = synchronized(writeLock) {
        ActivityLog.event("Sorgenti","Nuovo tentativo ${ActivityLog.ref(id)}")
        val now = System.currentTimeMillis() / 1000
        writableDatabase.compileStatement(
            "UPDATE autonomous_link_queue SET status = 'pending', next_attempt_at = 0, updated_at = ? WHERE id = ?",
        ).use { st ->
            st.bindLong(1, now)
            st.bindString(2, id)
            st.executeUpdateDelete() > 0
        }
    }

    fun forceRetryDueNow(): Int = synchronized(writeLock) {
        val now = System.currentTimeMillis() / 1000
        writableDatabase.compileStatement(
            "UPDATE autonomous_link_queue SET next_attempt_at = 0, updated_at = ? WHERE status = 'retry_wait'",
        ).use { st ->
            st.bindLong(1, now)
            st.executeUpdateDelete()
        }
    }

    fun deleteAutonomousLink(id: String): Boolean = synchronized(writeLock) {
        val n = writableDatabase.delete("autonomous_link_queue", "id = ?", arrayOf(id))
        ActivityLog.event("Sorgenti","Rimozione ${ActivityLog.ref(id)} · $n righe")
        n > 0
    }

    fun clearCompletedAutonomousLinks(): Int = synchronized(writeLock) {
        writableDatabase.delete(
            "autonomous_link_queue",
            "status IN ('imported', 'duplicate')",
            null,
        )
    }

    fun extractXtreamMirrorKey(url: String, contentType: String): String? {
        val m = XTREAM_MIRROR_KEY_RE.find(url.trim()) ?: return null
        val host = m.groupValues[1].lowercase(Locale.US)
        val rawType = m.groupValues[2].lowercase(Locale.US)
        val streamId = m.groupValues[3]
        if (host.isBlank() || streamId.isBlank()) return null
        val resolvedType = rawType.ifBlank { contentType.lowercase(Locale.US).ifBlank { "live" } }
        // A credential substitution must reproduce the exact path and format.
        if ('?' in url || '#' in url) return null
        val tail = url.substringAfterLast('/')
        return "${url.substringBefore(':').lowercase(Locale.US)}|$host|$resolvedType|$rawType|$tail"
    }

    // A large WAL can be reusable. Measure pending frames before stopping a run.
    internal fun checkDedupeStorage() {
        val file = appContext.getDatabasePath(DB_NAME)
        check(file.usableSpace > 10L * 1024 * 1024 * 1024) { "Deduplicazione sospesa: spazio insufficiente" }
        if (File("${file.path}-wal").length() < 512L * 1024 * 1024) return
        val db = writableDatabase
        val pageSize = db.compileStatement("PRAGMA page_size").use { it.simpleQueryForLong() }
        db.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null).use { c ->
            check(c.moveToFirst())
            lastWalCheckpoint = "PASSIVE busy=${c.getInt(0)} log=${c.getLong(1)} checkpointed=${c.getLong(2)}"
            ActivityLog.progress("SQLite","pending",lastWalCheckpoint)
            check(c.getInt(0) == 0 &&
                (c.getLong(1) - c.getLong(2)) * pageSize < 1024L * 1024 * 1024) {
                "Deduplicazione sospesa: checkpoint WAL occupato o arretrato di almeno 1 GiB"
            }
        }
    }

    private fun deleteChannelIdsChunked(
        ids: List<String>,
        protectedFavs: Set<String>,
        shouldPause: () -> Boolean = { false },
        streamReplacements: Map<String, String> = emptyMap(),
    ): Int {
        if (ids.isEmpty()) return 0
        val targets = if (protectedFavs.isEmpty()) ids else ids.filter { it !in protectedFavs }
        if (targets.isEmpty()) return 0
        var removedTotal = 0
        for (batch in targets.chunked(400)) {
            while (shouldPause()) {
                runCatching { Thread.sleep(2_000L) }
            }
            synchronized(writeLock) {
                val db = writableDatabase
                db.beginTransaction()
                try {
                    if (streamReplacements.isEmpty() && incompleteImports()) return@synchronized
                    // Recheck both sides and all profiles under the same write transaction.
                    val idsToCheck = (batch + batch.mapNotNull { streamReplacements[it] }).distinct()
                    val marks = idsToCheck.joinToString(",") { "?" }
                    val keys = HashMap<String, String>()
                    val eligible = HashSet<String>()
                    db.rawQuery(
                        """SELECT id FROM channels WHERE id IN ($marks)
                           AND NOT EXISTS (SELECT 1 FROM profile_library WHERE item_id=channels.id AND favorite=1)
                           AND (CAST(? AS INTEGER)=1 OR NOT EXISTS (SELECT 1 FROM playlist_channels WHERE channel_id=channels.id))""",
                        (idsToCheck + if (streamReplacements.isEmpty()) "0" else "1").toTypedArray(),
                    ).use { c ->
                        while (c.moveToNext()) eligible.add(c.getString(0))
                    }
                    val deletable = if (streamReplacements.isEmpty()) {
                        batch.filter { it in eligible }
                    } else {
                        // A favorite can be the destination. Never trust a stale index entry.
                        val accounts = HashMap<String, XtreamUrlParts>()
                        db.rawQuery("""SELECT id,url,content_type FROM channels WHERE id IN ($marks)
                            AND EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id=channels.id)
                            AND NOT EXISTS (SELECT 1 FROM playlists p WHERE p.id=channels.playlist_id
                                AND (p.enabled=0 OR p.status='importing'))""",
                            idsToCheck.toTypedArray()).use { c ->
                            while (c.moveToNext()) {
                                val url = c.getString(1) ?: continue
                                val parts = parseXtreamUrlParts(url) ?: continue
                                val key = extractXtreamMirrorKey(url, c.getString(2).orEmpty()) ?: continue
                                keys[c.getString(0)] = key
                                accounts[c.getString(0)] = parts
                            }
                        }
                        db.compileStatement("SELECT EXISTS(SELECT 1 FROM xtream_accounts WHERE host=? AND username=? AND password=? AND scheme=?)").use { check ->
                            val verified = mutableMapOf<Triple<String, String, String>, Boolean>()
                            batch.filter { id ->
                                val dest = streamReplacements.getValue(id)
                                val acc = accounts[id] ?: return@filter false
                                id in eligible && id != dest && keys[id] == keys[dest] &&
                                    verified.getOrPut(Triple("${acc.scheme}://${acc.host}", acc.username, acc.password)) {
                                        check.bindString(1, acc.host)
                                        check.bindString(2, acc.username)
                                        check.bindString(3, acc.password)
                                        check.bindString(4, acc.scheme)
                                        check.simpleQueryForLong() == 1L
                                    }
                            }
                        }
                    }
                    if (deletable.isEmpty()) return@synchronized
                    if (streamReplacements.isNotEmpty()) {
                        db.compileStatement(
                            """
                            INSERT OR IGNORE INTO playlist_channels (playlist_id, channel_id, position)
                            SELECT playlist_id, ?, position FROM playlist_channels WHERE channel_id = ?
                            """.trimIndent(),
                        ).use { transfer ->
                            for (duplicateId in deletable) {
                                transfer.bindString(1, streamReplacements.getValue(duplicateId))
                                transfer.bindString(2, duplicateId)
                                transfer.executeInsert()
                            }
                        }
                    }
                    val placeholders = deletable.joinToString(",") { "?" }
                    val args = deletable.toTypedArray()
                    db.execSQL("DELETE FROM playlist_channels WHERE channel_id IN ($placeholders)", args)
                    db.execSQL("DELETE FROM live_canonical_map WHERE channel_id IN ($placeholders)", args)
                    db.execSQL("DELETE FROM channels WHERE id IN ($placeholders)", args)
                    val ch = db.compileStatement("SELECT changes()").use { it.simpleQueryForLong().toInt() }
                    if (streamReplacements.isNotEmpty() && ch > 0) ActivityLog.progress("Spostamento","mirror","Lotto · $ch duplicati trasferiti ai canali principali")
                    removedTotal += ch
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            runCatching { Thread.sleep(10L) }
        }
        return removedTotal
    }

    fun cleanupDuplicateStreamsIncremental(
        shouldPause: () -> Boolean,
        onProgress: (phase: String, scanned: Int, removedPlaylists: Int, removedOrphans: Int, removedStreams: Int) -> Unit,
    ): StreamDedupeResult {
        check(catalogTask.compareAndSet(false, true)) { "Catalogo occupato" }
        try {
            return dedupeWhileIdle(shouldPause, onProgress)
        } finally {
            catalogTask.set(false)
        }
    }

    private fun dedupeWhileIdle(
        shouldPause: () -> Boolean,
        onProgress: (String, Int, Int, Int, Int) -> Unit,
    ): StreamDedupeResult {
        val startedMs = System.currentTimeMillis()
        onProgress("streams", 0, 0, 0, 0)
        synchronized(writeLock) {
            writableDatabase.execSQL("CREATE INDEX IF NOT EXISTS idx_dedupe_favorites ON profile_library(item_id) WHERE favorite=1")
        }
        val protectedFavs = listFavoriteChannelIds()
        var scannedRows = 0
        var removedOrphans = 0
        var removedStreams = 0
        var sinceWal = 0

        fun waitWhilePlayback() {
            while (shouldPause()) {
                runCatching { Thread.sleep(2_000L) }
            }
        }

        fun readMetaLong(key: String): Long = runCatching {
            readableDatabase.rawQuery(
                "SELECT val FROM search_meta WHERE key = ? LIMIT 1",
                arrayOf(key),
            ).use { c -> if (c.moveToFirst()) c.getString(0)?.toLongOrNull() ?: 0L else 0L }
        }.getOrDefault(0L)

        fun writeMetaLong(key: String, value: Long) {
            runCatching {
                synchronized(writeLock) {
                    writableDatabase.execSQL(
                        "INSERT OR REPLACE INTO search_meta(key, val) VALUES (?, ?)",
                        arrayOf(key, value.toString()),
                    )
                }
            }
        }

        val maxRowId = readableDatabase.rawQuery("SELECT COALESCE(MAX(rowid), 0) FROM channels", null).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }

        // Scan stream mirrors before the potentially slow playlist deletions.
        val indexFile = File(appContext.noBackupFilesDir, "mirror-index-v1.db")
        var cursorRowId: Long
        val seenHarvestedCreds = HashSet<Triple<String, String, String>>()
        MirrorIndex(indexFile).use { index ->
            cursorRowId = index.cursor().coerceIn(0L, maxRowId)
            while (cursorRowId < maxRowId) {
                waitWhilePlayback()
                val endRowId = (cursorRowId + 25_000L).coerceAtMost(maxRowId)
                val firstIds = HashMap<String, String>()
                val streamKeys = HashMap<String, String>()
                if (seenHarvestedCreds.size >= 4096) seenHarvestedCreds.clear()
                val harvestedBatch = ArrayList<XtreamAccountRow>(32)
                readableDatabase.rawQuery(
                    "SELECT rowid, id, url, content_type, playlist_id FROM channels WHERE rowid > ? AND rowid <= ? ORDER BY rowid ASC",
                    arrayOf(cursorRowId.toString(), endRowId.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        scannedRows++
                        val id = c.getString(1) ?: continue
                        val url = c.getString(2).orEmpty()
                        val ct = c.getString(3).orEmpty()
                        val plId = c.getString(4).orEmpty()
                        val parts = parseXtreamUrlParts(url)
                        if (parts != null) {
                            val credKey = Triple(parts.host, parts.username, parts.password)
                            if (seenHarvestedCreds.add(credKey)) {
                                harvestedBatch.add(
                                    XtreamAccountRow(
                                        host = parts.host,
                                        scheme = parts.scheme,
                                        username = parts.username,
                                        password = parts.password,
                                        playlistId = plId,
                                    ),
                                )
                            }
                        }
                        if (parts == null) continue
                        val key = extractXtreamMirrorKey(url, ct) ?: continue
                        firstIds.getOrPut(key) { id }
                        streamKeys[id] = key
                    }
                }
                checkDedupeStorage()
                index.resolve(firstIds)
                val streamReplacements = HashMap<String, String>()
                for ((id, key) in streamKeys) {
                    val canonical = firstIds.getValue(key)
                    if (id != canonical) streamReplacements[id] = canonical
                }
                if (harvestedBatch.isNotEmpty()) {
                    upsertXtreamAccountsBatch(harvestedBatch)
                }
                if (streamReplacements.isNotEmpty()) {
                    val del = deleteChannelIdsChunked(
                        streamReplacements.keys.toList(),
                        protectedFavs,
                        shouldPause,
                        streamReplacements,
                    )
                    removedStreams += del
                    sinceWal += del
                    if (sinceWal >= 25_000) {
                        sinceWal = 0
                        runIncrementalMaintenance(pages = 8_192)
                    }
                }
                cursorRowId = endRowId
                index.advance(cursorRowId)
                onProgress("streams", scannedRows, 0, 0, removedStreams)
                runCatching { Thread.sleep(15L) }
            }
        }
        SQLiteDatabase.deleteDatabase(indexFile)
        runIncrementalMaintenance(pages = 8_192)

        waitWhilePlayback()
        val removedPlaylists = 0 // Playlist removal requires a separate explicit operation.

        // Recheck orphan status inside each deletion transaction.
        cursorRowId = readMetaLong("dedupe_orphans_cursor_rowid").coerceIn(0L, maxRowId)
        var orphansIter = 0
        val skipOrphans = incompleteImports()
        if (skipOrphans) ActivityLog.event("Deduplica","Orfani rinviati per importazioni incomplete","WARN")
        while (!skipOrphans && cursorRowId < maxRowId) {
            waitWhilePlayback()
            val endRowId = (cursorRowId + 5_000L).coerceAtMost(maxRowId)
            val orphanIds = ArrayList<String>(256)
            readableDatabase.rawQuery(
                """
                SELECT c.id FROM channels c
                WHERE c.rowid > ? AND c.rowid <= ?
                  AND NOT EXISTS (SELECT 1 FROM playlist_channels pc WHERE pc.channel_id = c.id)
                """.trimIndent(),
                arrayOf(cursorRowId.toString(), endRowId.toString()),
            ).use { c ->
                while (c.moveToNext()) orphanIds += c.getString(0)
            }
            scannedRows += (endRowId - cursorRowId).toInt()
            if (orphanIds.isNotEmpty()) {
                checkDedupeStorage()
                val del = deleteChannelIdsChunked(orphanIds, protectedFavs, shouldPause)
                removedOrphans += del
                sinceWal += del
                if (sinceWal >= 25_000) {
                    sinceWal = 0
                    checkpointWal(truncate = false)
                }
            }
            cursorRowId = endRowId
            orphansIter++
            if (orphansIter % 20 == 0) {
                writeMetaLong("dedupe_orphans_cursor_rowid", cursorRowId)
            }
            onProgress("orphans", scannedRows, removedPlaylists, removedOrphans, removedStreams)
        }
        writeMetaLong("dedupe_orphans_cursor_rowid", 0L)

        // Phase 4: refresh playlist channel counts + search/stats state
        onProgress("finalize", scannedRows, removedPlaylists, removedOrphans, removedStreams)
        val totalDeleted = removedOrphans + removedStreams
        if (removedPlaylists > 0 || totalDeleted > 0) {
            val playlistCounts = HashMap<String, Int>()
            run {
                readableDatabase.rawQuery(
                    "SELECT playlist_id, COUNT(*) FROM playlist_channels GROUP BY playlist_id",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val pid = c.getString(0) ?: continue
                        playlistCounts[pid] = c.getInt(1)
                    }
                }
            }
            val playlistIds = runCatching {
                readableDatabase.rawQuery("SELECT id FROM playlists", null).use { c ->
                    buildList {
                        while (c.moveToNext()) {
                            c.getString(0)?.let { add(it) }
                        }
                    }
                }
            }.getOrDefault(emptyList())
            synchronized(writeLock) {
                val wdb = writableDatabase
                wdb.beginTransaction()
                try {
                    if (playlistIds.isNotEmpty()) {
                        wdb.compileStatement("UPDATE playlists SET channel_count = ? WHERE id = ? AND status != 'importing'").use { stmt ->
                            for (pid in playlistIds) {
                                stmt.clearBindings()
                                stmt.bindLong(1, (playlistCounts[pid] ?: 0).toLong())
                                stmt.bindString(2, pid)
                                stmt.executeUpdateDelete()
                            }
                        }
                    }
                    if (totalDeleted > 0) {
                        resetSearchIndexLocked(wdb)
                    }
                    wdb.setTransactionSuccessful()
                } finally {
                    wdb.endTransaction()
                }
            }
            checkpointWal(truncate = false)
            invalidateCatalogCache()
        }
        val durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val nowSec = System.currentTimeMillis() / 1000
        val summary = (if (skipOrphans) "Pulizia orfani rinviata per import incompleti · " else "") +
            "Playlist rimosse: $removedPlaylists · Orfani rimossi: $removedOrphans · Flussi duplicati rimossi: $removedStreams (${durationMs / 1000}s)"
        synchronized(writeLock) {
            val wdb = writableDatabase
            wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('auto_last_dedupe_summary', ?)", arrayOf(summary))
            wdb.execSQL("INSERT OR REPLACE INTO search_meta(key, val) VALUES ('auto_last_dedupe_at', ?)", arrayOf(nowSec.toString()))
        }
        return StreamDedupeResult(
            removedPlaylists = removedPlaylists,
            removedOrphans = removedOrphans,
            removedDuplicateStreams = removedStreams,
            scannedRows = scannedRows,
            durationMs = durationMs,
        )
    }

    /* ------------------------------------------------------------------ */
    /* Watch History, Watched State, Metadata Cache & Cross-Country Match  */
    /* ------------------------------------------------------------------ */

    fun setItemWatched(profileId: String, itemId: String, watched: Boolean) {
        val nowSec = System.currentTimeMillis() / 1000
        synchronized(writeLock) {
            writableDatabase.execSQL(
                """
                INSERT INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count, position_ms, duration_ms, watched)
                VALUES (?, ?, 0, ?, ?, 0, 0, ?)
                ON CONFLICT(profile_id, item_id)
                DO UPDATE SET watched = excluded.watched,
                              position_ms = CASE WHEN excluded.watched = 1 AND profile_library.position_ms > 1 THEN 0 ELSE profile_library.position_ms END
                """.trimIndent(),
                arrayOf(profileId, itemId, if (watched) nowSec else 0L, if (watched) 1 else 0, if (watched) 1 else 0),
            )
        }
    }

    fun getWatchedIds(profileId: String, itemIds: Collection<String>): Set<String> {
        if (itemIds.isEmpty()) return emptySet()
        val result = HashSet<String>(itemIds.size)
        val db = readableDatabase
        itemIds.distinct().chunked(400).forEach { chunk ->
            val ph = chunk.joinToString(",") { "?" }
            val args = (listOf(profileId) + chunk).toTypedArray()
            db.rawQuery(
                """
                SELECT item_id FROM profile_library
                WHERE profile_id = ?
                  AND (COALESCE(watched, 0) = 1 OR (duration_ms > 0 AND position_ms >= (duration_ms * 92) / 100))
                  AND item_id IN ($ph)
                """.trimIndent(),
                args,
            ).use { c ->
                while (c.moveToNext()) result += c.getString(0)
            }
        }
        return result
    }

    fun getVodMetadataCache(cacheKey: String): Pair<String, Long>? {
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT payload_json, updated_at FROM vod_metadata_cache WHERE cache_key = ? LIMIT 1",
                arrayOf(cacheKey),
            ).use { c ->
                if (c.moveToFirst()) c.getString(0) to c.getLong(1) else null
            }
        }.getOrNull()
    }

    fun putVodMetadataCache(cacheKey: String, payloadJson: String, updatedAt: Long = System.currentTimeMillis()) {
        synchronized(writeLock) {
            runCatching {
                writableDatabase.execSQL(
                    "INSERT OR REPLACE INTO vod_metadata_cache(cache_key, payload_json, updated_at) VALUES (?, ?, ?)",
                    arrayOf(cacheKey, payloadJson, updatedAt),
                )
            }
        }
    }

    fun startOrUpdateWatchHistory(
        profileId: String,
        itemId: String,
        historyId: Long?,
        deviceName: String,
        atSec: Long = System.currentTimeMillis() / 1000,
    ): Long {
        val cleanDevice = deviceName.trim().take(80)
        synchronized(writeLock) {
            val db = writableDatabase
            if (historyId != null && historyId > 0L) {
                var startedAt = -1L
                db.rawQuery(
                    "SELECT started_at FROM watch_history WHERE id = ? AND profile_id = ? LIMIT 1",
                    arrayOf(historyId.toString(), profileId),
                ).use { c ->
                    if (c.moveToFirst()) startedAt = c.getLong(0)
                }
                if (startedAt > 0L) {
                    val endSec = maxOf(startedAt, atSec)
                    val dur = (endSec - startedAt).coerceAtLeast(0L)
                    db.execSQL(
                        "UPDATE watch_history SET ended_at = ?, duration_sec = ? WHERE id = ? AND profile_id = ?",
                        arrayOf(endSec, dur, historyId, profileId),
                    )
                    return historyId
                }
            }
            // Coalesce rapid reconnects on the same channel + device within 60 seconds
            var recentId = -1L
            var recentStart = 0L
            db.rawQuery(
                """
                SELECT id, started_at, ended_at FROM watch_history
                WHERE profile_id = ? AND item_id = ? AND device_name = ?
                ORDER BY id DESC LIMIT 1
                """.trimIndent(),
                arrayOf(profileId, itemId, cleanDevice),
            ).use { c ->
                if (c.moveToFirst()) {
                    val lastEnd = c.getLong(2)
                    if (atSec - lastEnd <= 60L) {
                        recentId = c.getLong(0)
                        recentStart = c.getLong(1)
                    }
                }
            }
            if (recentId > 0L) {
                val endSec = maxOf(recentStart, atSec)
                val dur = (endSec - recentStart).coerceAtLeast(0L)
                db.execSQL(
                    "UPDATE watch_history SET ended_at = ?, duration_sec = ? WHERE id = ?",
                    arrayOf(endSec, dur, recentId),
                )
                return recentId
            }

            val ch = getChannel(itemId)
            val name = ch?.name ?: itemId
            val contentType = ch?.contentType ?: "live"
            val country = ch?.country ?: ""
            val logo = ch?.logo.orEmpty()
            val stmt = db.compileStatement(
                """
                INSERT INTO watch_history(profile_id, item_id, channel_name, content_type, country, logo, started_at, ended_at, duration_sec, device_name)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                """.trimIndent(),
            )
            stmt.bindString(1, profileId)
            stmt.bindString(2, itemId)
            stmt.bindString(3, name)
            stmt.bindString(4, contentType)
            stmt.bindString(5, country)
            stmt.bindString(6, logo)
            stmt.bindLong(7, atSec)
            stmt.bindLong(8, atSec)
            stmt.bindString(9, cleanDevice)
            val rowId = stmt.executeInsert()
            // Keep at most 1500 rows per profile
            runCatching {
                db.execSQL(
                    """
                    DELETE FROM watch_history
                    WHERE profile_id = ? AND id NOT IN (
                        SELECT id FROM watch_history WHERE profile_id = ? ORDER BY started_at DESC, id DESC LIMIT 1500
                    )
                    """.trimIndent(),
                    arrayOf(profileId, profileId),
                )
            }
            return rowId
        }
    }

    fun finishWatchHistory(
        profileId: String,
        historyId: Long?,
        itemId: String? = null,
        deviceName: String = "",
        atSec: Long = System.currentTimeMillis() / 1000,
    ) {
        synchronized(writeLock) {
            val db = writableDatabase
            val targetId = if (historyId != null && historyId > 0L) {
                historyId
            } else if (!itemId.isNullOrBlank()) {
                db.rawQuery(
                    "SELECT id FROM watch_history WHERE profile_id = ? AND item_id = ? AND (? = '' OR device_name = ?) ORDER BY id DESC LIMIT 1",
                    arrayOf(profileId, itemId, deviceName.trim(), deviceName.trim()),
                ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
            } else {
                -1L
            }
            if (targetId <= 0L) return
            var startedAt = -1L
            db.rawQuery(
                "SELECT started_at FROM watch_history WHERE id = ? AND profile_id = ? LIMIT 1",
                arrayOf(targetId.toString(), profileId),
            ).use { if (it.moveToFirst()) startedAt = it.getLong(0) }
            if (startedAt > 0L) {
                val endSec = maxOf(startedAt, atSec)
                val dur = (endSec - startedAt).coerceAtLeast(0L)
                db.execSQL(
                    "UPDATE watch_history SET ended_at = ?, duration_sec = ? WHERE id = ? AND profile_id = ?",
                    arrayOf(endSec, dur, targetId, profileId),
                )
            }
        }
    }

    fun listWatchHistory(profileId: String, limit: Int = 100, offset: Int = 0): Pair<List<WatchHistoryRow>, Int> {
        val db = readableDatabase
        val total = db.rawQuery(
            "SELECT COUNT(*) FROM watch_history WHERE profile_id = ?",
            arrayOf(profileId),
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val rows = db.rawQuery(
            """
            SELECT id, profile_id, item_id, channel_name, content_type, country, logo, started_at, ended_at, duration_sec, device_name
            FROM watch_history
            WHERE profile_id = ?
            ORDER BY started_at DESC, id DESC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            arrayOf(profileId, limit.toString(), offset.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        WatchHistoryRow(
                            id = c.getLong(0),
                            profileId = c.getString(1).orEmpty(),
                            itemId = c.getString(2).orEmpty(),
                            channelName = c.getString(3).orEmpty(),
                            contentType = c.getString(4).orEmpty().ifBlank { "live" },
                            country = c.getString(5).orEmpty(),
                            logo = c.getString(6).orEmpty(),
                            startedAt = c.getLong(7),
                            endedAt = c.getLong(8),
                            durationSec = c.getLong(9),
                            deviceName = c.getString(10).orEmpty(),
                        ),
                    )
                }
            }
        }
        return rows to total
    }

    fun clearWatchHistory(profileId: String) {
        synchronized(writeLock) {
            writableDatabase.delete("watch_history", "profile_id = ?", arrayOf(profileId))
        }
    }

    fun extractCoreChannelBrand(rawName: String): String {
        var s = rawName.trim()
        for (i in 0 until 3) {
            val stripped = SIMILAR_LEADING_TAG_RE.replaceFirst(s, "").trim()
            if (stripped == s || stripped.isBlank()) break
            s = stripped
        }
        s = LIVE_BRACKET_RE.replace(s, " ")
        s = LIVE_SYMBOL_RE.replace(s, " ")
        s = s.replace("Ⓖ", " ").replace("Ⓥ", " ")
        s = LIVE_QUALITY_TOKEN_RE.replace(s, " ")
        s = LIVE_PUNCT_RE.replace(s, " ")
        s = LIVE_SPACE_RE.replace(s, " ").trim().trim('-', ':', '|', '/')
        // Strip trailing country words/codes only when preceded by at least one brand word
        val trailingCountryRe = Regex(
            """^(.{2,}?)\s+(?:usa|us|uk|gb|ita|italy|italia|esp|es|spain|spagna|fra|fr|france|francia|de|ger|germany|germania|jp|jpn|japan|giappone|br|bra|brazil|brasile|pt|portugal|portogallo|mx|mexico|messico|ar|argentina|latam|pl|poland|polonia|tr|turkey|turchia|nl|netherlands|be|belgium|ch|swiss|at|austria|ca|canada|au|australia|ro|romania|gr|greece|ru|russia|ar|arabic|in|india|kr|korea)\s*$""",
            RegexOption.IGNORE_CASE,
        )
        for (i in 0 until 2) {
            val m = trailingCountryRe.matchEntire(s) ?: break
            val candidate = m.groupValues[1].trim()
            if (candidate.length >= 2) s = candidate
        }
        return LIVE_SPACE_RE.replace(s, " ").trim()
    }

    fun findSimilarChannelsAcrossCountries(channel: IptvChannel, limit: Int = 120): Pair<String, List<IptvChannel>> {
        val brand = extractCoreChannelBrand(channel.name)
        if (brand.length < 2) return brand to emptyList()
        val db = readableDatabase
        val enabledWhere = enabledChannelWhere()
        val liveWhere = contentTypeClause("live") ?: "1 = 1"
        val escaped = escapeSqlLikeLiteral(brand)
        val rawMatches = db.rawQuery(
            """
            SELECT c.* FROM channels c
            WHERE $liveWhere AND $enabledWhere
              AND c.name LIKE ? ESCAPE '\'
            LIMIT 600
            """.trimIndent(),
            arrayOf("%$escaped%"),
        ).use { it.mapAll(::readChannel) }

        val brandKey = brand.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
        val wholeWordRe = Regex("""(?:^|\b)${Regex.escape(brand)}(?:\b|$)""", RegexOption.IGNORE_CASE)
        val filtered = rawMatches.filter { cand ->
            val candBrand = extractCoreChannelBrand(cand.name)
            val candKey = candBrand.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
            candKey == brandKey || (brand.length >= 3 && wholeWordRe.containsMatchIn(candBrand))
        }
        // Group best representative per (country, normalizedName)
        val dedup = LinkedHashMap<String, IptvChannel>(filtered.size)
        for (cand in filtered) {
            val k = "${cand.country.uppercase(Locale.ROOT)}|${normalizeAlternativeName(cand.name)}"
            val prev = dedup[k]
            if (prev == null || alternativeReliabilityScore(cand, "") < alternativeReliabilityScore(prev, "")) {
                dedup[k] = cand
            }
        }
        val sorted = dedup.values
            .sortedWith(
                compareBy<IptvChannel> { it.id != channel.id }
                    .thenBy { it.country.isBlank() }
                    .thenBy { it.country.uppercase(Locale.ROOT) }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
            .take(limit)
        return brand to sorted
    }

    fun storageBreakdown(context: Context): Map<String, Long> {
        val dbFile = context.getDatabasePath(DB_NAME)
        val walFile = File("${dbFile.path}-wal")
        val shmFile = File("${dbFile.path}-shm")
        fun dirSize(dir: File): Long {
            if (!dir.exists()) return 0L
            return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        val importsDir = File(context.cacheDir, "m3u_imports")
        val recordingsDir = File(context.filesDir, "recordings")
        return mapOf(
            "dbBytes" to (if (dbFile.exists()) dbFile.length() else 0L),
            "walBytes" to (if (walFile.exists()) walFile.length() else 0L),
            "shmBytes" to (if (shmFile.exists()) shmFile.length() else 0L),
            "importsBytes" to dirSize(importsDir),
            "recordingsBytes" to dirSize(recordingsDir),
        )
    }

    companion object {
        val VALID_ISO_SET = Locale.getISOCountries().toHashSet()
        private val XTREAM_MIRROR_KEY_RE = Regex(
            """^https?://([^/]+)/(?:(live|movie|series)/)?[^/]+/[^/]+/(\d+)(?:\.[a-z0-9]+)?(?:\?.*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val XTREAM_PATH_TYPED_RE = Regex(
            """^(https?)://([^/]+)/(live|movie|series)/([^/?#]+)/([^/?#]+)/([^#]+)$""",
            RegexOption.IGNORE_CASE,
        )
        private val XTREAM_PATH_BARE_RE = Regex(
            """^(https?)://([^/]+)/([^/?#]+)/([^/?#]+)/(\d+(?:\.[a-z0-9]+)?(?:\?[^#]*)?)$""",
            RegexOption.IGNORE_CASE,
        )
        private const val LIVE_CANON_VERSION = "v1"
        private val LIVE_LEADING_TAG_RE = Regex("""^(?:\[([^\]]{2,10})]|\(([^)]{2,10})\)|([A-Za-z0-9]{2,8}(?:-[A-Za-z0-9]{2,4})?))\s*[:|/]\s*""")
        private val SIMILAR_LEADING_TAG_RE = Regex("""^(?:\[[^\]]{1,12}\]|\([^)]{1,12}\)|[A-Za-z0-9]{2,6}\s*[:|\-]|\d{1,4}\s*[:|\-])\s*""")
        private val LIVE_BRACKET_RE = Regex("""\([^)]*\)|\[[^\]]*]""")
        private val LIVE_SYMBOL_RE = Regex("""[✦★☆◈◆●•]+""")
        private val LIVE_QUALITY_TOKEN_RE = Regex("""\b(?:uhd|4k|fhd|hd|sd|hevc|h265|h264|vip|raw|backup|bk|50fps|60fps|aac|mp4|opt|opc|alt)\b""", RegexOption.IGNORE_CASE)
        private val LIVE_PUNCT_RE = Regex("""[|_•·/]+""")
        private val LIVE_SPACE_RE = Regex("""\s+""")
        private val SEARCH_TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")
        private const val DB_NAME = "casatv-server.db"
        private const val DB_VERSION = 2
        private const val CLIENT_TTL_SECONDS = 90
        const val DIAGNOSTIC_RETENTION_DAYS = 14
        private const val DIAGNOSTIC_MAX_ROWS = 50_000
        private const val MAX_VOD_SOURCES_PER_TITLE = 3
        private const val ENABLED_CHANNEL_WHERE = """
            (EXISTS (
                SELECT 1 FROM playlist_channels pc
                JOIN playlists p ON pc.playlist_id = p.id
                WHERE pc.channel_id = c.id AND p.enabled = 1
            ) OR (
                NOT EXISTS (SELECT 1 FROM playlist_channels pc2 WHERE pc2.channel_id = c.id)
                AND NOT EXISTS (SELECT 1 FROM playlists p2 WHERE p2.id = c.playlist_id AND p2.enabled = 0)
            ))
        """

        @Volatile
        private var instance: ServerDatabase? = null

        private fun applyArmedDatabaseSwapIfPending(appCtx: Context) {
            val dbFile = appCtx.getDatabasePath(DB_NAME)
            val parent = dbFile.parentFile ?: return
            val staged = File(parent, "$DB_NAME.staged")
            val armed = File(parent, "$DB_NAME.swap-armed")
            val oldBak = File(parent, "$DB_NAME.old")
            if (!armed.exists()) return
            val expectedBytes = runCatching { armed.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L }.getOrDefault(0L)
            if (!staged.exists() || staged.length() <= 0L || (expectedBytes > 0L && staged.length() != expectedBytes)) {
                Log.e("CasaSync", "Swap annullato: file staged non valido (${staged.length()} vs attesi $expectedBytes)")
                runCatching { armed.delete() }
                return
            }
            val sanityOk = runCatching {
                SQLiteDatabase.openDatabase(staged.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { sdb ->
                    val uv = sdb.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                    val profilesCnt = sdb.rawQuery("SELECT COUNT(*) FROM profiles", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
                    val hasChannel = sdb.rawQuery("SELECT 1 FROM channels LIMIT 1", null).use { it.moveToFirst() }
                    uv == DB_VERSION && profilesCnt >= 1L && hasChannel
                }
            }.getOrElse { err ->
                Log.e("CasaSync", "Controllo pre-swap fallito su staged: ${err.message}", err)
                false
            }
            if (!sanityOk) {
                Log.e("CasaSync", "Swap annullato: controllo rapido su staged fallito (rollback su DB originale)")
                runCatching { armed.delete() }
                return
            }
            for (f in listOf(oldBak, File("${oldBak.path}-wal"), File("${oldBak.path}-shm"))) {
                if (f.exists()) runCatching { f.delete() }
            }
            if (dbFile.exists() && !dbFile.renameTo(oldBak)) {
                Log.e("CasaSync", "Swap annullato: impossibile spostare il DB originale in ${oldBak.name}")
                runCatching { armed.delete() }
                return
            }
            for (sidecar in listOf(File("${dbFile.path}-wal"), File("${dbFile.path}-shm"))) {
                if (sidecar.exists()) runCatching { sidecar.delete() }
            }
            if (!staged.renameTo(dbFile)) {
                Log.e("CasaSync", "Errore critico rename staged -> DB; ripristino backup originale")
                if (oldBak.exists()) oldBak.renameTo(dbFile)
                runCatching { armed.delete() }
                return
            }
            for (extra in listOf(File("${staged.path}-wal"), File("${staged.path}-shm"), armed)) {
                if (extra.exists()) runCatching { extra.delete() }
            }
            runCatching {
                SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { wdb ->
                    wdb.execSQL(
                        "DELETE FROM search_meta WHERE key IN ('catalog_stats_v1', 'catalog_stats_v2', 'live_canon_version', 'live_canon_max_rowid')",
                    )
                }
            }
            runCatching {
                val mirrorFile = File(appCtx.noBackupFilesDir, "mirror-index-v1.db")
                if (mirrorFile.exists()) mirrorFile.delete()
                File("${mirrorFile.path}-wal").takeIf { it.exists() }?.delete()
                File("${mirrorFile.path}-shm").takeIf { it.exists() }?.delete()
            }
            Log.i("CasaSync", "Swap database completato: nuovo DB=${dbFile.length()} byte, backup=${oldBak.length()} byte")
        }

        fun get(context: Context): ServerDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    val appCtx = context.applicationContext
                    applyArmedDatabaseSwapIfPending(appCtx)
                    ServerDatabase(appCtx).also { instance = it }
                }
            }
    }
}

private fun <T> Cursor.mapAll(mapper: (Cursor) -> T): List<T> {
    val out = ArrayList<T>()
    while (moveToNext()) out += mapper(this)
    return out
}
