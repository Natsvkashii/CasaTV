package it.casatv.server.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ProfileRow(
    val id: String,
    val name: String,
    val avatar: String,
    val language: String,
    val country: String,
    val createdAt: Long,
    val updatedAt: Long,
    val pinHash: String = "",
    val pinPromptDismissed: Boolean = false,
)

/** A channel imported from an M3U playlist. Streamed directly to the TV. */
data class IptvChannel(
    val id: String,
    val name: String,
    val url: String,
    val logo: String? = null,
    val category: String = M3uParser.GENERAL_CATEGORY,
    val language: String = "",
    val country: String = "",
    val tvgId: String = "",
    val quality: String = "",
    val number: Int = 0,
    val addedAt: Long = 0,
    val playlistId: String = "default",
    val contentType: String = "live", // "live" | "movie" | "series"
    val sourceCount: Int = 1,
    val availableLanguageFlags: List<String> = emptyList(),
) {
    val isVod: Boolean
        get() = contentType == "movie" || contentType == "series"
}

data class CatalogStatsSummary(
    val liveChannels: Int,
    val liveStreams: Int,
    val movies: Int,
    val series: Int,
    val totalItems: Int,
    val countries: Int,
    val byCountry: List<Pair<String, Int>>,
    val byLanguage: List<Pair<String, Int>>,
    val byCategory: List<Pair<String, Int>>,
)

data class PlaylistEntry(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val channelCount: Int = 0,
    val addedAt: Long = System.currentTimeMillis() / 1000,
    val updatedAt: Long = System.currentTimeMillis() / 1000,
    val status: String = "ok",
    val lastError: String = "",
    val contentHash: String = "",
)

data class PlaylistStatus(
    val count: Int = 0,
    val source: String = "",
    val url: String = "",
    val lastImport: Long = 0,
    val categories: List<Pair<String, Int>> = emptyList(),
)

data class PlaylistImportResult(
    val count: Int,
    val source: String,
    val skipped: Int = 0,
)

data class ClientRow(
    val id: String,
    val name: String,
    val platform: String,
    val appVersion: String,
    val profileId: String,
    val state: String,
    val channel: String,
    val ip: String,
    val firstSeen: Long,
    val lastSeen: Long,
)

data class ServerStatus(
    val running: Boolean = false,
    val port: Int = Prefs.DEFAULT_PORT,
    val ip: String? = null,
    val startedAt: Long = 0,
    val error: String? = null,
) {
    val baseUrl: String
        get() = NetworkUtils.baseUrl(ip, port)
}

/** Process-wide bridge between the foreground service and the UI. */
object ServerRuntime {
    private val _status = MutableStateFlow(ServerStatus())
    val status: StateFlow<ServerStatus> = _status.asStateFlow()

    fun update(transform: (ServerStatus) -> ServerStatus) {
        _status.value = transform(_status.value)
    }

    fun setRunning(port: Int, ip: String?) {
        _status.value = ServerStatus(running = true, port = port, ip = ip, startedAt = System.currentTimeMillis())
    }

    fun setStopped(error: String? = null) {
        _status.value = ServerStatus(running = false, error = error)
    }
}

data class AutonomousLinkSeed(
    val url: String,
    val normalizedUrl: String,
    val host: String,
    val label: String,
    val sourceKind: String = "paste",
)

data class AutonomousLinkEntry(
    val id: String,
    val url: String,
    val normalizedUrl: String,
    val host: String,
    val label: String,
    val sourceKind: String,
    val status: String, // pending | downloading | retry_wait | imported | duplicate
    val attempts: Int,
    val distinctDays: List<String>,
    val timeSlots: List<String>,
    val nextAttemptAt: Long,
    val lastAttemptAt: Long,
    val firstFailedAt: Long,
    val lastError: String,
    val playlistId: String,
    val contentHash: String,
    val createdAt: Long,
    val updatedAt: Long,
)

data class AutonomousQueueStats(
    val pending: Int = 0,
    val downloading: Int = 0,
    val retryWait: Int = 0,
    val imported: Int = 0,
    val duplicate: Int = 0,
    val total: Int = 0,
    val prunedDead: Int = 0,
    val lastDedupeSummary: String = "",
    val lastDedupeAt: Long = 0L,
)

data class AutonomousIngestDbResult(
    val inserted: Int,
    val alreadyQueued: Int,
    val alreadyImported: Int,
)

data class StreamDedupeResult(
    val removedPlaylists: Int,
    val removedOrphans: Int,
    val removedDuplicateStreams: Int,
    val scannedRows: Int,
    val durationMs: Long,
)

data class WatchHistoryRow(
    val id: Long,
    val profileId: String,
    val itemId: String,
    val channelName: String,
    val contentType: String,
    val country: String,
    val logo: String,
    val startedAt: Long,
    val endedAt: Long,
    val durationSec: Long,
    val deviceName: String,
)

data class VodMetadataInfo(
    val title: String,
    val originalTitle: String = "",
    val year: String = "",
    val runtimeMinutes: Int = 0,
    val rating: String = "",
    val overview: String = "",
    val genres: List<String> = emptyList(),
    val cast: List<String> = emptyList(),
    val creatorOrDirector: String = "",
    val backdropUrl: String = "",
    val posterUrl: String = "",
    val source: String = "",
)
