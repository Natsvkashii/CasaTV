package it.casatv.mobile.ui

import it.casatv.core.mix.MixCatalog
import it.casatv.mobile.data.MobileChannel
import java.util.EnumMap

typealias MobileMixLanguageOption = it.casatv.core.mix.MixLanguageOption
typealias MobileMixGenreOption = it.casatv.core.mix.MixGenreOption

val MOBILE_MIX_LANGUAGES: List<MobileMixLanguageOption> = MixCatalog.LANGUAGES
val MOBILE_MIX_GENRES: List<MobileMixGenreOption> = MixCatalog.GENRES

fun sortedMobileMixLanguages(uiLanguage: String): List<MobileMixLanguageOption> =
    MixCatalog.sortedLanguages(uiLanguage)

fun sortedMobileMixGenres(uiLanguage: String): List<MobileMixGenreOption> =
    MixCatalog.sortedGenres(uiLanguage)

fun matchesMobileMixLanguages(channel: MobileChannel, selectedCodes: Set<String>): Boolean =
    MixCatalog.matchesLanguages(
        languageValues = listOfNotNull(channel.language),
        normalizedCountry = MixCatalog.normalizeCountryIso(channel.country),
        selectedCodes = selectedCodes,
    )

fun matchesMobileMixGenres(channel: MobileChannel, selectedGenreIds: Set<String>): Boolean =
    MixCatalog.matchesGenres(
        categoryValues = listOf(channel.category),
        channelName = channel.name,
        selectedGenreIds = selectedGenreIds,
    )

data class MobileIndexedMixChannel(
    val channel: MobileChannel,
    val region: MixRegion?,
    val isAudioOnly: Boolean,
    val langMask: Long,
    val genreMask: Long,
)

data class MobileMixPickerStats(
    val regionCounts: Map<MixRegion, Int> = emptyMap(),
    val matchingCount: Int? = null,
)

fun mobileLanguageCodesToMask(selectedCodes: Set<String>): Long =
    MixCatalog.languageCodesToMask(selectedCodes)

fun mobileGenreIdsToMask(selectedGenreIds: Set<String>): Long =
    MixCatalog.genreIdsToMask(selectedGenreIds)

fun computeMobileChannelLanguageMask(channel: MobileChannel): Long =
    MixCatalog.computeLanguageMask(
        languageValues = listOfNotNull(channel.language),
        normalizedCountry = MixCatalog.normalizeCountryIso(channel.country),
    )

fun computeMobileChannelGenreMask(channel: MobileChannel): Long =
    MixCatalog.computeGenreMask(
        categoryValues = listOf(channel.category),
        channelName = channel.name,
    )

fun buildMobileMixIndex(channels: List<MobileChannel>): List<MobileIndexedMixChannel> {
    val out = ArrayList<MobileIndexedMixChannel>(channels.size)
    for (ch in channels) {
        out.add(
            MobileIndexedMixChannel(
                channel = ch,
                region = resolveMixRegion(ch.country),
                isAudioOnly = isLikelyAudioOnlyChannel(ch),
                langMask = computeMobileChannelLanguageMask(ch),
                genreMask = computeMobileChannelGenreMask(ch),
            ),
        )
    }
    return out
}

fun computeMobileIndexedMixPickerStats(
    index: List<MobileIndexedMixChannel>,
    includeAudioOnly: Boolean,
    selectedRegions: Set<MixRegion>,
    selectedLangMask: Long,
    selectedGenreMask: Long,
): MobileMixPickerStats {
    val allWorld = selectedRegions.isEmpty() || MixRegion.ALL_WORLD in selectedRegions
    val regionCountsArr = IntArray(MixRegion.entries.size)
    var matchCount = 0
    for (i in index.indices) {
        val entry = index[i]
        if (!includeAudioOnly && entry.isAudioOnly) continue
        if (selectedLangMask != 0L && (entry.langMask and selectedLangMask) == 0L) continue
        if (selectedGenreMask != 0L && (entry.genreMask and selectedGenreMask) == 0L) continue
        val reg = entry.region
        if (reg != null) {
            regionCountsArr[reg.ordinal]++
        }
        if (allWorld || (reg != null && reg in selectedRegions)) {
            matchCount++
        }
    }
    val result = EnumMap<MixRegion, Int>(MixRegion::class.java)
    MixRegion.entries.forEach { reg ->
        if (reg != MixRegion.ALL_WORLD) {
            val c = regionCountsArr[reg.ordinal]
            if (c > 0) result[reg] = c
        }
    }
    return MobileMixPickerStats(
        regionCounts = result,
        matchingCount = matchCount,
    )
}
