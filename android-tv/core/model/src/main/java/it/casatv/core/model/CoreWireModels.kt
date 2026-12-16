package it.casatv.core.model

import kotlinx.serialization.Serializable

/** Canonical wire DTO contracts shared across CasaTV server, Android TV, and Mobile modules. */
@Serializable
data class HealthzDto(
    val ok: Boolean = false,
    val name: String = "CasaTV",
    val version: String = "",
    val channels: Int = 0,
    val liveChannels: Int? = null,
    val streams: Int = 0,
    val movies: Int = 0,
    val series: Int = 0,
    val vodTotal: Int = 0,
    val epg: Boolean = false,
)

@Serializable
data class ApiErrorDto(
    val error: String? = null,
)

@Serializable
data class UpdateInfoDto(
    val latest: String = "",
    val current: String? = null,
    val updateAvailable: Boolean = false,
    val downloadUrl: String? = null,
    val changelog: String? = null,
    val minVersion: String? = null,
)

@Serializable
data class EpgProgramDto(
    val title: String = "",
    val start: Long = 0L,
    val stop: Long = 0L,
    val description: String? = null,
    val category: String? = null,
)

@Serializable
data class EpgGuideChannelDto(
    val id: String = "",
    val name: String = "",
    val number: Int? = null,
    val logo: String? = null,
    val country: String? = null,
)

@Serializable
data class EpgGuideProgramDto(
    val channelId: String = "",
    val start: Long = 0L,
    val stop: Long = 0L,
    val title: String = "",
    val subtitle: String? = null,
    val description: String? = null,
    val category: String? = null,
)

@Serializable
data class EpgGuideResponseDto(
    val from: Long = 0L,
    val to: Long = 0L,
    val channels: List<EpgGuideChannelDto> = emptyList(),
    val programs: List<EpgGuideProgramDto> = emptyList(),
)

@Serializable
data class RelayTuneResponseDto(
    val ok: Boolean = false,
    val mode: String = "direct",
    val relayKey: String = "",
    val playlistUrl: String = "",
    val url: String = "",
    val viewers: Int = 0,
    val hasAudioTrack: Boolean = true,
    val reason: String = "",
)

@Serializable
data class SourceHealthDto(
    val stallCount: Int = 0,
    val failCount: Int = 0,
    val successCount: Int = 0,
    val avgLatencyMs: Long = 0L,
    val state: String = "active",
    val isIntermittent: Boolean = false,
)
