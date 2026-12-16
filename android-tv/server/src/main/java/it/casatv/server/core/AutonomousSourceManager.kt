package it.casatv.server.core

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request

data class LinkExtractionResult(
    val seeds: List<AutonomousLinkSeed>,
    val totalUrlsFound: Int,
    val ignoredUrls: List<String>,
)

data class AutonomousIngestSummary(
    val extractedCount: Int,
    val insertedCount: Int,
    val alreadyQueuedCount: Int,
    val alreadyImportedCount: Int,
    val ignoredCount: Int,
    val sampleIgnored: List<String>,
    val stats: AutonomousQueueStats,
)

data class DedupeRunSnapshot(
    val running: Boolean = false,
    val trigger: String = "",
    val phase: String = "idle",
    val scannedRows: Int = 0,
    val removedPlaylists: Int = 0,
    val removedOrphans: Int = 0,
    val removedDuplicateStreams: Int = 0,
    val lastError: String = "",
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
)

/**
 * Autonomous background source acquisition & stream cleanup manager for CasaTV Server.
 * - Filters raw pasted text, remote text URLs, or uploaded link files to extract valid IPTV/M3U URLs.
 * - Downloads pending links with per-host concurrency, playback-aware yielding, and import-engine backpressure.
 * - Pre-deduplicates downloaded M3U content and skips exact duplicate files before touching SQLite.
 * - Retries failed links across multiple days and time-of-day windows before automatically pruning dead links.
 * - Periodically (and on demand) deduplicates playlists, orphans, and redundant Xtream mirrors.
 */
class AutonomousSourceManager private constructor(context: Context) {

    private val app = context.applicationContext
    private val db = ServerDatabase.get(app)
    private val started = AtomicBoolean(false)
    private val wakeSignal = AtomicBoolean(false)

    @Volatile
    var playbackActiveCheck: (() -> Boolean)? = null

    private val activeHosts = ConcurrentHashMap.newKeySet<String>()
    private val activeDownloadUrls = ConcurrentHashMap<String, String>()
    private val hostBackoffUntilMs = ConcurrentHashMap<String, Long>()
    private val dedupeState = AtomicReference(DedupeRunSnapshot())
    private val hostConsolidationRunning = AtomicBoolean(false)
    @Volatile
    private var hostConsolidationDone = false
    private var lastHostConsolidationAttemptMs = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val dedupeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(180, TimeUnit.SECONDS)
        .build()

    private val textFetchClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(35, TimeUnit.SECONDS)
        .build()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            runCatching { db.resetStuckDownloadingAutonomousLinks() }
                .onFailure { Log.w(TAG, "resetStuck failed: ${it.message}") }
            delay(6_000L)
            while (isActive) {
                try {
                    runWorkerTick()
                } catch (err: Throwable) {
                    Log.w(TAG, "Worker tick error: ${err.message}")
                }
                maybeScheduleAutoDedupe()
                maybeScheduleHostConsolidation()
                val sleepMs = if (wakeSignal.getAndSet(false)) 800L else 12_000L
                var waited = 0L
                while (waited < sleepMs && isActive) {
                    if (wakeSignal.getAndSet(false)) break
                    val step = minOf(1_500L, sleepMs - waited)
                    delay(step)
                    waited += step
                }
            }
        }
        Log.i(TAG, "AutonomousSourceManager started")
    }

    fun wakeWorker(forceRetryDue: Boolean = false): Int {
        val reset = if (forceRetryDue) {
            hostBackoffUntilMs.clear()
            db.forceRetryDueNow()
        } else {
            0
        }
        wakeSignal.set(true)
        return reset
    }

    fun activeDownloadsSnapshot(): List<Pair<String, String>> =
        activeDownloadUrls.entries.map { it.key to it.value }

    fun dedupeSnapshot(): DedupeRunSnapshot = dedupeState.get()

    internal fun isPlaybackBusy(): Boolean =
        playbackActiveCheck?.invoke() ?: db.hasActivePlayingClient()

    internal fun isDiskSpaceGuarded(): Boolean = runCatching {
        val statFs = android.os.StatFs(app.filesDir.absolutePath)
        val total = statFs.totalBytes
        val avail = statFs.availableBytes
        val freeGb = avail / (1024.0 * 1024.0 * 1024.0)
        val usedPct = if (total > 0L) ((total - avail) * 100.0 / total) else 0.0
        usedPct >= 88.0 || freeGb < 10.0
    }.getOrDefault(false)

    private var lastDiskGuardLogMs = 0L

    private suspend fun runWorkerTick() {
        if (isPlaybackBusy() || db.isCatalogFrozen() || UnifiedBookStore.get(app).isMigrating()) return
        if (isDiskSpaceGuarded()) {
            val nowMs = System.currentTimeMillis()
            val nowSec = nowMs / 1000L
            if (nowMs - lastDiskGuardLogMs >= 3_600_000L) {
                lastDiskGuardLogMs = nowMs
                ActivityLog.event("Sorgenti","Download M3U sospesi per spazio disco · raccolta credenziali attiva","WARN")
                Log.w(TAG, "Disk guard attivo (>=88% o <10GB liberi): download M3U in pausa, raccolta sole credenziali Xtream")
            }
            val pending = db.pickNextDueAutonomousLinks(nowSec = nowSec, limit = 15, excludedHosts = emptySet())
            val xtreamEntries = pending.filter { isXtreamPlaylistUrl(it.url) }
            val rows = xtreamEntries.mapNotNull { db.parseXtreamPlaylistUrl(it.url) }
            if (rows.isNotEmpty()) {
                runCatching { db.upsertXtreamAccountsBatch(rows) }
            }
            for (entry in xtreamEntries) {
                runCatching {
                    db.markAutonomousLinkDuplicate(
                        id = entry.id,
                        reason = "Credenziale salvata nel pool Xtream · spazio disco limitato",
                        contentHash = "",
                        nowSec = nowSec,
                    )
                }
            }
            return
        }
        runCatching { db.skipCappedXtreamHostsInQueue(MAX_HEALTHY_PLAYLISTS_PER_XTREAM_HOST) }
            .onFailure { Log.w(TAG, "skipCappedXtreamHostsInQueue failed: ${it.message}") }
        val importEngine = PlaylistImportEngine.get(app)
        if (importEngine.pendingQueueCount() >= MAX_IMPORT_BACKPRESSURE) return

        val nowMs = System.currentTimeMillis()
        hostBackoffUntilMs.entries.removeIf { it.value <= nowMs }

        val excluded = HashSet<String>(activeHosts.size + hostBackoffUntilMs.size).apply {
            addAll(activeHosts)
            addAll(hostBackoffUntilMs.keys)
        }
        val nowSec = nowMs / 1000L
        val picks = db.pickNextDueAutonomousLinks(
            nowSec = nowSec,
            limit = MAX_CONCURRENT_DOWNLOADS,
            excludedHosts = excluded,
        )
        if (picks.isEmpty()) return

        coroutineScope {
            picks.map { entry ->
                async(Dispatchers.IO) {
                    processEntry(entry)
                }
            }.awaitAll()
        }
    }

    private fun isXtreamPlaylistUrl(url: String): Boolean =
        url.contains("get.php", ignoreCase = true) &&
            (url.contains("username=", ignoreCase = true) || url.contains("password=", ignoreCase = true))

    private suspend fun processEntry(entry: AutonomousLinkEntry) {
        ActivityLog.event("Sorgenti","Analisi sorgente ${ActivityLog.ref(entry.id)}")
        val importEngine = PlaylistImportEngine.get(app)
        if (importEngine.pendingQueueCount() >= MAX_IMPORT_BACKPRESSURE + 1) return

        val hostKey = entry.host.lowercase(Locale.US)
        if (hostKey.isNotEmpty() && isXtreamPlaylistUrl(entry.url)) {
            db.parseXtreamPlaylistUrl(entry.url)?.let { acc ->
                runCatching { db.upsertXtreamAccountsBatch(listOf(acc)) }
            }
            val activeForHost = db.countActiveOrImportingPlaylistsForHost(hostKey)
            if (activeForHost >= MAX_HEALTHY_PLAYLISTS_PER_XTREAM_HOST || isDiskSpaceGuarded()) {
                db.markAutonomousLinkDuplicate(
                    id = entry.id,
                    reason = "Credenziale salvata nel pool Xtream ($hostKey · $activeForHost playlist attive)",
                    contentHash = "",
                    nowSec = System.currentTimeMillis() / 1000L,
                )
                ActivityLog.event("Sorgenti","Account integrato ${ActivityLog.ref(entry.id)} · download evitato","OK")
                Log.i(TAG, "Saved Xtream cred to pool & skipped M3U download for $hostKey ($activeForHost active playlists)")
                wakeSignal.set(true)
                return
            }
        }

        if (hostKey.isNotEmpty() && !activeHosts.add(hostKey)) return
        activeDownloadUrls[entry.id] = entry.url
        val nowSec = System.currentTimeMillis() / 1000L
        db.markAutonomousLinkDownloading(entry.id, nowSec)
        val tmpFile = File(importEngine.importsDir(), "auto_${entry.id}_${System.currentTimeMillis()}.m3u.tmp")

        try {
            val res = downloadAndPreDedupe(entry.url, tmpFile)
            val cleanFile = File(importEngine.importsDir(), "auto_${entry.id}_${System.currentTimeMillis()}.m3u")
            if (!tmpFile.renameTo(cleanFile)) {
                tmpFile.copyTo(cleanFile, overwrite = true)
                tmpFile.delete()
            }
            val fp = PlaylistImportEngine.computeFileFingerprint(cleanFile)
            val dupPlaylist = db.findPlaylistByContentHash(fp)
            if (dupPlaylist != null) {
                runCatching { cleanFile.delete() }
                val reason = "Contenuto identico a '${dupPlaylist.name}' (${res.keptStreams} flussi)"
                db.markAutonomousLinkDuplicate(entry.id, reason, fp, System.currentTimeMillis() / 1000L)
                ActivityLog.event("Sorgenti","Duplicato ignorato ${ActivityLog.ref(entry.id)}")
                Log.i(TAG, "Skipped duplicate link ${entry.host}: $reason")
                return
            }

            val label = entry.label.ifBlank { buildLabelForUrl(entry.url) }
            val job = importEngine.enqueueFile(
                file = cleanFile,
                name = label,
                existingPlaylistId = null,
                sourceUrl = entry.url,
            )
            db.markAutonomousLinkImported(
                id = entry.id,
                playlistId = job.playlistId,
                contentHash = fp,
                nowSec = System.currentTimeMillis() / 1000L,
            )
            runCatching {
                db.insertDiagnosticLogs(
                    listOf(
                        DiagnosticLogInput(
                            tsMs = System.currentTimeMillis(),
                            source = "server",
                            severity = "info",
                            code = "SRV_AUTO_LINK_IMPORTED",
                            deviceName = "CasaTV Server",
                            channelId = job.playlistId,
                            channelName = label,
                            streamUrl = entry.url,
                            message = "Playlist scaricata autonomamente (${res.keptStreams} flussi, ${res.intraDupesRemoved} duplicati interni rimossi)",
                        ),
                    ),
                )
            }
            wakeSignal.set(true)
        } catch (err: Throwable) {
            runCatching { tmpFile.delete() }
            val msg = (err.message ?: err.javaClass.simpleName).trim().ifBlank { "Errore sconosciuto" }
            val failMs = System.currentTimeMillis()
            val failSec = failMs / 1000L
            val dayKey = dayKeyFor(failMs)
            val timeSlot = timeSlotFor(failMs)
            val nextAttemptNum = entry.attempts + 1
            val nextTrySec = failSec + retryDelaySeconds(nextAttemptNum)
            val prunedDead = db.recordAutonomousLinkFailure(
                id = entry.id,
                error = msg,
                nowSec = failSec,
                dayKey = dayKey,
                timeSlot = timeSlot,
                nextAttemptAt = nextTrySec,
            )
            if (hostKey.isNotEmpty()) {
                hostBackoffUntilMs[hostKey] = failMs + HOST_BACKOFF_MS
            }
            ActivityLog.failure("Sorgenti","${ActivityLog.ref(entry.id)} · tentativo $nextAttemptNum · ${if (prunedDead) "rimosso" else "riprogrammato"}",err)
            if (prunedDead) {
                Log.w(TAG, "Pruned dead link after ${nextAttemptNum} attempts: ${entry.url} ($msg)")
                runCatching {
                    db.insertDiagnosticLogs(
                        listOf(
                            DiagnosticLogInput(
                                tsMs = failMs,
                                source = "server",
                                severity = "warn",
                                code = "SRV_AUTO_LINK_DEAD",
                                deviceName = "CasaTV Server",
                                channelName = entry.label.ifBlank { entry.host },
                                streamUrl = entry.url,
                                message = "Link non raggiungibile eliminato dalla coda dopo $nextAttemptNum tentativi in più giorni e fasce orarie ($msg)",
                            ),
                        ),
                    )
                }
            } else {
                Log.i(TAG, "Scheduled retry #$nextAttemptNum for ${entry.host}: $msg")
            }
        } finally {
            activeDownloadUrls.remove(entry.id)
            if (hostKey.isNotEmpty()) activeHosts.remove(hostKey)
        }
    }

    private data class DownloadPreDedupeResult(
        val keptStreams: Int,
        val intraDupesRemoved: Int,
    )

    private fun downloadAndPreDedupe(url: String, destFile: File): DownloadPreDedupeResult {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "VLC/3.0.20 LibVLC/3.0.20")
            .header("Accept", "*/*")
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code} ${resp.message}".trim())
            }
            val body = resp.body ?: throw IllegalStateException("Risposta vuota dal server")
            val ct = resp.header("Content-Type").orEmpty().lowercase(Locale.US)
            if (ct.contains("text/html")) {
                throw IllegalStateException("Risposta HTML invece di playlist M3U")
            }
            val seenStreamHashes = HashSet<Long>(8192)
            var keptStreams = 0
            var intraDupesRemoved = 0
            var inspectedLines = 0
            var looksHtml = false
            val pendingMeta = ArrayList<String>(4)

            BufferedWriter(OutputStreamWriter(FileOutputStream(destFile), Charsets.UTF_8), 65_536).use { out ->
                body.byteStream().bufferedReader(Charsets.UTF_8).use { reader ->
                    var wroteHeader = false
                    while (true) {
                        val rawLine = reader.readLine() ?: break
                        val trimmed = rawLine.trim().removePrefix("\uFEFF")
                        if (trimmed.isEmpty()) continue
                        if (inspectedLines < 8) {
                            inspectedLines++
                            val lower = trimmed.lowercase(Locale.US)
                            if (lower.startsWith("<!doctype html") || lower.startsWith("<html")) {
                                looksHtml = true
                                break
                            }
                        }
                        if (!wroteHeader && trimmed.startsWith("#EXTM3U", ignoreCase = true)) {
                            out.write(trimmed)
                            out.newLine()
                            wroteHeader = true
                            continue
                        }
                        if (trimmed.startsWith("#")) {
                            pendingMeta.add(trimmed)
                            if (pendingMeta.size > 6) pendingMeta.removeAt(0)
                            continue
                        }
                        val lowerUrl = trimmed.lowercase(Locale.US)
                        if (lowerUrl.startsWith("http://") || lowerUrl.startsWith("https://")) {
                            val h = fnv1a64(trimmed)
                            if (seenStreamHashes.size > 300_000) {
                                seenStreamHashes.clear()
                            }
                            if (!seenStreamHashes.add(h)) {
                                intraDupesRemoved++
                                pendingMeta.clear()
                                continue
                            }
                            // Keep distinct credentials until the transactional merge has saved them.
                            if (!wroteHeader) {
                                out.write("#EXTM3U")
                                out.newLine()
                                wroteHeader = true
                            }
                            for (metaLine in pendingMeta) {
                                out.write(metaLine)
                                out.newLine()
                            }
                            pendingMeta.clear()
                            out.write(trimmed)
                            out.newLine()
                            keptStreams++
                        } else if (trimmed.startsWith("File", ignoreCase = true) && trimmed.contains("=http", ignoreCase = true)) {
                            if (!wroteHeader) {
                                out.write("#EXTM3U")
                                out.newLine()
                                wroteHeader = true
                            }
                            out.write(trimmed)
                            out.newLine()
                            keptStreams++
                        } else {
                            pendingMeta.clear()
                        }
                    }
                }
            }
            if (looksHtml) {
                throw IllegalStateException("Pagina HTML ricevuta al posto della playlist M3U")
            }
            if (keptStreams <= 0 || !destFile.exists() || destFile.length() == 0L) {
                throw IllegalStateException("Playlist vuota (0 flussi validi trovati)")
            }
            return DownloadPreDedupeResult(keptStreams = keptStreams, intraDupesRemoved = intraDupesRemoved)
        }
    }

    private fun maybeScheduleAutoDedupe() {
        if (dedupeState.get().running || db.catalogBusy || db.directImport.get() || db.isCatalogFrozen() || UnifiedBookStore.get(app).isMigrating()) return
        if (isPlaybackBusy()) return
        if (activeDownloadUrls.isNotEmpty()) return
        if (PlaylistImportEngine.get(app).hasActiveImport()) return
        val stats = db.autonomousQueueStats()
        val nowSec = System.currentTimeMillis() / 1000L
        if (nowSec - stats.lastDedupeAt < AUTO_DEDUPE_INTERVAL_SEC) return
        triggerDuplicateCleanup("auto")
    }

    fun triggerDuplicateCleanup(trigger: String = "manual"): DedupeRunSnapshot {
        val current = dedupeState.get()
        if (current.running || db.isCatalogFrozen()) return current
        val initSnap = DedupeRunSnapshot(
            running = true,
            trigger = trigger,
            phase = "streams",
            startedAt = System.currentTimeMillis() / 1000L,
        )
        if (!dedupeState.compareAndSet(current, initSnap)) return dedupeState.get()
        dedupeScope.launch {
            ActivityLog.event("Deduplica","Avvio ${if(trigger=="auto") "automatico" else "manuale"}")
            var lastPhase = ""
            try {
                val res = db.cleanupDuplicateStreamsIncremental(
                    shouldPause = { db.directImport.get() || isPlaybackBusy() || PlaylistImportEngine.get(app).hasActiveImport() },
                    onProgress = { phase, scanned, remPl, remOrph, remStr ->
                        val label = when(phase) {
                            "streams" -> "Flussi"
                            "orphans" -> "Orfani"
                            "finalize" -> "Aggiornamento conteggi"
                            else -> "Playlist"
                        }
                        val line = "$label · $scanned esaminati · $remStr duplicati · $remOrph orfani · $remPl playlist rimosse"
                        if (phase != lastPhase) ActivityLog.event("Deduplica",line)
                        else ActivityLog.progress("Deduplica",phase,line)
                        lastPhase = phase
                        dedupeState.updateAndGetCompat {
                            it.copy(
                                running = true,
                                phase = phase,
                                scannedRows = scanned,
                                removedPlaylists = remPl,
                                removedOrphans = remOrph,
                                removedDuplicateStreams = remStr,
                            )
                        }
                    },
                )
                ActivityLog.event("Deduplica","Fine · ${res.scannedRows} esaminati · ${res.removedDuplicateStreams} duplicati · ${res.removedOrphans} orfani · ${res.durationMs} ms","OK")
                dedupeState.set(
                    DedupeRunSnapshot(
                        running = false,
                        trigger = trigger,
                        phase = "done",
                        scannedRows = res.scannedRows,
                        removedPlaylists = res.removedPlaylists,
                        removedOrphans = res.removedOrphans,
                        removedDuplicateStreams = res.removedDuplicateStreams,
                        startedAt = initSnap.startedAt,
                        finishedAt = System.currentTimeMillis() / 1000L,
                    ),
                )
                runCatching {
                    db.insertDiagnosticLogs(
                        listOf(
                            DiagnosticLogInput(
                                tsMs = System.currentTimeMillis(),
                                source = "server",
                                severity = "info",
                                code = "SRV_AUTO_DEDUPE",
                                deviceName = "CasaTV Server",
                                message = "Pulizia duplicati ($trigger) completata in ${res.durationMs / 1000}s: ${res.removedPlaylists} playlist, ${res.removedOrphans} orfani, ${res.removedDuplicateStreams} flussi duplicati rimossi",
                            ),
                        ),
                    )
                }
            } catch (err: Throwable) {
                ActivityLog.failure("Deduplica","Fase $lastPhase",err)
                Log.w(TAG, "Dedupe cleanup failed: ${err.message}")
                dedupeState.set(
                    DedupeRunSnapshot(
                        running = false,
                        trigger = trigger,
                        phase = "error",
                        lastError = err.message ?: "Errore pulizia duplicati",
                        startedAt = initSnap.startedAt,
                        finishedAt = System.currentTimeMillis() / 1000L,
                    ),
                )
            }
        }
        return dedupeState.get()
    }

    fun ingestText(
        rawText: String,
        sourceKind: String = "paste",
        strictFilter: Boolean = true,
    ): AutonomousIngestSummary {
        val extracted = extractRelevantM3uLinks(rawText, strictFilter = strictFilter, sourceKind = sourceKind)
        val dbRes = db.upsertAutonomousLinks(extracted.seeds)
        if (dbRes.inserted > 0) wakeWorker()
        return AutonomousIngestSummary(
            extractedCount = extracted.seeds.size,
            insertedCount = dbRes.inserted,
            alreadyQueuedCount = dbRes.alreadyQueued,
            alreadyImportedCount = dbRes.alreadyImported,
            ignoredCount = extracted.ignoredUrls.size,
            sampleIgnored = extracted.ignoredUrls.take(8),
            stats = db.autonomousQueueStats(),
        )
    }

    fun ingestExplicitLinks(
        urls: List<String>,
        sourceKind: String = "migration",
        strictFilter: Boolean = true,
    ): AutonomousIngestSummary {
        val joined = urls.joinToString("\n")
        return ingestText(joined, sourceKind = sourceKind, strictFilter = strictFilter)
    }

    fun ingestFileBytes(
        filename: String,
        bytes: ByteArray,
        strictFilter: Boolean = true,
    ): AutonomousIngestSummary {
        val text = decodeBestTextForUrlExtraction(bytes)
        val kind = "file:${filename.take(40)}"
        return ingestText(text, sourceKind = kind, strictFilter = strictFilter)
    }

    fun ingestFromRemoteUrl(
        remoteUrl: String,
        strictFilter: Boolean = true,
    ): AutonomousIngestSummary {
        val clean = remoteUrl.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) {
            throw IllegalArgumentException("L'URL deve iniziare con http:// o https://")
        }
        val req = Request.Builder()
            .url(clean)
            .header("User-Agent", "CasaTV-Server/26.12")
            .header("Accept", "text/plain, application/json, */*")
            .build()
        val bodyText = textFetchClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Impossibile scaricare il testo: HTTP ${resp.code}")
            }
            val rawBytes = resp.body?.source()?.let { src ->
                src.request(8L * 1024L * 1024L)
                val buf = src.buffer
                val n = minOf(buf.size, 8L * 1024L * 1024L).toInt()
                buf.readByteArray(n.toLong())
            } ?: ByteArray(0)
            decodeBestTextForUrlExtraction(rawBytes)
        }
        val trimmed = bodyText.trimStart().removePrefix("\uFEFF")
        // If the pasted remote URL is ITSELF an M3U/PLS playlist rather than a list of links, queue it directly
        if (trimmed.startsWith("#EXTM3U", ignoreCase = true) || M3uParser.isPlsContent(trimmed)) {
            val seed = AutonomousLinkSeed(
                url = clean,
                normalizedUrl = normalizeUrl(clean),
                host = extractHostPort(clean),
                label = buildLabelForUrl(clean),
                sourceKind = "remote_text",
            )
            val dbRes = db.upsertAutonomousLinks(listOf(seed))
            if (dbRes.inserted > 0) wakeWorker()
            return AutonomousIngestSummary(
                extractedCount = 1,
                insertedCount = dbRes.inserted,
                alreadyQueuedCount = dbRes.alreadyQueued,
                alreadyImportedCount = dbRes.alreadyImported,
                ignoredCount = 0,
                sampleIgnored = emptyList(),
                stats = db.autonomousQueueStats(),
            )
        }
        return ingestText(bodyText, sourceKind = "remote_text", strictFilter = strictFilter)
    }

    fun decodeBestTextForUrlExtraction(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(minOf(bytes.size, 256_000))
        // Extract printable UTF-8 chars; replace control bytes/binary plist tags with spaces
        val utf8 = bytes.toString(Charsets.UTF_8)
        for (ch in utf8) {
            if (ch == '\n' || ch == '\r' || ch == '\t' || (ch >= ' ' && ch <= '~') || ch.code >= 0xA0) {
                sb.append(ch)
            } else {
                sb.append(' ')
            }
        }
        return sb.toString()
    }

    fun extractRelevantM3uLinks(
        rawText: String,
        strictFilter: Boolean = true,
        sourceKind: String = "paste",
    ): LinkExtractionResult {
        val cleaned = rawText
            .replace("\\/", "/")
            .replace("&amp;", "&")
        val matches = URL_REGEX.findAll(cleaned)
        val totalFound = ArrayList<String>()
        val seenRawNorm = HashSet<String>()
        for (m in matches) {
            val rawUrl = m.value.trimEnd('.', ',', ';', ')', ']', '}', '>', '"', '\'')
            val norm = normalizeUrl(rawUrl)
            if (norm.isBlank() || !seenRawNorm.add(norm)) continue
            totalFound.add(rawUrl)
        }

        val accepted = LinkedHashMap<String, AutonomousLinkSeed>()
        val ignored = ArrayList<String>()
        val xtreamAccountWinner = HashMap<String, Pair<String, Boolean>>() // acctKey -> (normUrl, isPlus)

        for (url in totalFound) {
            val verdict = evaluateUrlRelevance(url, strictFilter)
            if (!verdict) {
                ignored.add(url)
                continue
            }
            val norm = normalizeUrl(url)
            val xtreamSig = xtreamCredentialsSignature(url)
            if (xtreamSig != null) {
                val (acctKey, isPlus) = xtreamSig
                val prev = xtreamAccountWinner[acctKey]
                if (prev != null) {
                    if (!prev.second && isPlus) {
                        accepted.remove(prev.first)
                    } else {
                        continue
                    }
                }
                xtreamAccountWinner[acctKey] = norm to isPlus
            }
            accepted[norm] = AutonomousLinkSeed(
                url = url,
                normalizedUrl = norm,
                host = extractHostPort(url),
                label = buildLabelForUrl(url),
                sourceKind = sourceKind,
            )
        }

        return LinkExtractionResult(
            seeds = accepted.values.toList(),
            totalUrlsFound = totalFound.size,
            ignoredUrls = ignored,
        )
    }

    private fun evaluateUrlRelevance(url: String, strictFilter: Boolean): Boolean {
        val u = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = u.scheme?.lowercase(Locale.US).orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = u.host?.lowercase(Locale.US)?.trim().orEmpty()
        if (host.isBlank() || "." !in host) return false

        for (noise in NOISE_DOMAINS) {
            if (host == noise || host.endsWith(".$noise")) return false
        }

        val path = (u.rawPath ?: "").lowercase(Locale.US)
        val query = (u.rawQuery ?: "").lowercase(Locale.US)
        if ((path.isEmpty() || path == "/") && query.isEmpty()) return false

        for (ext in NOISE_EXTENSIONS) {
            if (path.endsWith(ext)) return false
        }
        if ("xmltv" in path && !("m3u" in query)) return false

        if (!strictFilter) return true

        val fullLower = url.lowercase(Locale.US)
        if (".m3u8" in path || ".m3u" in path || ".pls" in path) return true
        if ("/get.php" in path || "get.php" in path) return true
        if ("type=m3u" in query || "type=m3u_plus" in query || "output=ts" in query || "output=m3u" in query) return true
        if ("username=" in query && "password=" in query) return true
        if ("/playlist" in path || "/iptv" in path || "/m3u" in path || "/tv/" in path) return true
        if (host in RAW_TEXT_M3U_HOSTS && (".m3u" in fullLower || "iptv" in fullLower || "playlist" in fullLower || "/raw/" in path)) return true
        return false
    }

    private fun xtreamCredentialsSignature(url: String): Pair<String, Boolean>? {
        val u = runCatching { URI(url) }.getOrNull() ?: return null
        val path = (u.rawPath ?: "").lowercase(Locale.US)
        if ("get.php" !in path) return null
        val q = u.rawQuery ?: return null
        val params = HashMap<String, String>(4)
        q.split('&').forEach { part ->
            val idx = part.indexOf('=')
            if (idx > 0) {
                val k = part.substring(0, idx).lowercase(Locale.US)
                val v = runCatching { URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrDefault(part.substring(idx + 1))
                params[k] = v
            }
        }
        val user = params["username"].orEmpty().trim()
        val pass = params["password"].orEmpty().trim()
        if (user.isEmpty() || pass.isEmpty()) return null
        val hostPort = extractHostPort(url).lowercase(Locale.US)
        val type = params["type"].orEmpty().lowercase(Locale.US)
        val isPlus = type == "m3u_plus"
        return "$hostPort|$user|$pass" to isPlus
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isBlank()) return ""
        return runCatching {
            val u = URI(trimmed)
            val scheme = u.scheme?.lowercase(Locale.US).orEmpty()
            val host = u.host?.lowercase(Locale.US).orEmpty()
            val port = if (u.port > 0) ":${u.port}" else ""
            val path = (u.rawPath ?: "").trimEnd('/')
            val query = u.rawQuery?.let { "?$it" }.orEmpty()
            if (scheme.isNotBlank() && host.isNotBlank()) "$scheme://$host$port$path$query" else trimmed
        }.getOrElse { trimmed }
    }

    private fun extractHostPort(url: String): String {
        val u = runCatching { URI(url) }.getOrNull() ?: return ""
        val host = u.host.orEmpty()
        return if (u.port > 0) "$host:${u.port}" else host
    }

    private fun buildLabelForUrl(url: String): String {
        val u = runCatching { URI(url) }.getOrNull() ?: return "Playlist M3U"
        val host = u.host.orEmpty().ifBlank { "playlist" }
        val q = u.rawQuery.orEmpty()
        val userMatch = USER_PARAM_RE.find(q)
        if (userMatch != null) {
            val user = userMatch.groupValues[1].replace(Regex("[^A-Za-z0-9._-]"), "_").take(36)
            if (user.isNotBlank()) return "${host}_$user"
        }
        val leaf = (u.rawPath ?: "").substringAfterLast('/').substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (leaf.isNotBlank() && !leaf.equals("get", true)) "${host}_$leaf".take(72) else host.take(72)
    }

    private fun dayKeyFor(nowMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))

    private fun timeSlotFor(nowMs: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        return when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 0..5 -> "night"
            in 6..11 -> "morning"
            in 12..17 -> "afternoon"
            else -> "evening"
        }
    }

    private fun retryDelaySeconds(attemptNumber: Int): Long {
        val jitter = ((System.nanoTime() and 0x7FFF) % 35) * 60L
        return when (attemptNumber) {
            1 -> 5L * 3600L + jitter
            2 -> 8L * 3600L + jitter
            3 -> 14L * 3600L + jitter
            4 -> 19L * 3600L + jitter
            5 -> 23L * 3600L + jitter
            else -> 27L * 3600L + jitter
        }
    }

    private fun fnv1a64(s: String): Long {
        var h = -3750763034362895579L
        for (i in 0 until s.length) {
            h = h xor s[i].code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    private fun maybeScheduleHostConsolidation() {
        if (hostConsolidationDone || hostConsolidationRunning.get()) return
        if (isPlaybackBusy() || db.isCatalogFrozen() || db.catalogBusy || db.directImport.get() || UnifiedBookStore.get(app).isMigrating()) return
        if (PlaylistImportEngine.get(app).hasActiveImport()) return
        val now = System.currentTimeMillis()
        if (now - lastHostConsolidationAttemptMs < 60_000L) return
        lastHostConsolidationAttemptMs = now
        triggerHostConsolidationAsync()
    }

    fun triggerHostConsolidationAsync(): Boolean {
        if (db.isCatalogFrozen() || db.catalogBusy || db.directImport.get()) return false
        if (!hostConsolidationRunning.compareAndSet(false, true)) return false
        dedupeScope.launch {
            try {
                while (true) {
                    if (isPlaybackBusy() || db.isCatalogFrozen() || db.catalogBusy || db.directImport.get() ||
                        PlaylistImportEngine.get(app).hasActiveImport()
                    ) {
                        delay(30_000L)
                        continue
                    }
                    val step = db.consolidateOneDuplicateHostPlaylist(
                        shouldPause = {
                            isPlaybackBusy() || db.isCatalogFrozen() || db.catalogBusy ||
                                db.directImport.get() || PlaylistImportEngine.get(app).hasActiveImport()
                        },
                    )
                    if (step.message == "done" || step.remainingDuplicates <= 0 && step.merged) {
                        if (step.remainingDuplicates <= 0) {
                            hostConsolidationDone = true
                            db.invalidateCatalogStatsCache()
                            break
                        }
                    }
                    delay(if (step.merged) 500L else 15_000L)
                }
            } catch (err: Throwable) {
                Log.w(TAG, "Host consolidation error: ${err.message}")
            } finally {
                hostConsolidationRunning.set(false)
            }
        }
        return true
    }

    companion object {
        private const val TAG = "CasaAutoSource"
        private const val MAX_CONCURRENT_DOWNLOADS = 3
        private const val MAX_IMPORT_BACKPRESSURE = 3
        private const val MAX_HEALTHY_PLAYLISTS_PER_XTREAM_HOST = 1
        private const val HOST_BACKOFF_MS = 25_000L
        private const val AUTO_DEDUPE_INTERVAL_SEC = 86_400L

        private val URL_REGEX = Regex("""https?://[^\s"'<>\]\)]+""", RegexOption.IGNORE_CASE)
        private val USER_PARAM_RE = Regex("""(?:^|&)username=([^&]+)""", RegexOption.IGNORE_CASE)

        private val NOISE_DOMAINS = setOf(
            "t.me", "telegram.me", "telegram.org",
            "wa.me", "whatsapp.com", "chat.whatsapp.com",
            "youtube.com", "youtu.be", "m.youtube.com",
            "facebook.com", "fb.com", "m.facebook.com",
            "instagram.com", "twitter.com", "x.com", "tiktok.com",
            "discord.gg", "discord.com", "reddit.com",
            "google.com", "play.google.com", "apple.com", "apps.apple.com",
            "amazon.com", "amazon.it", "wikipedia.org", "paypal.com",
        )

        private val RAW_TEXT_M3U_HOSTS = setOf(
            "pastebin.com", "raw.githubusercontent.com", "gist.githubusercontent.com", "rentry.co",
        )

        private val NOISE_EXTENSIONS = setOf(
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico",
            ".css", ".js", ".html", ".htm", ".php5", ".pdf",
            ".zip", ".rar", ".7z", ".tar", ".gz", ".xml", ".apk", ".exe",
        )

        @Volatile
        private var instance: AutonomousSourceManager? = null

        fun get(context: Context): AutonomousSourceManager =
            instance ?: synchronized(this) {
                instance ?: AutonomousSourceManager(context).also { instance = it }
            }
    }
}

private inline fun <T> AtomicReference<T>.updateAndGetCompat(transform: (T) -> T): T {
    while (true) {
        val prev = get()
        val next = transform(prev)
        if (compareAndSet(prev, next)) return next
    }
}
