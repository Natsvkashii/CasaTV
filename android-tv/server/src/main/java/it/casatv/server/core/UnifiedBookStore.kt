package it.casatv.server.core

import android.app.ActivityManager
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Process
import android.util.Log
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

data class UnifiedBookStatus(
    val phase: String,
    val active: Boolean,
    val ready: Boolean,
    val migrating: Boolean,
    val pausedForPlayback: Boolean,
    val scannedRows: Long,
    val maxRowId: Long,
    val progressPercent: Double,
    val entitiesCount: Long,
    val xtreamSourcesCount: Long,
    val rawSourcesCount: Long,
    val hostsCount: Long,
    val bookDbBytes: Long,
    val userDbBytes: Long,
    val legacyDbBytes: Long,
    val rowsPerSec: Long,
    val etaSeconds: Long,
    val nativeCacheMb: Int,
    val mmapMb: Int,
    val deviceTotalRamMb: Long,
    val deviceAvailRamMb: Long,
    val lastError: String = "",
)

/**
 * 3-layer integer-packed catalog store (`casatv-book.db`) + isolated user state (`casatv-user.db`).
 *
 * Replaces bloated `channels` (~37 GB text URLs) + `playlist_channels` (136M+ bridge rows) with:
 * - `entities` (~350K canonical channels/VOD/episodes + FTS4 over 350K titles)
 * - `hosts` (~250 normalized Xtream hosts)
 * - `xtream_sources` (integer-packed `(entity_id, host_id, type_ext, stream_id, query_str)`)
 * - `raw_sources` (non-Xtream URLs verbatim)
 */
class UnifiedBookStore private constructor(context: Context) {

    private val app = context.applicationContext
    private val legacyDb: ServerDatabase get() = ServerDatabase.get(app)
    private val bookHelper = BookDbHelper(app)
    private val userHelper = UserDbHelper(app)
    private val writeLock = Any()
    private val userWriteLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val migratingFlag = AtomicBoolean(false)
    private val statsRefreshing = AtomicBoolean(false)
    private val fastIndexesEnsured = AtomicBoolean(false)
    @Volatile
    private var pausedForPlayback = false
    @Volatile
    private var lastErrorMsg = ""
    @Volatile
    private var currentRowsPerSec = 0L
    @Volatile
    private var currentMaxRowId = 0L
    @Volatile
    private var currentLastRowId = 0L
    @Volatile
    private var currentScannedRows = 0L
    @Volatile
    private var liveEntitiesCount = 0L
    @Volatile
    private var liveXtreamCount = 0L
    @Volatile
    private var liveRawCount = 0L
    @Volatile
    private var livePhase = ""
    @Volatile
    private var migrationStartedMs = 0L
    @Volatile
    private var cachedStats: CatalogStatsSummary? = null
    @Volatile
    private var cachedPhase: String = ""
    private val hostCache = ConcurrentHashMap<String, HostEntry>(256)
    private val vodCatCache = ConcurrentHashMap<String, Pair<Long, List<Pair<String, Int>>>>()
    private val vodCountryCache = ConcurrentHashMap<String, Pair<Long, Map<String, Int>>>()

    @Volatile
    var playbackActiveCheck: (() -> Boolean)? = null

    private data class HostEntry(val id: Long, val scheme: String, val host: String)

    private fun memoryTier(): Triple<Int, Long, Pair<Long, Long>> {
        val mi = ActivityManager.MemoryInfo()
        runCatching {
            val am = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.getMemoryInfo(mi)
        }
        val totalMb = mi.totalMem / (1024L * 1024L)
        val availMb = mi.availMem / (1024L * 1024L)
        val (cacheMb, mmapBytes) = when {
            mi.totalMem >= 6L * 1024L * 1024L * 1024L -> 384 to 2_147_483_648L // 384 MiB native cache + 2 GiB mmap
            mi.totalMem >= 3L * 1024L * 1024L * 1024L -> 128 to 536_870_912L   // 128 MiB native cache + 512 MiB mmap
            else -> 32 to 268_435_456L
        }
        return Triple(cacheMb, mmapBytes, totalMb to availMb)
    }

    private fun getMeta(db: SQLiteDatabase, key: String, defaultVal: String = ""): String =
        runCatching {
            db.rawQuery("SELECT val FROM book_meta WHERE key = ? LIMIT 1", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) ?: defaultVal else defaultVal
            }
        }.getOrDefault(defaultVal)

    private fun setMeta(db: SQLiteDatabase, key: String, value: String) {
        db.compileStatement("INSERT OR REPLACE INTO book_meta(key, val) VALUES (?, ?)").use { st ->
            st.bindString(1, key)
            st.bindString(2, value)
            st.execute()
        }
    }

    fun isMigrating(): Boolean = migratingFlag.get()

    fun isReady(): Boolean {
        if (cachedPhase == PHASE_READY) return true
        val dbFile = app.getDatabasePath(BOOK_DB_NAME)
        if (!dbFile.exists() || dbFile.length() == 0L) return false
        val ph = runCatching { getMeta(bookHelper.readableDatabase, "migration_phase", PHASE_IDLE) }.getOrDefault(PHASE_IDLE)
        cachedPhase = ph
        return ph == PHASE_READY
    }

    fun isActive(): Boolean = Prefs.isUnifiedBookActive(app) && isReady()

    fun invalidateCaches() {
        cachedStats = null
        vodCatCache.clear()
        vodCountryCache.clear()
    }

    fun startOrResumeMigration(forceRestart: Boolean = false): Boolean {
        if (!forceRestart && isReady() && !migratingFlag.get()) {
            if (!Prefs.isUnifiedBookActive(app)) {
                Prefs.setUnifiedBookActive(app, true)
                legacyDb.invalidateCatalogStatsCache()
            }
            ensureFastReadIndexesAsync()
            return false
        }
        if (!migratingFlag.compareAndSet(false, true)) return false
        scope.launch {
            try {
                runMigrationLoop(forceRestart)
            } catch (err: Throwable) {
                lastErrorMsg = err.message ?: err.javaClass.simpleName
                Log.e(TAG, "Migrazione Libro Unico fallita: $lastErrorMsg", err)
                ActivityLog.failure("LibroUnico", "Errore migrazione", err)
            } finally {
                pausedForPlayback = false
                migratingFlag.set(false)
            }
        }
        return true
    }

    private fun shouldYieldToPlayback(): Boolean =
        (playbackActiveCheck?.invoke() == true) ||
            legacyDb.hasActivePlayingClient() ||
            legacyDb.isCatalogFrozen() ||
            legacyDb.directImport.get() ||
            legacyDb.catalogBusy

    private suspend fun waitWhileBusy() {
        while (shouldYieldToPlayback()) {
            pausedForPlayback = true
            delay(2_000L)
        }
        pausedForPlayback = false
    }

    private suspend fun runMigrationLoop(forceRestart: Boolean) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT) }
        lastErrorMsg = ""
        cachedPhase = ""
        livePhase = PHASE_SCANNING

        val bdb = bookHelper.writableDatabase
        if (forceRestart) {
            synchronized(writeLock) {
                bdb.beginTransaction()
                try {
                    bdb.execSQL("DELETE FROM xtream_sources")
                    bdb.execSQL("DELETE FROM raw_sources")
                    bdb.execSQL("DELETE FROM user_id_remap")
                    bdb.execSQL("DELETE FROM entities")
                    bdb.execSQL("DELETE FROM hosts")
                    bdb.execSQL("DELETE FROM book_meta")
                    bdb.setTransactionSuccessful()
                } finally {
                    bdb.endTransaction()
                }
            }
            hostCache.clear()
            Prefs.setUnifiedBookActive(app, false)
        }

        // Boost native SQLite memory outside JVM heap during bulk build
        synchronized(writeLock) {
            runCatching { bdb.rawQuery("PRAGMA journal_mode = OFF", null).use { it.moveToFirst() } }
            runCatching { bdb.execSQL("PRAGMA synchronous = OFF") }
            val (cacheMb, mmapBytes, _) = memoryTier()
            val migrationCacheKb = max(cacheMb * 1024, 262_144)
            runCatching { bdb.execSQL("PRAGMA cache_size = -$migrationCacheKb") }
            runCatching { bdb.execSQL("PRAGMA mmap_size = $mmapBytes") }
            runCatching { bdb.execSQL("PRAGMA temp_store = MEMORY") }
        }

        val ldb = legacyDb.readableDatabase
        val maxRowId = ldb.rawQuery("SELECT COALESCE(MAX(rowid), 0) FROM channels", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }
        currentMaxRowId = maxRowId

        var lastRowId = getMeta(bdb, "last_rowid", "0").toLongOrNull() ?: 0L
        var scannedRows = getMeta(bdb, "scanned_rows", "0").toLongOrNull() ?: 0L
        var phase = getMeta(bdb, "migration_phase", PHASE_SCANNING)
        if (phase == PHASE_IDLE || phase.isBlank()) phase = PHASE_SCANNING
        currentScannedRows = scannedRows

        if (phase == PHASE_SCANNING && lastRowId < maxRowId) {
            synchronized(writeLock) {
                setMeta(bdb, "migration_phase", PHASE_SCANNING)
                setMeta(bdb, "max_rowid", maxRowId.toString())
            }
            ActivityLog.event("LibroUnico", "Avvio migrazione a pieno regime · maxRowId=$maxRowId (da riga $lastRowId)")

            // Load existing hosts & protected user item IDs
            bdb.rawQuery("SELECT id, scheme, host FROM hosts", null).use { c ->
                while (c.moveToNext()) {
                    val e = HostEntry(c.getLong(0), c.getString(1), c.getString(2))
                    hostCache["${e.scheme}|${e.host}"] = e
                }
            }
            val protectedUserIds = HashSet<String>(1024)
            runCatching {
                ldb.rawQuery("SELECT DISTINCT item_id FROM profile_library", null).use { c ->
                    while (c.moveToNext()) c.getString(0)?.let { protectedUserIds.add(it) }
                }
                ldb.rawQuery("SELECT DISTINCT item_id FROM watch_history", null).use { c ->
                    while (c.moveToNext()) c.getString(0)?.let { protectedUserIds.add(it) }
                }
            }

            var approxX = queryLong(bdb, "SELECT COUNT(*) FROM xtream_sources")
            var approxR = queryLong(bdb, "SELECT COUNT(*) FROM raw_sources")
            liveXtreamCount = approxX
            liveRawCount = approxR
            // Bounded entity key cache (~120K entries < 20 MiB heap)
            val entityCache = LruCache<String, EntityMeta>(120_000)
            migrationStartedMs = System.currentTimeMillis()
            val runStartRows = scannedRows
            var lastLogRows = scannedRows
            val batchStep = 100_000L

            val batchRows = ArrayList<LegacyChannelRow>(16_384)
            while (lastRowId < maxRowId) {
                waitWhileBusy()
                val nextEnd = minOf(lastRowId + batchStep, maxRowId)
                batchRows.clear()
                ldb.rawQuery(
                    """
                    SELECT rowid, id, name, url, logo, category, language, country, tvg_id, quality, number, added_at, playlist_id, content_type
                    FROM channels
                    WHERE rowid > ? AND rowid <= ?
                    ORDER BY rowid ASC
                    """.trimIndent(),
                    arrayOf(lastRowId.toString(), nextEnd.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        batchRows.add(
                            LegacyChannelRow(
                                rowid = c.getLong(0),
                                id = c.getString(1).orEmpty(),
                                name = c.getString(2).orEmpty(),
                                url = c.getString(3).orEmpty(),
                                logo = c.getString(4)?.takeIf { it.isNotBlank() },
                                category = c.getString(5).orEmpty(),
                                language = c.getString(6).orEmpty(),
                                country = c.getString(7).orEmpty(),
                                tvgId = c.getString(8).orEmpty(),
                                quality = c.getString(9).orEmpty(),
                                number = c.getInt(10),
                                addedAt = c.getLong(11),
                                playlistId = c.getString(12).orEmpty(),
                                contentType = c.getString(13).orEmpty().ifBlank { "live" },
                            ),
                        )
                    }
                }

                lastRowId = nextEnd
                if (batchRows.isEmpty()) {
                    synchronized(writeLock) {
                        setMeta(bdb, "last_rowid", lastRowId.toString())
                    }
                    continue
                }

                val harvestedCreds = LinkedHashMap<String, ServerDatabase.XtreamAccountRow>(64)
                synchronized(writeLock) {
                    bdb.beginTransaction()
                    try {
                        val insHost = bdb.compileStatement("INSERT OR IGNORE INTO hosts(scheme, host) VALUES (?, ?)")
                        val selHost = bdb.compileStatement("SELECT id FROM hosts WHERE scheme = ? AND host = ? LIMIT 1")
                        val insEntity = bdb.compileStatement(
                            """
                            INSERT OR IGNORE INTO entities
                            (canonical_id, entity_key, content_type, name, name_norm, country, language, category, logo, tvg_id, quality, number, source_count, primary_score, added_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                            """.trimIndent(),
                        )
                        val updEntityLogo = bdb.compileStatement(
                            "UPDATE entities SET logo = ? WHERE id = ? AND (logo IS NULL OR logo = '')",
                        )
                        val updEntityMeta = bdb.compileStatement(
                            """
                            UPDATE entities SET
                                canonical_id = ?, name = ?, name_norm = ?, logo = COALESCE(?, logo),
                                category = CASE WHEN ? != '' AND LOWER(?) != 'general' THEN ? ELSE category END,
                                primary_score = ?
                            WHERE id = ?
                            """.trimIndent(),
                        )
                        val insXSrc = bdb.compileStatement(
                            """
                            INSERT OR IGNORE INTO xtream_sources
                            (entity_id, host_id, type_ext, stream_id, query_str, quality_code, health_score)
                            VALUES (?, ?, ?, ?, ?, ?, 100)
                            """.trimIndent(),
                        )
                        val insRawSrc = bdb.compileStatement(
                            """
                            INSERT OR IGNORE INTO raw_sources
                            (entity_id, url, quality_code, health_score)
                            VALUES (?, ?, ?, 100)
                            """.trimIndent(),
                        )
                        val insRemap = bdb.compileStatement(
                            "INSERT OR REPLACE INTO user_id_remap(old_id, entity_id) VALUES (?, ?)",
                        )

                        try {
                            for (row in batchRows) {
                                scannedRows++
                                val xtParts = parseXtreamSourceParts(row.url)
                                if (xtParts != null) {
                                    harvestedCreds.putIfAbsent(
                                        "${xtParts.host}|${xtParts.username}|${xtParts.password}",
                                        ServerDatabase.XtreamAccountRow(
                                            host = xtParts.host,
                                            scheme = xtParts.scheme,
                                            username = xtParts.username,
                                            password = xtParts.password,
                                            playlistId = row.playlistId,
                                            addedAt = row.addedAt.takeIf { it > 0L } ?: (System.currentTimeMillis() / 1000L),
                                        ),
                                    )
                                }

                                val (eKey, nameNorm, effCountry, score) = buildEntityKeyAndScore(row)
                                var em = entityCache.get(eKey)
                                if (em == null) {
                                    em = loadEntityMetaByKey(bdb, eKey)
                                }
                                val entityId: Long
                                if (em == null) {
                                    insEntity.clearBindings()
                                    insEntity.bindString(1, row.id)
                                    insEntity.bindString(2, eKey)
                                    insEntity.bindString(3, row.contentType)
                                    insEntity.bindString(4, row.name)
                                    insEntity.bindString(5, nameNorm)
                                    insEntity.bindString(6, effCountry)
                                    insEntity.bindString(7, row.language)
                                    insEntity.bindString(8, row.category)
                                    if (row.logo != null) insEntity.bindString(9, row.logo) else insEntity.bindNull(9)
                                    insEntity.bindString(10, row.tvgId)
                                    insEntity.bindString(11, row.quality)
                                    insEntity.bindLong(12, row.number.toLong())
                                    insEntity.bindLong(13, score.toLong())
                                    insEntity.bindLong(14, row.addedAt)
                                    val insertedId = insEntity.executeInsert()
                                    val resolved = if (insertedId > 0L) {
                                        EntityMeta(insertedId, row.id, score, row.logo != null)
                                    } else {
                                        loadEntityMetaByKey(bdb, eKey)
                                            ?: throw IllegalStateException("Impossibile risolvere entity_key=$eKey")
                                    }
                                    entityCache.put(eKey, resolved)
                                    entityId = resolved.id
                                    if (row.id in protectedUserIds || resolved.canonicalId != row.id) {
                                        insRemap.clearBindings()
                                        insRemap.bindString(1, row.id)
                                        insRemap.bindLong(2, entityId)
                                        insRemap.execute()
                                    }
                                } else {
                                    entityId = em.id
                                    if (!em.hasLogo && row.logo != null) {
                                        updEntityLogo.clearBindings()
                                        updEntityLogo.bindString(1, row.logo)
                                        updEntityLogo.bindLong(2, entityId)
                                        updEntityLogo.executeUpdateDelete()
                                        entityCache.put(eKey, em.copy(hasLogo = true))
                                    }
                                    val rowIsProtected = row.id in protectedUserIds
                                    val canonIsProtected = em.canonicalId in protectedUserIds
                                    if ((rowIsProtected && !canonIsProtected) || (rowIsProtected == canonIsProtected && score < em.score)) {
                                        updEntityMeta.clearBindings()
                                        updEntityMeta.bindString(1, row.id)
                                        updEntityMeta.bindString(2, row.name)
                                        updEntityMeta.bindString(3, nameNorm)
                                        if (row.logo != null) updEntityMeta.bindString(4, row.logo) else updEntityMeta.bindNull(4)
                                        updEntityMeta.bindString(5, row.category)
                                        updEntityMeta.bindString(6, row.category)
                                        updEntityMeta.bindString(7, row.category)
                                        updEntityMeta.bindLong(8, score.toLong())
                                        updEntityMeta.bindLong(9, entityId)
                                        updEntityMeta.executeUpdateDelete()
                                        entityCache.put(eKey, EntityMeta(entityId, row.id, score, em.hasLogo || row.logo != null))
                                    }
                                    if (rowIsProtected) {
                                        insRemap.clearBindings()
                                        insRemap.bindString(1, row.id)
                                        insRemap.bindLong(2, entityId)
                                        insRemap.execute()
                                    }
                                }

                                val qCode = encodeQuality(row.quality, row.name).toLong()
                                if (xtParts != null) {
                                    val hKey = "${xtParts.scheme}|${xtParts.host}"
                                    val hostEntry = hostCache[hKey] ?: run {
                                        insHost.clearBindings()
                                        insHost.bindString(1, xtParts.scheme)
                                        insHost.bindString(2, xtParts.host)
                                        val hid = insHost.executeInsert().let { rawId ->
                                            if (rawId > 0L) rawId else {
                                                selHost.clearBindings()
                                                selHost.bindString(1, xtParts.scheme)
                                                selHost.bindString(2, xtParts.host)
                                                selHost.simpleQueryForLong()
                                            }
                                        }
                                        HostEntry(hid, xtParts.scheme, xtParts.host).also { hostCache[hKey] = it }
                                    }
                                    val (typeExt, qStr) = encodeTypeExtAndQuery(xtParts.typeSegment, xtParts.ext, xtParts.query)
                                    insXSrc.clearBindings()
                                    insXSrc.bindLong(1, entityId)
                                    insXSrc.bindLong(2, hostEntry.id)
                                    insXSrc.bindLong(3, typeExt.toLong())
                                    insXSrc.bindLong(4, xtParts.streamId)
                                    insXSrc.bindString(5, qStr)
                                    insXSrc.bindLong(6, qCode)
                                    if (insXSrc.executeInsert() > 0L) approxX++
                                } else {
                                    insRawSrc.clearBindings()
                                    insRawSrc.bindLong(1, entityId)
                                    insRawSrc.bindString(2, row.url)
                                    insRawSrc.bindLong(3, qCode)
                                    if (insRawSrc.executeInsert() > 0L) approxR++
                                }
                            }
                        } finally {
                            insHost.close()
                            selHost.close()
                            insEntity.close()
                            updEntityLogo.close()
                            updEntityMeta.close()
                            insXSrc.close()
                            insRawSrc.close()
                            insRemap.close()
                        }

                        setMeta(bdb, "last_rowid", lastRowId.toString())
                        setMeta(bdb, "scanned_rows", scannedRows.toString())
                        bdb.setTransactionSuccessful()
                    } finally {
                        bdb.endTransaction()
                    }
                }

                if (harvestedCreds.isNotEmpty()) {
                    runCatching { legacyDb.upsertXtreamAccountsBatch(harvestedCreds.values) }
                }

                currentScannedRows = scannedRows
                currentLastRowId = lastRowId
                liveEntitiesCount = max(liveEntitiesCount, entityCache.size().toLong())
                liveXtreamCount = approxX
                liveRawCount = approxR
                val elapsedSec = max(1L, (System.currentTimeMillis() - migrationStartedMs) / 1000L)
                currentRowsPerSec = (scannedRows - runStartRows) / elapsedSec
                if (scannedRows - lastLogRows >= 100_000L || lastRowId >= maxRowId) {
                    lastLogRows = scannedRows
                    val pct = if (maxRowId > 0L) (lastRowId * 100.0 / maxRowId).coerceIn(0.0, 100.0) else 100.0
                    ActivityLog.progress(
                        "LibroUnico",
                        "migrate",
                        String.format(
                            Locale.US,
                            "Migrazione · %.1f%% · %,d flussi · %,d righe/s",
                            pct,
                            scannedRows,
                            currentRowsPerSec,
                        ),
                    )
                }
            }
            synchronized(writeLock) {
                setMeta(bdb, "migration_phase", PHASE_INDEXING)
            }
            phase = PHASE_INDEXING
            livePhase = PHASE_INDEXING
        }

        if (phase == PHASE_INDEXING) {
            waitWhileBusy()
            ActivityLog.event("LibroUnico", "Creazione indici compatti, FTS e conteggi...")
            synchronized(writeLock) {
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_xsrc_entity ON xtream_sources(entity_id, quality_code DESC, health_score DESC)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_rsrc_entity ON raw_sources(entity_id, quality_code DESC, health_score DESC)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_country_num ON entities(content_type, country, number)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_country_sources ON entities(content_type, country, source_count DESC, number)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_cat_num ON entities(content_type, category, number)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_name ON entities(content_type, name COLLATE NOCASE, number)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_country_num ON entities(country, number)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_number ON entities(number)")
                bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_num ON entities(content_type, number)")
                bdb.execSQL(
                    """
                    UPDATE entities SET source_count = MAX(1,
                        (SELECT COUNT(*) FROM xtream_sources x WHERE x.entity_id = entities.id) +
                        (SELECT COUNT(*) FROM raw_sources r WHERE r.entity_id = entities.id)
                    )
                    """.trimIndent(),
                )
                bdb.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS entities_fts USING fts4(content=\"entities\", name, tokenize=unicode61)")
                bdb.execSQL("INSERT INTO entities_fts(entities_fts) VALUES('rebuild')")
                setMeta(bdb, "migration_phase", PHASE_VERIFYING)
            }
            phase = PHASE_VERIFYING
            livePhase = PHASE_VERIFYING
        }

        if (phase == PHASE_VERIFYING) {
            ActivityLog.event("LibroUnico", "Verifica integrità e attivazione WAL...")
            synchronized(writeLock) {
                runCatching { bdb.rawQuery("PRAGMA journal_mode = WAL", null).use { it.moveToFirst() } }
                runCatching { bdb.execSQL("PRAGMA synchronous = NORMAL") }
                runCatching { bdb.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() } }
            }
            val qc = bdb.rawQuery("PRAGMA quick_check", null).use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
            val entCount = queryLong(bdb, "SELECT COUNT(*) FROM entities")
            val xCount = queryLong(bdb, "SELECT COUNT(*) FROM xtream_sources")
            val rCount = queryLong(bdb, "SELECT COUNT(*) FROM raw_sources")
            check(qc.equals("ok", ignoreCase = true)) { "quick_check fallito: $qc" }
            check(entCount > 0L && (xCount + rCount) > 0L) { "Catalogo vuoto dopo migrazione" }

            syncUserDatabase()

            synchronized(writeLock) {
                setMeta(bdb, "migration_phase", PHASE_READY)
            }
            cachedPhase = PHASE_READY
            livePhase = PHASE_READY
            invalidateCaches()
            Prefs.setUnifiedBookActive(app, true)
            legacyDb.invalidateCatalogStatsCache()
            ActivityLog.event(
                "LibroUnico",
                "Libro Unico attivo! $entCount entità, ${xCount + rCount} sorgenti (${app.getDatabasePath(BOOK_DB_NAME).length() / (1024L * 1024L)} MB)",
                "OK",
            )
            Log.i(TAG, "Libro Unico attivo: entities=$entCount xtream_sources=$xCount raw_sources=$rCount")
        }
    }

    fun syncUserDatabase(): Map<String, Long> {
        val ldb = legacyDb.readableDatabase
        val udb = userHelper.writableDatabase
        val counts = LinkedHashMap<String, Long>()
        synchronized(userWriteLock) {
            udb.beginTransaction()
            try {
                // Profiles
                udb.execSQL("DELETE FROM profiles")
                var nProf = 0L
                ldb.rawQuery(
                    "SELECT id, name, avatar, language, country, created_at, updated_at, COALESCE(pin_hash,''), COALESCE(pin_prompt_dismissed,0) FROM profiles",
                    null,
                ).use { c ->
                    udb.compileStatement(
                        "INSERT INTO profiles(id, name, avatar, language, country, created_at, updated_at, pin_hash, pin_prompt_dismissed) VALUES (?,?,?,?,?,?,?,?,?)",
                    ).use { st ->
                        while (c.moveToNext()) {
                            st.clearBindings()
                            st.bindString(1, c.getString(0))
                            st.bindString(2, c.getString(1))
                            st.bindString(3, c.getString(2))
                            st.bindString(4, c.getString(3))
                            st.bindString(5, c.getString(4))
                            st.bindLong(6, c.getLong(5))
                            st.bindLong(7, c.getLong(6))
                            st.bindString(8, c.getString(7))
                            st.bindLong(9, c.getLong(8))
                            st.execute()
                            nProf++
                        }
                    }
                }
                counts["profiles"] = nProf

                // profile_library
                udb.execSQL("DELETE FROM profile_library")
                var nLib = 0L
                ldb.rawQuery(
                    "SELECT profile_id, item_id, favorite, COALESCE(last_played_at,0), COALESCE(watch_count,0), COALESCE(position_ms,0), COALESCE(duration_ms,0), COALESCE(watched,0) FROM profile_library",
                    null,
                ).use { c ->
                    udb.compileStatement(
                        "INSERT OR IGNORE INTO profile_library(profile_id, item_id, favorite, last_played_at, watch_count, position_ms, duration_ms, watched) VALUES (?,?,?,?,?,?,?,?)",
                    ).use { st ->
                        while (c.moveToNext()) {
                            st.clearBindings()
                            st.bindString(1, c.getString(0))
                            st.bindString(2, c.getString(1))
                            st.bindLong(3, c.getLong(2))
                            st.bindLong(4, c.getLong(3))
                            st.bindLong(5, c.getLong(4))
                            st.bindLong(6, c.getLong(5))
                            st.bindLong(7, c.getLong(6))
                            st.bindLong(8, c.getLong(7))
                            st.execute()
                            nLib++
                        }
                    }
                }
                counts["profile_library"] = nLib

                // watch_history
                udb.execSQL("DELETE FROM watch_history")
                var nHist = 0L
                ldb.rawQuery(
                    "SELECT profile_id, item_id, channel_name, content_type, country, logo, started_at, ended_at, duration_sec, COALESCE(device_name,'') FROM watch_history",
                    null,
                ).use { c ->
                    udb.compileStatement(
                        "INSERT INTO watch_history(profile_id, item_id, channel_name, content_type, country, logo, started_at, ended_at, duration_sec, device_name) VALUES (?,?,?,?,?,?,?,?,?,?)",
                    ).use { st ->
                        while (c.moveToNext()) {
                            st.clearBindings()
                            st.bindString(1, c.getString(0))
                            st.bindString(2, c.getString(1))
                            st.bindString(3, c.getString(2))
                            st.bindString(4, c.getString(3))
                            st.bindString(5, c.getString(4))
                            st.bindString(6, c.getString(5))
                            st.bindLong(7, c.getLong(6))
                            st.bindLong(8, c.getLong(7))
                            st.bindLong(9, c.getLong(8))
                            st.bindString(10, c.getString(9))
                            st.execute()
                            nHist++
                        }
                    }
                }
                counts["watch_history"] = nHist

                // xtream_accounts
                udb.execSQL("DELETE FROM xtream_accounts")
                var nXt = 0L
                runCatching {
                    ldb.rawQuery(
                        "SELECT host, scheme, username, password, playlist_id, xtream_status, exp_date, max_connections, fail_count, cooldown_until, last_fail_at, last_ok_at, last_checked_at, added_at FROM xtream_accounts",
                        null,
                    ).use { c ->
                        udb.compileStatement(
                            "INSERT OR IGNORE INTO xtream_accounts(host, scheme, username, password, playlist_id, xtream_status, exp_date, max_connections, fail_count, cooldown_until, last_fail_at, last_ok_at, last_checked_at, added_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        ).use { st ->
                            while (c.moveToNext()) {
                                st.clearBindings()
                                st.bindString(1, c.getString(0))
                                st.bindString(2, c.getString(1))
                                st.bindString(3, c.getString(2))
                                st.bindString(4, c.getString(3))
                                st.bindString(5, c.getString(4))
                                st.bindString(6, c.getString(5))
                                st.bindLong(7, c.getLong(6))
                                st.bindLong(8, c.getLong(7))
                                st.bindLong(9, c.getLong(8))
                                st.bindLong(10, c.getLong(9))
                                st.bindLong(11, c.getLong(10))
                                st.bindLong(12, c.getLong(11))
                                st.bindLong(13, c.getLong(12))
                                st.bindLong(14, c.getLong(13))
                                st.execute()
                                nXt++
                            }
                        }
                    }
                }
                counts["xtream_accounts"] = nXt
                udb.setTransactionSuccessful()
            } finally {
                udb.endTransaction()
            }
        }
        return counts
    }

    fun statusSnapshot(): UnifiedBookStatus {
        val (cacheMb, mmapBytes, ramPair) = memoryTier()
        val bookFile = app.getDatabasePath(BOOK_DB_NAME)
        val userFile = app.getDatabasePath(USER_DB_NAME)
        val legacyFile = app.getDatabasePath("casatv-server.db")
        val hasBook = bookFile.exists() && bookFile.length() > 0L
        if (migratingFlag.get()) {
            val maxRow = currentMaxRowId
            val lastRow = currentLastRowId
            val scanned = currentScannedRows
            val ph = livePhase.ifBlank { PHASE_SCANNING }
            val pct = when {
                ph == PHASE_READY || ph == PHASE_INDEXING || ph == PHASE_VERIFYING -> 100.0
                maxRow > 0L -> (lastRow * 100.0 / maxRow).coerceIn(0.0, 99.9)
                else -> 0.0
            }
            val rps = currentRowsPerSec
            val etaSec = if (rps > 0L && maxRow > lastRow && lastRow > 0L) {
                val density = scanned.toDouble() / lastRow.toDouble()
                val estRemainingRows = ((maxRow - lastRow) * density).toLong().coerceAtLeast(0L)
                estRemainingRows / rps
            } else 0L
            return UnifiedBookStatus(
                phase = ph,
                active = isActive(),
                ready = ph == PHASE_READY,
                migrating = true,
                pausedForPlayback = pausedForPlayback,
                scannedRows = scanned,
                maxRowId = maxRow,
                progressPercent = pct,
                entitiesCount = liveEntitiesCount,
                xtreamSourcesCount = liveXtreamCount,
                rawSourcesCount = liveRawCount,
                hostsCount = hostCache.size.toLong(),
                bookDbBytes = if (bookFile.exists()) bookFile.length() else 0L,
                userDbBytes = if (userFile.exists()) userFile.length() else 0L,
                legacyDbBytes = if (legacyFile.exists()) legacyFile.length() else 0L,
                rowsPerSec = rps,
                etaSeconds = etaSec,
                nativeCacheMb = cacheMb,
                mmapMb = (mmapBytes / (1024L * 1024L)).toInt(),
                deviceTotalRamMb = ramPair.first,
                deviceAvailRamMb = ramPair.second,
                lastError = lastErrorMsg,
            )
        }
        val phase = if (hasBook) {
            runCatching { getMeta(bookHelper.readableDatabase, "migration_phase", PHASE_IDLE) }.getOrDefault(PHASE_IDLE)
        } else {
            PHASE_IDLE
        }
        val bdb = if (hasBook) bookHelper.readableDatabase else null
        val maxRow = currentMaxRowId.takeIf { it > 0L }
            ?: (bdb?.let { getMeta(it, "max_rowid", "0").toLongOrNull() } ?: 0L)
        val lastRow = bdb?.let { getMeta(it, "last_rowid", "0").toLongOrNull() } ?: 0L
        val scanned = currentScannedRows.takeIf { it > 0L }
            ?: (bdb?.let { getMeta(it, "scanned_rows", "0").toLongOrNull() } ?: 0L)
        val pct = when {
            phase == PHASE_READY || phase == PHASE_INDEXING || phase == PHASE_VERIFYING -> 100.0
            maxRow > 0L -> (lastRow * 100.0 / maxRow).coerceIn(0.0, 99.9)
            else -> 0.0
        }
        val rps = currentRowsPerSec
        val etaSec = if (migratingFlag.get() && rps > 0L && maxRow > lastRow && lastRow > 0L) {
            val density = scanned.toDouble() / lastRow.toDouble()
            val estRemainingRows = ((maxRow - lastRow) * density).toLong().coerceAtLeast(0L)
            estRemainingRows / rps
        } else 0L

        val entCount = bdb?.let { queryLong(it, "SELECT COALESCE(MAX(id), 0) FROM entities") } ?: 0L
        val xCount = bdb?.let { queryLong(it, "SELECT COALESCE(MAX(rowid), 0) FROM xtream_sources") } ?: 0L
        val rCount = bdb?.let { queryLong(it, "SELECT COALESCE(MAX(id), 0) FROM raw_sources") } ?: 0L
        val hCount = bdb?.let { queryLong(it, "SELECT COUNT(*) FROM hosts") } ?: 0L

        return UnifiedBookStatus(
            phase = phase,
            active = isActive(),
            ready = phase == PHASE_READY,
            migrating = migratingFlag.get(),
            pausedForPlayback = pausedForPlayback,
            scannedRows = scanned,
            maxRowId = maxRow,
            progressPercent = pct,
            entitiesCount = entCount,
            xtreamSourcesCount = xCount,
            rawSourcesCount = rCount,
            hostsCount = hCount,
            bookDbBytes = if (bookFile.exists()) bookFile.length() else 0L,
            userDbBytes = if (userFile.exists()) userFile.length() else 0L,
            legacyDbBytes = if (legacyFile.exists()) legacyFile.length() else 0L,
            rowsPerSec = rps,
            etaSeconds = etaSec,
            nativeCacheMb = cacheMb,
            mmapMb = (mmapBytes / (1024L * 1024L)).toInt(),
            deviceTotalRamMb = ramPair.first,
            deviceAvailRamMb = ramPair.second,
            lastError = lastErrorMsg,
        )
    }

    /* ------------------------------------------------------------------ */
    /* Fast Unified Book Reads (<10ms over ~350K canonical entities)       */
    /* ------------------------------------------------------------------ */

    fun ensureFastReadIndexesAsync() {
        if (!isReady() || !fastIndexesEnsured.compareAndSet(false, true)) return
        scope.launch {
            runCatching {
                val bdb = bookHelper.writableDatabase
                synchronized(writeLock) {
                    bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_num ON entities(content_type, number)")
                    bdb.execSQL("CREATE INDEX IF NOT EXISTS idx_entities_type_country_sources ON entities(content_type, country, source_count DESC, number)")
                }
                Log.i(TAG, "Indice veloce idx_entities_type_num verificato su casatv-book.db")
            }.onFailure { err ->
                Log.w(TAG, "Creazione idx_entities_type_num fallita: ${err.message}")
            }
            refreshStatsAndVodCachesAsync()
        }
    }

    fun refreshStatsAndVodCachesAsync() {
        if (!isReady() || !statsRefreshing.compareAndSet(false, true)) return
        scope.launch {
            try {
                val db = bookHelper.readableDatabase
                val liveCount = queryLong(db, "SELECT COUNT(*) FROM entities WHERE content_type = 'live'").toInt()
                val movieCount = queryLong(db, "SELECT COUNT(*) FROM entities WHERE content_type = 'movie'").toInt()
                val seriesCount = queryLong(db, "SELECT COUNT(*) FROM entities WHERE content_type = 'series'").toInt()
                val totalSources = (queryLong(db, "SELECT COUNT(*) FROM xtream_sources") + queryLong(db, "SELECT COUNT(*) FROM raw_sources")).toInt()

                val byCountry = ArrayList<Pair<String, Int>>()
                db.rawQuery(
                    "SELECT country, COUNT(*) FROM entities WHERE content_type = 'live' AND country != '' GROUP BY country ORDER BY COUNT(*) DESC",
                    null,
                ).use { c -> while (c.moveToNext()) byCountry.add(c.getString(0) to c.getInt(1)) }

                val byLang = ArrayList<Pair<String, Int>>()
                db.rawQuery(
                    "SELECT language, COUNT(*) FROM entities WHERE content_type = 'live' AND language != '' GROUP BY language ORDER BY COUNT(*) DESC LIMIT 40",
                    null,
                ).use { c -> while (c.moveToNext()) byLang.add(c.getString(0) to c.getInt(1)) }

                val byCat = ArrayList<Pair<String, Int>>()
                db.rawQuery(
                    "SELECT category, COUNT(*) FROM entities WHERE content_type = 'live' AND category != '' GROUP BY category ORDER BY COUNT(*) DESC LIMIT 120",
                    null,
                ).use { c -> while (c.moveToNext()) byCat.add(c.getString(0) to c.getInt(1)) }

                val summary = CatalogStatsSummary(
                    liveChannels = liveCount,
                    liveStreams = totalSources,
                    movies = movieCount,
                    series = seriesCount,
                    totalItems = totalSources + movieCount + seriesCount,
                    countries = byCountry.size,
                    byCountry = byCountry,
                    byLanguage = byLang,
                    byCategory = byCat,
                )
                cachedStats = summary

                val wdb = bookHelper.writableDatabase
                synchronized(writeLock) {
                    savePersistedStats(wdb, summary)
                }

                // Warm global VOD categories cache + persist in book_meta
                val now = System.currentTimeMillis()
                for (t in listOf("movie", "series", "vod")) {
                    val tc = when (t) {
                        "movie" -> "content_type = 'movie'"
                        "series" -> "content_type = 'series'"
                        else -> "content_type IN ('movie', 'series')"
                    }
                    val list = ArrayList<Pair<String, Int>>()
                    db.rawQuery(
                        "SELECT category, COUNT(*) FROM entities WHERE $tc AND category != '' GROUP BY category ORDER BY COUNT(*) DESC LIMIT 200",
                        null,
                    ).use { c -> while (c.moveToNext()) list.add(c.getString(0) to c.getInt(1)) }
                    vodCatCache["$t:"] = now to list
                    synchronized(writeLock) {
                        savePersistedPairs(wdb, "vod_cats_$t", list)
                    }
                }
            } catch (err: Throwable) {
                Log.w(TAG, "refreshStatsAndVodCachesAsync error: ${err.message}")
            } finally {
                statsRefreshing.set(false)
            }
        }
    }

    private fun savePersistedPairs(db: SQLiteDatabase, key: String, pairs: List<Pair<String, Int>>) {
        val arr = JSONArray()
        for ((k, v) in pairs) {
            arr.put(JSONArray().put(k).put(v))
        }
        setMeta(db, key, arr.toString())
    }

    private fun loadPersistedPairs(db: SQLiteDatabase, key: String): List<Pair<String, Int>>? {
        val raw = getMeta(db, key, "")
        if (raw.isBlank()) return null
        return runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val pair = arr.getJSONArray(i)
                    add(pair.getString(0) to pair.getInt(1))
                }
            }
        }.getOrNull()
    }

    private fun savePersistedStats(db: SQLiteDatabase, s: CatalogStatsSummary) {
        fun pairsToJson(list: List<Pair<String, Int>>): JSONArray = JSONArray().apply {
            for ((k, v) in list) put(JSONArray().put(k).put(v))
        }
        val obj = JSONObject().apply {
            put("liveChannels", s.liveChannels)
            put("liveStreams", s.liveStreams)
            put("movies", s.movies)
            put("series", s.series)
            put("totalItems", s.totalItems)
            put("countries", s.countries)
            put("byCountry", pairsToJson(s.byCountry))
            put("byLanguage", pairsToJson(s.byLanguage))
            put("byCategory", pairsToJson(s.byCategory))
        }
        setMeta(db, "cached_stats_json", obj.toString())
    }

    private fun loadPersistedStats(db: SQLiteDatabase): CatalogStatsSummary? {
        val raw = getMeta(db, "cached_stats_json", "")
        if (raw.isBlank()) return null
        return runCatching {
            val o = JSONObject(raw)
            fun jsonToPairs(arr: JSONArray): List<Pair<String, Int>> = buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONArray(i)
                    add(p.getString(0) to p.getInt(1))
                }
            }
            CatalogStatsSummary(
                liveChannels = o.getInt("liveChannels"),
                liveStreams = o.getInt("liveStreams"),
                movies = o.getInt("movies"),
                series = o.getInt("series"),
                totalItems = o.getInt("totalItems"),
                countries = o.getInt("countries"),
                byCountry = jsonToPairs(o.getJSONArray("byCountry")),
                byLanguage = jsonToPairs(o.getJSONArray("byLanguage")),
                byCategory = jsonToPairs(o.getJSONArray("byCategory")),
            )
        }.getOrNull()
    }

    fun fastCatalogStatsSummary(): CatalogStatsSummary {
        cachedStats?.let { return it }
        val db = bookHelper.readableDatabase
        loadPersistedStats(db)?.let { persisted ->
            cachedStats = persisted
            ensureFastReadIndexesAsync()
            refreshStatsAndVodCachesAsync()
            return persisted
        }
        ensureFastReadIndexesAsync()
        refreshStatsAndVodCachesAsync()
        // Instant O(1) cold-boot fallback until background refresh populates cached_stats_json
        val approxEntities = queryLong(db, "SELECT COALESCE(MAX(id), 0) FROM entities").toInt()
        val approxSources = (queryLong(db, "SELECT COALESCE(MAX(rowid), 0) FROM xtream_sources") +
            queryLong(db, "SELECT COALESCE(MAX(id), 0) FROM raw_sources")).toInt()
        return CatalogStatsSummary(
            liveChannels = approxEntities,
            liveStreams = approxSources,
            movies = 0,
            series = 0,
            totalItems = approxSources,
            countries = 0,
            byCountry = emptyList(),
            byLanguage = emptyList(),
            byCategory = emptyList(),
        )
    }

    fun getChannel(id: String): IptvChannel? {
        if (id.isBlank()) return null
        val db = bookHelper.readableDatabase
        val row = db.rawQuery(
            "SELECT id, canonical_id, content_type, name, country, language, category, logo, tvg_id, quality, number, source_count, added_at FROM entities WHERE canonical_id = ? LIMIT 1",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) readEntityRow(c) else null }
            ?: db.rawQuery(
                """
                SELECT e.id, e.canonical_id, e.content_type, e.name, e.country, e.language, e.category, e.logo, e.tvg_id, e.quality, e.number, e.source_count, e.added_at
                FROM user_id_remap r
                JOIN entities e ON e.id = r.entity_id
                WHERE r.old_id = ? LIMIT 1
                """.trimIndent(),
                arrayOf(id),
            ).use { c -> if (c.moveToFirst()) readEntityRow(c) else null }
            ?: return null
        return resolvePrimaryUrl(db, row)
    }

    fun getChannelsByIds(ids: Collection<String>): Map<String, IptvChannel> {
        val unique = ids.asSequence().filter { it.isNotBlank() }.distinct().toList()
        if (unique.isEmpty()) return emptyMap()
        val db = bookHelper.readableDatabase
        val out = LinkedHashMap<String, IptvChannel>(unique.size)
        for (chunk in unique.chunked(300)) {
            val ph = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT id, canonical_id, content_type, name, country, language, category, logo, tvg_id, quality, number, source_count, added_at FROM entities WHERE canonical_id IN ($ph)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val row = readEntityRow(c)
                    out[row.canonicalId] = resolvePrimaryUrl(db, row)
                }
            }
            val missing = chunk.filterNot { it in out }
            if (missing.isNotEmpty()) {
                val ph2 = missing.joinToString(",") { "?" }
                db.rawQuery(
                    """
                    SELECT r.old_id, e.id, e.canonical_id, e.content_type, e.name, e.country, e.language, e.category, e.logo, e.tvg_id, e.quality, e.number, e.source_count, e.added_at
                    FROM user_id_remap r
                    JOIN entities e ON e.id = r.entity_id
                    WHERE r.old_id IN ($ph2)
                    """.trimIndent(),
                    missing.toTypedArray(),
                ).use { c ->
                    while (c.moveToNext()) {
                        val oldId = c.getString(0)
                        val row = readEntityRow(c, offset = 1)
                        out[oldId] = resolvePrimaryUrl(db, row).copy(id = oldId)
                    }
                }
            }
        }
        return out
    }

    fun listAlternativeChannels(channel: IptvChannel, limit: Int = 12): List<IptvChannel> {
        val db = bookHelper.readableDatabase
        val entityId = resolveEntityId(db, channel.id) ?: return listOf(channel)
        val out = ArrayList<IptvChannel>(limit)
        val seenUrls = LinkedHashSet<String>(limit * 2)
        if (channel.url.isNotBlank() && seenUrls.add(channel.url)) {
            out.add(channel)
        }

        // Pull compact Xtream mirror sources for this entity + expand healthy accounts
        db.rawQuery(
            """
            SELECT h.scheme, h.host, x.type_ext, x.stream_id, x.query_str, x.quality_code
            FROM xtream_sources x
            JOIN hosts h ON h.id = x.host_id
            WHERE x.entity_id = ?
            ORDER BY x.health_score DESC, x.quality_code DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(entityId.toString(), (limit * 2).toString()),
        ).use { c ->
            while (c.moveToNext() && out.size < limit) {
                val scheme = c.getString(0)
                val host = c.getString(1)
                val typeExt = c.getInt(2)
                val streamId = c.getLong(3)
                val queryStr = c.getString(4)
                val qLabel = decodeQuality(c.getInt(5))
                val (typeSeg, ext, actualQuery) = decodeTypeExtAndQuery(typeExt, queryStr)
                val urls = legacyDb.listAllXtreamUrlsForSource(scheme, host, typeSeg, streamId, ext, actualQuery, limit = 3)
                for (u in urls) {
                    if (out.size >= limit) break
                    if (seenUrls.add(u)) {
                        out.add(channel.copy(id = "${channel.id}#m${out.size}", url = u, quality = qLabel.ifBlank { channel.quality }))
                    }
                }
            }
        }

        if (out.size < limit) {
            db.rawQuery(
                "SELECT url, quality_code FROM raw_sources WHERE entity_id = ? ORDER BY health_score DESC, quality_code DESC LIMIT ?",
                arrayOf(entityId.toString(), limit.toString()),
            ).use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val u = c.getString(0)
                    val qLabel = decodeQuality(c.getInt(1))
                    if (u.isNotBlank() && seenUrls.add(u)) {
                        out.add(channel.copy(id = "${channel.id}#r${out.size}", url = u, quality = qLabel.ifBlank { channel.quality }))
                    }
                }
            }
        }
        return out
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
        limit: Int = 100,
        offset: Int = 0,
    ): Pair<List<IptvChannel>, Int> {
        val db = bookHelper.readableDatabase
        val clauses = ArrayList<String>(8)
        val args = ArrayList<String>(32)

        when (contentType?.trim()?.lowercase(Locale.ROOT)) {
            "vod" -> clauses += "e.content_type IN ('movie', 'series')"
            "live", "movie", "series" -> {
                clauses += "e.content_type = ?"
                args += contentType.trim().lowercase(Locale.ROOT)
            }
        }
        if (!country.isNullOrBlank()) {
            clauses += "e.country = ?"
            args += country.trim().uppercase(Locale.ROOT)
        }
        if (!category.isNullOrBlank()) {
            clauses += "e.category = ?"
            args += category
        } else if (categories.isNotEmpty()) {
            val clean = categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(60)
            if (clean.isNotEmpty()) {
                clauses += "e.category IN (${clean.joinToString(",") { "?" }})"
                args.addAll(clean)
            }
        }
        val cleanLangCountries = vodLangCountries.map { it.trim().uppercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct().take(40)
        val cleanLangCats = vodLangCategories.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(80)
        if (cleanLangCountries.isNotEmpty() || cleanLangCats.isNotEmpty()) {
            val sub = ArrayList<String>(2)
            if (cleanLangCountries.isNotEmpty()) {
                sub += "e.country IN (${cleanLangCountries.joinToString(",") { "?" }})"
                args.addAll(cleanLangCountries)
            }
            if (cleanLangCats.isNotEmpty()) {
                sub += "e.category IN (${cleanLangCats.joinToString(",") { "?" }})"
                args.addAll(cleanLangCats)
            }
            clauses += "(${sub.joinToString(" OR ")})"
        }
        if (!favoriteOnlyProfileId.isNullOrBlank()) {
            val favIds = legacyDb.favoriteIds(favoriteOnlyProfileId).toList()
            if (favIds.isEmpty()) return emptyList<IptvChannel>() to 0
            val ph = favIds.take(400).joinToString(",") { "?" }
            clauses += "(e.canonical_id IN ($ph) OR e.id IN (SELECT entity_id FROM user_id_remap WHERE old_id IN ($ph)))"
            args.addAll(favIds.take(400))
            args.addAll(favIds.take(400))
        }

        val rawLowerQuery = query?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val ftsTokens = rawLowerQuery.let { q ->
            TOKEN_RE.findAll(q).map { it.value }.filter { it.isNotEmpty() }.toList()
        }

        val rows = ArrayList<EntityRow>(limit + 1)
        val orderSql = when {
            sortByName -> "ORDER BY e.name COLLATE NOCASE ASC, e.number ASC"
            sortByPopularity -> "ORDER BY e.source_count DESC, e.number ASC"
            else -> "ORDER BY e.number ASC"
        }
        val nonMatchWhere = if (clauses.isEmpty()) "1 = 1" else clauses.joinToString(" AND ")

        if (ftsTokens.isNotEmpty()) {
            val ftsMatch = ftsTokens.joinToString(" ") { "$it*" }
            val ftsCap = maxOf((offset + limit) * 8, 300).coerceAtMost(800)
            val ftsArgs = (listOf(ftsMatch, ftsCap.toString()) + args).toTypedArray()
            val ftsSql = "SELECT e.id, e.canonical_id, e.content_type, e.name, e.country, e.language, e.category, e.logo, e.tvg_id, e.quality, e.number, e.source_count, e.added_at FROM (SELECT docid FROM entities_fts WHERE entities_fts MATCH ? LIMIT ?) f INNER JOIN entities e ON e.rowid = f.docid WHERE $nonMatchWhere"
            val candidates = ArrayList<EntityRow>(ftsCap)
            val execRows = runCatching {
                db.rawQuery(ftsSql, ftsArgs).use { c ->
                    while (c.moveToNext()) candidates.add(readEntityRow(c))
                }
            }
            if (execRows.isFailure) {
                val fallbackArgs = (listOf("%${query?.trim().orEmpty()}%") + args + listOf((offset + limit + 1).toString())).toTypedArray()
                db.rawQuery(
                    "SELECT e.id, e.canonical_id, e.content_type, e.name, e.country, e.language, e.category, e.logo, e.tvg_id, e.quality, e.number, e.source_count, e.added_at FROM entities e WHERE e.name LIKE ? COLLATE NOCASE AND $nonMatchWhere $orderSql LIMIT ?",
                    fallbackArgs,
                ).use { c -> while (c.moveToNext()) candidates.add(readEntityRow(c)) }
            }
            val ranked = candidates.sortedWith(
                compareBy<EntityRow>(
                    {
                        val low = it.name.lowercase(Locale.ROOT)
                        when {
                            low == rawLowerQuery -> 0
                            low.startsWith(rawLowerQuery) -> 1
                            ftsTokens.all { tok -> low.contains(" $tok") || low.startsWith(tok) } -> 2
                            else -> 3
                        }
                    },
                    { it.number },
                ),
            )
            val sliced = ranked.drop(offset).take(limit + 1)
            rows.addAll(sliced)
        } else if (dedupVod) {
            val needDistinct = offset + limit + 1
            val seenKeys = HashSet<String>(needDistinct * 2)
            val distinctRows = ArrayList<EntityRow>(minOf(needDistinct, limit + offset + 32))
            var rawOffset = 0
            val batchSize = 1500
            val maxScan = 18000
            while (distinctRows.size < needDistinct && rawOffset < maxScan) {
                val queryArgs = (args + batchSize.toString() + rawOffset.toString()).toTypedArray()
                val sql = "SELECT e.id, e.canonical_id, e.content_type, e.name, e.country, e.language, e.category, e.logo, e.tvg_id, e.quality, e.number, e.source_count, e.added_at FROM entities e WHERE $nonMatchWhere $orderSql LIMIT ? OFFSET ?"
                var fetched = 0
                db.rawQuery(sql, queryArgs).use { c ->
                    while (c.moveToNext()) {
                        fetched++
                        val r = readEntityRow(c)
                        if (languageCodes.isNotEmpty() && M3uParser.normalizeLanguage(r.language) !in languageCodes) {
                            continue
                        }
                        val key = canonicalVodListKey(r)
                        if (seenKeys.add(key)) {
                            distinctRows.add(r)
                            if (distinctRows.size >= needDistinct) break
                        }
                    }
                }
                if (fetched < batchSize) break
                rawOffset += batchSize
            }
            val pageSlice = distinctRows.drop(offset).take(limit + 1)
            val hasMore = pageSlice.size > limit
            val pageRows = pageSlice.take(limit)
            val total = if (hasMore) offset + pageRows.size + 1 else offset + pageRows.size
            return resolvePrimaryUrlsBatch(db, pageRows) to total
        } else {
            val queryArgs = (args + (limit + 1).toString() + offset.toString()).toTypedArray()
            val sql = "SELECT e.id, e.canonical_id, e.content_type, e.name, e.country, e.language, e.category, e.logo, e.tvg_id, e.quality, e.number, e.source_count, e.added_at FROM entities e WHERE $nonMatchWhere $orderSql LIMIT ? OFFSET ?"
            db.rawQuery(sql, queryArgs).use { c ->
                while (c.moveToNext()) rows.add(readEntityRow(c))
            }
        }

        val filteredRows = if (languageCodes.isNotEmpty()) {
            rows.filter { M3uParser.normalizeLanguage(it.language) in languageCodes }
        } else {
            rows
        }
        val hasMore = filteredRows.size > limit
        val pageRows = filteredRows.take(limit)
        val total = if (hasMore) {
            offset + pageRows.size + 1
        } else {
            offset + pageRows.size
        }
        return resolvePrimaryUrlsBatch(db, pageRows) to total
    }

    fun listVodCountryCounts(contentType: String = "vod"): Map<String, Int> {
        val norm = contentType.trim().lowercase(Locale.ROOT).ifBlank { "vod" }
        val now = System.currentTimeMillis()
        vodCountryCache[norm]?.let { (ts, cached) -> if (now - ts < 600_000L) return cached }
        val db = bookHelper.readableDatabase
        val typeClause = when (norm) {
            "movie" -> "content_type = 'movie'"
            "series" -> "content_type = 'series'"
            else -> "content_type IN ('movie', 'series')"
        }
        val map = LinkedHashMap<String, Int>()
        db.rawQuery(
            "SELECT country, COUNT(*) FROM entities WHERE $typeClause AND country != '' GROUP BY country ORDER BY COUNT(*) DESC",
            null,
        ).use { c ->
            while (c.moveToNext()) map[c.getString(0)] = c.getInt(1)
        }
        vodCountryCache[norm] = now to map
        return map
    }

    fun listVodCategories(country: String? = null, contentType: String = "vod", limit: Int = 60): List<Pair<String, Int>> {
        val normType = contentType.trim().lowercase(Locale.ROOT).ifBlank { "vod" }
        val normCountry = country?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val key = "$normType:$normCountry"
        val now = System.currentTimeMillis()
        vodCatCache[key]?.let { (ts, cached) -> if (now - ts < 600_000L) return cached.take(limit) }
        val db = bookHelper.readableDatabase
        if (normCountry.isEmpty()) {
            loadPersistedPairs(db, "vod_cats_$normType")?.let { persisted ->
                vodCatCache[key] = now to persisted
                refreshStatsAndVodCachesAsync()
                return persisted.take(limit)
            }
        }
        val typeClause = when (normType) {
            "movie" -> "content_type = 'movie'"
            "series" -> "content_type = 'series'"
            else -> "content_type IN ('movie', 'series')"
        }
        val sql = if (normCountry.isNotEmpty()) {
            "SELECT category, COUNT(*) FROM entities WHERE $typeClause AND country = ? AND category != '' GROUP BY category ORDER BY COUNT(*) DESC LIMIT 200"
        } else {
            "SELECT category, COUNT(*) FROM entities WHERE $typeClause AND category != '' GROUP BY category ORDER BY COUNT(*) DESC LIMIT 200"
        }
        val args = if (normCountry.isNotEmpty()) arrayOf(normCountry) else null
        val list = ArrayList<Pair<String, Int>>()
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) list.add(c.getString(0) to c.getInt(1))
        }
        vodCatCache[key] = now to list
        return list.take(limit)
    }

    fun listSeriesEpisodes(channel: IptvChannel, limit: Int = 600): List<IptvChannel> {
        val db = bookHelper.readableDatabase
        val parsed = M3uParser.parseSeriesEpisode(channel.name)
        val prefix = M3uParser.extractSeriesBaseTitle(channel.name).orEmpty().ifBlank { parsed?.showTitle ?: channel.name }
        val targetNorm = VodTaxonomy.normalizeShowKey(parsed?.showTitle ?: channel.name)
        val low = prefix.trim().lowercase(Locale.ROOT)
        val upper = low.takeIf { it.isNotEmpty() && it.last() != Char.MAX_VALUE }
            ?.let { it.dropLast(1) + (it.last().code + 1).toChar() } ?: return listOf(channel)
        val rows = ArrayList<EntityRow>(minOf(limit, 200))
        db.rawQuery(
            "SELECT id, canonical_id, content_type, name, country, language, category, logo, tvg_id, quality, number, source_count, added_at FROM entities WHERE content_type = 'series' AND name >= ? COLLATE NOCASE AND name < ? COLLATE NOCASE ORDER BY name COLLATE NOCASE ASC LIMIT ?",
            arrayOf(low, upper, (limit * 2).toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val r = readEntityRow(c)
                val rParsed = M3uParser.parseSeriesEpisode(r.name)
                val rNorm = VodTaxonomy.normalizeShowKey(rParsed?.showTitle ?: r.name)
                if (targetNorm.isEmpty() || rNorm == targetNorm) rows.add(r)
            }
        }
        return resolvePrimaryUrlsBatch(db, rows.take(limit))
    }

    fun ingestChannelsBatch(batch: List<IptvChannel>, playlistId: String) {
        if (batch.isEmpty() || (!isActive() && !migratingFlag.get())) return
        val bdb = bookHelper.writableDatabase
        val harvested = LinkedHashMap<String, ServerDatabase.XtreamAccountRow>(16)
        synchronized(writeLock) {
            bdb.beginTransaction()
            try {
                val insHost = bdb.compileStatement("INSERT OR IGNORE INTO hosts(scheme, host) VALUES (?, ?)")
                val selHost = bdb.compileStatement("SELECT id FROM hosts WHERE scheme = ? AND host = ? LIMIT 1")
                val insEntity = bdb.compileStatement(
                    """
                    INSERT OR IGNORE INTO entities
                    (canonical_id, entity_key, content_type, name, name_norm, country, language, category, logo, tvg_id, quality, number, source_count, primary_score, added_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)
                    """.trimIndent(),
                )
                val insXSrc = bdb.compileStatement(
                    "INSERT OR IGNORE INTO xtream_sources(entity_id, host_id, type_ext, stream_id, query_str, quality_code, health_score) VALUES (?, ?, ?, ?, ?, ?, 100)",
                )
                val insRawSrc = bdb.compileStatement(
                    "INSERT OR IGNORE INTO raw_sources(entity_id, url, quality_code, health_score) VALUES (?, ?, ?, 100)",
                )
                val updFts = bdb.compileStatement("INSERT INTO entities_fts(docid, name) VALUES (?, ?)")
                try {
                    val ftsReady = isReady()
                    for (ch in batch) {
                        val row = LegacyChannelRow(
                            rowid = 0L,
                            id = ch.id,
                            name = ch.name,
                            url = ch.url,
                            logo = ch.logo?.takeIf { it.isNotBlank() },
                            category = ch.category,
                            language = ch.language,
                            country = ch.country,
                            tvgId = ch.tvgId,
                            quality = ch.quality,
                            number = ch.number,
                            addedAt = ch.addedAt,
                            playlistId = playlistId,
                            contentType = ch.contentType.ifBlank { "live" },
                        )
                        val xtParts = parseXtreamSourceParts(row.url)
                        if (xtParts != null) {
                            harvested.putIfAbsent(
                                "${xtParts.host}|${xtParts.username}|${xtParts.password}",
                                ServerDatabase.XtreamAccountRow(
                                    host = xtParts.host,
                                    scheme = xtParts.scheme,
                                    username = xtParts.username,
                                    password = xtParts.password,
                                    playlistId = playlistId,
                                    addedAt = row.addedAt.takeIf { it > 0L } ?: (System.currentTimeMillis() / 1000L),
                                ),
                            )
                        }
                        val (eKey, nameNorm, effCountry, score) = buildEntityKeyAndScore(row)
                        insEntity.clearBindings()
                        insEntity.bindString(1, row.id)
                        insEntity.bindString(2, eKey)
                        insEntity.bindString(3, row.contentType)
                        insEntity.bindString(4, row.name)
                        insEntity.bindString(5, nameNorm)
                        insEntity.bindString(6, effCountry)
                        insEntity.bindString(7, row.language)
                        insEntity.bindString(8, row.category)
                        if (row.logo != null) insEntity.bindString(9, row.logo) else insEntity.bindNull(9)
                        insEntity.bindString(10, row.tvgId)
                        insEntity.bindString(11, row.quality)
                        insEntity.bindLong(12, row.number.toLong())
                        insEntity.bindLong(13, score.toLong())
                        insEntity.bindLong(14, row.addedAt)
                        val insertedId = insEntity.executeInsert()
                        val entityId = if (insertedId > 0L) {
                            if (ftsReady) {
                                updFts.clearBindings()
                                updFts.bindLong(1, insertedId)
                                updFts.bindString(2, row.name)
                                runCatching { updFts.execute() }
                            }
                            insertedId
                        } else {
                            loadEntityMetaByKey(bdb, eKey)?.id ?: continue
                        }
                        val qCode = encodeQuality(row.quality, row.name).toLong()
                        if (xtParts != null) {
                            val hKey = "${xtParts.scheme}|${xtParts.host}"
                            val hostEntry = hostCache[hKey] ?: run {
                                insHost.clearBindings()
                                insHost.bindString(1, xtParts.scheme)
                                insHost.bindString(2, xtParts.host)
                                val hid = insHost.executeInsert().let { rid ->
                                    if (rid > 0L) rid else {
                                        selHost.clearBindings()
                                        selHost.bindString(1, xtParts.scheme)
                                        selHost.bindString(2, xtParts.host)
                                        selHost.simpleQueryForLong()
                                    }
                                }
                                HostEntry(hid, xtParts.scheme, xtParts.host).also { hostCache[hKey] = it }
                            }
                            val (typeExt, qStr) = encodeTypeExtAndQuery(xtParts.typeSegment, xtParts.ext, xtParts.query)
                            insXSrc.clearBindings()
                            insXSrc.bindLong(1, entityId)
                            insXSrc.bindLong(2, hostEntry.id)
                            insXSrc.bindLong(3, typeExt.toLong())
                            insXSrc.bindLong(4, xtParts.streamId)
                            insXSrc.bindString(5, qStr)
                            insXSrc.bindLong(6, qCode)
                            insXSrc.execute()
                        } else {
                            insRawSrc.clearBindings()
                            insRawSrc.bindLong(1, entityId)
                            insRawSrc.bindString(2, row.url)
                            insRawSrc.bindLong(3, qCode)
                            insRawSrc.execute()
                        }
                    }
                } finally {
                    insHost.close()
                    selHost.close()
                    insEntity.close()
                    insXSrc.close()
                    insRawSrc.close()
                    updFts.close()
                }
                bdb.setTransactionSuccessful()
            } finally {
                bdb.endTransaction()
            }
        }
        if (harvested.isNotEmpty()) runCatching { legacyDb.upsertXtreamAccountsBatch(harvested.values) }
        invalidateCaches()
    }

    /* ------------------------------------------------------------------ */
    /* Helpers & Bit-packing                                               */
    /* ------------------------------------------------------------------ */

    private data class XtreamSourceParts(
        val scheme: String,
        val host: String,
        val typeSegment: String,
        val username: String,
        val password: String,
        val streamId: Long,
        val ext: String,
        val query: String,
    )

    private data class LegacyChannelRow(
        val rowid: Long,
        val id: String,
        val name: String,
        val url: String,
        val logo: String?,
        val category: String,
        val language: String,
        val country: String,
        val tvgId: String,
        val quality: String,
        val number: Int,
        val addedAt: Long,
        val playlistId: String,
        val contentType: String,
    )

    private data class EntityMeta(
        val id: Long,
        val canonicalId: String,
        val score: Int,
        val hasLogo: Boolean,
    )

    private data class EntityRow(
        val id: Long,
        val canonicalId: String,
        val contentType: String,
        val name: String,
        val country: String,
        val language: String,
        val category: String,
        val logo: String?,
        val tvgId: String,
        val quality: String,
        val number: Int,
        val sourceCount: Int,
        val addedAt: Long,
    )

    private data class KeyComputation(
        val entityKey: String,
        val nameNorm: String,
        val effectiveCountry: String,
        val score: Int,
    )

    private fun parseXtreamSourceParts(url: String): XtreamSourceParts? {
        val parts = legacyDb.parseXtreamUrlParts(url) ?: return null
        val m = STREAM_TAIL_ID_RE.matchEntire(parts.tail) ?: return null
        val sid = m.groupValues[1].toLongOrNull() ?: return null
        val ext = m.groupValues[2].lowercase(Locale.ROOT)
        val q = m.groupValues[3]
        return XtreamSourceParts(
            scheme = parts.scheme,
            host = parts.host,
            typeSegment = parts.typeSegment,
            username = parts.username,
            password = parts.password,
            streamId = sid,
            ext = ext,
            query = q,
        )
    }

    private fun buildEntityKeyAndScore(row: LegacyChannelRow): KeyComputation {
        val ct = row.contentType
        val score = legacyDb.livePrimaryScore(row.name, row.url, row.logo, row.quality, row.number)
        if (ct == "live") {
            val (canonGroup, effCountry) = legacyDb.canonicalLiveGroupKeyAndCountry(row.name, row.country, row.tvgId)
            val cleanCountry = if (row.country.isNotBlank()) row.country.uppercase(Locale.ROOT) else effCountry.takeIf { it != "XX" }.orEmpty()
            val nameNorm = canonGroup.substringAfter('|', row.name.lowercase(Locale.ROOT))
            val key = "live|${cleanCountry.lowercase(Locale.ROOT)}|$nameNorm"
            return KeyComputation(key, nameNorm, cleanCountry, score)
        }
        val langTag = (row.language.ifBlank { row.country }).trim().lowercase(Locale.ROOT)
        val ch = IptvChannel(
            id = row.id,
            name = row.name,
            url = row.url,
            logo = row.logo,
            category = row.category,
            language = row.language,
            country = row.country,
            tvgId = row.tvgId,
            quality = row.quality,
            number = row.number,
            addedAt = row.addedAt,
            playlistId = row.playlistId,
            contentType = ct,
        )
        if (ct == "series") {
            val epKey = VodTaxonomy.normalizeSeriesEpisodeKey(ch)
            val normShow = VodTaxonomy.normalizeShowKey(row.name)
            return KeyComputation("$epKey|$langTag", normShow, row.country.uppercase(Locale.ROOT), score)
        }
        val showNorm = VodTaxonomy.normalizeShowKey(row.name)
        val movieKey = if (showNorm.isNotEmpty()) "movie|$langTag|$showNorm" else "movie|id|${row.id}"
        return KeyComputation(movieKey, showNorm, row.country.uppercase(Locale.ROOT), score)
    }

    private fun loadEntityMetaByKey(db: SQLiteDatabase, eKey: String): EntityMeta? =
        db.rawQuery("SELECT id, canonical_id, primary_score, (logo IS NOT NULL AND logo != '') FROM entities WHERE entity_key = ? LIMIT 1", arrayOf(eKey))
            .use { c -> if (c.moveToFirst()) EntityMeta(c.getLong(0), c.getString(1), c.getInt(2), c.getInt(3) == 1) else null }

    private fun resolveEntityId(db: SQLiteDatabase, id: String): Long? {
        db.rawQuery("SELECT id FROM entities WHERE canonical_id = ? LIMIT 1", arrayOf(id)).use { c ->
            if (c.moveToFirst()) return c.getLong(0)
        }
        return db.rawQuery("SELECT entity_id FROM user_id_remap WHERE old_id = ? LIMIT 1", arrayOf(id)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else null
        }
    }

    private fun resolvePrimaryUrl(db: SQLiteDatabase, row: EntityRow): IptvChannel =
        resolvePrimaryUrlsBatch(db, listOf(row)).first()

    private fun resolvePrimaryUrlsBatch(db: SQLiteDatabase, rows: List<EntityRow>): List<IptvChannel> {
        if (rows.isEmpty()) return emptyList()
        val urlByEntity = HashMap<Long, String>(rows.size * 2)
        val entityIds = rows.map { it.id }.distinct()
        for (chunk in entityIds.chunked(300)) {
            val ph = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            db.rawQuery(
                """
                SELECT x.entity_id, h.scheme, h.host, x.type_ext, x.stream_id, x.query_str
                FROM xtream_sources x
                JOIN hosts h ON h.id = x.host_id
                WHERE x.entity_id IN ($ph)
                ORDER BY x.health_score DESC, x.quality_code DESC
                """.trimIndent(),
                args,
            ).use { c ->
                while (c.moveToNext()) {
                    val eid = c.getLong(0)
                    if (eid in urlByEntity) continue
                    val (typeSeg, ext, actualQuery) = decodeTypeExtAndQuery(c.getInt(3), c.getString(5))
                    val built = legacyDb.pickBestXtreamUrlForSource(
                        scheme = c.getString(1),
                        host = c.getString(2),
                        typeSeg = typeSeg,
                        streamId = c.getLong(4),
                        ext = ext,
                        query = actualQuery,
                    )
                    if (!built.isNullOrBlank()) urlByEntity[eid] = built
                }
            }
            val missingRaw = chunk.filterNot { it in urlByEntity }
            if (missingRaw.isNotEmpty()) {
                val ph2 = missingRaw.joinToString(",") { "?" }
                db.rawQuery(
                    "SELECT entity_id, url FROM raw_sources WHERE entity_id IN ($ph2) ORDER BY health_score DESC, quality_code DESC",
                    missingRaw.map { it.toString() }.toTypedArray(),
                ).use { c ->
                    while (c.moveToNext()) {
                        val eid = c.getLong(0)
                        if (eid !in urlByEntity) urlByEntity[eid] = c.getString(1)
                    }
                }
            }
        }
        return rows.map { r ->
            IptvChannel(
                id = r.canonicalId,
                name = r.name,
                url = urlByEntity[r.id].orEmpty(),
                logo = r.logo,
                category = r.category.ifBlank { M3uParser.GENERAL_CATEGORY },
                language = r.language,
                country = r.country,
                tvgId = r.tvgId,
                quality = r.quality,
                number = r.number,
                addedAt = r.addedAt,
                playlistId = "unified",
                contentType = r.contentType,
                sourceCount = r.sourceCount,
            )
        }
    }

    private fun readEntityRow(c: Cursor, offset: Int = 0): EntityRow = EntityRow(
        id = c.getLong(offset),
        canonicalId = c.getString(offset + 1),
        contentType = c.getString(offset + 2),
        name = c.getString(offset + 3),
        country = c.getString(offset + 4).orEmpty(),
        language = c.getString(offset + 5).orEmpty(),
        category = c.getString(offset + 6).orEmpty(),
        logo = c.getString(offset + 7)?.takeIf { it.isNotBlank() },
        tvgId = c.getString(offset + 8).orEmpty(),
        quality = c.getString(offset + 9).orEmpty(),
        number = c.getInt(offset + 10),
        sourceCount = c.getInt(offset + 11).coerceAtLeast(1),
        addedAt = c.getLong(offset + 12),
    )

    private fun queryLong(db: SQLiteDatabase, sql: String): Long =
        runCatching { db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getLong(0) else 0L } }.getOrDefault(0L)

    private fun encodeTypeExtAndQuery(typeSeg: String, ext: String, query: String): Pair<Int, String> {
        val typeCode = when (typeSeg.lowercase(Locale.ROOT)) {
            "live" -> 1
            "movie" -> 2
            "series" -> 3
            else -> 0
        }
        val extCode = when (ext.lowercase(Locale.ROOT)) {
            "" -> 0
            ".ts" -> 1
            ".m3u8" -> 2
            ".mp4" -> 3
            ".mkv" -> 4
            ".avi" -> 5
            ".webm" -> 6
            ".m4v" -> 7
            ".mov" -> 8
            else -> 9
        }
        val storedQuery = if (extCode == 9) "${EXT_MARKER}${ext}${EXT_MARKER}${query}" else query
        return ((typeCode shl 4) or extCode) to storedQuery
    }

    private fun decodeTypeExtAndQuery(typeExt: Int, storedQuery: String): Triple<String, String, String> {
        val typeSeg = when ((typeExt ushr 4) and 0x0F) {
            1 -> "live"
            2 -> "movie"
            3 -> "series"
            else -> ""
        }
        val extCode = typeExt and 0x0F
        if (extCode == 9 && storedQuery.startsWith(EXT_MARKER)) {
            val idx = storedQuery.indexOf(EXT_MARKER, 1)
            if (idx > 0) {
                val customExt = storedQuery.substring(1, idx)
                val q = storedQuery.substring(idx + 1)
                return Triple(typeSeg, customExt, q)
            }
        }
        val ext = when (extCode) {
            1 -> ".ts"
            2 -> ".m3u8"
            3 -> ".mp4"
            4 -> ".mkv"
            5 -> ".avi"
            6 -> ".webm"
            7 -> ".m4v"
            8 -> ".mov"
            else -> ""
        }
        return Triple(typeSeg, ext, storedQuery)
    }

    private fun encodeQuality(quality: String, name: String): Int {
        val q = quality.trim().lowercase(Locale.ROOT)
        val n = name.lowercase(Locale.ROOT)
        return when {
            "2160" in q || "4k" in q || "4k" in n || "uhd" in n -> 4
            "1080" in q || "fhd" in q || "1080" in n -> 3
            "720" in q || "hd" in q || "720" in n -> 2
            q.isNotBlank() -> 1
            else -> 0
        }
    }

    private fun decodeQuality(code: Int): String = when (code) {
        4 -> "2160p"
        3 -> "1080p"
        2 -> "720p"
        1 -> "SD"
        else -> ""
    }

    private class BookDbHelper(private val ctx: Context) : SQLiteOpenHelper(ctx, BOOK_DB_NAME, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            val mi = ActivityManager.MemoryInfo()
            runCatching {
                (ctx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.getMemoryInfo(mi)
            }
            val cacheKb = if (mi.totalMem >= 6L * 1024L * 1024L * 1024L) 262_144 else 65_536
            val mmap = if (mi.totalMem >= 6L * 1024L * 1024L * 1024L) 2_147_483_648L else 536_870_912L
            runCatching { db.execSQL("PRAGMA auto_vacuum = INCREMENTAL") }
            runCatching { db.execSQL("PRAGMA cache_size = -$cacheKb") }
            runCatching { db.execSQL("PRAGMA mmap_size = $mmap") }
            runCatching { db.execSQL("PRAGMA busy_timeout = 15000") }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE book_meta (key TEXT PRIMARY KEY, val TEXT NOT NULL)")
            db.execSQL(
                """
                CREATE TABLE hosts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    scheme TEXT NOT NULL,
                    host TEXT NOT NULL,
                    UNIQUE(scheme, host)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE entities (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    canonical_id TEXT NOT NULL UNIQUE,
                    entity_key TEXT NOT NULL UNIQUE,
                    content_type TEXT NOT NULL,
                    name TEXT NOT NULL,
                    name_norm TEXT NOT NULL,
                    country TEXT NOT NULL DEFAULT '',
                    language TEXT NOT NULL DEFAULT '',
                    category TEXT NOT NULL DEFAULT '',
                    logo TEXT,
                    tvg_id TEXT NOT NULL DEFAULT '',
                    quality TEXT NOT NULL DEFAULT '',
                    number INTEGER NOT NULL DEFAULT 0,
                    source_count INTEGER NOT NULL DEFAULT 1,
                    primary_score INTEGER NOT NULL DEFAULT 999999,
                    added_at INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE xtream_sources (
                    entity_id INTEGER NOT NULL,
                    host_id INTEGER NOT NULL,
                    type_ext INTEGER NOT NULL,
                    stream_id INTEGER NOT NULL,
                    query_str TEXT NOT NULL DEFAULT '',
                    quality_code INTEGER NOT NULL DEFAULT 0,
                    health_score INTEGER NOT NULL DEFAULT 100,
                    PRIMARY KEY (host_id, type_ext, stream_id, query_str)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE raw_sources (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    entity_id INTEGER NOT NULL,
                    url TEXT NOT NULL UNIQUE,
                    quality_code INTEGER NOT NULL DEFAULT 0,
                    health_score INTEGER NOT NULL DEFAULT 100
                )
                """.trimIndent(),
            )
            db.execSQL("CREATE TABLE user_id_remap (old_id TEXT PRIMARY KEY, entity_id INTEGER NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    private class UserDbHelper(ctx: Context) : SQLiteOpenHelper(ctx, USER_DB_NAME, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            runCatching { db.enableWriteAheadLogging() }
            runCatching { db.execSQL("PRAGMA synchronous = NORMAL") }
            runCatching { db.execSQL("PRAGMA temp_store = MEMORY") }
            runCatching { db.execSQL("PRAGMA cache_size = -16384") }
            runCatching { db.execSQL("PRAGMA busy_timeout = 10000") }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE profiles (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, avatar TEXT NOT NULL,
                    language TEXT NOT NULL, country TEXT NOT NULL,
                    created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
                    pin_hash TEXT NOT NULL DEFAULT '', pin_prompt_dismissed INTEGER NOT NULL DEFAULT 0
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE profile_library (
                    profile_id TEXT NOT NULL, item_id TEXT NOT NULL,
                    favorite INTEGER NOT NULL DEFAULT 0, last_played_at INTEGER NOT NULL DEFAULT 0,
                    watch_count INTEGER NOT NULL DEFAULT 0, position_ms INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0, watched INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (profile_id, item_id)
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE watch_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, profile_id TEXT NOT NULL,
                    item_id TEXT NOT NULL, channel_name TEXT NOT NULL,
                    content_type TEXT NOT NULL, country TEXT NOT NULL DEFAULT '',
                    logo TEXT NOT NULL DEFAULT '', started_at INTEGER NOT NULL,
                    ended_at INTEGER NOT NULL, duration_sec INTEGER NOT NULL,
                    device_name TEXT NOT NULL DEFAULT ''
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE xtream_accounts (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, host TEXT NOT NULL, scheme TEXT NOT NULL DEFAULT 'http',
                    username TEXT NOT NULL, password TEXT NOT NULL, playlist_id TEXT NOT NULL DEFAULT '',
                    xtream_status TEXT NOT NULL DEFAULT '', exp_date INTEGER NOT NULL DEFAULT 0,
                    max_connections INTEGER NOT NULL DEFAULT 0, fail_count INTEGER NOT NULL DEFAULT 0,
                    cooldown_until INTEGER NOT NULL DEFAULT 0, last_fail_at INTEGER NOT NULL DEFAULT 0,
                    last_ok_at INTEGER NOT NULL DEFAULT 0, last_checked_at INTEGER NOT NULL DEFAULT 0,
                    added_at INTEGER NOT NULL DEFAULT 0, UNIQUE(host, username, password)
                )
                """.trimIndent(),
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    companion object {
        private const val TAG = "CasaBook"
        private const val BOOK_DB_NAME = "casatv-book.db"
        private const val USER_DB_NAME = "casatv-user.db"
        private const val PHASE_IDLE = "idle"
        private const val PHASE_SCANNING = "scanning"
        private const val PHASE_INDEXING = "indexing"
        private const val PHASE_VERIFYING = "verifying"
        private const val PHASE_READY = "ready"
        private const val EXT_MARKER = "\u0001"
        private val STREAM_TAIL_ID_RE = Regex("""^(\d+)(\.[A-Za-z0-9]+)?(?:\?(.*))?$""", RegexOption.IGNORE_CASE)
        private val TOKEN_RE = Regex("[\\p{L}\\p{N}]+")
        private val VOD_PREFIX_RE = Regex("""^(?:[a-z]{2}\s*[\|\-:]\s*)+""", RegexOption.IGNORE_CASE)
        private val VOD_QUALITY_RE = Regex("""\s*(?:\[[^\]]*\]|\([^\)]*\)|\b(?:4K|UHD|FHD|HD|SD|HEVC|H\.?265|SUB\s*ITA|MULTI|VOSE|DUAL|DUB|SUBS|ITA|ENG|ESP|SPA|FRE|FRA|GER|DEU|TUR|POR|RUS|ARA|JAP|JPN|LAT)\b)\s*""", RegexOption.IGNORE_CASE)
        private val VOD_NON_ALNUM_RE = Regex("""[^a-z0-9 ]+""")

        private fun canonicalVodListKey(row: EntityRow): String {
            val base = if (row.contentType == "series") {
                M3uParser.extractSeriesBaseTitle(row.name)?.takeIf { it.isNotBlank() } ?: row.name
            } else {
                row.name
            }
            val norm = base.lowercase(Locale.ROOT)
                .replace(VOD_PREFIX_RE, "")
                .replace(VOD_QUALITY_RE, " ")
                .replace(VOD_NON_ALNUM_RE, " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            return "${row.contentType}|${norm.ifEmpty { row.id }}"
        }

        @Volatile
        private var instance: UnifiedBookStore? = null

        fun get(context: Context): UnifiedBookStore =
            instance ?: synchronized(this) {
                instance ?: UnifiedBookStore(context).also { instance = it }
            }
    }
}
