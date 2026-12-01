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
    val loading by vm.favoritesLoading.collectAsStateWithLifecycle()
    val error by vm.favoritesError.collectAsStateWithLifecycle()
    val lastPlayedId by vm.lastPlayedChannelId.collectAsStateWithLifecycle()
    val lastVodFocusId by vm.lastVodFocusId.collectAsStateWithLifecycle()
    val strings = LocalAppStrings.current
    val focusTargetId = lastPlayedId ?: lastVodFocusId
    val liveFavorites = remember(favorites) { favorites.filter { !it.isVodContent } }
    val movieFavorites = remember(favorites) {
        favorites.filter { it.contentType == "movie" || (it.isVodContent && it.contentType != "series") }
    }
    val seriesFavorites = remember(favorites) { favorites.filter { it.contentType == "series" } }
    val firstSectionItemId = remember(liveFavorites, movieFavorites, seriesFavorites) {
        liveFavorites.firstOrNull()?.id ?: movieFavorites.firstOrNull()?.id ?: seriesFavorites.firstOrNull()?.id
    }
    val effectiveFocusId = remember(favorites, focusTargetId, firstSectionItemId) {
        if (!focusTargetId.isNullOrBlank() && favorites.any { it.id == focusTargetId }) {
            focusTargetId
        } else {
            firstSectionItemId
        }
    }
    val targetIndex = remember(liveFavorites, movieFavorites, seriesFavorites, effectiveFocusId) {
        if (effectiveFocusId.isNullOrBlank()) {
            -1
        } else {
            val livePos = liveFavorites.indexOfFirst { it.id == effectiveFocusId }
            val moviePos = movieFavorites.indexOfFirst { it.id == effectiveFocusId }
            val seriesPos = seriesFavorites.indexOfFirst { it.id == effectiveFocusId }
            val liveSectionItems = if (liveFavorites.isNotEmpty()) 1 + liveFavorites.size else 0
            val movieSectionItems = if (movieFavorites.isNotEmpty()) 1 + movieFavorites.size else 0
            when {
                livePos >= 0 -> 1 + livePos
                moviePos >= 0 -> liveSectionItems + 1 + moviePos
                seriesPos >= 0 -> liveSectionItems + movieSectionItems + 1 + seriesPos
                else -> -1
            }
        }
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

    LaunchedEffect(favorites.isNotEmpty(), targetIndex) {
        if (favorites.isNotEmpty()) {
            val focusIdx = if (targetIndex >= 0) targetIndex else 1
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
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = strings.t("Preferiti", "Favorites", "Favoritos"),
                    color = CasaText,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (favorites.isNotEmpty()) {
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "·  ${favorites.size} ${if (favorites.size == 1) strings.t("preferito", "favorite", "favorito") else strings.t("preferiti", "favorites", "favoritos")}",
                        color = CasaMuted,
                        fontSize = 14.sp,
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = strings.t("TIENI OK / MENU", "HOLD OK / MENU", "MANTÉN OK / MENU"),
                    color = CasaGreen,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = strings.t(
                        "apre le opzioni del canale",
                        "opens channel options",
                        "abre las opciones del canal",
                    ),
                    color = CasaDim,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.width(14.dp))
                TvButton(
                    text = strings.t("Sfoglia i canali", "Browse channels", "Explorar canales"),
                    onClick = onBrowse,
                    primary = false,
                )
            }
        }
        Spacer(Modifier.height(12.dp))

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

            favorites.isEmpty() -> EmptyBox(
                title = strings.t("Nessun preferito", "No favorites yet"),
                message = strings.t(
                    "Apri Canali o Home, evidenzia un canale e premi il tasto MENU del telecomando. " +
                        "Lo ritroverai qui, sincronizzato con il server.",
                    "Open Channels or Home, highlight a channel and press MENU on the remote. " +
                        "You will find it here, synced with the server.",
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
                if (liveFavorites.isNotEmpty()) {
                    item(key = "fav_hdr_live", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = strings.t("CANALI TV (${liveFavorites.size})", "TV CHANNELS (${liveFavorites.size})", "CANALES TV (${liveFavorites.size})"),
                            color = CasaMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                        )
                    }
                    itemsIndexed(
                        liveFavorites,
                        key = { _, channel -> "fav_live_${channel.id}" },
                        contentType = { _, _ -> "live_card" },
                    ) { _, channel ->
                        val onCardClick = remember(channel, liveFavorites) { { vm.openVodItem(channel, liveFavorites) } }
                        val onCardFavorite = remember(channel) { { vm.toggleFavorite(channel) } }
                        GridChannelCard(
                            channel = channel,
                            onClick = onCardClick,
                            onFavorite = onCardFavorite,
                            onLongClick = {
                                contextMenuQueue = liveFavorites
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
                if (movieFavorites.isNotEmpty()) {
                    item(key = "fav_hdr_movie", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = strings.t("FILM (${movieFavorites.size})", "MOVIES (${movieFavorites.size})", "PELÍCULAS (${movieFavorites.size})"),
                            color = CasaMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier.padding(top = if (liveFavorites.isNotEmpty()) 6.dp else 0.dp),
                        )
                    }
                    itemsIndexed(
                        movieFavorites,
                        key = { _, channel -> "fav_movie_${channel.id}" },
                        contentType = { _, _ -> "vod_card" },
                    ) { _, channel ->
                        val onCardClick = remember(channel, movieFavorites) { { vm.openVodItem(channel, movieFavorites) } }
                        val onCardFavorite = remember(channel) { { vm.toggleFavorite(channel) } }
                        GridChannelCard(
                            channel = channel,
                            onClick = onCardClick,
                            onFavorite = onCardFavorite,
                            onLongClick = {
                                contextMenuQueue = movieFavorites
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
                if (seriesFavorites.isNotEmpty()) {
                    item(key = "fav_hdr_series", span = { GridItemSpan(maxLineSpan) }) {
                        Text(
                            text = strings.t("SERIE TV (${seriesFavorites.size})", "TV SERIES (${seriesFavorites.size})", "SERIES TV (${seriesFavorites.size})"),
                            color = CasaMuted,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.2.sp,
                            modifier = Modifier.padding(top = if (liveFavorites.isNotEmpty() || movieFavorites.isNotEmpty()) 6.dp else 0.dp),
                        )
                    }
                    itemsIndexed(
                        seriesFavorites,
                        key = { _, channel -> "fav_series_${channel.id}" },
                        contentType = { _, _ -> "vod_card" },
                    ) { _, channel ->
                        val onCardClick = remember(channel, seriesFavorites) { { vm.openVodItem(channel, seriesFavorites) } }
                        val onCardFavorite = remember(channel) { { vm.toggleFavorite(channel) } }
                        GridChannelCard(
                            channel = channel,
                            onClick = onCardClick,
                            onFavorite = onCardFavorite,
                            onLongClick = {
                                contextMenuQueue = seriesFavorites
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
