package it.casatv.server.core

import android.content.Context
import android.util.Log
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

data class MaintenanceStatusSnapshot(
    val running: Boolean,
    val phase: String,
    val progressDone: Int,
    val progressTotal: Int,
    val lastSummary: String,
    val lastVerifyAtMs: Long,
    val lastCleanupAtMs: Long,
    val totalAutoPurgedStreams: Int,
    val totalAutoPurgedPlaylists: Int,
    val playlistsOk: Int,
    val playlistsWarn: Int,
    val playlistsDisabled: Int,
    val accountsActive: Int,
    val accountsSuspect: Int,
    val accountsQuarantine: Int,
    val accountsPurgeReady: Int,
    val sourcesActive: Int,
    val sourcesCooldown: Int,
    val sourcesQuarantine: Int,
    val sourcesPurgeReady: Int,
    val intermittentCount: Int,
    val vodCanonReady: Boolean,
    val importPausedForPlayback: Boolean,
)

/**
 * Autonomous, non-24/7-safe stream health verifier & database cleaner:
 * - Never deletes playlists or streams on a single failed check (respects 12h multi-window hysteresis).
 * - Preserves intermittent / [Not 24/7] / flapping streams and reprobes them in their active hours.
 * - Immediately pauses whenever any client is playing or an import is running.
 */
class StreamHealthManager private constructor(context: Context) {

    private val app = context.applicationContext
    private val db = ServerDatabase.get(app)
    private val playlistManager = PlaylistManager(app)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var isPlaybackActive: () -> Boolean = { false }

    @Volatile
    private var isImportActive: () -> Boolean = { false }

    private val started = AtomicBoolean(false)
    private val jobRunning = AtomicBoolean(false)

    @Volatile
    private var currentPhase: String = "idle"
    private val progressDone = AtomicInteger(0)
    private val progressTotal = AtomicInteger(0)

    @Volatile
    private var lastSummary: String = ""
    private val lastVerifyAtMs = AtomicLong(0L)
    private val lastCleanupAtMs = AtomicLong(0L)
    private val totalAutoPurgedStreams = AtomicInteger(0)
    private val totalAutoPurgedPlaylists = AtomicInteger(0)
    private val recentXtreamVerifyAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val xtreamSweepRunning = AtomicBoolean(false)

    fun start(
        isPlaybackActive: () -> Boolean,
        isImportActive: () -> Boolean,
    ) {
        this.isPlaybackActive = isPlaybackActive
        this.isImportActive = isImportActive
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            delay(120_000L)
            while (true) {
                runCatching {
                    waitUntilIdle()
                    verifyWarnPlaylists(maxCount = 80)
                    if (!isBusy()) {
                        reprobeQuarantinedAndIntermittentSources(maxSources = 30)
                    }
                    if (!isBusy()) {
                        runSafeCleanup(purgeConfirmedDeadPlaylists = false)
                    }
                    if (!isBusy()) {
                        sweepXtreamAccounts(maxCount = 60, manual = false)
                    }
                    if (!isBusy() && !db.isVodCanonReady()) {
                        db.incrementalPopulateVodCanonicalCatalog(stopCheck = ::isBusy, maxBatches = 15)
                    }
                }.onFailure { err ->
                    ActivityLog.failure("Analisi","Manutenzione automatica",err)
                    Log.w("CasaHealth", "Background health cycle error: ${err.message}")
                }
                delay(CYCLE_INTERVAL_MS)
            }
        }
    }

    private fun isBusy(): Boolean = db.isCatalogFrozen() || db.catalogBusy || db.directImport.get() || isPlaybackActive() || isImportActive()

    private suspend fun waitUntilIdle(maxWaitMs: Long = 300_000L) {
        val startedWait = System.currentTimeMillis()
        while (isBusy() && (System.currentTimeMillis() - startedWait) < maxWaitMs) {
            delay(3_000L)
        }
    }

    fun triggerVerifyWarnPlaylistsAsync(maxCount: Int = 100): Boolean {
        if (!jobRunning.compareAndSet(false, true)) return false
        scope.launch {
            try {
                verifyWarnPlaylists(maxCount = maxCount, manual = true)
            } finally {
                currentPhase = "idle"
                jobRunning.set(false)
            }
        }
        return true
    }

    fun triggerSafeCleanupAsync(purgeConfirmedDeadPlaylists: Boolean = false): Boolean {
        if (!jobRunning.compareAndSet(false, true)) return false
        scope.launch {
            try {
                runSafeCleanup(purgeConfirmedDeadPlaylists = purgeConfirmedDeadPlaylists)
            } finally {
                currentPhase = "idle"
                jobRunning.set(false)
            }
        }
        return true
    }

    suspend fun verifyWarnPlaylists(maxCount: Int = 100, manual: Boolean = false): String {
        if (!manual && isBusy()) return "skipped_busy"
        val playlists = db.listPlaylists()
        val accountsByPl = db.listProviderAccounts(1000).associateBy { it.playlistId }
        val now = System.currentTimeMillis()
        val candidates = playlists.filter { pl ->
            pl.channelCount > 0 && (
                pl.status == "warn" ||
                    accountsByPl[pl.id]?.state in setOf("suspect", "quarantine")
                )
        }.sortedWith(
            compareBy<PlaylistEntry>(
                { accountsByPl[it.id]?.lastCheckedAt ?: 0L },
                { -it.channelCount },
            ),
        ).take(maxCount.coerceIn(1, 300))

        if (candidates.isEmpty()) {
            val msg = "Nessuna playlist in avviso/quarantena da verificare"
            lastSummary = msg
            lastVerifyAtMs.set(now)
            return msg
        }

        currentPhase = "verify_warn"
        progressDone.set(0)
        progressTotal.set(candidates.size)

        var recoveredOk = 0
        var suspectCount = 0
        var quarantinedCount = 0
        var purgeReadyCount = 0

        for (pl in candidates) {
            if (!manual && isBusy()) {
                Log.i("CasaHealth", "Verifica playlist in pausa per riproduzione o import attivo")
                break
            }
            while (manual && isPlaybackActive()) {
                delay(1_500L)
            }
            val checkRes = runCatching { playlistManager.deepCheckPlaylist(pl.id) }.getOrNull()
            progressDone.incrementAndGet()
            if (checkRes == null) continue

            val prevAcc = accountsByPl[pl.id]
            val checkNow = System.currentTimeMillis()
            if (checkRes.status == "ok") {
                recoveredOk++
                if (!pl.enabled && prevAcc?.state in setOf("quarantine", "suspect")) {
                    db.togglePlaylist(pl.id, true)
                }
                db.upsertProviderAccount(
                    ServerDatabase.ProviderAccountRow(
                        accountKey = checkRes.accountKey,
                        playlistId = pl.id,
                        host = checkRes.sampleHost,
                        kind = if (checkRes.xtreamCheck != null) "xtream" else "m3u",
                        state = "active",
                        xtreamStatus = checkRes.xtreamCheck?.status.orEmpty(),
                        xtreamExpDate = checkRes.xtreamCheck?.expDateSec ?: 0L,
                        failWindows = 0,
                        lastFailWindowAt = 0L,
                        firstFailedAt = 0L,
                        lastOkAt = checkNow,
                        lastCheckedAt = checkNow,
                        lastError = "",
                        quarantinedAt = 0L,
                        updatedAt = checkNow,
                    ),
                )
                Log.i("CasaHealth", "Playlist '${pl.name}' verificata attiva (warn -> ok)")
            } else {
                val prevWinAt = prevAcc?.lastFailWindowAt ?: 0L
                val distinctWindow = prevWinAt == 0L || (checkNow - prevWinAt) >= WINDOW_GAP_MS
                val failWindows = if (distinctWindow) (prevAcc?.failWindows ?: 0) + 1 else (prevAcc?.failWindows ?: 1).coerceAtLeast(1)
                val lastWinAt = if (distinctWindow) checkNow else prevWinAt
                val firstFailed = prevAcc?.firstFailedAt?.takeIf { it > 0L } ?: checkNow
                val ageMs = checkNow - firstFailed

                val nextState = when {
                    failWindows >= 2 && checkRes.hardDeadAccount -> "purge_ready"
                    prevAcc?.state == "quarantine" && prevAcc.quarantinedAt > 0L &&
                        (checkNow - prevAcc.quarantinedAt) >= QUARANTINE_HOLD_MS &&
                        checkRes.hardDeadAccount -> "purge_ready"
                    prevAcc?.state == "quarantine" -> "quarantine"
                    failWindows >= 2 && (failWindows >= 4 && ageMs >= 7L * 86_400_000L) -> "quarantine"
                    else -> "suspect"
                }
                val qAt = if (nextState == "quarantine" || nextState == "purge_ready") {
                    prevAcc?.quarantinedAt?.takeIf { it > 0L } ?: checkNow
                } else {
                    0L
                }
                if (nextState == "quarantine" && pl.enabled) {
                    db.togglePlaylist(pl.id, false)
                    Log.w("CasaHealth", "Playlist '${pl.name}' messa in quarantena dopo $failWindows finestre fallite")
                }
                when (nextState) {
                    "suspect" -> suspectCount++
                    "quarantine" -> quarantinedCount++
                    "purge_ready" -> purgeReadyCount++
                }
                db.upsertProviderAccount(
                    ServerDatabase.ProviderAccountRow(
                        accountKey = checkRes.accountKey,
                        playlistId = pl.id,
                        host = checkRes.sampleHost,
                        kind = if (checkRes.xtreamCheck != null) "xtream" else "m3u",
                        state = nextState,
                        xtreamStatus = checkRes.xtreamCheck?.status.orEmpty(),
                        xtreamExpDate = checkRes.xtreamCheck?.expDateSec ?: 0L,
                        failWindows = failWindows,
                        lastFailWindowAt = lastWinAt,
                        firstFailedAt = firstFailed,
                        lastOkAt = prevAcc?.lastOkAt ?: 0L,
                        lastCheckedAt = checkNow,
                        lastError = checkRes.lastError.take(220),
                        quarantinedAt = qAt,
                        updatedAt = checkNow,
                    ),
                )
            }
            delay(350L)
        }

        val summary = "Verifica completata: $recoveredOk ripristinate OK, $suspectCount in osservazione (finestra 1), $quarantinedCount in quarantena, $purgeReadyCount pronte per purga"
        lastSummary = summary
        lastVerifyAtMs.set(System.currentTimeMillis())
        Log.i("CasaHealth", summary)
        ActivityLog.event("Analisi",summary,"OK")
        return summary
    }

    suspend fun reprobeQuarantinedAndIntermittentSources(maxSources: Int = 30) {
        if (isBusy()) return
        currentPhase = "reprobe_sources"
        val now = System.currentTimeMillis()
        val cal = java.util.Calendar.getInstance()
        val hourBit = 1 shl cal.get(java.util.Calendar.HOUR_OF_DAY).coerceIn(0, 23)
        val snap = db.snapshotSourceHealth()

        val due = snap.entries
            .asSequence()
            .filter { (_, h) -> h.state in setOf("cooldown", "quarantine") }
            .filter { (_, h) ->
                val minGap = if (h.isIntermittent) 6L * 3600_000L else 12L * 3600_000L
                if (now - h.updatedAt < minGap) return@filter false
                // For intermittent channels with learned active hours, check inside their active hour unless stale > 7d
                if (h.isIntermittent && h.activeHoursMask != 0 && (now - h.updatedAt) < 7L * 86_400_000L) {
                    (h.activeHoursMask and hourBit) != 0
                } else {
                    true
                }
            }
            .sortedBy { it.value.updatedAt }
            .take(maxSources.coerceIn(1, 80))
            .toList()

        if (due.isEmpty()) return
        progressDone.set(0)
        progressTotal.set(due.size)

        val seenHosts = HashMap<String, Long>()
        for ((url, _) in due) {
            if (isBusy()) break
            val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
            val prevHostAt = seenHosts[host] ?: 0L
            val sinceHost = now - prevHostAt
            if (sinceHost < 1_000L) delay(1_000L - sinceHost)
            seenHosts[host] = System.currentTimeMillis()

            val (ok, code) = playlistManager.probeSingleStreamForHealth(url)
            if (ok) {
                db.recordSourceFeedback(groupKey = null, url = url, event = "healthy", httpStatus = code)
            } else {
                db.recordSourceFeedback(groupKey = null, url = url, event = "error", httpStatus = code)
            }
            progressDone.incrementAndGet()
        }
    }

    suspend fun runSafeCleanup(purgeConfirmedDeadPlaylists: Boolean = false): String {
        if (isBusy()) return "skipped_busy"
        currentPhase = "cleanup"
        ActivityLog.event("Analisi","Pulizia sorgenti")
        val now = System.currentTimeMillis()
        val snap = db.snapshotSourceHealth()
        val favIds = db.listFavoriteChannelIds()
        val purgeUrls = ArrayList<String>()

        for ((url, h) in snap) {
            if (isBusy()) break
            if (h.state == "purge_ready") {
                purgeUrls += url
                continue
            }
            if (h.state == "quarantine" && h.quarantinedAt > 0L) {
                val ch = db.findChannelByUrl(url) ?: continue
                if (ch.id in favIds) continue // Never auto-purge a favorite stream
                val activeAlts = db.countActiveAlternativeSourcesForUrl(url, ch)
                val holdMs = when {
                    activeAlts >= 2 && !h.isIntermittent -> 14L * 86_400_000L
                    activeAlts >= 2 && h.isIntermittent -> 45L * 86_400_000L
                    !h.isIntermittent -> 60L * 86_400_000L
                    else -> 90L * 86_400_000L
                }
                if (now - h.quarantinedAt >= holdMs) {
                    val (okRetry, _) = playlistManager.probeSingleStreamForHealth(url)
                    if (okRetry) {
                        db.recordSourceFeedback(groupKey = null, url = url, event = "healthy", httpStatus = 200)
                    } else {
                        db.updateSourceHealthState(url, "purge_ready")
                        purgeUrls += url
                    }
                }
            }
        }

        val purgedStreams = if (purgeUrls.isNotEmpty() && !isBusy()) {
            db.deleteChannelsByUrlsChunked(purgeUrls)
        } else 0

        var purgedPlaylists = 0
        val accounts = db.listProviderAccounts(500)
        for (acc in accounts) {
            if (isBusy()) break
            val eligible = acc.state == "purge_ready" ||
                (purgeConfirmedDeadPlaylists && acc.state == "quarantine" && acc.failWindows >= 2 &&
                    acc.xtreamStatus.lowercase(Locale.ROOT) in setOf("expired", "banned", "disabled", "authfailed"))
            if (purgeConfirmedDeadPlaylists && eligible) {
                // Final safety check before deleting playlist
                val finalCheck = runCatching { playlistManager.deepCheckPlaylist(acc.playlistId) }.getOrNull()
                if (finalCheck?.status == "ok") {
                    db.upsertProviderAccount(acc.copy(state = "active", failWindows = 0, lastOkAt = System.currentTimeMillis(), quarantinedAt = 0L, updatedAt = System.currentTimeMillis()))
                    db.togglePlaylist(acc.playlistId, true)
                } else {
                    db.deletePlaylist(acc.playlistId, skipOrphanScan = false)
                    purgedPlaylists++
                }
            }
        }

        if (!isBusy()) {
            db.runIncrementalMaintenance()
        }

        totalAutoPurgedStreams.addAndGet(purgedStreams)
        totalAutoPurgedPlaylists.addAndGet(purgedPlaylists)
        lastCleanupAtMs.set(System.currentTimeMillis())
        val msg = "Pulizia completata: $purgedStreams flussi morti rimossi, $purgedPlaylists playlist scadute eliminate, manutenzione WAL eseguita"
        lastSummary = msg
        Log.i("CasaHealth", msg)
        ActivityLog.event("Analisi",msg,"OK")
        return msg
    }

    fun restorePlaylist(playlistId: String): Boolean {
        val pl = db.getPlaylist(playlistId) ?: return false
        val prev = db.getProviderAccountByPlaylist(playlistId)
        val now = System.currentTimeMillis()
        db.togglePlaylist(playlistId, true)
        db.updatePlaylistStatus(playlistId, "ok", "")
        if (prev != null) {
            db.upsertProviderAccount(
                prev.copy(
                    state = "active",
                    failWindows = 0,
                    lastFailWindowAt = 0L,
                    firstFailedAt = 0L,
                    lastOkAt = now,
                    lastError = "",
                    quarantinedAt = 0L,
                    updatedAt = now,
                ),
            )
        }
        Log.i("CasaHealth", "Playlist '${pl.name}' ripristinata manualmente come attiva")
        return true
    }

    fun verifyAndRevokeXtreamUrlAsync(streamUrl: String, httpStatus: Int) {
        val creds = playlistManager.extractXtreamCredentials(streamUrl) ?: return
        val baseUri = runCatching { URI(creds.baseUrl) }.getOrNull()
        val hostPort = if (baseUri != null) {
            val rawAuthority = if (baseUri.port > 0) "${baseUri.host.orEmpty()}:${baseUri.port}" else baseUri.host.orEmpty()
            db.normalizeXtreamHostPort(baseUri.scheme.orEmpty(), rawAuthority)
        } else {
            creds.host
        }
        val throttleKey = "$hostPort|${creds.username}"
        val now = System.currentTimeMillis()
        val prevAt = recentXtreamVerifyAt[throttleKey] ?: 0L
        if (now - prevAt < 300_000L) return
        recentXtreamVerifyAt[throttleKey] = now

        scope.launch {
            runCatching {
                val res = playlistManager.checkXtreamAccount(creds)
                val nowSec = System.currentTimeMillis() / 1000L
                val isHardDead = res.reachable && !res.active && (
                    res.status in setOf("Expired", "Banned", "Disabled", "AuthFailed") ||
                        (res.expDateSec > 0L && res.expDateSec < nowSec)
                    )
                when {
                    isHardDead -> {
                        db.markXtreamAccountCooldown(
                            host = hostPort,
                            username = creds.username,
                            password = creds.password,
                            cooldownSec = 86400L,
                        )
                    }
                    res.reachable && res.active && res.maxCons > 0 && res.activeCons >= res.maxCons -> {
                        db.markXtreamAccountCooldown(hostPort, creds.username, creds.password, 900L)
                    }
                    res.reachable && res.active -> {
                        db.markXtreamAccountHealthy(
                            host = hostPort,
                            username = creds.username,
                            password = creds.password,
                            xtreamStatus = res.status,
                            expDate = res.expDateSec,
                            maxConnections = res.maxCons,
                        )
                    }
                }
            }
        }
    }

    fun triggerXtreamSweepAsync(maxCount: Int = 100): Boolean {
        if (!xtreamSweepRunning.compareAndSet(false, true)) return false
        scope.launch {
            try {
                sweepXtreamAccounts(maxCount = maxCount, manual = true)
            } finally {
                xtreamSweepRunning.set(false)
            }
        }
        return true
    }

    suspend fun sweepXtreamAccounts(maxCount: Int = 80, manual: Boolean = false): String {
        if (!manual && isBusy()) return "skipped_busy"
        val (existingCount, _) = db.xtreamAccountStats()
        if (existingCount == 0 || manual) {
            runCatching { db.seedXtreamAccountsFromExistingCatalog(1000) }
        }
        val nowSec = System.currentTimeMillis() / 1000L
        val due = db.listXtreamAccountsDueForCheck(nowSec = nowSec, limit = maxCount)
        if (due.isEmpty()) return "Nessuna credenziale Xtream da verificare"

        var okCount = 0
        var revokedCount = 0
        var cooldownCount = 0
        for (acc in due) {
            if (!manual && isBusy()) break
            val creds = PlaylistManager.XtreamCredentials(
                baseUrl = "${acc.scheme}://${acc.host}",
                host = acc.host.substringBefore(':'),
                username = acc.username,
                password = acc.password,
            )
            val res = runCatching { playlistManager.checkXtreamAccount(creds) }.getOrNull() ?: continue
            val checkSec = System.currentTimeMillis() / 1000L
            val isHardDead = res.reachable && !res.active && (
                res.status in setOf("Expired", "Banned", "Disabled", "AuthFailed") ||
                    (res.expDateSec > 0L && res.expDateSec < checkSec)
                )
            when {
                isHardDead -> {
                    db.markXtreamAccountCooldown(
                        host = acc.host,
                        username = acc.username,
                        password = acc.password,
                        cooldownSec = 86400L,
                    )
                    revokedCount++
                }
                res.reachable && res.active && res.maxCons > 0 && res.activeCons >= res.maxCons -> {
                    db.markXtreamAccountCooldown(acc.host, acc.username, acc.password, 900L)
                    cooldownCount++
                }
                res.reachable && res.active -> {
                    db.markXtreamAccountHealthy(
                        host = acc.host,
                        username = acc.username,
                        password = acc.password,
                        xtreamStatus = res.status,
                        expDate = res.expDateSec,
                        maxConnections = res.maxCons,
                    )
                    okCount++
                }
                else -> {
                    db.markXtreamAccountCooldown(acc.host, acc.username, acc.password, 3600L)
                }
            }
            delay(250L)
        }
        val msg = "Sweep credenziali Xtream: $okCount attive, $revokedCount scadute/revocate sospese, $cooldownCount in cooldown"
        Log.i("CasaHealth", msg)
        ActivityLog.event("Analisi",msg,"OK")
        return msg
    }

    fun snapshot(): MaintenanceStatusSnapshot {
        val pls = db.listPlaylists()
        val accounts = db.listProviderAccounts(1000)
        val sources = db.snapshotSourceHealth()
        val importPaused = runCatching { PlaylistImportEngine.get(app).pausedForPlayback }.getOrDefault(false)
        return MaintenanceStatusSnapshot(
            running = jobRunning.get(),
            phase = currentPhase,
            progressDone = progressDone.get(),
            progressTotal = progressTotal.get(),
            lastSummary = lastSummary,
            lastVerifyAtMs = lastVerifyAtMs.get(),
            lastCleanupAtMs = lastCleanupAtMs.get(),
            totalAutoPurgedStreams = totalAutoPurgedStreams.get(),
            totalAutoPurgedPlaylists = totalAutoPurgedPlaylists.get(),
            playlistsOk = pls.count { it.enabled && it.status == "ok" },
            playlistsWarn = pls.count { it.enabled && it.status == "warn" },
            playlistsDisabled = pls.count { !it.enabled },
            accountsActive = accounts.count { it.state == "active" },
            accountsSuspect = accounts.count { it.state == "suspect" },
            accountsQuarantine = accounts.count { it.state == "quarantine" },
            accountsPurgeReady = accounts.count { it.state == "purge_ready" },
            sourcesActive = sources.values.count { it.state == "active" },
            sourcesCooldown = sources.values.count { it.state == "cooldown" },
            sourcesQuarantine = sources.values.count { it.state == "quarantine" },
            sourcesPurgeReady = sources.values.count { it.state == "purge_ready" },
            intermittentCount = sources.values.count { it.isIntermittent },
            vodCanonReady = db.isVodCanonReady(),
            importPausedForPlayback = importPaused,
        )
    }

    companion object {
        private const val CYCLE_INTERVAL_MS = 6L * 3600_000L
        private const val WINDOW_GAP_MS = 12L * 3600_000L
        private const val QUARANTINE_HOLD_MS = 7L * 86_400_000L

        @Volatile
        private var instance: StreamHealthManager? = null

        fun get(context: Context): StreamHealthManager =
            instance ?: synchronized(this) {
                instance ?: StreamHealthManager(context).also { instance = it }
            }
    }
}
