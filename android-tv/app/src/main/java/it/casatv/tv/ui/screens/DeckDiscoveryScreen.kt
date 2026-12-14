package it.casatv.tv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import it.casatv.tv.data.DiscoveryItem
import it.casatv.tv.ui.LocalAppStrings
import it.casatv.tv.ui.MainViewModel
import it.casatv.tv.ui.components.CasaIcons
import it.casatv.tv.ui.components.CountryFlagIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged

private val DiscSurface = Color(0xFF131C23)
private val DiscAccent = Color(0xFF38D4F5)
private val DiscStroke = Color(0xFF23323D)
private val DiscMuted = Color(0xFF8CA0B0)
private val DiscGreen = Color(0xFF34D399)
private val DiscRed = Color(0xFFF87171)

@Composable
fun DeckDiscoveryScreen(vm: MainViewModel) {
    val strings = LocalAppStrings.current
    val items by vm.discoveryItems.collectAsStateWithLifecycle()
    val status by vm.discoveryStatus.collectAsStateWithLifecycle()
    val filter by vm.discoveryFilter.collectAsStateWithLifecycle()
    val loading by vm.discoveryLoading.collectAsStateWithLifecycle()

    var selectedId by remember { mutableStateOf(vm.discoverySelectedId) }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = vm.discoveryScrollIndex,
        initialFirstVisibleItemScrollOffset = vm.discoveryScrollOffset,
    )
    val restoreFocusRequester = remember { FocusRequester() }

    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (idx, off) ->
                vm.discoveryScrollIndex = idx
                vm.discoveryScrollOffset = off
            }
    }

    LaunchedEffect(items) {
        if (items.isNotEmpty() && items.none { it.id == selectedId }) {
            selectedId = items.first().id
            vm.discoverySelectedId = selectedId
        }
        if (vm.deckPendingFocusRestore && selectedId != null && items.isNotEmpty()) {
            val idx = items.indexOfFirst { it.id == selectedId }
            if (idx >= 0) {
                val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == idx }
                if (!visible) runCatching { listState.scrollToItem(idx) }
                delay(60)
                runCatching { restoreFocusRequester.requestFocus() }
            }
            vm.deckPendingFocusRestore = false
        }
    }

    LaunchedEffect(status.scanning) {
        if (status.scanning) {
            delay(4_000L)
            vm.loadDiscovery(filter)
        }
    }

    val selected = items.firstOrNull { it.id == selectedId } ?: items.firstOrNull()
    val filterOptions = listOf(
        "all" to strings.t("Tutti (${status.total})", "All (${status.total})"),
        "peertube" to "PeerTube (${status.peertubeCount})",
        "archive" to strings.t("Archivio (${status.archiveCount})", "Archive (${status.archiveCount})"),
        "open_code" to "Open M3U (${status.openCodeCount})",
        "community" to strings.t("Comunità (${status.communityCount})", "Community (${status.communityCount})"),
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 24.dp, end = 24.dp, top = 22.dp, bottom = 18.dp),
    ) {
        // Header + Scan button
        Row(
            modifier = Modifier.fillMaxWidth().padding(end = 150.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = strings.t("Scoperte Web & Nicchia", "Web & Niche Discovery"),
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (status.scanning) {
                        strings.t(
                            "Scansione automatica in corso (${status.phase})...",
                            "Background discovery scanning (${status.phase})...",
                        )
                    } else {
                        strings.t(
                            "${status.pending} da verificare · ${status.approved} approvati · Cerca in idle quando nessuna TV è attiva",
                            "${status.pending} pending review · ${status.approved} approved · Idle-only background scan",
                        )
                    },
                    color = DiscMuted,
                    fontSize = 12.sp,
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DiscActionButton(
                    label = if (status.scanning) strings.t("Scansione...", "Scanning...") else strings.t("Cerca ora", "Scan now"),
                    icon = Icons.Filled.Refresh,
                    primary = true,
                    onClick = { vm.triggerDiscoveryScan() },
                )
                DiscActionButton(
                    label = strings.t("Aggiorna", "Refresh"),
                    icon = null,
                    primary = false,
                    onClick = { vm.loadDiscovery(filter) },
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Source filter chips
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filterOptions) { (key, label) ->
                val interaction = remember { MutableInteractionSource() }
                val focused by interaction.collectIsFocusedAsState()
                val active = filter == key
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(
                            when {
                                active -> DiscAccent
                                focused -> Color(0xFF1D2C36)
                                else -> DiscSurface
                            },
                        )
                        .border(1.dp, if (focused) DiscAccent else DiscStroke, RoundedCornerShape(999.dp))
                        .clickable(interactionSource = interaction, indication = null) { vm.setDiscoveryFilter(key) }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text(
                        text = label,
                        color = if (active) Color(0xFF071117) else Color.White,
                        fontSize = 12.sp,
                        fontWeight = if (active || focused) FontWeight.Bold else FontWeight.Medium,
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        if (loading && items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = DiscAccent)
            }
        } else if (items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(CasaIcons.Public, contentDescription = null, tint = DiscMuted, modifier = Modifier.size(44.dp))
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = strings.t(
                            "Nessun contenuto scoperto ancora in questo filtro.\nPremi «Cerca ora» per avviare la ricerca profonda sul server.",
                            "No discovered items yet.\nPress «Scan now» to start deep web discovery on the server.",
                        ),
                        color = DiscMuted,
                        fontSize = 14.sp,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                // Left scrollable discovery list
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1.15f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items, key = { it.id }) { item ->
                        DiscItemRow(
                            item = item,
                            selected = item.id == selected?.id,
                            modifier = if (item.id == selectedId) Modifier.focusRequester(restoreFocusRequester) else Modifier,
                            onFocused = {
                                selectedId = item.id
                                vm.discoverySelectedId = item.id
                            },
                            onClick = {
                                selectedId = item.id
                                vm.discoverySelectedId = item.id
                                vm.playDiscoveryItem(item)
                            },
                        )
                    }
                }

                // Right verification & details panel
                if (selected != null) {
                    DiscDetailPanel(
                        item = selected,
                        modifier = Modifier.weight(0.95f).fillMaxHeight(),
                        onPlay = { vm.playDiscoveryItem(selected) },
                        onApprove = { vm.approveDiscoveryItem(selected) },
                        onReject = { vm.rejectDiscoveryItem(selected) },
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscItemRow(
    item: DiscoveryItem,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onFocused: () -> Unit,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    LaunchedEffect(focused) { if (focused) onFocused() }

    val badgeColor = when (item.sourceType) {
        "peertube" -> Color(0xFFFB923C)
        "archive" -> Color(0xFFA78BFA)
        "open_code" -> DiscAccent
        else -> DiscGreen
    }
    val badgeText = when (item.sourceType) {
        "peertube" -> "PeerTube"
        "archive" -> "Archive"
        "open_code" -> "Open M3U"
        else -> "Community"
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) Color(0xFF192833) else DiscSurface)
            .border(
                width = if (focused || selected) 1.5.dp else 1.dp,
                color = if (focused || selected) DiscAccent else DiscStroke,
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .size(width = 64.dp, height = 42.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF0B1116)),
            contentAlignment = Alignment.Center,
        ) {
            if (item.logo.isNotBlank()) {
                AsyncImage(
                    model = ImageRequest.Builder(LocalContext.current).data(item.logo).crossfade(true).build(),
                    contentDescription = item.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(CasaIcons.Tv, contentDescription = null, tint = DiscMuted, modifier = Modifier.size(20.dp))
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.title,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.country.isNotBlank()) {
                    CountryFlagIcon(countryCode = item.country, width = 16.dp, height = 11.dp)
                }
                if (item.status == "approved") {
                    Icon(Icons.Filled.Check, contentDescription = "Approvato", tint = DiscGreen, modifier = Modifier.size(14.dp))
                }
            }
            Spacer(Modifier.height(3.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = badgeText,
                    color = badgeColor,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (item.category.isNotBlank()) {
                    Text(
                        text = "· ${item.category}",
                        color = DiscMuted,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscDetailPanel(
    item: DiscoveryItem,
    modifier: Modifier = Modifier,
    onPlay: () -> Unit,
    onApprove: () -> Unit,
    onReject: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(DiscSurface)
            .border(1.dp, DiscStroke, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (item.logo.isNotBlank()) {
            AsyncImage(
                model = ImageRequest.Builder(LocalContext.current).data(item.logo).crossfade(true).build(),
                contentDescription = item.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(155.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0A1015)),
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = item.title,
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = listOfNotNull(
                    item.originLabel.takeIf { it.isNotBlank() },
                    item.category.takeIf { it.isNotBlank() },
                    item.language.takeIf { it.isNotBlank() }?.uppercase(),
                    item.quality.takeIf { it.isNotBlank() },
                ).joinToString(" · "),
                color = DiscAccent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
            )
        }

        if (item.description.isNotBlank()) {
            Text(
                text = item.description,
                color = DiscMuted,
                fontSize = 12.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Text(
            text = if (item.status == "approved") {
                strings.t("Stato: Verificato e approvato ✓", "Status: Verified & Approved ✓")
            } else {
                strings.t("Stato: Scoperto in attesa di tua verifica", "Status: Pending your review")
            },
            color = if (item.status == "approved") DiscGreen else DiscMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )

        Spacer(Modifier.weight(1f))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DiscActionButton(
                label = strings.t("Guarda ora", "Watch"),
                icon = Icons.Filled.PlayArrow,
                primary = true,
                onClick = onPlay,
            )
            if (item.status != "approved") {
                DiscActionButton(
                    label = strings.t("Approva", "Approve"),
                    icon = Icons.Filled.Check,
                    primary = false,
                    accentColor = DiscGreen,
                    onClick = onApprove,
                )
            }
            DiscActionButton(
                label = strings.t("Scarta", "Reject"),
                icon = Icons.Filled.Close,
                primary = false,
                accentColor = DiscRed,
                onClick = onReject,
            )
        }
    }
}

@Composable
private fun DiscActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector?,
    primary: Boolean,
    accentColor: Color = DiscAccent,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = when {
        primary && focused -> Color.White
        primary -> DiscAccent
        focused -> accentColor.copy(alpha = 0.25f)
        else -> Color(0xFF1A252E)
    }
    val fg = if (primary) Color(0xFF071117) else Color.White

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .border(1.dp, if (focused) accentColor else DiscStroke, RoundedCornerShape(10.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = if (!primary) accentColor else fg, modifier = Modifier.size(16.dp))
        }
        Text(text = label, color = fg, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}
