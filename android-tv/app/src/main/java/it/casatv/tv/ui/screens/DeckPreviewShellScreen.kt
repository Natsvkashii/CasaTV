package it.casatv.tv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import it.casatv.tv.BuildConfig
import it.casatv.tv.data.Channel
import it.casatv.tv.data.GlobalSearchResult
import it.casatv.tv.ui.MainViewModel
import it.casatv.tv.ui.TvMixRegionPickerHost
import it.casatv.tv.ui.buildCountryCatalog
import it.casatv.tv.ui.components.CasaIcons
import it.casatv.tv.ui.components.ChannelLivePreviewBox
import it.casatv.tv.ui.components.ChannelLogo
import it.casatv.tv.ui.components.CountryFlagIcon
import it.casatv.tv.ui.components.LogoContrastCache
import it.casatv.tv.ui.components.ProfileAvatarBadge
import it.casatv.tv.ui.components.TvUniversalSearchBar
import it.casatv.tv.ui.countryName
import it.casatv.tv.ui.initials
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DeckCanvas = Color(0xFF0C1217)
private val DeckRailBg = Color(0xFF10171D)
private val DeckCardBg = Color(0xFF131C23)
private val DeckCardElevated = Color(0xFF19252E)
private val DeckLogoBoxBg = Color(0xFF0E161D)
private val DeckAccent = Color(0xFF38D4F5)
private val DeckStroke = Color(0xFF23323D)
private val DeckTextDim = Color(0xFF8CA0B0)

private enum class DeckSection(val label: String) {
    HOME("Home"),
    SEARCH("Cerca"),
    TV_GUIDE("Guida TV"),
    CHANNELS("Canali TV"),
    MOVIES("Film"),
    SERIES("Serie TV"),
    FAVORITES("Preferiti"),
}

private val VOD_DEDUP_PREFIX_RE = Regex("""^(?:[a-z]{2}\s*[\|\-:]\s*)+""", RegexOption.IGNORE_CASE)
private val VOD_DEDUP_QUALITY_RE = Regex("""\s*(?:\[[^\]]*\]|\([^\)]*\)|\b(?:4K|UHD|FHD|HD|SD|HEVC|H\.?265|SUB\s*ITA|MULTI|VOSE|DUAL|DUB|SUBS|ITA|ENG|ESP|SPA|FRE|FRA|GER|DEU|TUR|POR|RUS|ARA|JAP|JPN|LAT)\b)\s*""", RegexOption.IGNORE_CASE)
private val VOD_DEDUP_NON_ALNUM_RE = Regex("""[^a-z0-9 ]+""")

private fun normalizedVodDedupKey(channel: Channel): String {
    val raw = vodDisplayTitle(channel).lowercase(Locale.ROOT)
        .replace(VOD_DEDUP_PREFIX_RE, "")
        .replace(VOD_DEDUP_QUALITY_RE, " ")
        .replace(VOD_DEDUP_NON_ALNUM_RE, " ")
        .replace(Regex("\\s+"), " ")
        .trim()
    return "${channel.contentType}|${raw.ifEmpty { channel.id }}"
}

private fun vodDisplayTitle(channel: Channel): String =
    if (channel.contentType == "series") {
        channel.seriesTitle?.takeIf { it.isNotBlank() } ?: channel.name
    } else {
        channel.name
    }

/**
 * Side-by-side "CasaTV Preview" TV interface tuned cleanly for 960x540dp
 * Android TV viewports, with uncropped channel logos, portrait 2:3 VOD
 * posters, even left rail spacing with Settings, and separated Favorites.
 */
@Composable
fun DeckPreviewShellScreen(
    vm: MainViewModel,
    onOpenSettings: () -> Unit,
    onOpenRecordings: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenUpdate: () -> Unit,
) {
    val deckSectionName by vm.deckSection.collectAsStateWithLifecycle()
    val section = remember(deckSectionName) {
        DeckSection.entries.firstOrNull { it.name == deckSectionName } ?: DeckSection.HOME
    }
    fun selectDeckSection(target: DeckSection) {
        vm.setDeckSection(target.name)
    }
    var railExpanded by remember { mutableStateOf(false) }

    val profile by vm.activeProfile.collectAsStateWithLifecycle()
    val config by vm.config.collectAsStateWithLifecycle()
    val tvCountry by vm.tvCountry.collectAsStateWithLifecycle()
    val topTvCountries by vm.topTvCountries.collectAsStateWithLifecycle()
    val tvSortMode by vm.tvSortMode.collectAsStateWithLifecycle()
    val zapQueue by vm.zapQueue.collectAsStateWithLifecycle()
    val tvLoading by vm.tvLoading.collectAsStateWithLifecycle()
    val tvError by vm.tvError.collectAsStateWithLifecycle()
    val isServerDisconnected by vm.isServerDisconnected.collectAsStateWithLifecycle()
    val vodItems by vm.vodItems.collectAsStateWithLifecycle()
    val vodContinue by vm.vodContinue.collectAsStateWithLifecycle()
    val vodLoading by vm.vodLoading.collectAsStateWithLifecycle()
    val vodGenres by vm.vodGenres.collectAsStateWithLifecycle()
    val vodSelectedGenre by vm.vodSelectedGenre.collectAsStateWithLifecycle()
    val favorites by vm.favorites.collectAsStateWithLifecycle()
    val favoritesFilter by vm.favoritesFilter.collectAsStateWithLifecycle()
    val searchQuery by vm.searchQuery.collectAsStateWithLifecycle()
    val searchResults by vm.searchResults.collectAsStateWithLifecycle()
    val searchLoading by vm.searchLoading.collectAsStateWithLifecycle()
    val epgGuide by vm.epgGuide.collectAsStateWithLifecycle()
    val mixPickerOpen by vm.showMixRegionPicker.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        vm.ensureTvLoaded()
        vm.loadFavorites(showLoading = false)
        vm.loadEpgCountries()
        vm.loadEpgGuide()
        if (vodItems.isEmpty()) {
            vm.loadVodCatalog(reset = true)
        }
    }

    LaunchedEffect(section) {
        when (section) {
            DeckSection.MOVIES -> if (vm.vodFilterType.value != "movie") vm.setVodFilterType("movie")
            DeckSection.SERIES -> if (vm.vodFilterType.value != "series") vm.setVodFilterType("series")
            DeckSection.HOME -> if (vm.vodFilterType.value != "vod") vm.setVodFilterType("vod")
            DeckSection.TV_GUIDE -> vm.loadEpgGuide()
            DeckSection.CHANNELS -> vm.ensureTvLoaded()
            DeckSection.FAVORITES -> vm.loadFavorites(showLoading = false)
            else -> Unit
        }
    }

    BackHandler(enabled = section != DeckSection.HOME) {
        selectDeckSection(DeckSection.HOME)
    }

    var clockText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val fmt = DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault())
        while (true) {
            clockText = LocalTime.now().format(fmt)
            delay(15_000L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DeckCanvas),
    ) {
        Row(modifier = Modifier.fillMaxSize()) {
            // Evenly spaced Left Navigation Rail fitting cleanly within 540dp
            Column(
                modifier = Modifier
                    .width(if (railExpanded) 184.dp else 58.dp)
                    .fillMaxHeight()
                    .background(DeckRailBg)
                    .border(1.dp, DeckStroke.copy(alpha = 0.55f))
                    .onFocusChanged { railExpanded = it.hasFocus }
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                // Brand Mark
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = if (railExpanded) Arrangement.Start else Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(DeckAccent.copy(alpha = 0.18f))
                            .border(1.dp, DeckAccent.copy(alpha = 0.5f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "CasaTV Preview",
                            tint = DeckAccent,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (railExpanded) {
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "CasaTV",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            if (BuildConfig.IS_PREVIEW_DECK) {
                                Text(
                                    text = "Preview",
                                    color = DeckAccent,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(2.dp))

                val navIcons: List<Pair<DeckSection, ImageVector>> = listOf(
                    DeckSection.HOME to Icons.Filled.Home,
                    DeckSection.SEARCH to Icons.Filled.Search,
                    DeckSection.TV_GUIDE to Icons.Filled.List,
                    DeckSection.CHANNELS to CasaIcons.Tv,
                    DeckSection.MOVIES to Icons.Filled.PlayArrow,
                    DeckSection.SERIES to CasaIcons.Layers,
                    DeckSection.FAVORITES to Icons.Filled.Favorite,
                )
                navIcons.forEach { (item, icon) ->
                    DeckRailItem(
                        icon = icon,
                        label = item.label,
                        expanded = railExpanded,
                        selected = section == item,
                        onClick = { selectDeckSection(item) },
                    )
                }

                DeckRailItem(
                    icon = CasaIcons.Radio,
                    label = "Mix TV",
                    expanded = railExpanded,
                    selected = false,
                    onClick = { vm.openMixSection() },
                )

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .height(1.dp)
                        .background(DeckStroke.copy(alpha = 0.65f)),
                )

                DeckRailItem(
                    icon = CasaIcons.History,
                    label = "Registrazioni",
                    expanded = railExpanded,
                    selected = false,
                    onClick = onOpenRecordings,
                )
                DeckRailItem(
                    icon = CasaIcons.Public,
                    label = "Cronologia",
                    expanded = railExpanded,
                    selected = false,
                    onClick = onOpenHistory,
                )
                DeckRailItem(
                    icon = Icons.Filled.Settings,
                    label = "Impostazioni",
                    expanded = railExpanded,
                    selected = false,
                    onClick = onOpenSettings,
                )
            }

            // Main Content Canvas
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(DeckCanvas),
            ) {
                when (section) {
                    DeckSection.HOME -> DeckHomeScreen(
                        vm = vm,
                        vodContinue = vodContinue,
                        vodItems = vodItems,
                        zapQueue = zapQueue,
                        epgGuide = epgGuide,
                        onOpenGuide = { selectDeckSection(DeckSection.TV_GUIDE) },
                        onOpenChannels = { selectDeckSection(DeckSection.CHANNELS) },
                        onOpenRecordings = onOpenRecordings,
                        onOpenUpdate = onOpenUpdate,
                    )
                    DeckSection.TV_GUIDE -> TvGuideScreen(vm = vm)
                    DeckSection.CHANNELS -> DeckChannelsSplitScreen(
                        vm = vm,
                        tvCountry = tvCountry,
                        topCountries = topTvCountries,
                        sortMode = tvSortMode,
                        countryFacets = config?.facets?.countries.orEmpty(),
                        language = profile?.language ?: "it",
                        channels = zapQueue,
                        loading = tvLoading,
                        tvError = tvError,
                        isDisconnected = isServerDisconnected,
                        epgGuide = epgGuide,
                        favorites = favorites,
                    )
                    DeckSection.MOVIES -> DeckVodCatalogScreen(
                        title = "Film",
                        items = vodItems,
                        genres = vodGenres,
                        selectedGenre = vodSelectedGenre,
                        loading = vodLoading,
                        savedScrollIndex = vm.vodMoviesScrollIndex,
                        savedScrollOffset = vm.vodMoviesScrollOffset,
                        onSaveScroll = { idx, off ->
                            vm.vodMoviesScrollIndex = idx
                            vm.vodMoviesScrollOffset = off
                        },
                        restoreFocusId = vm.lastVodFocusId.collectAsStateWithLifecycle().value,
                        pendingFocusRestore = vm.deckPendingFocusRestore,
                        onConsumedFocusRestore = { vm.deckPendingFocusRestore = false },
                        onSelectGenre = { vm.setVodGenre(it) },
                        onOpenItem = { item -> vm.openVodItem(item, vodItems) },
                        onLoadMore = { vm.loadVodCatalog(reset = false) },
                    )
                    DeckSection.SERIES -> DeckVodCatalogScreen(
                        title = "Serie TV",
                        items = vodItems,
                        genres = vodGenres,
                        selectedGenre = vodSelectedGenre,
                        loading = vodLoading,
                        savedScrollIndex = vm.vodSeriesScrollIndex,
                        savedScrollOffset = vm.vodSeriesScrollOffset,
                        onSaveScroll = { idx, off ->
                            vm.vodSeriesScrollIndex = idx
                            vm.vodSeriesScrollOffset = off
                        },
                        restoreFocusId = vm.lastVodFocusId.collectAsStateWithLifecycle().value,
                        pendingFocusRestore = vm.deckPendingFocusRestore,
                        onConsumedFocusRestore = { vm.deckPendingFocusRestore = false },
                        onSelectGenre = { vm.setVodGenre(it) },
                        onOpenItem = { item -> vm.openVodItem(item, vodItems) },
                        onLoadMore = { vm.loadVodCatalog(reset = false) },
                    )
                    DeckSection.SEARCH -> DeckSearchScreen(
                        vm = vm,
                        query = searchQuery,
                        results = searchResults,
                        loading = searchLoading,
                    )
                    DeckSection.FAVORITES -> DeckFavoritesScreen(
                        vm = vm,
                        favorites = favorites,
                        favoritesFilter = favoritesFilter,
                    )
                }

                // Compact Top-Right Clock + Settings Shortcut + Profile Pill
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 8.dp, end = 16.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color(0xD80D141A))
                        .border(1.dp, DeckStroke, RoundedCornerShape(999.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (BuildConfig.IS_PREVIEW_DECK) {
                        Text(
                            text = "PREVIEW",
                            color = DeckAccent,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 0.7.sp,
                        )
                    }
                    if (clockText.isNotBlank()) {
                        Text(
                            text = clockText,
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    val activeProf = profile
                    if (activeProf != null) {
                        val pInteraction = remember { MutableInteractionSource() }
                        val pFocused by pInteraction.collectIsFocusedAsState()
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .border(
                                    width = if (pFocused) 1.5.dp else 0.dp,
                                    color = if (pFocused) DeckAccent else Color.Transparent,
                                    shape = CircleShape,
                                )
                                .clickable(interactionSource = pInteraction, indication = null) {
                                    vm.switchProfile()
                                },
                        ) {
                            ProfileAvatarBadge(
                                avatar = activeProf.avatar,
                                name = activeProf.name,
                                size = 22.dp,
                            )
                        }
                    }
                }
            }
        }

        if (mixPickerOpen) {
            TvMixRegionPickerHost(vm = vm)
        }
    }
}

@Composable
private fun DeckRailItem(
    icon: ImageVector,
    label: String,
    expanded: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg by animateColorAsState(
        targetValue = when {
            focused -> DeckCardElevated
            selected -> Color(0xFF172834)
            else -> Color.Transparent
        },
        label = "railBg",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = when {
                    focused -> DeckAccent
                    selected -> DeckAccent.copy(alpha = 0.45f)
                    else -> Color.Transparent
                },
                shape = RoundedCornerShape(9.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = if (expanded) 10.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (selected || focused) DeckAccent else Color(0xFFB5C4D0),
            modifier = Modifier.size(17.dp),
        )
        if (expanded) {
            Spacer(Modifier.width(9.dp))
            Text(
                text = label,
                color = if (selected || focused) Color.White else Color(0xFFB5C4D0),
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DeckHomeScreen(
    vm: MainViewModel,
    vodContinue: List<Channel>,
    vodItems: List<Channel>,
    zapQueue: List<Channel>,
    epgGuide: it.casatv.tv.data.EpgDeckGuideResponse?,
    onOpenGuide: () -> Unit,
    onOpenChannels: () -> Unit,
    onOpenRecordings: () -> Unit,
    onOpenUpdate: () -> Unit,
) {
    val hero = remember(vodContinue, vodItems, zapQueue) {
        vodContinue.firstOrNull() ?: vodItems.firstOrNull() ?: zapQueue.firstOrNull()
    }
    val epgNowChannels = remember(epgGuide) {
        epgGuide?.channels.orEmpty().filter { it.now != null }.take(18)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Compact Hero Spotlight Banner (no stretched/cropped images)
        item(key = "hero") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(194.dp)
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color(0xFF0E1B24), Color(0xFF132531), DeckCanvas),
                        ),
                    ),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, DeckCanvas),
                            ),
                        ),
                )

                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(start = 20.dp, end = 24.dp, top = 28.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                ) {
                    if (hero != null) {
                        val isVodHero = hero.isVodContent
                        Box(
                            modifier = Modifier
                                .size(
                                    width = if (isVodHero) 84.dp else 96.dp,
                                    height = if (isVodHero) 124.dp else 72.dp,
                                )
                                .clip(RoundedCornerShape(10.dp))
                                .background(DeckLogoBoxBg)
                                .border(1.dp, DeckStroke, RoundedCornerShape(10.dp))
                                .padding(if (isVodHero) 2.dp else 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ChannelLogo(
                                channel = hero,
                                displayTitle = vodDisplayTitle(hero),
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(DeckAccent.copy(alpha = 0.2f))
                                    .border(1.dp, DeckAccent.copy(alpha = 0.5f), RoundedCornerShape(5.dp))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                            ) {
                                Text(
                                    text = "IN EVIDENZA",
                                    color = DeckAccent,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            if (hero != null && !hero.country.isNullOrBlank()) {
                                CountryFlagIcon(countryCode = hero.country, width = 16.dp, height = 11.dp)
                            }
                        }

                        Text(
                            text = hero?.let { vodDisplayTitle(it) } ?: "CasaTV Preview",
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.ExtraBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )

                        if (hero != null) {
                            Text(
                                text = hero.subtitle,
                                color = DeckTextDim,
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val heroFocus = remember { FocusRequester() }
                            LaunchedEffect(Unit) {
                                delay(120L)
                                runCatching { heroFocus.requestFocus() }
                            }
                            DeckHeroButton(
                                label = "Guarda",
                                primary = true,
                                modifier = Modifier.focusRequester(heroFocus),
                                onClick = {
                                    if (hero != null) {
                                        if (hero.isVodContent) vm.openVodItem(hero, vodItems)
                                        else vm.startPlayback(hero, zapQueue)
                                    } else {
                                        onOpenChannels()
                                    }
                                },
                            )
                            DeckHeroButton(
                                label = "Guida TV",
                                primary = false,
                                onClick = onOpenGuide,
                            )
                            DeckHeroButton(
                                label = "Registrazioni",
                                primary = false,
                                onClick = onOpenRecordings,
                            )
                        }
                    }
                }
            }
        }

        // Continue Watching Row (Portrait poster inset + progress bar)
        if (vodContinue.isNotEmpty()) {
            item(key = "continue") {
                DeckSectionHeader(
                    title = "Continua a guardare",
                    subtitle = "${vodContinue.size} in corso",
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(vodContinue, key = { "cont_${it.id}" }) { ch ->
                        DeckContinueCard(
                            channel = ch,
                            onClick = { vm.openVodItem(ch, vodContinue) },
                        )
                    }
                }
            }
        }

        // On Now with Dual Timezones
        if (epgNowChannels.isNotEmpty()) {
            item(key = "epg_now") {
                DeckSectionHeader(
                    title = "In onda adesso · Guida TV",
                    subtitle = "${epgNowChannels.size} canali con EPG",
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(epgNowChannels, key = { "epg_home_${it.id}" }) { ch ->
                        val nowProg = ch.now
                        val timeText = if (nowProg != null) {
                            val (localStr, originStr) = formatDualProgramTimes(
                                nowProg.start, nowProg.stop, ch.originTimezone, ch.country,
                            )
                            if (originStr != null) "$localStr · $originStr" else localStr
                        } else ch.country
                        DeckEpgHighlightCard(
                            channel = ch,
                            title = nowProg?.title ?: ch.name,
                            timeLabel = timeText,
                            onClick = { vm.playEpgChannel(ch, epgNowChannels) },
                        )
                    }
                }
            }
        }

        // Quick Live Channels Row (uncropped logos)
        if (zapQueue.isNotEmpty()) {
            item(key = "live_row") {
                DeckSectionHeader(
                    title = "Canali Live",
                    subtitle = "${zapQueue.size} disponibili",
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(zapQueue.take(20), key = { "live_home_${it.id}" }) { ch ->
                        DeckLiveChannelCard(
                            channel = ch,
                            subtitle = ch.now?.title ?: ch.subtitle,
                            onClick = { vm.startPlayback(ch, zapQueue) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeckChannelsSplitScreen(
    vm: MainViewModel,
    tvCountry: String?,
    topCountries: List<String>,
    sortMode: String,
    countryFacets: List<it.casatv.tv.data.Facet>,
    language: String,
    channels: List<Channel>,
    loading: Boolean,
    tvError: String?,
    isDisconnected: Boolean,
    epgGuide: it.casatv.tv.data.EpgDeckGuideResponse?,
    favorites: List<Channel>,
) {
    val epgMap = remember(epgGuide) {
        epgGuide?.channels.orEmpty().associateBy { it.id }
    }
    val lastPlayedId by vm.lastPlayedChannelId.collectAsStateWithLifecycle()
    val restoreTargetId = vm.deckSelectedChannelId ?: lastPlayedId
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = vm.channelsScrollIndex,
        initialFirstVisibleItemScrollOffset = vm.channelsScrollOffset,
    )
    val restoreFocusRequester = remember { FocusRequester() }

    var selectedChannel by remember(channels, restoreTargetId) {
        mutableStateOf(
            channels.firstOrNull { it.id == restoreTargetId } ?: channels.firstOrNull(),
        )
    }
    var showAllCountriesDialog by remember { mutableStateOf(false) }

    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (idx, off) ->
                vm.channelsScrollIndex = idx
                vm.channelsScrollOffset = off
            }
    }

    LaunchedEffect(listState, channels.size, loading) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .distinctUntilChanged()
            .collect { lastVis ->
                if (!loading && channels.isNotEmpty() && lastVis >= channels.lastIndex - 8) {
                    vm.loadMoreZapQueue()
                }
            }
    }

    LaunchedEffect(channels, loading) {
        if (channels.isEmpty()) {
            selectedChannel = null
        } else {
            val match = restoreTargetId?.let { id -> channels.firstOrNull { it.id == id } }
            if (match != null) {
                selectedChannel = match
            } else if (selectedChannel == null || channels.none { it.id == selectedChannel?.id }) {
                selectedChannel = channels.firstOrNull()
            }
            if (vm.deckPendingFocusRestore && restoreTargetId != null) {
                val targetIdx = channels.indexOfFirst { it.id == restoreTargetId }
                if (targetIdx >= 0) {
                    val visible = listState.layoutInfo.visibleItemsInfo.any { it.index == targetIdx }
                    if (!visible) {
                        runCatching { listState.scrollToItem(targetIdx) }
                    }
                    delay(60)
                    runCatching { restoreFocusRequester.requestFocus() }
                }
                vm.deckPendingFocusRestore = false
            }
        }
    }

    val allCountriesAlpha = remember(countryFacets, language) {
        buildCountryCatalog(countryFacets, language)
            .sortedBy { it.name.lowercase(Locale.ROOT) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp, vertical = 10.dp),
    ) {
        // Header Row: Dynamic Top 4 countries (ordered by watch time) + active + "Tutti i paesi" button
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Canali",
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
            )
            val quickCountries = remember(topCountries, tvCountry) {
                val base = topCountries.take(4).ifEmpty { listOf("IT", "US", "ES", "GB") }
                val cur = tvCountry?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 }
                if (cur != null && cur !in base) listOf(cur) + base else base
            }
            LazyRow(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(end = 135.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(quickCountries, key = { "ch_cc_$it" }) { cc ->
                    val selected = tvCountry.equals(cc, ignoreCase = true)
                    DeckCountryChip(
                        code = cc,
                        selected = selected,
                        onClick = { vm.setTvCountry(cc) },
                    )
                }
                item(key = "all_countries_btn") {
                    DeckGenreChip(
                        label = "Tutti i paesi ▾",
                        selected = showAllCountriesDialog,
                        onClick = { showAllCountriesDialog = true },
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        // Sort Selector Row: Più famosi | Più visti | A–Z
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Ordina:",
                color = DeckTextDim,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
            listOf(
                "famous" to "Più famosi",
                "most_watched" to "Più visti",
                "name" to "A–Z",
            ).forEach { (mode, label) ->
                DeckGenreChip(
                    label = label,
                    selected = sortMode == mode,
                    onClick = { vm.setTvSortMode(mode) },
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        if (channels.isEmpty()) {
            val activeCountryLabel = remember(tvCountry, language) {
                tvCountry?.let { countryName(it, language) } ?: "paese selezionato"
            }
            var showSlowRetry by remember(loading, tvCountry) { mutableStateOf(false) }
            LaunchedEffect(loading, channels.isEmpty(), tvCountry) {
                if (loading && channels.isEmpty()) {
                    delay(5_000L)
                    showSlowRetry = true
                } else {
                    showSlowRetry = false
                }
            }
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (loading) {
                        CircularProgressIndicator(color = DeckAccent, strokeWidth = 3.dp)
                        Text(
                            text = "Caricamento canali di $activeCountryLabel...",
                            color = DeckTextDim,
                            fontSize = 13.sp,
                        )
                        if (showSlowRetry || isDisconnected) {
                            Spacer(Modifier.height(4.dp))
                            DeckGenreChip(
                                label = "Riprova / Riconnetti",
                                selected = true,
                                onClick = { vm.retryChannelsOrReconnect() },
                            )
                        }
                    } else {
                        Text(
                            text = "Impossibile caricare i canali di $activeCountryLabel",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = tvError?.takeIf { it.isNotBlank() }
                                ?: if (isDisconnected) "Server CasaTV non raggiungibile sulla rete locale"
                                else "Nessun canale disponibile per questo filtro",
                            color = DeckTextDim,
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.height(4.dp))
                        DeckGenreChip(
                            label = "Riprova / Cerca server",
                            selected = true,
                            onClick = { vm.retryChannelsOrReconnect() },
                        )
                    }
                }
            }
            return
        }

        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(0.56f)
                    .fillMaxHeight(),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(channels, key = { _, ch -> ch.id }) { idx, ch ->
                    val isFav = ch.favorite || favorites.any { it.id == ch.id }
                    val epgEntry = epgMap[ch.id]
                    val nowProg = epgEntry?.now
                    val nextProg = epgEntry?.next
                    val interaction = remember { MutableInteractionSource() }
                    val focused by interaction.collectIsFocusedAsState()
                    val isSelected = selectedChannel?.id == ch.id

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (ch.id == restoreTargetId) Modifier.focusRequester(restoreFocusRequester) else Modifier,
                            )
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                when {
                                    focused -> DeckCardElevated
                                    isSelected -> Color(0xFF162530)
                                    else -> DeckCardBg
                                },
                            )
                            .border(
                                width = if (focused) 2.dp else 1.dp,
                                color = when {
                                    focused -> DeckAccent
                                    isSelected -> DeckAccent.copy(alpha = 0.5f)
                                    else -> DeckStroke.copy(alpha = 0.55f)
                                },
                                shape = RoundedCornerShape(10.dp),
                            )
                            .onFocusChanged {
                                if (it.isFocused) {
                                    selectedChannel = ch
                                    vm.deckSelectedChannelId = ch.id
                                }
                            }
                            .clickable(interactionSource = interaction, indication = null) {
                                selectedChannel = ch
                                vm.deckSelectedChannelId = ch.id
                                vm.startPlayback(ch, channels)
                            }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "${ch.number ?: (idx + 1)}",
                            color = DeckTextDim,
                            fontSize = 11.sp,
                            modifier = Modifier.width(28.dp),
                        )
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(DeckLogoBoxBg)
                                .padding(4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ChannelLogo(
                                channel = ch,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = ch.name,
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (!ch.country.isNullOrBlank()) {
                                    CountryFlagIcon(countryCode = ch.country, width = 14.dp, height = 10.dp)
                                }
                                if (ch.quality.isNotBlank()) {
                                    Text(
                                        text = ch.quality,
                                        color = DeckTextDim,
                                        fontSize = 9.sp,
                                        modifier = Modifier
                                            .border(1.dp, DeckStroke, RoundedCornerShape(4.dp))
                                            .padding(horizontal = 3.dp, vertical = 1.dp),
                                    )
                                }
                                if (isFav) {
                                    Icon(
                                        imageVector = Icons.Filled.Favorite,
                                        contentDescription = "Preferito",
                                        tint = Color(0xFFFF5A6E),
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }

                            if (nowProg != null) {
                                val (localStr, _) = formatDualProgramTimes(
                                    nowProg.start, nowProg.stop, epgEntry.originTimezone, epgEntry.country,
                                )
                                Text(
                                    text = "$localStr  ${nowProg.title}",
                                    color = DeckAccent,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Text(
                                    text = ch.subtitle,
                                    color = DeckTextDim,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                )
                            }

                            if (nextProg != null) {
                                Text(
                                    text = "Successivo · ${nextProg.title}",
                                    color = DeckTextDim,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            // Right Live Preview + Upcoming Schedule
            val focusedCh = selectedChannel
            val focusedEpg = focusedCh?.let { epgMap[it.id] }
            Column(
                modifier = Modifier
                    .weight(0.44f)
                    .fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(168.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(
                            Brush.linearGradient(
                                listOf(Color(0xFF0D1D28), Color(0xFF091118)),
                            ),
                        )
                        .border(1.dp, DeckStroke, RoundedCornerShape(12.dp)),
                ) {
                    val logoUrl = focusedCh?.logo?.let { vm.resolveServerMediaUrl(it) }
                    if (!logoUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = ImageRequest.Builder(LocalContext.current)
                                .data(logoUrl)
                                .crossfade(true)
                                .build(),
                            contentDescription = focusedCh.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .size(width = 148.dp, height = 84.dp)
                                .padding(bottom = 12.dp),
                        )
                    }
                    if (focusedCh != null && focusedCh.streamUrl.isNotBlank()) {
                        ChannelLivePreviewBox(
                            streamUrl = vm.resolveServerMediaUrl(focusedCh.streamUrl),
                            active = true,
                            modifier = Modifier.fillMaxSize(),
                            dwellMs = 450L,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)))),
                    )
                    if (focusedCh != null) {
                        Text(
                            text = focusedCh.name,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(10.dp),
                        )
                    }
                }

                if (focusedCh != null) {
                    val focusedIsFav = focusedCh.favorite || favorites.any { it.id == focusedCh.id }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DeckHeroButton(
                            label = "Guarda ora",
                            primary = true,
                            onClick = { vm.startPlayback(focusedCh, channels) },
                        )
                        DeckHeroButton(
                            label = if (focusedIsFav) "Nei preferiti" else "+ Preferiti",
                            primary = false,
                            onClick = { vm.toggleFavorite(focusedCh) },
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(DeckCardBg)
                        .border(1.dp, DeckStroke, RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val tzLabel = focusedEpg?.originTimezone?.substringAfterLast('/')
                    Text(
                        text = if (tzLabel != null) "Programmazione (Ora TV / $tzLabel)" else "Programmazione canale",
                        color = DeckAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    val schedule = focusedEpg?.programs.orEmpty()
                    if (schedule.isEmpty()) {
                        Text(
                            text = "Nessuna guida EPG associata a questo canale. Puoi scegliere i paesi EPG nella sezione Guida TV.",
                            color = DeckTextDim,
                            fontSize = 11.sp,
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            items(schedule.take(10), key = { "${it.start}_${it.title}" }) { prog ->
                                val (localStr, originStr) = formatDualProgramTimes(
                                    prog.start,
                                    prog.stop,
                                    focusedEpg?.originTimezone ?: "UTC",
                                    focusedEpg?.country ?: focusedCh?.country.orEmpty(),
                                )
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(7.dp))
                                        .background(Color(0xFF101820))
                                        .padding(horizontal = 8.dp, vertical = 5.dp),
                                ) {
                                    Text(
                                        text = prog.title,
                                        color = Color.White,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (originStr != null) "TV: $localStr  •  Origine: $originStr" else localStr,
                                        color = DeckTextDim,
                                        fontSize = 10.sp,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAllCountriesDialog) {
        Dialog(onDismissRequest = { showAllCountriesDialog = false }) {
            Column(
                modifier = Modifier
                    .width(460.dp)
                    .height(420.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(DeckCardBg)
                    .border(1.dp, DeckStroke, RoundedCornerShape(16.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Tutti i paesi (A–Z)",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    DeckGenreChip(
                        label = "Chiudi",
                        selected = false,
                        onClick = { showAllCountriesDialog = false },
                    )
                }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(allCountriesAlpha, key = { "all_cc_${it.code}" }) { facet ->
                        val active = tvCountry.equals(facet.code, ignoreCase = true)
                        val interaction = remember { MutableInteractionSource() }
                        val focused by interaction.collectIsFocusedAsState()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    when {
                                        active -> Color(0xFF17313E)
                                        focused -> DeckCardElevated
                                        else -> Color(0xFF0E161D)
                                    },
                                )
                                .border(
                                    width = if (focused || active) 1.5.dp else 1.dp,
                                    color = if (focused || active) DeckAccent else DeckStroke.copy(alpha = 0.5f),
                                    shape = RoundedCornerShape(10.dp),
                                )
                                .clickable(interactionSource = interaction, indication = null) {
                                    showAllCountriesDialog = false
                                    vm.setTvCountry(facet.code)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                CountryFlagIcon(countryCode = facet.code, width = 20.dp, height = 14.dp)
                                Text(
                                    text = facet.name,
                                    color = if (active) DeckAccent else Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (facet.count > 0) {
                                Text(
                                    text = "${facet.count}",
                                    color = if (active) DeckAccent else DeckTextDim,
                                    fontSize = 11.sp,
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
private fun DeckCountryChip(
    code: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    selected -> DeckAccent
                    focused -> DeckCardElevated
                    else -> DeckCardBg
                },
            )
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = if (focused || selected) DeckAccent else DeckStroke,
                shape = RoundedCornerShape(999.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CountryFlagIcon(countryCode = code, width = 16.dp, height = 11.dp)
        Text(
            text = code,
            color = if (selected) Color(0xFF041016) else Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun DeckVodCatalogScreen(
    title: String,
    items: List<Channel>,
    genres: List<it.casatv.tv.data.Facet>,
    selectedGenre: String?,
    loading: Boolean,
    savedScrollIndex: Int,
    savedScrollOffset: Int,
    onSaveScroll: (Int, Int) -> Unit,
    restoreFocusId: String?,
    pendingFocusRestore: Boolean,
    onConsumedFocusRestore: () -> Unit,
    onSelectGenre: (String?) -> Unit,
    onOpenItem: (Channel) -> Unit,
    onLoadMore: () -> Unit,
) {
    val dedupItems = remember(items) {
        val seen = HashSet<String>(items.size)
        items.filter { ch ->
            seen.add(normalizedVodDedupKey(ch))
        }
    }
    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = savedScrollIndex,
        initialFirstVisibleItemScrollOffset = savedScrollOffset,
    )
    val restoreFocusRequester = remember { FocusRequester() }

    LaunchedEffect(gridState) {
        snapshotFlow { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (idx, off) -> onSaveScroll(idx, off) }
    }

    LaunchedEffect(pendingFocusRestore, dedupItems.size) {
        if (pendingFocusRestore && restoreFocusId != null && dedupItems.isNotEmpty()) {
            val targetIdx = dedupItems.indexOfFirst { it.id == restoreFocusId }
            if (targetIdx >= 0) {
                val visible = gridState.layoutInfo.visibleItemsInfo.any { it.index == targetIdx }
                if (!visible) runCatching { gridState.scrollToItem(targetIdx) }
                delay(60)
                runCatching { restoreFocusRequester.requestFocus() }
            }
            onConsumedFocusRestore()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        Text(
            text = title,
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(6.dp))

        if (genres.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item(key = "all_genres") {
                    DeckGenreChip(
                        label = "Tutti",
                        selected = selectedGenre == null,
                        onClick = { onSelectGenre(null) },
                    )
                }
                items(genres.take(18), key = { it.name }) { facet ->
                    DeckGenreChip(
                        label = "${facet.name} (${facet.count})",
                        selected = selectedGenre == facet.name,
                        onClick = { onSelectGenre(facet.name) },
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        if (loading && dedupItems.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = DeckAccent)
            }
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(minSize = 118.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 14.dp, start = 4.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(dedupItems, key = { it.id }) { item ->
                    DeckVodPosterCard(
                        channel = item,
                        modifier = if (item.id == restoreFocusId) Modifier.focusRequester(restoreFocusRequester) else Modifier,
                        onClick = { onOpenItem(item) },
                    )
                }
                item(key = "load_more") {
                    DeckGenreChip(
                        label = "Carica altri",
                        selected = false,
                        onClick = onLoadMore,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeckSearchScreen(
    vm: MainViewModel,
    query: String,
    results: List<GlobalSearchResult>,
    loading: Boolean,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Cerca in CasaTV",
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        TvUniversalSearchBar(
            query = query,
            onQueryChange = { vm.searchGlobalChannels(it) },
            onClear = { vm.clearSearch() },
            placeholderText = "Cerca canali, film o serie...",
            modifier = Modifier.fillMaxWidth(0.72f),
        )
        if (loading && results.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = DeckAccent)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 160.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 14.dp, start = 4.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(results, key = { r ->
                    when (r) {
                        is GlobalSearchResult.ChannelResult -> r.channel.id
                        else -> r.hashCode().toString()
                    }
                }) { res ->
                    if (res is GlobalSearchResult.ChannelResult) {
                        val ch = res.channel
                        if (ch.isVodContent) {
                            DeckVodPosterCard(
                                channel = ch,
                                onClick = { vm.openVodItem(ch, emptyList()) },
                            )
                        } else {
                            DeckLiveChannelCard(
                                channel = ch,
                                subtitle = ch.subtitle,
                                onClick = { vm.startPlayback(ch, listOf(ch)) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeckFavoritesScreen(
    vm: MainViewModel,
    favorites: List<Channel>,
    favoritesFilter: String,
) {
    val liveCount = remember(favorites) { favorites.count { !it.isVodContent } }
    val movieCount = remember(favorites) { favorites.count { it.contentType == "movie" || (it.isVodContent && it.contentType != "series") } }
    val seriesCount = remember(favorites) { favorites.count { it.contentType == "series" } }

    val filtered = remember(favorites, favoritesFilter) {
        when (favoritesFilter) {
            "series" -> favorites.filter { it.contentType == "series" }
            "movie" -> favorites.filter { it.contentType == "movie" || (it.isVodContent && it.contentType != "series") }
            else -> favorites.filter { !it.isVodContent }
        }
    }
    val favGridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = vm.favoritesScrollIndex,
        initialFirstVisibleItemScrollOffset = vm.favoritesScrollOffset,
    )
    val favRestoreFocusRequester = remember { FocusRequester() }
    val favTargetId = vm.favoritesSelectedId ?: vm.lastPlayedChannelId.collectAsStateWithLifecycle().value

    LaunchedEffect(favGridState) {
        snapshotFlow { favGridState.firstVisibleItemIndex to favGridState.firstVisibleItemScrollOffset }
            .distinctUntilChanged()
            .collect { (idx, off) ->
                vm.favoritesScrollIndex = idx
                vm.favoritesScrollOffset = off
            }
    }

    LaunchedEffect(filtered.size) {
        if (vm.deckPendingFocusRestore && favTargetId != null && filtered.isNotEmpty()) {
            val idx = filtered.indexOfFirst { it.id == favTargetId }
            if (idx >= 0) {
                val visible = favGridState.layoutInfo.visibleItemsInfo.any { it.index == idx }
                if (!visible) runCatching { favGridState.scrollToItem(idx) }
                delay(60)
                runCatching { favRestoreFocusRequester.requestFocus() }
            }
            vm.deckPendingFocusRestore = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Preferiti (${filtered.size})",
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            DeckGenreChip(
                label = "Canali TV ($liveCount)",
                selected = favoritesFilter == "live",
                onClick = { vm.setFavoritesFilter("live") },
            )
            DeckGenreChip(
                label = "Film ($movieCount)",
                selected = favoritesFilter == "movie",
                onClick = { vm.setFavoritesFilter("movie") },
            )
            DeckGenreChip(
                label = "Serie TV ($seriesCount)",
                selected = favoritesFilter == "series",
                onClick = { vm.setFavoritesFilter("series") },
            )
        }

        if (filtered.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "Nessun preferito in questa categoria per questo profilo.",
                    color = DeckTextDim,
                    fontSize = 13.sp,
                )
            }
        } else {
            LazyVerticalGrid(
                state = favGridState,
                columns = GridCells.Adaptive(minSize = if (favoritesFilter == "live") 168.dp else 118.dp),
                contentPadding = PaddingValues(top = 8.dp, bottom = 14.dp, start = 4.dp, end = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(filtered, key = { "fav_${it.id}" }) { ch ->
                    val mod = if (ch.id == favTargetId) Modifier.focusRequester(favRestoreFocusRequester) else Modifier
                    if (ch.isVodContent) {
                        DeckVodPosterCard(
                            channel = ch,
                            modifier = mod,
                            onClick = {
                                vm.favoritesSelectedId = ch.id
                                vm.openVodItem(ch, filtered)
                            },
                        )
                    } else {
                        DeckLiveChannelCard(
                            channel = ch,
                            subtitle = ch.subtitle,
                            modifier = mod,
                            onClick = {
                                vm.favoritesSelectedId = ch.id
                                vm.startPlayback(ch, filtered)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeckSectionHeader(
    title: String,
    subtitle: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(
            text = title,
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = subtitle,
            color = DeckTextDim,
            fontSize = 11.sp,
        )
    }
}

@Composable
private fun DeckHeroButton(
    label: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (focused) 1.02f else 1f
    Box(
        modifier = modifier
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    primary -> DeckAccent
                    focused -> Color(0xFF283A47)
                    else -> Color(0xCC1B2730)
                },
            )
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused || primary) DeckAccent else DeckStroke,
                shape = RoundedCornerShape(999.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            color = if (primary) Color(0xFF041016) else Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Uncropped padded channel logo card with automatic contrast backdrop. */
@Composable
private fun DeckLiveChannelCard(
    channel: Channel,
    subtitle: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (focused) 1.015f else 1f
    var contrast by remember(channel.logo) { mutableStateOf(LogoContrastCache.peek(channel.logo)) }
    val logoBackdrop by animateColorAsState(
        targetValue = when {
            contrast?.isDark == true -> Color(0xFFE6EDF3)
            contrast?.isVeryLight == true -> Color(0xFF0A1117)
            else -> DeckLogoBoxBg
        },
        label = "logoBackdrop",
    )
    Column(
        modifier = modifier
            .width(176.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) DeckCardElevated else DeckCardBg)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) DeckAccent else DeckStroke.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(90.dp)
                .background(logoBackdrop)
                .padding(10.dp),
            contentAlignment = Alignment.Center,
        ) {
            ChannelLogo(
                channel = channel,
                modifier = Modifier.fillMaxSize(),
                onContrastDetected = { contrast = it },
            )
            if (!channel.country.isNullOrBlank()) {
                CountryFlagIcon(
                    countryCode = channel.country,
                    width = 16.dp,
                    height = 11.dp,
                    modifier = Modifier.align(Alignment.TopEnd),
                )
            }
        }
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = channel.name,
                color = Color.White,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                color = DeckTextDim,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Compact Continue-Watching card using portrait poster inset on left + progress bar. */
@Composable
private fun DeckContinueCard(
    channel: Channel,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (focused) 1.015f else 1f
    val progress = if (channel.durationMs > 0) {
        (channel.positionMs.toFloat() / channel.durationMs.toFloat()).coerceIn(0.05f, 1f)
    } else 0f
    val remText = if (channel.durationMs > 0 && channel.positionMs > 0) {
        val rem = ((channel.durationMs - channel.positionMs) / 60_000L).coerceAtLeast(1L)
        "$rem min rimanenti"
    } else {
        channel.subtitle
    }

    Row(
        modifier = Modifier
            .width(224.dp)
            .height(92.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) DeckCardElevated else DeckCardBg)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) DeckAccent else DeckStroke.copy(alpha = 0.6f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .width(54.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(7.dp))
                .background(DeckLogoBoxBg),
            contentAlignment = Alignment.Center,
        ) {
            if (!channel.logo.isNullOrBlank()) {
                ChannelLogo(
                    channel = channel,
                    displayTitle = vodDisplayTitle(channel),
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = initials(vodDisplayTitle(channel)),
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                    Text(
                        text = if (channel.contentType == "series") "SERIE" else "FILM",
                        color = DeckAccent,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = vodDisplayTitle(channel),
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = remText,
                    color = DeckTextDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                )
            }
            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.White.copy(alpha = 0.16f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress)
                            .fillMaxHeight()
                            .background(DeckAccent),
                    )
                }
            }
        }
    }
}

/** Portrait 2:3 poster card tailored to movie & series cover artwork (no cropping). */
@Composable
private fun DeckVodPosterCard(
    channel: Channel,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (focused) 1.015f else 1f
    val title = vodDisplayTitle(channel)

    Column(
        modifier = modifier
            .width(118.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(10.dp))
            .background(if (focused) DeckCardElevated else DeckCardBg)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) DeckAccent else DeckStroke.copy(alpha = 0.6f),
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(166.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Color(0xFF0A1015)),
            contentAlignment = Alignment.Center,
        ) {
            ChannelLogo(
                channel = channel,
                displayTitle = title,
                modifier = Modifier.fillMaxSize(),
            )
            if (!channel.country.isNullOrBlank()) {
                CountryFlagIcon(
                    countryCode = channel.country,
                    width = 16.dp,
                    height = 11.dp,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp),
                )
            }
        }
        Text(
            text = title,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DeckEpgHighlightCard(
    channel: it.casatv.tv.data.EpgGuideChannelDto,
    title: String,
    timeLabel: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val scale = if (focused) 1.015f else 1f
    val logoChannel = remember(channel.id, channel.logo) { channel.toChannel() }
    Column(
        modifier = Modifier
            .width(214.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(RoundedCornerShape(12.dp))
            .background(if (focused) DeckCardElevated else DeckCardBg)
            .border(
                width = if (focused) 2.dp else 1.dp,
                color = if (focused) DeckAccent else DeckStroke.copy(alpha = 0.65f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(DeckLogoBoxBg)
                    .padding(3.dp),
                contentAlignment = Alignment.Center,
            ) {
                ChannelLogo(channel = logoChannel, modifier = Modifier.fillMaxSize())
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = channel.name,
                    color = DeckTextDim,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = title,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            CountryFlagIcon(countryCode = channel.country, width = 15.dp, height = 10.dp)
        }
        Text(
            text = timeLabel,
            color = DeckAccent,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DeckGenreChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    selected -> DeckAccent
                    focused -> DeckCardElevated
                    else -> DeckCardBg
                },
            )
            .border(
                width = if (focused) 1.5.dp else 1.dp,
                color = if (focused || selected) DeckAccent else DeckStroke,
                shape = RoundedCornerShape(999.dp),
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            color = if (selected) Color(0xFF041016) else Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
