package it.casatv.tv.ui

import it.casatv.core.mix.MixCatalog
import it.casatv.tv.data.Channel
import it.casatv.tv.data.Facet
import java.util.EnumMap

typealias MixLanguageOption = it.casatv.core.mix.MixLanguageOption
typealias MixGenreOption = it.casatv.core.mix.MixGenreOption

val MIX_LANGUAGES: List<MixLanguageOption> = MixCatalog.LANGUAGES
val MIX_GENRES: List<MixGenreOption> = MixCatalog.GENRES

fun sortedMixLanguages(uiLanguage: String): List<MixLanguageOption> =
    MixCatalog.sortedLanguages(uiLanguage)

fun sortedMixGenres(uiLanguage: String): List<MixGenreOption> =
    MixCatalog.sortedGenres(uiLanguage)

fun matchesMixLanguages(channel: Channel, selectedCodes: Set<String>): Boolean =
    MixCatalog.matchesLanguages(
        languageValues = channel.languages + channel.languageNames,
        normalizedCountry = normalizeCountryCode(channel.country),
        selectedCodes = selectedCodes,
    )

fun matchesMixGenres(channel: Channel, selectedGenreIds: Set<String>): Boolean =
    MixCatalog.matchesGenres(
        categoryValues = channel.categories + channel.categoryNames,
        channelName = channel.name,
        selectedGenreIds = selectedGenreIds,
    )

data class IndexedMixChannel(
    val channel: Channel,
    val region: MixRegion?,
    val isAudioOnly: Boolean,
    val langMask: Long,
    val genreMask: Long,
)

data class MixPickerStats(
    val regionCounts: Map<MixRegion, Int> = emptyMap(),
    val matchingCount: Int? = null,
)

fun languageCodesToMask(selectedCodes: Set<String>): Long =
    MixCatalog.languageCodesToMask(selectedCodes)

fun genreIdsToMask(selectedGenreIds: Set<String>): Long =
    MixCatalog.genreIdsToMask(selectedGenreIds)

fun computeChannelLanguageMask(channel: Channel): Long =
    MixCatalog.computeLanguageMask(
        languageValues = channel.languages + channel.languageNames,
        normalizedCountry = normalizeCountryCode(channel.country),
    )

fun computeChannelGenreMask(channel: Channel): Long =
    MixCatalog.computeGenreMask(
        categoryValues = channel.categories + channel.categoryNames,
        channelName = channel.name,
    )

fun buildMixIndex(channels: List<Channel>): List<IndexedMixChannel> {
    val out = ArrayList<IndexedMixChannel>(channels.size)
    for (ch in channels) {
        out.add(
            IndexedMixChannel(
                channel = ch,
                region = resolveMixRegion(ch.country),
                isAudioOnly = isLikelyAudioOnlyChannel(ch),
                langMask = computeChannelLanguageMask(ch),
                genreMask = computeChannelGenreMask(ch),
            ),
        )
    }
    return out
}

fun computeIndexedMixPickerStats(
    index: List<IndexedMixChannel>,
    fallbackCountries: List<Facet>,
    includeAudioOnly: Boolean,
    selectedRegions: Set<MixRegion>,
    selectedLangMask: Long,
    selectedGenreMask: Long,
): MixPickerStats {
    if ((selectedLangMask == 0L && selectedGenreMask == 0L) || index.isEmpty()) {
        return MixPickerStats(
            regionCounts = computeMixRegionCounts(fallbackCountries),
            matchingCount = null,
        )
    }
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
    return MixPickerStats(
        regionCounts = result,
        matchingCount = matchCount,
    )
}
