package it.casatv.server.core

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

enum class PlaylistError { Empty, InvalidUrl, Download }

class PlaylistException(val reason: PlaylistError, cause: Throwable? = null) :
    Exception(reason.name, cause)

/**
 * Downloads and stores M3U playlists. Every import replaces the previous one, so
 * refreshing a playlist also removes channels the provider dropped.
 */
class PlaylistManager(context: Context) {

    private val app = context.applicationContext
    private val db = ServerDatabase.get(app)
    private val baseClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private val downloadClient = baseClient.newBuilder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .callTimeout(600, TimeUnit.SECONDS)
        .build()
    private val probeClient = baseClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val mixProbeClient = baseClient.newBuilder()
        .connectTimeout(1800, TimeUnit.MILLISECONDS)
        .readTimeout(1800, TimeUnit.MILLISECONDS)
        .callTimeout(2800, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    fun status(): PlaylistStatus = PlaylistStatus(
        count = db.channelCount(),
        source = Prefs.playlistSource(app),
        url = Prefs.playlistUrl(app),
        lastImport = Prefs.playlistLastImport(app),
        categories = db.channelCountsByCategory(),
    )

    fun listPlaylists(): List<PlaylistEntry> = db.listPlaylists()

    suspend fun addPlaylist(name: String, rawUrl: String): PlaylistEntry = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        ActivityLog.event("Playlist","Analisi nuova sorgente remota")
        val existingByUrl = db.findPlaylistByUrl(url)
        val playlistId = existingByUrl?.id ?: ("pl_" + java.util.UUID.randomUUID().toString().take(8))
        val cleanName = name.trim().ifBlank {
            existingByUrl?.name?.takeIf { it.isNotBlank() }
                ?: url.substringAfterLast('/').substringBefore('?').ifBlank { "Playlist ${db.listPlaylists().size + 1}" }
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            val failed = PlaylistEntry(
                id = playlistId,
                name = cleanName,
                url = url,
                channelCount = 0,
                enabled = true,
                status = "error",
                lastError = "Indirizzo non valido (deve iniziare con http:// o https://)",
            )
            db.savePlaylistRecord(failed)
            return@withContext failed
        }
        if (existingByUrl == null) {
            db.tryAbsorbDuplicateXtreamSource(url)?.let { coveredHost ->
                ActivityLog.event("Import", "Account Xtream aggiunto al pool per $coveredHost · download evitato", "OK")
                return@withContext PlaylistEntry(
                    id = playlistId,
                    name = cleanName,
                    url = url,
                    channelCount = 0,
                    enabled = true,
                    status = "ok",
                    lastError = "Credenziale Xtream aggiunta al pool per $coveredHost (catalogo già presente)",
                )
            }
        }
        val dlFile = try {
            downloadToTempFile(url)
        } catch (error: Exception) {
            ActivityLog.failure("Import","Download sorgente",error)
            val failed = PlaylistEntry(
                id = playlistId,
                name = cleanName,
                url = url,
                channelCount = 0,
                enabled = true,
                status = "error",
                lastError = "Download fallito: ${error.message ?: error.javaClass.simpleName}",
            )
            db.savePlaylistRecord(failed)
            return@withContext failed
        }
        try {
            val entry = ingestStreamingFile(
                file = dlFile,
                playlistId = playlistId,
                name = cleanName,
                url = url,
            )
            entry
        } finally {
            runCatching { dlFile.delete() }
        }
    }

    suspend fun addPlaylistFromText(
        name: String,
        text: String,
        sourceLabel: String = "",
    ): PlaylistEntry = withContext(Dispatchers.IO) {
        val playlistId = "pl_" + java.util.UUID.randomUUID().toString().take(8)
        val cleanName = name.trim().ifBlank {
            sourceLabel.trim().ifBlank { "File M3U ${db.listPlaylists().size + 1}" }
        }
        val channels = if (text.isBlank()) emptyList() else M3uParser.parse(text, playlistId)
        if (channels.isEmpty()) {
            val failed = PlaylistEntry(
                id = playlistId,
                name = cleanName,
                url = "",
                channelCount = 0,
                enabled = true,
                status = "error",
                lastError = diagnoseEmptyPlaylistError(text),
            )
            db.savePlaylistRecord(failed)
            return@withContext failed
        }
        val (status, lastError) = probeSampleStreams(channels)
        val entry = PlaylistEntry(
            id = playlistId,
            name = cleanName,
            url = "",
            channelCount = channels.size,
            enabled = true,
            status = status,
            lastError = lastError,
        )
        db.addChannelsForPlaylist(entry, channels)
        entry
    }

    private fun readHeadSample(file: java.io.File, maxBytes: Int = 8192): String {
        return runCatching {
            file.inputStream().use { input ->
                val buf = ByteArray(maxBytes)
                val read = input.read(buf)
                if (read <= 0) "" else String(buf, 0, read, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    private fun copyStreamToTempFile(
        input: java.io.InputStream,
        prefix: String = "pl_in_",
        destDir: java.io.File = app.cacheDir,
        contentLength: Long = -1L,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): java.io.File {
        val temp = java.io.File.createTempFile(prefix, ".m3u", destDir)
        try {
            var total = 0L
            var lastNotify = 0L
            temp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        out.write(buf, 0, read)
                        total += read
                        if (total - lastNotify >= 256L * 1024L) {
                            lastNotify = total
                            onProgress(total, contentLength)
                        }
                    }
                }
            }
            onProgress(total, contentLength)
            return temp
        } catch (t: Throwable) {
            runCatching { temp.delete() }
            throw t
        }
    }

    // Resume an interrupted legacy download only from its own local file.
    // Never discard the partial links during recovery.
    fun recoverLocalRefresh(row: PlaylistEntry, file: java.io.File) {
        if (row.status != "importing" || row.channelCount != 0 || row.url.isBlank()) return
        if (db.getPlaylist(row.id) != row || db.catalogBusy || db.isCatalogFrozen() || app.filesDir.usableSpace < 16L * 1024 * 1024 * 1024) return
        ActivityLog.event("Recupero","Ripresa da file locale ${ActivityLog.ref(row.id)}")
        val result = ingestStreamingFile(file, row.id, row.name, row.url)
        if (result.channelCount > 0 && result.status != "importing") file.delete()
    }

    private fun ingestStreamingFile(
        file: java.io.File,
        playlistId: String,
        name: String,
        url: String,
    ): PlaylistEntry {
        check(db.directImport.compareAndSet(false, true)) { "Importazione già in corso" }
        try {
            check(!db.catalogBusy) { "Manutenzione catalogo in corso" }
            return ActivityLog.trace("Import","Integrazione ${ActivityLog.ref(playlistId)} · ${file.length()} byte") {
                importStreamingFile(file, playlistId, name, url)
            }
        } finally {
            db.directImport.set(false)
        }
    }

    private fun importStreamingFile(file: java.io.File, playlistId: String, name: String, url: String): PlaylistEntry {
        val fingerprint = PlaylistImportEngine.computeFileFingerprint(file)
        val seed = PlaylistEntry(
            id = playlistId,
            name = name,
            url = url,
            channelCount = 0,
            enabled = true,
            status = "importing",
            lastError = "Importazione in corso…",
            contentHash = fingerprint,
        )
        val old = db.getPlaylist(playlistId)
        if (old == null) {
            db.tryAbsorbDuplicateXtreamSource(url, readHeadSample(file, 32_768), playlistId)?.let { coveredHost ->
                ActivityLog.event("Import", "Account Xtream aggiunto al pool per $coveredHost · importazione duplicata evitata", "OK")
                return PlaylistEntry(
                    id = playlistId,
                    name = name,
                    url = url,
                    channelCount = 0,
                    enabled = true,
                    status = "ok",
                    lastError = "Credenziale Xtream aggiunta al pool per $coveredHost (catalogo già presente)",
                )
            }
        }
        val fullHash = if (url.isNotBlank()) {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } else ""
        val hashes = app.getSharedPreferences("playlist_sha256", Context.MODE_PRIVATE)
        if (fullHash.isNotEmpty() && old != null && old.status in setOf("ok","warn") &&
            old.channelCount > 0 && old.url == url && old.contentHash == fingerprint &&
            hashes.getString(playlistId, null) == fullHash) {
            ActivityLog.event("Import","File invariato ${ActivityLog.ref(playlistId)}")
            return old
        }
        hashes.edit().remove(playlistId).apply()
        val staging = old != null && url.isNotBlank()
        var total = 0
        try {
            var nextNum = if (staging) db.beginRefresh() else db.preparePlaylistImport(seed).second
            M3uParser.streamParse(file, playlistId, batchSize = 2500, fastCountryOnly = false) { batch, _ ->
                if (staging) db.checkDedupeStorage()
                val (linked, nextN) = db.upsertChannelBatch(playlistId, batch, total, nextNum, stageRefresh = staging)
                nextNum = nextN
                total += linked
            }
            if (total == 0) {
                val err = diagnoseEmptyPlaylistError(readHeadSample(file))
                if (staging) db.updatePlaylistStatus(playlistId, "error", err)
                else db.finalizePlaylistImport(playlistId, 0, "error", err)
                return db.getPlaylist(playlistId) ?: seed.copy(status = "error", lastError = err)
            }
            if (staging) total = db.publishRefresh(requireNotNull(old), fingerprint)
        } finally {
            if (staging) db.endRefresh()
        }
        val (status, lastError) = probeSamplesForPlaylist(playlistId, total)
        db.finalizePlaylistImport(playlistId, total, status, lastError)
        if (fullHash.isNotEmpty()) hashes.edit().putString(playlistId, fullHash).apply()
        return db.getPlaylist(playlistId) ?: seed.copy(channelCount = total, status = status, lastError = lastError)
    }

    fun probeSamplesForPlaylist(playlistId: String, totalChannels: Int): Pair<String, String> {
        ActivityLog.event("Analisi","Verifica campioni ${ActivityLog.ref(playlistId)} · $totalChannels canali")
        val samples = db.sampleChannelsForPlaylist(playlistId, 16)
        if (samples.isEmpty()) return "error" to "Nessun canale nella playlist"
        return probeSampleStreams(samples, totalChannels = totalChannels.coerceAtLeast(samples.size))
    }

    suspend fun addPlaylistFromFile(file: java.io.File, name: String): PlaylistEntry =
        withContext(Dispatchers.IO) {
            val displayName = name.trim().ifBlank { file.name }
            val cleanName = displayName.trim().ifBlank { "File M3U ${db.listPlaylists().size + 1}" }
            val fingerprint = PlaylistImportEngine.computeFileFingerprint(file)
            db.findPlaylistByContentHash(fingerprint)?.let { return@withContext it }
            val existingByName = db.findUploadedPlaylistByName(cleanName)
            val playlistId = existingByName?.id ?: ("pl_" + java.util.UUID.randomUUID().toString().take(8))
            try {
                ingestStreamingFile(file, playlistId, cleanName, "")
            } catch (error: Exception) {
                val msg = "Impossibile leggere il file: ${error.message ?: error.javaClass.simpleName}"
                db.finalizePlaylistImport(playlistId, 0, "error", msg)
                PlaylistEntry(
                    id = playlistId,
                    name = cleanName,
                    url = "",
                    channelCount = 0,
                    enabled = true,
                    status = "error",
                    lastError = msg,
                )
            }
        }

    suspend fun addPlaylistFromUri(uri: Uri): PlaylistEntry = withContext(Dispatchers.IO) {
        val name = resolveDisplayName(uri)
        val engine = PlaylistImportEngine.get(app)
        val temp = try {
            app.contentResolver.openInputStream(uri)?.use { stream ->
                copyStreamToTempFile(stream, "pl_uri_", destDir = engine.importsDir())
            } ?: throw IOException("Stream non disponibile")
        } catch (error: Exception) {
            val failed = PlaylistEntry(
                id = "pl_" + java.util.UUID.randomUUID().toString().take(8),
                name = name,
                url = "",
                channelCount = 0,
                enabled = true,
                status = "error",
                lastError = "Impossibile leggere il file: ${error.message ?: error.javaClass.simpleName}",
            )
            db.savePlaylistRecord(failed)
            return@withContext failed
        }
        if (temp.length() > 16L * 1024L * 1024L) {
            val job = engine.enqueueFile(temp, name)
            return@withContext db.getPlaylist(job.playlistId) ?: PlaylistEntry(
                id = job.playlistId,
                name = name,
                url = "",
                channelCount = 0,
                enabled = true,
                status = "importing",
                lastError = job.statusMessage,
            )
        }
        try {
            addPlaylistFromFile(temp, name)
        } finally {
            runCatching { temp.delete() }
        }
    }

    suspend fun checkPlaylist(id: String): PlaylistEntry? = withContext(Dispatchers.IO) {
        val res = deepCheckPlaylist(id) ?: return@withContext null
        db.getPlaylist(id)
    }

    suspend fun deepCheckPlaylist(id: String): DeepPlaylistProbeResult? = withContext(Dispatchers.IO) {
        ActivityLog.event("Analisi","Verifica playlist ${ActivityLog.ref(id)}")
        val p = db.getPlaylist(id) ?: return@withContext null
        val samples = db.sampleChannelsForPlaylist(id, 20)
        if (samples.isEmpty()) {
            if (p.url.isNotBlank()) {
                refreshPlaylist(id)
                val reloaded = db.getPlaylist(id)
                return@withContext DeepPlaylistProbeResult(
                    status = reloaded?.status ?: "error",
                    lastError = reloaded?.lastError.orEmpty(),
                    testedCount = 0,
                    okCount = if (reloaded?.status == "ok") 1 else 0,
                    hardDeadAccount = false,
                    xtreamCheck = null,
                    sampleHost = runCatching { URI(p.url).host.orEmpty() }.getOrDefault(""),
                    accountKey = "pl:$id",
                )
            }
            val err = p.lastError.ifBlank { "Nessun canale valido nella playlist" }
            db.updatePlaylistStatus(id, "error", err)
            return@withContext DeepPlaylistProbeResult(
                status = "error",
                lastError = err,
                testedCount = 0,
                okCount = 0,
                hardDeadAccount = false,
                xtreamCheck = null,
                sampleHost = "",
                accountKey = "pl:$id",
            )
        }
        var res = deepProbeSampleStreams(
            playlistId = id,
            channels = samples,
            totalChannels = p.channelCount.coerceAtLeast(samples.size),
        )
        if (res.status != "ok" && p.url.isNotBlank()) {
            val playlistUrlCheck = probeSingleStream(p.url, isPlaylistUrl = true)
            if (playlistUrlCheck != null) {
                res = res.copy(
                    status = "error",
                    lastError = "Link playlist non raggiungibile ($playlistUrlCheck)",
                )
            }
        }
        db.updatePlaylistStatus(id, res.status, res.lastError)
        res
    }

    suspend fun refreshPlaylist(id: String): PlaylistEntry? = withContext(Dispatchers.IO) {
        ActivityLog.event("Playlist","Aggiornamento remoto ${ActivityLog.ref(id)}")
        val p = db.getPlaylist(id) ?: return@withContext null
        if (p.url.isBlank()) return@withContext checkPlaylist(id)
        val dlFile = try {
            downloadToTempFile(p.url)
        } catch (error: Exception) {
            ActivityLog.failure("Playlist","Download ${ActivityLog.ref(id)}",error)
            db.updatePlaylistStatus(id, "error", "Download fallito: ${error.message ?: error.javaClass.simpleName}")
            return@withContext db.getPlaylist(id)
        }
        try {
            return@withContext ingestStreamingFile(dlFile, p.id, p.name, p.url)
        } finally {
            runCatching { dlFile.delete() }
        }
    }

    fun deletePlaylist(id: String) {
        db.deletePlaylist(id)
    }

    fun togglePlaylist(id: String, enabled: Boolean) {
        db.togglePlaylist(id, enabled)
    }

    suspend fun importUrl(rawUrl: String): PlaylistImportResult = withContext(Dispatchers.IO) {
        val url = rawUrl.trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw PlaylistException(PlaylistError.InvalidUrl)
        }
        val dlFile = try {
            downloadToTempFile(url)
        } catch (error: Exception) {
            ActivityLog.failure("Import","Download sorgente",error)
            throw PlaylistException(PlaylistError.Download, error)
        }
        try {
            storeFile(dlFile, url = url, source = url)
        } finally {
            runCatching { dlFile.delete() }
        }
    }

    suspend fun importUri(uri: Uri): PlaylistImportResult = withContext(Dispatchers.IO) {
        val name = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "playlist.m3u" }
        val temp = try {
            app.contentResolver.openInputStream(uri)?.use { stream ->
                copyStreamToTempFile(stream, "pl_imp_")
            } ?: throw IOException("Stream non disponibile")
        } catch (error: Exception) {
            throw PlaylistException(PlaylistError.Download, error)
        }
        try {
            storeFile(temp, url = "", source = name)
        } finally {
            runCatching { temp.delete() }
        }
    }

    /** Used by the HTTP upload endpoint, which receives a temp file. */
    suspend fun importFile(file: java.io.File, name: String): PlaylistImportResult =
        withContext(Dispatchers.IO) {
            try {
                storeFile(file, url = "", source = name.ifBlank { file.name })
            } catch (error: Exception) {
                if (error is PlaylistException) throw error
                throw PlaylistException(PlaylistError.Download, error)
            }
        }

    /** Re-downloads the last URL. Returns null when the playlist came from a file. */
    suspend fun refresh(): PlaylistImportResult? {
        val url = Prefs.playlistUrl(app)
        if (url.isBlank()) return null
        return importUrl(url)
    }

    suspend fun refreshAllEnabled(): Int = withContext(Dispatchers.IO) {
        val enabledRemote = db.listPlaylists().filter {
            it.enabled && (it.url.startsWith("http://", ignoreCase = true) || it.url.startsWith("https://", ignoreCase = true))
        }
        if (enabledRemote.isEmpty()) {
            return@withContext refresh()?.count ?: 0
        }
        var updated = 0
        for (entry in enabledRemote) {
            if (db.catalogBusy || db.isCatalogFrozen() || PlaylistImportEngine.get(app).hasActiveImport() ||
                AutonomousSourceManager.get(app).isDiskSpaceGuarded()) break
            runCatching { refreshPlaylist(entry.id) }
                .onSuccess { if (it != null && it.channelCount > 0) updated++ }
        }
        if (updated > 0) {
            Prefs.savePlaylist(app, Prefs.playlistUrl(app), Prefs.playlistSource(app), System.currentTimeMillis() / 1000)
        }
        updated
    }

    fun clear() {
        db.clearChannelsAndPlaylists()
        Prefs.clearPlaylist(app)
    }

    private fun storeFile(file: java.io.File, url: String, source: String): PlaylistImportResult {
        val playlistId = "pl_default"
        val entry = ingestStreamingFile(
            file = file,
            playlistId = playlistId,
            name = source.ifBlank { "Playlist Principale" },
            url = url,
        )
        if (entry.channelCount == 0) throw PlaylistException(PlaylistError.Empty)
        Prefs.savePlaylist(app, url, source, System.currentTimeMillis() / 1000)
        return PlaylistImportResult(count = entry.channelCount, source = source)
    }

    fun downloadUrlToTempFile(
        url: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): java.io.File {
        val first = executeDownloadToFile(url, CHROME_USER_AGENT, onProgress)
        if (first.code == 403 || first.code == 406) {
            first.file?.let { runCatching { it.delete() } }
            val second = executeDownloadToFile(url, VLC_USER_AGENT, onProgress)
            if (second.code !in 200..299 || second.file == null) {
                second.file?.let { runCatching { it.delete() } }
                throw IOException("HTTP ${second.code}")
            }
            return second.file
        }
        if (first.code !in 200..299 || first.file == null) {
            first.file?.let { runCatching { it.delete() } }
            throw IOException("HTTP ${first.code}")
        }
        return first.file
    }

    private fun downloadToTempFile(url: String): java.io.File =
        downloadUrlToTempFile(url)

    private data class DownloadFileResult(val code: Int, val file: java.io.File?)

    private fun executeDownloadToFile(
        url: String,
        userAgent: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): DownloadFileResult {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Accept", "audio/x-mpegurl, application/x-mpegurl, application/vnd.apple.mpegurl, text/plain, */*")
            .build()
        downloadClient.newCall(req).execute().use { res ->
            val code = res.code
            if (code !in 200..299) {
                return DownloadFileResult(code, null)
            }
            val body = res.body ?: return DownloadFileResult(code, null)
            val contentLength = body.contentLength()
            val temp = body.byteStream().use { stream ->
                copyStreamToTempFile(stream, "pl_dl_", contentLength = contentLength, onProgress = onProgress)
            }
            return DownloadFileResult(code, temp)
        }
    }

    private fun diagnoseEmptyPlaylistError(text: String): String {
        val trimmed = text.trimStart()
        if (trimmed.isEmpty()) return "Playlist vuota o non leggibile"
        val sample = trimmed.take(4096).lowercase(Locale.ROOT)
        if (sample.contains("<html") ||
            sample.contains("<!doctype") ||
            sample.contains("<body") ||
            sample.contains("<title") ||
            sample.contains("<b>warning</b>") ||
            sample.contains("<b>fatal error</b>") ||
            sample.contains("fopen(") ||
            sample.contains("failed to open stream")
        ) {
            return "Il link non restituisce una lista M3U (il server remoto ha risposto con una pagina HTML o un errore)"
        }
        if ((sample.contains("#ext-x-targetduration") ||
                sample.contains("#ext-x-media-sequence") ||
                sample.contains("#ext-x-stream-inf")) &&
            !sample.contains("#extinf:-1")
        ) {
            return "Questo link è un singolo flusso HLS, non una playlist di canali"
        }
        return "Nessun canale IPTV valido trovato (verifica il formato M3U/M3U8/PLS)"
    }

    private fun resolveDisplayName(uri: Uri): String {
        runCatching {
            app.contentResolver.query(
                uri,
                arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val n = c.getString(idx)?.trim()
                        if (!n.isNullOrEmpty()) return n
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "playlist.m3u" }
    }

    data class XtreamCredentials(
        val baseUrl: String,
        val host: String,
        val username: String,
        val password: String,
    )

    data class XtreamAccountCheck(
        val reachable: Boolean,
        val active: Boolean,
        val status: String,
        val expDateSec: Long,
        val activeCons: Int,
        val maxCons: Int,
        val error: String = "",
    )

    data class DeepPlaylistProbeResult(
        val status: String,
        val lastError: String,
        val testedCount: Int,
        val okCount: Int,
        val hardDeadAccount: Boolean,
        val xtreamCheck: XtreamAccountCheck?,
        val sampleHost: String,
        val accountKey: String,
    )

    fun extractXtreamCredentials(rawUrl: String): XtreamCredentials? = runCatching {
        val uri = URI(rawUrl.trim())
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return@runCatching null
        if (scheme != "http" && scheme != "https") return@runCatching null
        val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val portPart = if (uri.port > 0) ":${uri.port}" else ""
        val baseUrl = "$scheme://$host$portPart"
        val segs = (uri.rawPath ?: "").split('/').filter { it.isNotBlank() }
        val (user, pass) = when {
            segs.size >= 4 && segs[0].lowercase(Locale.ROOT) in setOf("live", "movie", "series") ->
                segs[1] to segs[2]
            segs.size == 3 && Regex("""^\d+(?:\.(?:ts|m3u8|mp4|mkv|avi))?$""", RegexOption.IGNORE_CASE).matches(segs[2]) ->
                segs[0] to segs[1]
            else -> return@runCatching null
        }
        if (user.isBlank() || pass.isBlank()) return@runCatching null
        XtreamCredentials(baseUrl = baseUrl, host = host, username = user, password = pass)
    }.getOrNull()

    fun checkXtreamAccount(creds: XtreamCredentials): XtreamAccountCheck {
        val apiUrl = "${creds.baseUrl}/player_api.php?username=${Uri.encode(creds.username)}&password=${Uri.encode(creds.password)}"
        for (ua in listOf(CHROME_USER_AGENT, VLC_USER_AGENT)) {
            val req = Request.Builder()
                .url(apiUrl)
                .get()
                .header("User-Agent", ua)
                .header("Accept", "application/json, */*")
                .build()
            val call = probeClient.newCall(req)
            try {
                call.execute().use { res ->
                    val code = res.code
                    val bodyStr = res.body?.string().orEmpty()
                    if (code == 401 || code == 403 || code == 458) {
                        return XtreamAccountCheck(
                            reachable = true,
                            active = false,
                            status = "AuthFailed",
                            expDateSec = 0L,
                            activeCons = 0,
                            maxCons = 0,
                            error = "HTTP $code",
                        )
                    }
                    if (code !in 200..299 || !bodyStr.trimStart().startsWith("{")) {
                        return@use
                    }
                    val root = JSONObject(bodyStr)
                    val ui = root.optJSONObject("user_info") ?: return XtreamAccountCheck(
                        reachable = true,
                        active = false,
                        status = "Invalid",
                        expDateSec = 0L,
                        activeCons = 0,
                        maxCons = 0,
                        error = "No user_info",
                    )
                    val authInt = ui.optString("auth", "").toIntOrNull() ?: ui.optInt("auth", 0)
                    val status = ui.optString("status", "").trim()
                    val expSec = ui.optString("exp_date", "").toLongOrNull() ?: ui.optLong("exp_date", 0L)
                    val activeCons = ui.optString("active_cons", "0").toIntOrNull() ?: ui.optInt("active_cons", 0)
                    val maxCons = ui.optString("max_connections", "0").toIntOrNull() ?: ui.optInt("max_connections", 0)
                    val nowSec = System.currentTimeMillis() / 1000L
                    val notExpired = expSec <= 0L || expSec > nowSec
                    val statusOk = status.isBlank() || status.equals("Active", ignoreCase = true)
                    val isActive = authInt == 1 && statusOk && notExpired
                    val resolvedStatus = when {
                        authInt != 1 -> status.ifBlank { "AuthFailed" }
                        !notExpired -> "Expired"
                        else -> status.ifBlank { "Active" }
                    }
                    return XtreamAccountCheck(
                        reachable = true,
                        active = isActive,
                        status = resolvedStatus,
                        expDateSec = expSec,
                        activeCons = activeCons,
                        maxCons = maxCons,
                    )
                }
            } catch (_: Exception) {
                // Retry with alternate User-Agent
            }
        }
        return XtreamAccountCheck(
            reachable = false,
            active = false,
            status = "Unreachable",
            expDateSec = 0L,
            activeCons = 0,
            maxCons = 0,
            error = "player_api_unreachable",
        )
    }

    private fun probeSampleStreams(
        channels: List<IptvChannel>,
        totalChannels: Int = channels.size,
    ): Pair<String, String> {
        val res = deepProbeSampleStreams("", channels, totalChannels)
        return res.status to res.lastError
    }

    private fun deepProbeSampleStreams(
        playlistId: String,
        channels: List<IptvChannel>,
        totalChannels: Int = channels.size,
    ): DeepPlaylistProbeResult {
        if (channels.isEmpty()) {
            return DeepPlaylistProbeResult("error", "Nessun canale nella playlist", 0, 0, false, null, "", "pl:$playlistId")
        }
        val orderedPool = ArrayList<IptvChannel>(channels.size)
        val nonInterm = channels.filter {
            !it.name.contains("[Not 24/7]", ignoreCase = true) &&
                !it.name.contains("[Geo-blocked]", ignoreCase = true)
        }
        orderedPool.addAll(nonInterm)
        for (c in channels) {
            if (c !in orderedPool) orderedPool += c
        }
        val samples = orderedPool.take(20)
        val firstHost = samples.firstNotNullOfOrNull { ch ->
            runCatching { URI(ch.url.trim()).host?.lowercase(Locale.ROOT) }.getOrNull()?.takeIf { it.isNotBlank() }
        }.orEmpty()
        val creds = samples.firstNotNullOfOrNull { extractXtreamCredentials(it.url) }
        val accountKey = if (creds != null) "${creds.host}|${creds.username}" else if (firstHost.isNotBlank()) "host:$firstHost|pl:$playlistId" else "pl:$playlistId"

        var xtreamCheck: XtreamAccountCheck? = null
        if (creds != null) {
            xtreamCheck = checkXtreamAccount(creds)
            if (xtreamCheck.reachable && xtreamCheck.active) {
                if (xtreamCheck.maxCons > 0 && xtreamCheck.activeCons >= xtreamCheck.maxCons) {
                    return DeepPlaylistProbeResult(
                        status = "ok",
                        lastError = "",
                        testedCount = 1,
                        okCount = 1,
                        hardDeadAccount = false,
                        xtreamCheck = xtreamCheck,
                        sampleHost = creds.host,
                        accountKey = accountKey,
                    )
                }
            }
        }

        // Serialized per-host probing: never open 4 parallel streams to a 1-connection IPTV account!
        val toTest = if (xtreamCheck?.reachable == true && !xtreamCheck.active) {
            samples.take(4)
        } else if (xtreamCheck?.active == true) {
            samples.take(6)
        } else {
            samples.take(16)
        }
        val byHost = toTest.groupBy { ch ->
            runCatching { URI(ch.url.trim()).host?.lowercase(Locale.ROOT) }.getOrNull().orEmpty()
        }

        val foundOk = AtomicBoolean(false)
        val lastReason = AtomicReference("")
        val testedCount = java.util.concurrent.atomic.AtomicInteger(0)
        val hardFailCount = java.util.concurrent.atomic.AtomicInteger(0)
        val hostSem = Semaphore(3)

        runBlocking(Dispatchers.IO) {
            supervisorScope {
                val hostJobs = byHost.values.map { hostChannels ->
                    async {
                        hostSem.withPermit {
                            for (ch in hostChannels) {
                                if (foundOk.get()) break
                                val err = try {
                                    probeSingleStream(ch.url)
                                } catch (ce: CancellationException) {
                                    throw ce
                                }
                                testedCount.incrementAndGet()
                                if (err == null) {
                                    if (foundOk.compareAndSet(false, true)) {
                                        this@supervisorScope.coroutineContext.cancelChildren()
                                    }
                                    break
                                } else {
                                    lastReason.set(err)
                                    if (err == "HTTP 401" || err == "HTTP 458" || err == "UnknownHostException") {
                                        hardFailCount.incrementAndGet()
                                    }
                                }
                                delay(250L)
                            }
                        }
                    }
                }
                for (job in hostJobs) {
                    runCatching { job.await() }
                }
            }
        }

        if (foundOk.get()) {
            return DeepPlaylistProbeResult(
                status = "ok",
                lastError = "",
                testedCount = testedCount.get().coerceAtLeast(1),
                okCount = 1,
                hardDeadAccount = false,
                xtreamCheck = xtreamCheck,
                sampleHost = firstHost,
                accountKey = accountKey,
            )
        }

        // If Xtream player_api.php explicitly confirmed the subscription is Active, trust it and avoid false dead/warn quarantine
        if (xtreamCheck?.reachable == true && xtreamCheck.active && hardFailCount.get() < 4) {
            return DeepPlaylistProbeResult(
                status = "ok",
                lastError = "",
                testedCount = testedCount.get(),
                okCount = 1,
                hardDeadAccount = false,
                xtreamCheck = xtreamCheck,
                sampleHost = firstHost,
                accountKey = accountKey,
            )
        }

        val tested = testedCount.get()
        val hardDead = (xtreamCheck?.reachable == true && !xtreamCheck.active && xtreamCheck.status in setOf("Expired", "Banned", "Disabled", "AuthFailed") && tested >= 2) ||
            (hardFailCount.get() >= 5 && tested >= 5)
        val reason = xtreamCheck?.takeIf { it.reachable && !it.active }?.let { "Account ${it.status}${if (it.error.isNotBlank()) " (${it.error})" else ""}" }
            ?: lastReason.get().ifBlank { "timeout" }
        return DeepPlaylistProbeResult(
            status = "warn",
            lastError = "Playlist valida ($totalChannels canali), ma i flussi di prova non rispondono ($reason)",
            testedCount = tested,
            okCount = 0,
            hardDeadAccount = hardDead,
            xtreamCheck = xtreamCheck,
            sampleHost = firstHost,
            accountKey = accountKey,
        )
    }

    fun probeMixCandidates(
        candidates: List<Pair<String, String>>,
        maxWinners: Int = 3,
    ): Pair<List<String>, List<String>> {
        val batch = candidates.take(12)
        if (batch.isEmpty()) return emptyList<String>() to emptyList()
        val goal = maxWinners.coerceIn(1, 5)
        val winners = java.util.Collections.synchronizedList(mutableListOf<String>())
        val dead = java.util.Collections.synchronizedList(mutableListOf<String>())
        val sem = Semaphore(6)
        runBlocking(Dispatchers.IO) {
            supervisorScope {
                val jobs = batch.map { (id, rawUrl) ->
                    async {
                        if (winners.size >= goal) return@async
                        sem.withPermit {
                            if (winners.size >= goal) return@withPermit
                            val ok = try {
                                probeMixSingleStream(rawUrl)
                            } catch (ce: CancellationException) {
                                throw ce
                            }
                            if (ok) {
                                val added = synchronized(winners) {
                                    if (winners.size < goal && !winners.contains(id)) {
                                        winners.add(id)
                                        true
                                    } else {
                                        false
                                    }
                                }
                                if (added && winners.size >= goal) {
                                    this@supervisorScope.coroutineContext.cancelChildren()
                                }
                            } else {
                                dead.add(id)
                            }
                        }
                    }
                }
                for (job in jobs) {
                    runCatching { job.await() }
                }
            }
        }
        return winners.toList() to dead.toList()
    }

    private fun probeMixSingleStream(rawUrl: String): Boolean = probeMixSingleStreamWithLatency(rawUrl) != null

    fun probeMixSingleStreamWithLatency(rawUrl: String): Long? {
        val t0 = System.currentTimeMillis()
        val clean = rawUrl.trim()
        val scheme = clean.substringBefore("://", "").lowercase(Locale.ROOT)
        if (scheme == "rtsp" || scheme == "rtmp" || scheme == "rtmps") return 50L
        if (scheme != "http" && scheme != "https") return null
        val path = clean.substringBefore('?').lowercase(Locale.ROOT)
        if (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".avi") ||
            path.endsWith(".mov") || path.endsWith(".m4v") || path.endsWith(".jpg") ||
            path.endsWith(".jpeg") || path.endsWith(".png") || path.endsWith(".webp") ||
            path.contains("/movie/") || path.contains("/series/")
        ) {
            return null
        }
        fun readSmallBodyPrefix(res: okhttp3.Response, call: okhttp3.Call, maxBytes: Int): ByteArray {
            val stream = res.body?.byteStream() ?: run {
                call.cancel()
                return ByteArray(0)
            }
            val buf = ByteArray(maxBytes)
            var total = 0
            while (total < maxBytes) {
                val r = try {
                    stream.read(buf, total, maxBytes - total)
                } catch (_: Exception) {
                    -1
                }
                if (r <= 0) break
                total += r
                if (maxBytes <= 512 && total >= 188) break
            }
            call.cancel()
            return buf.copyOf(total)
        }
        fun looksLikeHtml(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return false
            val head = String(bytes, 0, minOf(bytes.size, 200), Charsets.UTF_8).trimStart().lowercase(Locale.ROOT)
            return head.startsWith("<html") || head.startsWith("<!doctype") || head.startsWith("<head")
        }
        fun verifyFollowUp(targetUrl: okhttp3.HttpUrl, userAgent: String, isManifest: Boolean): Boolean {
            val req = Request.Builder()
                .url(targetUrl)
                .get()
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .build()
            val call = mixProbeClient.newCall(req)
            return try {
                call.execute().use { res ->
                    val code = res.code
                    val ctype = res.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (code !in 200..399 || ctype.contains("text/html")) {
                        call.cancel()
                        return false
                    }
                    val bytes = readSmallBodyPrefix(res, call, if (isManifest) 2048 else 512)
                    if (looksLikeHtml(bytes)) return false
                    if (isManifest) {
                        val txt = String(bytes, Charsets.UTF_8)
                        txt.contains("#EXTM3U")
                    } else {
                        bytes.size >= 188
                    }
                }
            } catch (_: Exception) {
                false
            }
        }
        fun tryGet(userAgent: String): Pair<Boolean, Int?> {
            val req = Request.Builder()
                .url(clean)
                .get()
                .header("User-Agent", userAgent)
                .header("Accept", "*/*")
                .build()
            val call = mixProbeClient.newCall(req)
            return try {
                call.execute().use { res ->
                    val code = res.code
                    val ctype = res.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                    if (code !in 200..399 || ctype.contains("text/html")) {
                        call.cancel()
                        return false to code
                    }
                    val finalUrl = res.request.url
                    val finalPath = finalUrl.encodedPath.lowercase(Locale.ROOT)
                    val looksHls = path.endsWith(".m3u8") || finalPath.endsWith(".m3u8") || ctype.contains("mpegurl")
                    if (looksHls) {
                        val bytes = readSmallBodyPrefix(res, call, 6144)
                        val bodyText = String(bytes, Charsets.UTF_8)
                        if (!bodyText.contains("#EXTM3U")) {
                            return false to code
                        }
                        val firstUri = bodyText.lineSequence()
                            .map { it.trim() }
                            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        if (firstUri == null) {
                            return true to code
                        }
                        val resolved = finalUrl.resolve(firstUri) ?: return false to code
                        val childIsPlaylist = firstUri.substringBefore('?').lowercase(Locale.ROOT).endsWith(".m3u8") ||
                            bodyText.contains("#EXT-X-STREAM-INF")
                        val childOk = verifyFollowUp(resolved, userAgent, isManifest = childIsPlaylist)
                        return childOk to code
                    }
                    val bytes = readSmallBodyPrefix(res, call, 512)
                    val okBytes = !looksLikeHtml(bytes) && bytes.size >= 188
                    okBytes to code
                }
            } catch (_: Exception) {
                false to null
            }
        }
        val (ok1, code1) = tryGet(CHROME_USER_AGENT)
        if (ok1) return (System.currentTimeMillis() - t0).coerceAtLeast(1L)
        if (code1 == null || code1 in setOf(400, 401, 403, 405, 406, 451)) {
            if (tryGet(VLC_USER_AGENT).first) {
                return (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            }
        }
        return null
    }

    private fun probeGetCode(cleanUrl: String, userAgent: String): Pair<Int?, String?> {
        val req = Request.Builder()
            .url(cleanUrl)
            .get()
            .header("User-Agent", userAgent)
            .header("Accept", "*/*")
            .build()
        val call = probeClient.newCall(req)
        return try {
            call.execute().use { res ->
                val code = res.code
                call.cancel()
                code to null
            }
        } catch (error: Exception) {
            null to error.javaClass.simpleName
        }
    }

    fun probeSingleStreamForHealth(rawUrl: String): Pair<Boolean, Int> {
        val clean = rawUrl.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return false to 0
        val (code, _) = probeGetCode(clean, CHROME_USER_AGENT)
        if (code != null && code in 200..399) return true to code
        if (code == null || code in setOf(400, 401, 403, 405, 406, 416, 451)) {
            val (vlcCode, _) = probeGetCode(clean, VLC_USER_AGENT)
            if (vlcCode != null && vlcCode in 200..399) return true to vlcCode
            return false to (vlcCode ?: code ?: 0)
        }
        return false to code
    }

    private fun probeSingleStream(rawUrl: String, isPlaylistUrl: Boolean = false): String? {
        val clean = rawUrl.trim()
        if (!clean.startsWith("http://") && !clean.startsWith("https://")) return "URL non HTTP"
        val (code, err) = probeGetCode(clean, CHROME_USER_AGENT)
        if (code != null && code in 200..399) return null
        if (code == null || code in setOf(400, 401, 403, 405, 406, 416, 451)) {
            val (vlcCode, vlcErr) = probeGetCode(clean, VLC_USER_AGENT)
            if (vlcCode != null && vlcCode in 200..399) return null
            return vlcErr ?: vlcCode?.let { "HTTP $it" } ?: err ?: "timeout"
        }
        return "HTTP $code"
    }

    private companion object {
        const val CHROME_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val VLC_USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"
    }
}
