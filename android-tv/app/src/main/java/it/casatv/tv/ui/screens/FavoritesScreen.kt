package it.casatv.tv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import it.casatv.tv.data.Channel
import it.casatv.tv.ui.LocalAppStrings
import it.casatv.tv.ui.MainViewModel
import it.casatv.tv.ui.components.ChannelContextMenuDialog
import it.casatv.tv.ui.components.EmptyBox
import it.casatv.tv.ui.components.ErrorBox
import it.casatv.tv.ui.components.GridChannelCard
import it.casatv.tv.ui.components.LoadingBox
import it.casatv.tv.ui.components.TvButton
import it.casatv.tv.ui.formatNumber
import it.casatv.tv.ui.theme.CasaDim
import it.casatv.tv.ui.theme.CasaGreen
import it.casatv.tv.ui.theme.CasaMuted
import it.casatv.tv.ui.theme.CasaText
import kotlinx.coroutines.delay

@Composable
fun FavoritesScreen(
    vm: MainViewModel,
    onBrowse: () -> Unit,
) {
    val favorites by vm.favorites.collectAsStateWithLifecycle()
    val favFilter by vm.favoritesFilter.collectAsStateWithLifecycle()
    val loading by vm.favoritesLoading.collectAsStateWithLifecycle()
    val error by vm.favoritesError.collectAsStateWithLifecycle()
    val lastPlayedId by vm.lastPlayedChannelId.collectAsStateWithLifecycle()
    val lastVodFocusId by vm.lastVodFocusId.collectAsStateWithLifecycle()
    val strings = LocalAppStrings.current
    val focusTargetId = lastPlayedId ?: lastVodFocusId
    val filteredFavorites = remember(favorites, favFilter) {
        when (favFilter) {
            "series" -> favorites.filter { it.contentType == "series" }
            "movie" -> favorites.filter { it.contentType == "movie" || (it.isVodContent && it.contentType != "series") }
            else -> favorites.filter { !it.isVodContent }
        }
    }
    val effectiveFocusId = remember(filteredFavorites, focusTargetId) {
        if (!focusTargetId.isNullOrBlank() && filteredFavorites.any { it.id == focusTargetId }) {
            focusTargetId
        } else {
            filteredFavorites.firstOrNull()?.id
        }
    }
    val targetIndex = remember(filteredFavorites, effectiveFocusId) {
        if (effectiveFocusId.isNullOrBlank()) -1 else filteredFavorites.indexOfFirst { it.id == effectiveFocusId }
    }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = vm.favoritesScrollIndex,
        initialFirstVisibleItemScrollOffset = vm.favoritesScrollOffset,
    )
    val firstFocus = remember { FocusRequester() }
    var contextMenuChannel by remember { mutableStateOf<Channel?>(null) }
    var contextMenuQueue by remember { mutableStateOf<List<Channel>>(emptyList()) }

    LaunchedEffect(Unit) {
        vm.loadFavorites(showLoading = favorites.isEmpty())
    }

    LaunchedEffect(gridState) {
        androidx.compose.runtime.snapshotFlow { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
            .collect { (idx, off) ->
                vm.favoritesScrollIndex = idx
                vm.favoritesScrollOffset = off
            }
    }

    LaunchedEffect(filteredFavorites.isNotEmpty(), targetIndex, favFilter) {
        if (filteredFavorites.isNotEmpty()) {
            val focusIdx = if (targetIndex >= 0) targetIndex else 0
            delay(40)
            val isVisible = gridState.layoutInfo.visibleItemsInfo.any { it.index == focusIdx }
            if (!isVisible && targetIndex >= 0) runCatching { gridState.scrollToItem(focusIdx) }
            repeat(10) {
                delay(60)
                if (runCatching { firstFocus.requestFocus(); true }.getOrDefault(false)) {
                    return@LaunchedEffect
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 32.dp),
    ) {
        Spacer(Modifier.height(8.dp))

        when {
            loading && favorites.isEmpty() -> LoadingBox(
                text = strings.t("Carico i preferiti…", "Loading favorites…"),
                modifier = Modifier.weight(1f),
            )

            error != null && favorites.isEmpty() -> ErrorBox(
                message = error.orEmpty(),
                onRetry = { vm.loadFavorites() },
                modifier = Modifier.weight(1f),
            )

            filteredFavorites.isEmpty() -> EmptyBox(
                title = strings.t("Nessun preferito", "No favorites yet"),
                message = strings.t(
                    "Apri Canali o Film & Serie, evidenzia un elemento e tieni premuto OK per salvarlo nei Preferiti.",
                    "Browse Channels or Movies & Series, highlight an item and hold OK to save it to Favorites.",
                ),
                modifier = Modifier.weight(1f),
                actionLabel = strings.t("Vai ai canali", "Go to channels"),
                onAction = onBrowse,
            )

            else -> LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(146.dp),
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(
                    filteredFavorites,
                    key = { _, channel -> "fav_${favFilter}_${channel.id}" },
                    contentType = { _, ch -> if (ch.isVodContent) "vod_card" else "live_card" },
                ) { _, channel ->
                    val onCardClick = remember(channel, filteredFavorites) { { vm.openVodItem(channel, filteredFavorites) } }
                    val onCardFavorite = remember(channel) { { vm.toggleFavorite(channel) } }
                    GridChannelCard(
                        channel = channel,
                        onClick = onCardClick,
                        onFavorite = onCardFavorite,
                        onLongClick = {
                            contextMenuQueue = filteredFavorites
                            contextMenuChannel = channel
                        },
                        showCountryFlag = true,
                        modifier = if (channel.id == effectiveFocusId) {
                            Modifier.focusRequester(firstFocus)
                        } else {
                            Modifier
                        },
                    )
                }
            }
        }
    }

    contextMenuChannel?.let { targetCh ->
        val activeQueue = contextMenuQueue.ifEmpty { favorites }
        ChannelContextMenuDialog(
            channel = targetCh,
            vm = vm,
            onDismiss = { contextMenuChannel = null },
            onPlay = {
                contextMenuChannel = null
                vm.startPlayback(targetCh, activeQueue)
            },
            onPlayWithSource = { srcs, idx ->
                contextMenuChannel = null
                vm.startPlayback(targetCh, activeQueue, preloadedSources = srcs, initialSourceIndex = idx)
            },
            onToggleFavorite = {
                vm.toggleFavorite(targetCh)
                contextMenuChannel = null
            },
            onStartMixCountry = { cc ->
                contextMenuChannel = null
                vm.startMixForCountry(cc)
            },
        )
    }
}
