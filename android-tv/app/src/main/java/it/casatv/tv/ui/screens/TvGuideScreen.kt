package it.casatv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import it.casatv.tv.data.EpgGuideChannelDto
import it.casatv.tv.data.EpgProgramDto
import it.casatv.tv.ui.MainViewModel
import it.casatv.tv.ui.components.ChannelLivePreviewBox
import it.casatv.tv.ui.components.ChannelLogo
import it.casatv.tv.ui.components.CountryFlagIcon
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DeckBg = Color(0xFF0C1217)
private val DeckSurface = Color(0xFF131C23)
private val DeckSurfaceAlt = Color(0xFF18242D)
private val DeckCyan = Color(0xFF38D4F5)
private val DeckBorder = Color(0xFF23323D)
private val DeckMuted = Color(0xFF8CA0B0)

private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
private val DAY_HEADER_FMT = DateTimeFormatter.ofPattern("EEE, d MMM", Locale.ITALIAN)

internal fun formatDualProgramTimes(
    startSec: Long,
    stopSec: Long,
    originTimezone: String,
    originCountry: String,
): Pair<String, String?> {
    val localZone = ZoneId.systemDefault()
    val originZone = runCatching { ZoneId.of(originTimezone) }.getOrDefault(localZone)
    val startInstant = Instant.ofEpochSecond(startSec)
    val stopInstant = Instant.ofEpochSecond(stopSec)
    val localRange = "${TIME_FMT.format(startInstant.atZone(localZone))}–${TIME_FMT.format(stopInstant.atZone(localZone))}"
    val sameZone = originZone.id == localZone.id ||
        originZone.rules.getOffset(startInstant) == localZone.rules.getOffset(startInstant)
    if (sameZone) {
        return localRange to null
    }
    val originRange = "${TIME_FMT.format(startInstant.atZone(originZone))}–${TIME_FMT.format(stopInstant.atZone(originZone))}"
    val tag = originCountry.uppercase(Locale.ROOT).ifBlank { originZone.id.substringAfterLast('/') }
    return localRange to "$originRange ($tag)"
}

/**
 * Country-filtered Dual-Timezone TV Guide screen inspired by IPTVDeck.
 * Strictly loads and renders programs ONLY for user-selected countries and
 * displays both TV-local and origin-country times when timezones differ.
 */
@Composable
fun TvGuideScreen(
    vm: MainViewModel,
    modifier: Modifier = Modifier,
) {
    val guide by vm.epgGuide.collectAsStateWithLifecycle()
    val countriesResp by vm.epgCountries.collectAsStateWithLifecycle()
    val loading by vm.epgLoading.collectAsStateWithLifecycle()
    val refreshing by vm.epgRefreshing.collectAsStateWithLifecycle()
    val error by vm.epgError.collectAsStateWithLifecycle()

    var activeCountryFilter by remember { mutableStateOf<String?>(null) }
    var showCountryPicker by remember { mutableStateOf(false) }
    var focusedChannel by remember { mutableStateOf<EpgGuideChannelDto?>(null) }
    var focusedProgram by remember { mutableStateOf<EpgProgramDto?>(null) }

    LaunchedEffect(Unit) {
        vm.loadEpgCountries()
        vm.loadEpgGuide()
    }

    val selectedCountries = countriesResp?.selected
        ?: guide?.selectedCountries
        ?: listOf("IT", "US")
    val supportedCountries = countriesResp?.supported
        ?: guide?.supportedCountries
        ?: emptyList()
    val allChannels = guide?.channels.orEmpty()
    val visibleChannels = remember(allChannels, activeCountryFilter, selectedCountries) {
        val allowed = selectedCountries.toSet()
        allChannels.filter { ch ->
            ch.country.uppercase(Locale.ROOT) in allowed &&
                (activeCountryFilter == null || ch.country.equals(activeCountryFilter, ignoreCase = true))
        }
    }

    LaunchedEffect(visibleChannels) {
        if (focusedChannel == null || visibleChannels.none { it.id == focusedChannel?.id }) {
            val first = visibleChannels.firstOrNull()
            focusedChannel = first
            focusedProgram = first?.now ?: first?.programs?.firstOrNull()
        }
    }

    Row(
        modifier = modifier
            .fillMaxSize()
            .background(DeckBg)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Left Filter Rail: strict selected-countries control + country filter pills
        Column(
            modifier = Modifier
                .width(182.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(12.dp))
                .background(DeckSurface)
                .border(1.dp, DeckBorder, RoundedCornerShape(12.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "GUIDA TV",
                color = DeckCyan,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.0.sp,
            )
            Text(
                text = "Solo paesi selezionati",
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
            )

            GuideRailButton(
                label = if (showCountryPicker) "Chiudi scelta paesi" else "Scegli paesi (${selectedCountries.size})",
                accent = true,
                onClick = { showCountryPicker = !showCountryPicker },
            )

            GuideRailButton(
                label = if (refreshing) "Aggiornamento..." else "Aggiorna EPG ora",
                accent = false,
                onClick = { vm.refreshEpgNow() },
            )

            Spacer(Modifier.height(4.dp))

            if (showCountryPicker) {
                Text(
                    text = "ATTIVA / DISATTIVA PAESI",
                    color = DeckMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(supportedCountries, key = { it.code }) { item ->
                        val enabled = item.code in selectedCountries
                        GuideCountryToggleRow(
                            code = item.code,
                            name = item.name,
                            enabled = enabled,
                            onClick = { vm.toggleEpgCountry(item.code) },
                        )
                    }
                }
            } else {
                Text(
                    text = "FILTRA PAESI ATTIVI",
                    color = DeckMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item(key = "ALL") {
                        GuideFilterItem(
                            label = "Tutti selezionati",
                            count = allChannels.count { it.country in selectedCountries },
                            countryCode = null,
                            selected = activeCountryFilter == null,
                            onClick = { activeCountryFilter = null },
                        )
                    }
                    items(selectedCountries, key = { it }) { cc ->
                        val name = supportedCountries.firstOrNull { it.code == cc }?.name ?: cc
                        val cnt = allChannels.count { it.country.equals(cc, ignoreCase = true) }
                        GuideFilterItem(
                            label = name,
                            count = cnt,
                            countryCode = cc,
                            selected = activeCountryFilter.equals(cc, ignoreCase = true),
                            onClick = { activeCountryFilter = cc },
                        )
                    }
                }
            }
        }

        // Right Main Area: Live preview + Dual-timezone program detail + Timeline Grid
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Top Spotlight Split (scaled for 960x540dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Live Video Preview Card
                val previewCh = focusedChannel
                Box(
                    modifier = Modifier
                        .width(210.dp)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0A0F14))
                        .border(1.dp, DeckBorder, RoundedCornerShape(12.dp)),
                ) {
                    if (previewCh != null && previewCh.url.isNotBlank()) {
                        ChannelLivePreviewBox(
                            streamUrl = vm.resolveServerMediaUrl(previewCh.url),
                            active = true,
                            modifier = Modifier.fillMaxSize(),
                            dwellMs = 650L,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f)),
                                ),
                            ),
                    )
                    if (previewCh != null) {
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CountryFlagIcon(countryCode = previewCh.country, width = 18.dp, height = 13.dp)
                            Text(
                                text = previewCh.name,
                                color = Color.White,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // Dual-Timezone Program Metadata Panel
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(12.dp))
                        .background(DeckSurface)
                        .border(1.dp, DeckBorder, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    val ch = focusedChannel
                    val prog = focusedProgram ?: ch?.now ?: ch?.programs?.firstOrNull()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = prog?.title?.ifBlank { "Nessuna programmazione disponibile" }
                                ?: ch?.name ?: "Guida TV",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(end = 132.dp),
                        )
                        if (ch != null && prog != null) {
                            val (localRange, originStr) = formatDualProgramTimes(
                                startSec = prog.start,
                                stopSec = prog.stop,
                                originTimezone = ch.originTimezone,
                                originCountry = ch.country,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(DeckCyan.copy(alpha = 0.16f))
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        text = "Ora TV: $localRange",
                                        color = DeckCyan,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                if (originStr != null) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(Color.White.copy(alpha = 0.08f))
                                            .padding(horizontal = 7.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = "Origine: $originStr",
                                            color = Color.White,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        } else if (ch != null) {
                            Text(
                                text = "${ch.name} · Fuso origine: ${ch.originTimezone}",
                                color = DeckMuted,
                                fontSize = 13.sp,
                            )
                        }
                        Text(
                            text = prog?.description?.ifBlank { "Premi OK per avviare subito la diretta di ${ch?.name ?: "questo canale"}." }
                                ?: "Seleziona un canale o programma nella griglia sottostante.",
                            color = Color(0xFFB5C4D0),
                            fontSize = 13.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Paesi attivi: ${selectedCountries.joinToString(" · ")}",
                            color = DeckMuted,
                            fontSize = 11.sp,
                        )
                        Text(
                            text = "OK · Guarda in diretta",
                            color = DeckCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            // Timeline EPG Grid
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(DeckSurface)
                    .border(1.dp, DeckBorder, RoundedCornerShape(16.dp)),
            ) {
                when {
                    loading && visibleChannels.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(color = DeckCyan, strokeWidth = 3.dp)
                                Text("Caricamento Guida TV...", color = DeckMuted, fontSize = 14.sp)
                            }
                        }
                    }
                    error != null && visibleChannels.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(error ?: "Errore Guida TV", color = Color(0xFFFF7A7A), fontSize = 14.sp)
                        }
                    }
                    visibleChannels.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "Nessun canale EPG trovato per i paesi selezionati (${selectedCountries.joinToString()}). Premi 'Aggiorna EPG ora'.",
                                color = DeckMuted,
                                fontSize = 14.sp,
                            )
                        }
                    }
                    else -> {
                        EpgTimelineGrid(
                            guide = guide,
                            channels = visibleChannels,
                            onFocusItem = { ch, prog ->
                                focusedChannel = ch
                                focusedProgram = prog
                            },
                            onPlayChannel = { ch ->
                                vm.playEpgChannel(ch, visibleChannels)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EpgTimelineGrid(
    guide: it.casatv.tv.data.EpgDeckGuideResponse?,
    channels: List<EpgGuideChannelDto>,
    onFocusItem: (EpgGuideChannelDto, EpgProgramDto?) -> Unit,
    onPlayChannel: (EpgGuideChannelDto) -> Unit,
) {
    val nowSec = guide?.serverNow?.takeIf { it > 0L } ?: (System.currentTimeMillis() / 1000L)
    val startBase = remember(nowSec) { (nowSec / 1800L) * 1800L - 1800L }
    val slotCount = 8 // 4 hours visible at 30-min intervals
    val dpPerMinute = 3.6f
    val slotWidthDp: Dp = (30f * dpPerMinute).dp
    val channelColWidth = 184.dp
    val horizontalScroll = rememberScrollState()
    val localZone = ZoneId.systemDefault()
    val dayLabel = remember(nowSec) { DAY_HEADER_FMT.format(Instant.ofEpochSecond(nowSec).atZone(localZone)).uppercase(Locale.ITALIAN) }
    val nowTimeText = remember(nowSec) { TIME_FMT.format(Instant.ofEpochSecond(nowSec).atZone(localZone)) }
    val nowOffsetMinutes = ((nowSec - startBase).coerceAtLeast(0L) / 60f)
    val nowMarkerX = (nowOffsetMinutes * dpPerMinute).dp

    Column(modifier = Modifier.fillMaxSize()) {
        // Timeline time header + non-overlapping ORA pill lane
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(42.dp)
                .background(Color(0xFF0E161C))
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.width(channelColWidth),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "$dayLabel · ORA TV",
                    color = DeckMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .horizontalScroll(horizontalScroll),
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .height(18.dp)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Box(
                        modifier = Modifier
                            .offset(x = (nowMarkerX - 28.dp).coerceAtLeast(0.dp))
                            .clip(RoundedCornerShape(999.dp))
                            .background(DeckCyan)
                            .padding(horizontal = 7.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = "ORA $nowTimeText",
                            color = Color(0xFF041016),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                        )
                    }
                }
                Row(
                    modifier = Modifier.height(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    repeat(slotCount) { idx ->
                        val slotSec = startBase + idx * 1800L
                        val label = TIME_FMT.format(Instant.ofEpochSecond(slotSec).atZone(localZone))
                        Box(
                            modifier = Modifier
                                .width(slotWidthDp)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = label,
                                color = Color(0xFFB5C4D0),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }

        // Scrollable channel + program rows
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 8.dp, horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(channels, key = { it.id }) { ch ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Fixed Left Channel Cell
                    val chInteraction = remember { MutableInteractionSource() }
                    val chFocused by chInteraction.collectIsFocusedAsState()
                    Row(
                        modifier = Modifier
                            .width(channelColWidth)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (chFocused) DeckSurfaceAlt else Color(0xFF101820))
                            .border(
                                width = if (chFocused) 2.dp else 1.dp,
                                color = if (chFocused) DeckCyan else DeckBorder.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(10.dp),
                            )
                            .onFocusChanged { if (it.isFocused) onFocusItem(ch, ch.now ?: ch.programs.firstOrNull()) }
                            .clickable(interactionSource = chInteraction, indication = null) { onPlayChannel(ch) }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val logoChannel = remember(ch.id, ch.logo) { ch.toChannel() }
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(Color(0xFF0E161D))
                                .padding(3.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ChannelLogo(
                                channel = logoChannel,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = ch.name,
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                CountryFlagIcon(countryCode = ch.country, width = 15.dp, height = 10.dp)
                                Text(
                                    text = "${ch.country} · ${ch.originTimezone.substringAfterLast('/')}",
                                    color = DeckMuted,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    // Horizontal Programs Row
                    LazyRow(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val rowPrograms = ch.programs.ifEmpty {
                            listOf(
                                EpgProgramDto(
                                    channelId = ch.id,
                                    title = "${ch.name} · In onda ora",
                                    start = nowSec,
                                    stop = nowSec + 3600L,
                                ),
                            )
                        }
                        items(rowPrograms, key = { "${ch.id}_${it.start}_${it.title}" }) { prog ->
                            val isNow = prog.start <= nowSec && prog.stop > nowSec
                            val durMin = ((prog.stop - prog.start).coerceIn(900L, 14_400L) / 60f)
                            val cardWidth = (durMin * dpPerMinute).coerceIn(170f, 440f).dp
                            val (localRange, originRange) = remember(prog.start, prog.stop, ch.originTimezone, ch.country) {
                                formatDualProgramTimes(prog.start, prog.stop, ch.originTimezone, ch.country)
                            }
                            val pInteraction = remember { MutableInteractionSource() }
                            val pFocused by pInteraction.collectIsFocusedAsState()

                            Column(
                                modifier = Modifier
                                    .width(cardWidth)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        when {
                                            pFocused -> Color(0xFF1A2B38)
                                            isNow -> Color(0xFF162430)
                                            else -> Color(0xFF101820)
                                        },
                                    )
                                    .border(
                                        width = if (pFocused || isNow) 1.5.dp else 1.dp,
                                        color = when {
                                            pFocused -> DeckCyan
                                            isNow -> DeckCyan.copy(alpha = 0.45f)
                                            else -> DeckBorder.copy(alpha = 0.55f)
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                    )
                                    .onFocusChanged { if (it.isFocused) onFocusItem(ch, prog) }
                                    .clickable(interactionSource = pInteraction, indication = null) {
                                        onPlayChannel(ch)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = prog.title,
                                    color = Color.White,
                                    fontSize = 12.sp,
                                    fontWeight = if (isNow) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (originRange != null) "$localRange  •  $originRange" else localRange,
                                    color = if (isNow) DeckCyan else DeckMuted,
                                    fontSize = 10.sp,
                                    fontWeight = if (isNow) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideRailButton(
    label: String,
    accent: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (focused) 1.02f else 1f
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    focused && accent -> DeckCyan
                    accent -> DeckCyan.copy(alpha = 0.2f)
                    focused -> DeckSurfaceAlt
                    else -> Color(0xFF0E151B)
                },
            )
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = if (focused || accent) DeckCyan.copy(alpha = 0.7f) else DeckBorder,
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(
            text = label,
            color = if (focused && accent) Color(0xFF041016) else Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun GuideFilterItem(
    label: String,
    count: Int,
    countryCode: String?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    selected -> Color(0xFF19303E)
                    focused -> DeckSurfaceAlt
                    else -> Color.Transparent
                },
            )
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = when {
                    focused -> DeckCyan
                    selected -> DeckCyan.copy(alpha = 0.5f)
                    else -> Color.Transparent
                },
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            if (countryCode != null) {
                CountryFlagIcon(countryCode = countryCode, width = 18.dp, height = 12.dp)
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(DeckCyan),
                )
            }
            Text(
                text = label,
                color = if (selected) DeckCyan else Color.White,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = count.toString(),
            color = if (selected) DeckCyan else DeckMuted,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun GuideCountryToggleRow(
    code: String,
    name: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) DeckSurfaceAlt else Color(0xFF0E161C))
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = when {
                    focused -> DeckCyan
                    enabled -> DeckCyan.copy(alpha = 0.45f)
                    else -> DeckBorder
                },
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f),
        ) {
            CountryFlagIcon(countryCode = code, width = 18.dp, height = 12.dp)
            Text(
                text = name,
                color = Color.White,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (enabled) DeckCyan else Color(0xFF1F2B35))
                .padding(horizontal = 7.dp, vertical = 2.dp),
        ) {
            Text(
                text = if (enabled) "ON" else "OFF",
                color = if (enabled) Color(0xFF041016) else DeckMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}
