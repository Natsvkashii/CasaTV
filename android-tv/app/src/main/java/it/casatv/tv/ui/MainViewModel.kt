package it.casatv.tv.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import it.casatv.tv.BuildConfig
import it.casatv.tv.data.LocalM3uParser
import it.casatv.tv.data.UpdateInfo
import it.casatv.tv.update.GitHubUpdater
import it.casatv.tv.update.TvUpdateFrequency
import java.io.File
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import it.casatv.tv.data.ApiException
import it.casatv.tv.data.CasaApi
import it.casatv.tv.data.DiagnosticReporter
import it.casatv.tv.data.OfflineCache
import kotlinx.coroutines.Dispatchers
import it.casatv.tv.data.Channel
import it.casatv.tv.data.DiscoveryItem
import it.casatv.tv.data.DiscoveryStatus
import it.casatv.tv.data.EpgCountriesResponse
import it.casatv.tv.data.EpgDeckGuideResponse
import it.casatv.tv.data.EpgGuideChannelDto
import it.casatv.tv.data.GlobalSearchResult
import it.casatv.tv.data.Presence
import it.casatv.tv.data.Profile
import it.casatv.tv.data.ProfileLanguage
import it.casatv.tv.data.RecordingDto
import it.casatv.tv.data.ServerConfig
import it.casatv.tv.data.StreamSource
import it.casatv.tv.data.SyncStateResponse
import it.casatv.tv.data.SystemAlert
import it.casatv.tv.data.SystemStatus
import it.casatv.tv.discovery.DiscoveredServer
import it.casatv.tv.discovery.MdnsDiscovery
import it.casatv.tv.service.CasaTvService
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PlaybackSession(
    val channel: Channel,
    val queue: List<Channel> = listOf(channel),
    val index: Int = 0,
    val sources: List<StreamSource> = emptyList(),
    val sourceIndex: Int = -1,
    val playToken: Int = 0,
    val isMixMode: Boolean = false,
    val pinSource: Boolean = false,
) {
    val activeStreamUrl: String
        get() = sources.getOrNull(sourceIndex)?.url?.takeIf { it.isNotBlank() } ?: channel.streamUrl
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val api = CasaApi()
    val diagnostics = DiagnosticReporter(application, api)
    private val discovery = MdnsDiscovery(application)
    private val deviceId: String = prefs.getString(KEY_DEVICE_ID, null)
        ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_ID, it).apply()
        }

    private val _system = MutableStateFlow<SystemStatus?>(null)
    val system: StateFlow<SystemStatus?> = _system.asStateFlow()

    private val _resourceAlert = MutableStateFlow<SystemAlert?>(null)
    val resourceAlert: StateFlow<SystemAlert?> = _resourceAlert.asStateFlow()
    private var lastAlertSignature: String? = null
    private var lastAlertShownAt: Long = 0L

    private val _systemBusy = MutableStateFlow(false)
    val systemBusy: StateFlow<Boolean> = _systemBusy.asStateFlow()

    private val _adminUnlocked = MutableStateFlow(false)
    val adminUnlocked: StateFlow<Boolean> = _adminUnlocked.asStateFlow()

    private val _adminIsDefaultPin = MutableStateFlow(false)
    val adminIsDefaultPin: StateFlow<Boolean> = _adminIsDefaultPin.asStateFlow()

    private val _adminMustChangePin = MutableStateFlow(false)
    val adminMustChangePin: StateFlow<Boolean> = _adminMustChangePin.asStateFlow()

    private val _adminAuthBusy = MutableStateFlow(false)
    val adminAuthBusy: StateFlow<Boolean> = _adminAuthBusy.asStateFlow()

    private val _adminAuthError = MutableStateFlow<String?>(null)
    val adminAuthError: StateFlow<String?> = _adminAuthError.asStateFlow()

    private var adminVerifiedOldPin: String = ""

    private val _serverUrl = MutableStateFlow(prefs.getString(KEY_SERVER_URL, null))
    val serverUrl: StateFlow<String?> = _serverUrl.asStateFlow()

    val offlineCache = OfflineCache(application)

    private val _config = MutableStateFlow<ServerConfig?>(
        offlineCache.cachedData.config ?: ServerConfig(
            name = "CasaTV",
            baseUrl = _serverUrl.value.orEmpty(),
        ),
    )
    val config: StateFlow<ServerConfig?> = _config.asStateFlow()

    private val _connecting = MutableStateFlow(false)
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()

    private val _connectionError = MutableStateFlow<String?>(null)
    val connectionError: StateFlow<String?> = _connectionError.asStateFlow()

    private val _isServerDisconnected = MutableStateFlow(false)
    val isServerDisconnected: StateFlow<Boolean> = _isServerDisconnected.asStateFlow()
    private val _startupPreloadReady = MutableStateFlow(false)
    val startupPreloadReady: StateFlow<Boolean> = _startupPreloadReady.asStateFlow()
    private var serverConnectedLive = false
    private var reconnectJob: Job? = null

    private val _updateInfo = MutableStateFlow<UpdateInfo?>(null)
    val updateInfo: StateFlow<UpdateInfo?> = _updateInfo.asStateFlow()

    private val _updateDownloading = MutableStateFlow(false)
    val updateDownloading: StateFlow<Boolean> = _updateDownloading.asStateFlow()

    private val _updateProgress = MutableStateFlow(0f)
    val updateProgress: StateFlow<Float> = _updateProgress.asStateFlow()

    private val _updateError = MutableStateFlow<String?>(null)
    val updateError: StateFlow<String?> = _updateError.asStateFlow()

    private val githubUpdater = GitHubUpdater(application)
    private val _updateFrequency = MutableStateFlow(githubUpdater.getFrequency())
    val updateFrequency: StateFlow<TvUpdateFrequency> = _updateFrequency.asStateFlow()

    val discoveredServers: StateFlow<List<DiscoveredServer>> = discovery.servers
    val discovering: StateFlow<Boolean> = discovery.discovering
    val discoveryError: StateFlow<String?> = discovery.error

    private val _profiles = MutableStateFlow(
        sortProfiles(offlineCache.cachedData.profiles).ifEmpty {
            listOf(
                Profile(
                    id = "guest",
                    name = "Ospite",
                    avatar = "slate",
                    language = "it",
                    country = "IT",
                    isGuest = true,
                ),
            )
        },
    )
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()

    private val _profileAvatars = MutableStateFlow(DEFAULT_AVATARS)
    val profileAvatars: StateFlow<List<String>> = _profileAvatars.asStateFlow()

    private val _profileLanguages = MutableStateFlow(DEFAULT_LANGUAGES)
    val profileLanguages: StateFlow<List<ProfileLanguage>> = _profileLanguages.asStateFlow()

    private val _savedProfileId = MutableStateFlow(prefs.getString(KEY_PROFILE_ID, null))
    val savedProfileId: StateFlow<String?> = _savedProfileId.asStateFlow()

    private val _activeProfile = MutableStateFlow<Profile?>(
        offlineCache.cachedData.let { cached ->
            val sorted = sortProfiles(cached.profiles)
            val savedId = prefs.getString(KEY_PROFILE_ID, null) ?: cached.activeProfileId
            sorted.firstOrNull { it.id == savedId } ?: sorted.firstOrNull()
        },
    )
    val activeProfile: StateFlow<Profile?> = _activeProfile.asStateFlow()

    private val _profileGate = MutableStateFlow(true)
    val profileGate: StateFlow<Boolean> = _profileGate.asStateFlow()

    private fun sortProfiles(list: List<Profile>): List<Profile> {
        return list.sortedWith(
            compareBy(
                { it.id == "guest" || it.isGuest || it.name.equals("Ospite", ignoreCase = true) || it.name.equals("Guest", ignoreCase = true) },
                { it.createdAt }
            )
        )
    }

    private val _profileBusy = MutableStateFlow(false)
    val profileBusy: StateFlow<Boolean> = _profileBusy.asStateFlow()
    private var profileJob: Job? = null
    private var profileSelectedByUser = false

    private val _tvCountry = MutableStateFlow<String?>(null)
    val tvCountry: StateFlow<String?> = _tvCountry.asStateFlow()

    private val _topTvCountries = MutableStateFlow(listOf("IT", "US", "ES", "GB"))
    val topTvCountries: StateFlow<List<String>> = _topTvCountries.asStateFlow()

    private val _tvSortMode = MutableStateFlow(
        prefs.getString(KEY_TV_SORT_MODE, "famous")?.takeIf { it in setOf("famous", "most_watched", "name") } ?: "famous",
    )
    val tvSortMode: StateFlow<String> = _tvSortMode.asStateFlow()

    private val _zapQueue = MutableStateFlow(offlineCache.cachedData.channels)
    val zapQueue: StateFlow<List<Channel>> = _zapQueue.asStateFlow()

    private val _tvLoading = MutableStateFlow(false)
    val tvLoading: StateFlow<Boolean> = _tvLoading.asStateFlow()

    private val _tvError = MutableStateFlow<String?>(null)
    val tvError: StateFlow<String?> = _tvError.asStateFlow()

    /** Selected country has no channels, so the queue shows the whole catalog. */
    private val _tvFallback = MutableStateFlow(false)
    val tvFallback: StateFlow<Boolean> = _tvFallback.asStateFlow()

    private val _tvInitialized = MutableStateFlow(offlineCache.cachedData.channels.isNotEmpty())
    val tvInitialized: StateFlow<Boolean> = _tvInitialized.asStateFlow()

    private val _tvTotal = MutableStateFlow(0)
    val tvTotal: StateFlow<Int> = _tvTotal.asStateFlow()

    private val _tvHasMore = MutableStateFlow(false)
    val tvHasMore: StateFlow<Boolean> = _tvHasMore.asStateFlow()

    private val _tvLoadingMore = MutableStateFlow(false)
    val tvLoadingMore: StateFlow<Boolean> = _tvLoadingMore.asStateFlow()

    // Deep Web Discovery ("Scoperte")
    private val _discoveryItems = MutableStateFlow<List<DiscoveryItem>>(emptyList())
    val discoveryItems: StateFlow<List<DiscoveryItem>> = _discoveryItems.asStateFlow()

    private val _discoveryStatus = MutableStateFlow(DiscoveryStatus())
    val discoveryStatus: StateFlow<DiscoveryStatus> = _discoveryStatus.asStateFlow()

    private val _discoveryFilter = MutableStateFlow("all")
    val discoveryFilter: StateFlow<String> = _discoveryFilter.asStateFlow()

    private val _discoveryLoading = MutableStateFlow(false)
    val discoveryLoading: StateFlow<Boolean> = _discoveryLoading.asStateFlow()

    // VOD (Movies & Series)
    private val _vodItems = MutableStateFlow<List<Channel>>(emptyList())
    val vodItems: StateFlow<List<Channel>> = _vodItems.asStateFlow()

    private val _vodTotal = MutableStateFlow(0)
    val vodTotal: StateFlow<Int> = _vodTotal.asStateFlow()

    private val _vodHasMore = MutableStateFlow(false)
    val vodHasMore: StateFlow<Boolean> = _vodHasMore.asStateFlow()

    private val _vodLoading = MutableStateFlow(false)
    val vodLoading: StateFlow<Boolean> = _vodLoading.asStateFlow()

    private val _vodContinue = MutableStateFlow<List<Channel>>(emptyList())
    val vodContinue: StateFlow<List<Channel>> = _vodContinue.asStateFlow()

    private val _vodCategories = MutableStateFlow<List<it.casatv.tv.data.Facet>>(emptyList())
    val vodCategories: StateFlow<List<it.casatv.tv.data.Facet>> = _vodCategories.asStateFlow()

    private val _vodGenres = MutableStateFlow<List<it.casatv.tv.data.Facet>>(emptyList())
    val vodGenres: StateFlow<List<it.casatv.tv.data.Facet>> = _vodGenres.asStateFlow()

    private val _vodPlatforms = MutableStateFlow<List<it.casatv.tv.data.Facet>>(emptyList())
    val vodPlatforms: StateFlow<List<it.casatv.tv.data.Facet>> = _vodPlatforms.asStateFlow()

    private val _vodLanguages = MutableStateFlow<List<it.casatv.tv.data.VodLanguageFacet>>(emptyList())
    val vodLanguages: StateFlow<List<it.casatv.tv.data.VodLanguageFacet>> = _vodLanguages.asStateFlow()

    private val _vodFilterType = MutableStateFlow("vod") // "vod" | "movie" | "series"
    val vodFilterType: StateFlow<String> = _vodFilterType.asStateFlow()

    private val _vodSelectedCategory = MutableStateFlow<String?>(null)
    val vodSelectedCategory: StateFlow<String?> = _vodSelectedCategory.asStateFlow()

    private val _vodSelectedGenre = MutableStateFlow<String?>(null)
    val vodSelectedGenre: StateFlow<String?> = _vodSelectedGenre.asStateFlow()

    private val _vodSelectedPlatform = MutableStateFlow<String?>(null)
    val vodSelectedPlatform: StateFlow<String?> = _vodSelectedPlatform.asStateFlow()

    private val _vodSelectedLanguage = MutableStateFlow<String?>(null)
    val vodSelectedLanguage: StateFlow<String?> = _vodSelectedLanguage.asStateFlow()

    private val _activeSeriesDetail = MutableStateFlow<it.casatv.tv.data.SeriesDetailResponse?>(null)
    val activeSeriesDetail: StateFlow<it.casatv.tv.data.SeriesDetailResponse?> = _activeSeriesDetail.asStateFlow()

    private val _activeVodDetail = MutableStateFlow<it.casatv.tv.data.VodDetailResponse?>(null)
    val activeVodDetail: StateFlow<it.casatv.tv.data.VodDetailResponse?> = _activeVodDetail.asStateFlow()

    private val _seriesDetailLoading = MutableStateFlow(false)
    val seriesDetailLoading: StateFlow<Boolean> = _seriesDetailLoading.asStateFlow()

    private val _selectedTvSubTab = MutableStateFlow(TvSubTab.Channels)
    val selectedTvSubTab: StateFlow<TvSubTab> = _selectedTvSubTab.asStateFlow()

    fun setSelectedTvSubTab(tab: TvSubTab) {
        _selectedTvSubTab.value = tab
    }

    private val _favoritesFilter = MutableStateFlow(prefs.getString(KEY_FAVORITES_FILTER, "live") ?: "live")
    val favoritesFilter: StateFlow<String> = _favoritesFilter.asStateFlow()

    fun setFavoritesFilter(filter: String) {
        val norm = when (filter.lowercase()) {
            "series", "movie" -> filter.lowercase()
            else -> "live"
        }
        _favoritesFilter.value = norm
        prefs.edit().putString(KEY_FAVORITES_FILTER, norm).apply()
    }

    private val _watchHistory = MutableStateFlow<List<it.casatv.tv.data.WatchHistoryEntry>>(emptyList())
    val watchHistory: StateFlow<List<it.casatv.tv.data.WatchHistoryEntry>> = _watchHistory.asStateFlow()

    private val _watchHistoryLoading = MutableStateFlow(false)
    val watchHistoryLoading: StateFlow<Boolean> = _watchHistoryLoading.asStateFlow()

    private var activeHistoryId: Long? = null
    private var activeHistoryChannelId: String? = null

    private val _recordings = MutableStateFlow<List<RecordingDto>>(emptyList())
    val recordings: StateFlow<List<RecordingDto>> = _recordings.asStateFlow()

    private val _recordingsLoading = MutableStateFlow(false)
    val recordingsLoading: StateFlow<Boolean> = _recordingsLoading.asStateFlow()

    private val _epgCountries = MutableStateFlow<EpgCountriesResponse?>(null)
    val epgCountries: StateFlow<EpgCountriesResponse?> = _epgCountries.asStateFlow()

    private val _epgGuide = MutableStateFlow<EpgDeckGuideResponse?>(null)
    val epgGuide: StateFlow<EpgDeckGuideResponse?> = _epgGuide.asStateFlow()

    private val _epgLoading = MutableStateFlow(false)
    val epgLoading: StateFlow<Boolean> = _epgLoading.asStateFlow()

    private val _epgRefreshing = MutableStateFlow(false)
    val epgRefreshing: StateFlow<Boolean> = _epgRefreshing.asStateFlow()

    private val _epgError = MutableStateFlow<String?>(null)
    val epgError: StateFlow<String?> = _epgError.asStateFlow()

    private var epgLoadJob: Job? = null

    private val vodLoadSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val _vodError = MutableStateFlow<String?>(null)
    val vodError: StateFlow<String?> = _vodError.asStateFlow()
    private var vodJob: Job? = null
    private var vodOffset = 0
    private var vodCountryUsed: String? = null

    private val maxTvZapQueue: Int
        get() = if (it.casatv.tv.CasaTvApplication.isLowRamDevice(getApplication())) 2000 else 4000

    private var zapOffset = 0
    private var zapCountryCode: String? = null
    private var zapMoreJob: Job? = null

    private val _mixChannels = MutableStateFlow<List<Channel>>(emptyList())
    val mixChannels: StateFlow<List<Channel>> = _mixChannels.asStateFlow()

    private val _mixLoading = MutableStateFlow(false)
    val mixLoading: StateFlow<Boolean> = _mixLoading.asStateFlow()

    private val _showMixRegionPicker = MutableStateFlow(false)
    val showMixRegionPicker: StateFlow<Boolean> = _showMixRegionPicker.asStateFlow()

    private val _selectedMixRegions = MutableStateFlow(setOf(MixRegion.ALL_WORLD))
    val selectedMixRegions: StateFlow<Set<MixRegion>> = _selectedMixRegions.asStateFlow()

    private val _selectedMixLanguages = MutableStateFlow<Set<String>>(emptySet())
    val selectedMixLanguages: StateFlow<Set<String>> = _selectedMixLanguages.asStateFlow()

    private val _selectedMixGenres = MutableStateFlow<Set<String>>(emptySet())
    val selectedMixGenres: StateFlow<Set<String>> = _selectedMixGenres.asStateFlow()

    @Volatile
    private var indexedMixEntries: List<IndexedMixChannel> = emptyList()
    private val _mixPickerStats = MutableStateFlow(MixPickerStats())
    val mixPickerStats: StateFlow<MixPickerStats> = _mixPickerStats.asStateFlow()
    private var mixStatsJob: Job? = null

    private val mixHistory = mutableListOf<Channel>()
    private var mixIndex: Int = -1
    private val recentMixPlayedIds = java.util.Collections.synchronizedSet(linkedSetOf<String>())
    private val deadMixChannelIds = java.util.Collections.synchronizedSet(linkedSetOf<String>())
    private val runtimeAudioOnlyMixIds = java.util.Collections.synchronizedSet(linkedSetOf<String>())
    private val verifiedMixQueueLock = Any()
    private val verifiedMixQueue = ArrayDeque<Channel>()
    @Volatile
    private var lastPrewarmedMixId: String? = null
    private var mixPreloadJob: Job? = null

    private fun recordMixPlayed(channelId: String) {
        val clean = channelId.trim()
        if (clean.isEmpty()) return
        synchronized(recentMixPlayedIds) {
            recentMixPlayedIds.remove(clean)
            recentMixPlayedIds.add(clean)
            while (recentMixPlayedIds.size > 250) {
                val eldest = recentMixPlayedIds.firstOrNull() ?: break
                recentMixPlayedIds.remove(eldest)
            }
        }
    }

    private fun buildMixExcludeIds(currentId: String? = null, includeQueued: Boolean = true): Set<String> = buildSet {
        synchronized(mixHistory) { mixHistory.takeLast(120).forEach { add(it.id) } }
        synchronized(recentMixPlayedIds) { recentMixPlayedIds.toList().takeLast(120).forEach { add(it) } }
        if (includeQueued) {
            synchronized(verifiedMixQueueLock) { verifiedMixQueue.forEach { add(it.id) } }
        }
        synchronized(deadMixChannelIds) { deadMixChannelIds.toList().takeLast(80).forEach { add(it) } }
        if (!currentId.isNullOrBlank()) add(currentId)
    }
    private var mixPoolJob: Job? = null

    private fun clearVerifiedMixQueue(cancelJob: Boolean = true) {
        if (cancelJob) {
            mixPreloadJob?.cancel()
            mixPreloadJob = null
        }
        synchronized(verifiedMixQueueLock) {
            verifiedMixQueue.clear()
        }
        lastPrewarmedMixId = null
    }

    private fun hasVerifiedMixHead(): Boolean = synchronized(verifiedMixQueueLock) {
        verifiedMixQueue.isNotEmpty()
    }

    private fun verifiedMixSize(): Int = synchronized(verifiedMixQueueLock) {
        verifiedMixQueue.size
    }

    private fun prewarmMixHead() {
        if (!_serverRelayEnabled.value) return
        val head = synchronized(verifiedMixQueueLock) { verifiedMixQueue.firstOrNull() } ?: return
        if (head.id == lastPrewarmedMixId) return
        lastPrewarmedMixId = head.id
        viewModelScope.launch(Dispatchers.IO) {
            api.prewarmLiveRelay(head.id, head.name, head.streamUrl)
        }
    }

    private fun isPlayableMixLiveUrl(raw: String): Boolean {
        if (!isHttpUrl(raw)) return false
        val low = raw.trim().lowercase()
        val path = low.substringBefore('?')
        return !path.endsWith(".mp4") &&
            !path.endsWith(".mkv") &&
            !path.endsWith(".avi") &&
            !path.endsWith(".mov") &&
            !path.endsWith(".m4v") &&
            !path.endsWith(".jpg") &&
            !path.endsWith(".jpeg") &&
            !path.endsWith(".png") &&
            !path.endsWith(".webp") &&
            !low.contains("/movie/") &&
            !low.contains("/series/")
    }

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<GlobalSearchResult>>(emptyList())
    val searchResults: StateFlow<List<GlobalSearchResult>> = _searchResults.asStateFlow()

    private val _searchLoading = MutableStateFlow(false)
    val searchLoading: StateFlow<Boolean> = _searchLoading.asStateFlow()

    private var searchJob: Job? = null
    private var searchRequestSeq: Long = 0L

    fun searchGlobalChannels(query: String) {
        _searchQuery.value = query
        searchScrollIndex = 0
        searchScrollOffset = 0
        val reqId = ++searchRequestSeq
        searchJob?.cancel()
        if (query.isBlank()) {
            _searchResults.value = emptyList()
            _searchLoading.value = false
            return
        }
        _searchLoading.value = true
        searchJob = viewModelScope.launch {
            delay(280)
            if (reqId != searchRequestSeq) return@launch
            try {
                val q = query.trim()
                val srv = _serverUrl.value
                val page = if (!srv.isNullOrBlank()) {
                    api.use(srv)
                    api.channels(
                        country = null,
                        query = q,
                        limit = 200,
                        sort = "number",
                    )
                } else {
                    null
                }
                if (reqId != searchRequestSeq) return@launch
                val channelResults = if (page != null && page.items.isNotEmpty()) {
                    page.items.map { GlobalSearchResult.ChannelResult(it) }
                } else {
                    offlineCache.getChannels(query = q).map { GlobalSearchResult.ChannelResult(it) }
                }
                if (reqId != searchRequestSeq) return@launch
                _searchResults.value = channelResults
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (reqId == searchRequestSeq) {
                    val q = query.trim()
                    _searchResults.value = offlineCache.getChannels(query = q).map { GlobalSearchResult.ChannelResult(it) }
                }
            } finally {
                if (reqId == searchRequestSeq) {
                    _searchLoading.value = false
                }
            }
        }
    }

    fun clearSearch() {
        searchRequestSeq++
        searchJob?.cancel()
        searchScrollIndex = 0
        searchScrollOffset = 0
        _searchQuery.value = ""
        _searchResults.value = emptyList()
        _searchLoading.value = false
    }

    private val _playback = MutableStateFlow<PlaybackSession?>(null)
    val playback: StateFlow<PlaybackSession?> = _playback.asStateFlow()

    private val _deckSection = MutableStateFlow("HOME")
    val deckSection: StateFlow<String> = _deckSection.asStateFlow()

    fun setDeckSection(name: String) {
        _deckSection.value = name
    }

    private val _lastPlayedChannelId = MutableStateFlow<String?>(null)
    val lastPlayedChannelId: StateFlow<String?> = _lastPlayedChannelId.asStateFlow()

    private val _lastVodFocusId = MutableStateFlow<String?>(null)
    val lastVodFocusId: StateFlow<String?> = _lastVodFocusId.asStateFlow()

    var channelsScrollIndex: Int = 0
    var channelsScrollOffset: Int = 0
    var deckSelectedChannelId: String? = null
    var vodScrollIndex: Int = 0
    var vodScrollOffset: Int = 0
    var vodMoviesScrollIndex: Int = 0
    var vodMoviesScrollOffset: Int = 0
    var vodSeriesScrollIndex: Int = 0
    var vodSeriesScrollOffset: Int = 0
    var discoveryScrollIndex: Int = 0
    var discoveryScrollOffset: Int = 0
    var discoverySelectedId: String? = null
    var favoritesScrollIndex: Int = 0
    var favoritesScrollOffset: Int = 0
    var favoritesSelectedId: String? = null
    var searchScrollIndex: Int = 0
    var searchScrollOffset: Int = 0
    var deckPendingFocusRestore: Boolean = false

    private val _aspectRatioMode = MutableStateFlow(
        prefs.getInt(KEY_ASPECT_RATIO_MODE, androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT)
    )
    val aspectRatioMode: StateFlow<Int> = _aspectRatioMode.asStateFlow()

    fun setAspectRatioMode(mode: Int) {
        _aspectRatioMode.value = mode
        prefs.edit().putInt(KEY_ASPECT_RATIO_MODE, mode).apply()
    }

    private val _multiTvSync = MutableStateFlow(prefs.getBoolean(KEY_MULTI_TV_SYNC, true))
    val multiTvSync: StateFlow<Boolean> = _multiTvSync.asStateFlow()

    fun setMultiTvSync(enabled: Boolean) {
        _multiTvSync.value = enabled
        prefs.edit().putBoolean(KEY_MULTI_TV_SYNC, enabled).apply()
    }

    private val _liveSafetyBufferEnabled = MutableStateFlow(prefs.getBoolean(KEY_LIVE_SAFETY_BUFFER, true))
    val liveSafetyBufferEnabled: StateFlow<Boolean> = _liveSafetyBufferEnabled.asStateFlow()

    fun setLiveSafetyBufferEnabled(enabled: Boolean) {
        _liveSafetyBufferEnabled.value = enabled
        prefs.edit().putBoolean(KEY_LIVE_SAFETY_BUFFER, enabled).apply()
    }

    private val _mixIncludeAudioOnly = MutableStateFlow(prefs.getBoolean(KEY_MIX_INCLUDE_AUDIO_ONLY, false))
    val mixIncludeAudioOnly: StateFlow<Boolean> = _mixIncludeAudioOnly.asStateFlow()

    fun setMixIncludeAudioOnly(enabled: Boolean) {
        if (_mixIncludeAudioOnly.value == enabled) return
        _mixIncludeAudioOnly.value = enabled
        prefs.edit().putBoolean(KEY_MIX_INCLUDE_AUDIO_ONLY, enabled).apply()
        cachedMixSourceRef = null
        cachedMixIncludeAudioOnly = null
        clearVerifiedMixQueue()
        recomputeMixPickerStats()
        if (_playback.value?.isMixMode == true) {
            preverifyNextMixChannel()
        }
    }

    private val _showRemoteHintsBanner = MutableStateFlow(prefs.getBoolean(KEY_SHOW_REMOTE_HINTS_BANNER, true))
    val showRemoteHintsBanner: StateFlow<Boolean> = _showRemoteHintsBanner.asStateFlow()

    fun setShowRemoteHintsBanner(enabled: Boolean) {
        _showRemoteHintsBanner.value = enabled
        prefs.edit().putBoolean(KEY_SHOW_REMOTE_HINTS_BANNER, enabled).apply()
    }

    private val _themeMode = MutableStateFlow(prefs.getString(KEY_THEME_MODE, "light") ?: "light")
    val themeMode: StateFlow<String> = _themeMode.asStateFlow()

    fun setThemeMode(mode: String) {
        val normalized = if (mode.equals("dark", ignoreCase = true)) "dark" else "light"
        _themeMode.value = normalized
        prefs.edit().putString(KEY_THEME_MODE, normalized).apply()
    }

    private val _subColorHex = MutableStateFlow(prefs.getString(KEY_SUB_COLOR, "#FFFFFF") ?: "#FFFFFF")
    val subColorHex: StateFlow<String> = _subColorHex.asStateFlow()

    private val _subBgAlpha = MutableStateFlow(prefs.getFloat(KEY_SUB_BG_ALPHA, 0.7f).coerceIn(0f, 1f))
    val subBgAlpha: StateFlow<Float> = _subBgAlpha.asStateFlow()

    private val _subSizeScale = MutableStateFlow(prefs.getFloat(KEY_SUB_SIZE_SCALE, 1f).coerceIn(0.75f, 1.75f))
    val subSizeScale: StateFlow<Float> = _subSizeScale.asStateFlow()

    fun setSubtitleColor(hex: String) {
        _subColorHex.value = hex
        prefs.edit().putString(KEY_SUB_COLOR, hex).apply()
    }

    fun setSubtitleBgAlpha(alpha: Float) {
        val bounded = alpha.coerceIn(0f, 1f)
        _subBgAlpha.value = bounded
        prefs.edit().putFloat(KEY_SUB_BG_ALPHA, bounded).apply()
    }

    fun setSubtitleSizeScale(scale: Float) {
        val bounded = scale.coerceIn(0.75f, 1.75f)
        _subSizeScale.value = bounded
        prefs.edit().putFloat(KEY_SUB_SIZE_SCALE, bounded).apply()
    }

    private val _timeshiftMaxHours = MutableStateFlow(
        prefs.getInt(KEY_TIMESHIFT_MAX_HOURS, 2).coerceIn(1, 12),
    )
    val timeshiftMaxHours: StateFlow<Int> = _timeshiftMaxHours.asStateFlow()

    fun setTimeshiftMaxHours(hours: Int) {
        val bounded = hours.coerceIn(1, 12)
        _timeshiftMaxHours.value = bounded
        prefs.edit().putInt(KEY_TIMESHIFT_MAX_HOURS, bounded).apply()
        viewModelScope.launch {
            api.updateTimeshiftMaxHours(bounded)
        }
    }

    suspend fun startTimeshift(channel: Channel, streamUrl: String): Result<it.casatv.tv.data.TimeshiftSessionDto> =
        runCatching {
            api.startTimeshift(
                channelId = channel.id,
                channelName = channel.name,
                streamUrl = streamUrl,
                maxHours = _timeshiftMaxHours.value,
            )
        }

    suspend fun pollTimeshiftStatus(sessionId: String): it.casatv.tv.data.TimeshiftSessionDto? =
        api.timeshiftStatus(sessionId)

    suspend fun checkPendingTimeshift(channelId: String): it.casatv.tv.data.TimeshiftSessionDto? =
        api.pendingTimeshift(channelId)

    fun deleteTimeshiftAsync(sessionId: String) {
        if (sessionId.isBlank()) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { api.deleteTimeshift(sessionId) }
        }
    }

    fun resolveServerMediaUrl(pathOrUrl: String): String =
        api.resolveUrl(pathOrUrl)

    private val _serverRelayEnabled = MutableStateFlow(false)
    val serverRelayEnabled: StateFlow<Boolean> = _serverRelayEnabled.asStateFlow()

    private fun applyServerConfig(serverConfig: ServerConfig) {
        _config.value = serverConfig
        if (serverConfig.timeshiftMaxHours in 1..12) {
            _timeshiftMaxHours.value = serverConfig.timeshiftMaxHours
            prefs.edit().putInt(KEY_TIMESHIFT_MAX_HOURS, serverConfig.timeshiftMaxHours).apply()
        }
        _serverRelayEnabled.value = serverConfig.serverRelayEnabled
        prefs.edit().putBoolean(KEY_SERVER_RELAY_ENABLED, serverConfig.serverRelayEnabled).apply()
        val dynamicTop = serverConfig.topCountries
            .mapNotNull { normalizeCountryCode(it) }
            .ifEmpty {
                listOfNotNull(
                    normalizeCountryCode(serverConfig.defaultCountry),
                    "IT",
                    "US",
                    "ES",
                    "GB",
                )
            }
            .distinct()
            .take(4)
        _topTvCountries.value = dynamicTop
    }

    fun setServerRelayEnabled(enabled: Boolean) {
        _serverRelayEnabled.value = enabled
        prefs.edit().putBoolean(KEY_SERVER_RELAY_ENABLED, enabled).apply()
        viewModelScope.launch {
            api.updateServerRelayEnabled(enabled)
        }
    }

    suspend fun tuneLiveRelay(
        channel: Channel,
        streamUrl: String,
        pinSource: Boolean = false,
    ): it.casatv.tv.data.LiveRelayTuneResponse? =
        api.tuneLiveRelay(
            channelId = channel.id,
            channelName = channel.name,
            streamUrl = streamUrl,
            pinSource = pinSource,
        )

    fun releaseLiveRelayAsync(channelId: String? = null) {
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            api.releaseLiveRelay(channelId)
        }
    }

    private var consecutiveHealthFailures = 0

    fun clearSyncPlaybackAsync() {
        viewModelScope.launch {
            runCatching { syncPlayback("", false, 0L, 0L) }
        }
    }

    suspend fun syncPlayback(
        channelId: String,
        isLive: Boolean,
        positionMs: Long,
        liveOffsetMs: Long,
        segmentSeq: Long = 0L,
        segmentOffsetMs: Long = 0L,
        segmentDurationMs: Long = 0L,
    ): SyncStateResponse = api.syncPlayback(
        channelId = channelId,
        isLive = isLive,
        positionMs = positionMs,
        liveOffsetMs = liveOffsetMs,
        segmentSeq = segmentSeq,
        segmentOffsetMs = segmentOffsetMs,
        segmentDurationMs = segmentDurationMs,
    )

    private val _favorites = MutableStateFlow(offlineCache.cachedData.favorites)
    val favorites: StateFlow<List<Channel>> = _favorites.asStateFlow()

    private val _favoritesLoading = MutableStateFlow(false)
    val favoritesLoading: StateFlow<Boolean> = _favoritesLoading.asStateFlow()

    private val _favoritesError = MutableStateFlow<String?>(null)
    val favoritesError: StateFlow<String?> = _favoritesError.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val localM3uHttpClient by lazy { OkHttpClient() }
    private val favoriteBusy = mutableSetOf<String>()
    private var connectJob: Job? = null
    private var favoritesJob: Job? = null
    private var systemJob: Job? = null
    private var zapJob: Job? = null

    private val language: String
        get() = _activeProfile.value?.language ?: "it"

    init {
        val deviceName = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}".trim()
        api.deviceId = deviceId
        api.deviceName = deviceName
        api.devicePlatform = "Android TV ${android.os.Build.VERSION.RELEASE}"
        api.setPlayback(Presence.playbackState, Presence.playbackChannel)

        val saved = _serverUrl.value
        startDiscovery()
        if (saved != null) {
            connect(saved, automatic = true)
        } else {
            viewModelScope.launch {
                delay(2800L)
                _startupPreloadReady.value = true
            }
        }
        checkForUpdates(silent = true)

        // Autonomous server connection: automatically connect to discovered server without user action
        viewModelScope.launch {
            discoveredServers.collect { servers ->
                if (!serverConnectedLive && !_connecting.value && servers.isNotEmpty()) {
                    val savedTarget = _serverUrl.value
                    val target = servers.firstOrNull { it.url == savedTarget } ?: servers.first()
                    android.util.Log.i("CasaTV", "Selezione autonoma server: ${target.name} (${target.url})")
                    connect(target.url, automatic = true)
                }
            }
        }
    }

    fun startDiscovery() {
        if (!serverConnectedLive) discovery.start()
    }

    fun stopDiscovery() = discovery.stop()

    fun refreshDiscovery() {
        discovery.stop()
        discovery.start()
    }

    fun changeServer(url: String) {
        connect(url, automatic = false)
    }

    fun connect(input: String, automatic: Boolean = false) {
        if (_connecting.value) return
        val normalized = try {
            CasaApi.normalizeBaseUrl(input)
        } catch (error: Exception) {
            _connectionError.value = error.message
                ?: localize(language, "Indirizzo non valido", "Invalid address", "Dirección no válida")
            return
        }

        val previousUrl = _serverUrl.value
        val previousProfileId = _activeProfile.value?.id
        _connecting.value = true
        _connectionError.value = null
        connectJob?.cancel()
        connectJob = viewModelScope.launch {
            try {
                val health = api.health(normalized)
                if (!health.ok) throw IllegalStateException("Server is not responding")
                api.use(normalized)
                api.useProfile(null)
                val profileResponse = api.profiles()
                val sortedProfiles = sortProfiles(profileResponse.profiles)
                _profiles.value = sortedProfiles
                _profileAvatars.value = profileResponse.avatars.ifEmpty { DEFAULT_AVATARS }
                _profileLanguages.value =
                    profileResponse.languages.ifEmpty { DEFAULT_LANGUAGES }

                val savedId = prefs.getString(KEY_PROFILE_ID, null)
                val selected = sortedProfiles.firstOrNull { it.id == savedId }
                    ?: sortedProfiles.firstOrNull()
                if (selected != null) {
                    api.useProfile(selected.id)
                    // Re-read the profiles with the active profile header so the
                    // country names on the gate match the selected UI language.
                    runCatching { api.profiles() }.onSuccess { localized ->
                        _profiles.value = sortProfiles(localized.profiles)
                        _profileAvatars.value = localized.avatars.ifEmpty { DEFAULT_AVATARS }
                        _profileLanguages.value =
                            localized.languages.ifEmpty { DEFAULT_LANGUAGES }
                    }
                }
                val serverConfig = api.config(normalized)
                applyServerConfig(serverConfig)
                _serverUrl.value = normalized
                it.casatv.tv.ui.components.AvatarServerConfig.serverBaseUrl = normalized
                _isServerDisconnected.value = false
                serverConnectedLive = true
                prefs.edit().putString(KEY_SERVER_URL, normalized).apply()
                discovery.stop()
                if (selected != null) {
                    _activeProfile.value = serverConfig.activeProfile ?: selected
                    val country = preferredTvCountry(selected)
                    _tvCountry.value = country
                    loadZapQueue(country)
                    loadFavorites()
                }
                // Update persistent offline cache with freshly received server metadata
                viewModelScope.launch(Dispatchers.IO) {
                    offlineCache.update(
                        config = serverConfig,
                        serverUrls = serverConfig.urls,
                        profiles = sortProfiles(profileResponse.profiles),
                        activeProfileId = selected?.id,
                        primaryServerUrl = normalized,
                    )
                }
                // Always enter user selection page on app startup
                if (!profileSelectedByUser) {
                    _profileGate.value = true
                }
                prefs.edit()
                    .putString(KEY_LANGUAGE, _activeProfile.value?.language ?: "it")
                    .apply()
                startSystemPolling()
                checkForUpdates()
                _startupPreloadReady.value = true
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (offlineCache.hasValidCache()) {
                    android.util.Log.w("CasaTV", "Server non raggiungibile, attivazione flussi memorizzati offline")
                    val cached = offlineCache.cachedData
                    val fallbackConfig = cached.config ?: ServerConfig(name = "CasaTV (Offline)", baseUrl = normalized)
                    _config.value = fallbackConfig
                    val sortedCached = sortProfiles(cached.profiles)
                    _profiles.value = sortedCached
                    val savedId = prefs.getString(KEY_PROFILE_ID, null) ?: cached.activeProfileId
                    val selected = sortedCached.firstOrNull { it.id == savedId }
                        ?: sortedCached.firstOrNull()
                    _activeProfile.value = selected
                    if (!profileSelectedByUser) {
                        _profileGate.value = true
                    }
                    val country = selected?.let { preferredTvCountry(it) }.orEmpty()
                    _tvCountry.value = country
                    _serverUrl.value = normalized
                it.casatv.tv.ui.components.AvatarServerConfig.serverBaseUrl = normalized
                    _isServerDisconnected.value = true
                    serverConnectedLive = false
                    api.useProfile(selected?.id ?: previousProfileId)
                    _connectionError.value = null

                    if (cached.channels.isNotEmpty()) {
                        _zapQueue.value = cached.channels
                        _tvInitialized.value = true
                    }
                    if (cached.favorites.isNotEmpty()) {
                        _favorites.value = cached.favorites
                    }

                    startReconnectionPoll()
                    discovery.start()
                } else {
                    if (previousUrl != null) {
                        api.use(previousUrl)
                        api.useProfile(previousProfileId)
                    }
                    _isServerDisconnected.value = true
                    _connectionError.value = null
                    startReconnectionPoll()
                    discovery.start()
                }
            } finally {
                _connecting.value = false
                _startupPreloadReady.value = true
            }
        }
    }


    fun startReconnectionPoll() {
        if (reconnectJob?.isActive == true) return
        discovery.start()
        reconnectJob = viewModelScope.launch {
            var attempt = 0
            while (isActive && _isServerDisconnected.value) {
                attempt++
                delay(if (attempt <= 3) 4_000L else 10_000L)
                if (!_isServerDisconnected.value) break

                val primary = _serverUrl.value ?: offlineCache.cachedData.primaryServerUrl
                val candidates = LinkedHashSet<String>()
                discoveredServers.value.mapNotNullTo(candidates) { it.url.takeIf { u -> u.isNotBlank() } }
                if (primary.isNotBlank()) candidates.add(primary)
                candidates.add("http://casatv.local:8787")
                offlineCache.cachedData.serverUrls
                    .mapNotNull { it.url.takeIf { u -> u.isNotBlank() } }
                    .forEach { candidates.add(it) }

                var reconnectedUrl: String? = null
                for (candidate in candidates) {
                    try {
                        val h = api.health(candidate)
                        if (h.ok) {
                            reconnectedUrl = candidate
                            break
                        }
                    } catch (_: Exception) {}
                }

                if (reconnectedUrl != null) {
                    android.util.Log.i("CasaTV", "Server ricollegato con successo: $reconnectedUrl")
                    api.use(reconnectedUrl)
                    val targetProfileId = _activeProfile.value?.id
                        ?: prefs.getString(KEY_PROFILE_ID, null)
                        ?: offlineCache.cachedData.activeProfileId
                    api.useProfile(targetProfileId)
                    _serverUrl.value = reconnectedUrl
                    it.casatv.tv.ui.components.AvatarServerConfig.serverBaseUrl = reconnectedUrl
                    prefs.edit().putString(KEY_SERVER_URL, reconnectedUrl).apply()
                    serverConnectedLive = true
                    _isServerDisconnected.value = false
                    discovery.stop()
                    try {
                        val refreshedProfiles = api.profiles()
                        val sorted = sortProfiles(refreshedProfiles.profiles)
                        if (sorted.isNotEmpty()) {
                            _profiles.value = sorted
                        }
                        val newConfig = api.config(reconnectedUrl)
                        applyServerConfig(newConfig)
                        val resolvedProfile = newConfig.activeProfile
                            ?: targetProfileId?.let { id -> sorted.firstOrNull { it.id == id } }
                        if (resolvedProfile != null && resolvedProfile.id != "guest") {
                            _activeProfile.value = resolvedProfile
                            prefs.edit().putString(KEY_PROFILE_ID, resolvedProfile.id).apply()
                        }
                        offlineCache.update(config = newConfig, serverUrls = newConfig.urls, primaryServerUrl = reconnectedUrl)
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                    }
                    loadZapQueue()
                    loadFavorites(showLoading = false)
                    showMessage(
                        localize(
                            language,
                            "Server ricollegato",
                            "Server reconnected",
                            "Servidor reconectado",
                        ),
                    )
                    break
                }
            }
        }
    }

    fun onAppResumed() {
        val url = _serverUrl.value
        if (url.isNullOrBlank()) {
            discovery.start()
            return
        }
        if (_isServerDisconnected.value || _config.value == null) {
            discovery.start()
            startReconnectionPoll()
            if (!_connecting.value && _config.value == null) {
                connect(url, automatic = true)
            }
        } else if (_zapQueue.value.isEmpty() && !_tvLoading.value) {
            loadZapQueue()
        }
    }

    fun retryChannelsOrReconnect() {
        _tvError.value = null
        val saved = _serverUrl.value
        if (_config.value == null || _isServerDisconnected.value) {
            serverConnectedLive = false
            _isServerDisconnected.value = true
            discovery.stop()
            discovery.start()
            startReconnectionPoll()
            if (saved != null && !_connecting.value) {
                connect(saved, automatic = true)
            } else {
                _tvLoading.value = false
            }
        } else {
            _tvInitialized.value = false
            loadZapQueue()
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        reconnectJob?.cancel()
        reconnectJob = null
        profileJob?.cancel()
        favoritesJob?.cancel()
        searchJob?.cancel()
        zapJob?.cancel()
        prefetchJob?.cancel()
        markJob?.cancel()
        mixStatsJob?.cancel()
        systemJob?.cancel()
        discovery.stop()
        serverConnectedLive = false
        profileSelectedByUser = false
        CasaTvService.stop(getApplication())
        Presence.idle()
        api.setPlayback("idle")
        _system.value = null
        _resourceAlert.value = null
        lastAlertSignature = null
        api.useProfile(null)
        prefs.edit().remove(KEY_SERVER_URL).apply()
        _serverUrl.value = null
        _config.value = null
        _connectionError.value = null
        _connecting.value = false
        _isServerDisconnected.value = false
        _profiles.value = emptyList()
        _activeProfile.value = null
        _profileGate.value = false
        _profileBusy.value = false
        _tvCountry.value = null
        _zapQueue.value = emptyList()
        _tvLoading.value = false
        _tvError.value = null
        _tvFallback.value = false
        _tvInitialized.value = false
        _playback.value = null
        resetMixState(clearPool = true)
        _favorites.value = emptyList()
        _favoritesError.value = null
    }

    fun selectProfile(profile: Profile) {
        if (_profileBusy.value) return
        val previousProfile = _activeProfile.value
        val wasGuest = previousProfile?.id == "guest" || prefs.getString(KEY_PROFILE_ID, null) == "guest"
        profileSelectedByUser = true
        _profileBusy.value = true
        zapJob?.cancel()
        zapMoreJob?.cancel()
        zapMoreJob = null
        zapOffset = 0
        zapCountryCode = null
        _zapQueue.value = emptyList()
        _tvTotal.value = 0
        _tvHasMore.value = false
        _tvLoadingMore.value = false
        _tvError.value = null
        _tvLoading.value = true
        _savedProfileId.value = profile.id
        prefs.edit().putString(KEY_PROFILE_ID, profile.id).apply()
        _activeProfile.value = profile
        _profileGate.value = false
        profileJob?.cancel()
        profileJob = viewModelScope.launch {
            try {
                if (profile.id == "guest" || wasGuest) {
                    api.clearGuestProfile()
                }
                activateProfile(profile, rollbackProfileId = previousProfile?.id)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                if (previousProfile != null) {
                    api.useProfile(previousProfile.id)
                    _activeProfile.value = previousProfile
                    _savedProfileId.value = previousProfile.id
                    prefs.edit().putString(KEY_PROFILE_ID, previousProfile.id).apply()
                }
                showMessage(humanError(error))
            } finally {
                _profileBusy.value = false
            }
        }
    }

    fun cancelProfileSelection() {
        profileJob?.cancel()
        _profileBusy.value = false
        if (_activeProfile.value != null) {
            _profileGate.value = false
        }
    }

    fun switchProfile() {
        _playback.value = null
        _profileGate.value = true
    }

    fun canCloseProfileGate(): Boolean = _activeProfile.value != null && profileSelectedByUser

    fun closeProfileGate() {
        if (_activeProfile.value != null && profileSelectedByUser) _profileGate.value = false
    }

    private fun replaceProfileInState(updated: Profile) {
        _profiles.value = sortProfiles(_profiles.value.map { if (it.id == updated.id) updated else it })
        if (_activeProfile.value?.id == updated.id) {
            _activeProfile.value = updated
        }
    }

    fun verifyProfilePin(
        profileId: String,
        pin: String,
        onResult: (Boolean, String?) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val ok = api.verifyProfilePin(profileId, pin)
                if (ok) {
                    onResult(true, null)
                } else {
                    val lang = _activeProfile.value?.language ?: "it"
                    onResult(
                        false,
                        localize(lang, "PIN errato. Riprova.", "Incorrect PIN. Try again.", "PIN incorrecto. Inténtalo de nuevo."),
                    )
                }
            } catch (error: Exception) {
                onResult(false, humanError(error))
            }
        }
    }

    fun setProfilePin(
        profileId: String,
        newPin: String,
        currentPin: String = "",
        onResult: (Boolean, String?) -> Unit,
    ) {
        viewModelScope.launch {
            try {
                val updated = api.setProfilePin(profileId, newPin, currentPin)
                replaceProfileInState(updated)
                val msg = if (newPin.isBlank()) {
                    localize(updated.language, "PIN profilo rimosso", "Profile PIN removed", "PIN del perfil eliminado")
                } else {
                    localize(updated.language, "PIN profilo salvato", "Profile PIN saved", "PIN del perfil guardado")
                }
                showMessage(msg)
                onResult(true, null)
            } catch (error: Exception) {
                onResult(false, humanError(error))
            }
        }
    }

    fun dismissProfilePinPrompt(
        profileId: String,
        onDone: () -> Unit = {},
    ) {
        val current = _profiles.value.firstOrNull { it.id == profileId }
        if (current != null) {
            replaceProfileInState(current.copy(pinPromptDismissed = true))
        }
        viewModelScope.launch {
            runCatching {
                val updated = api.dismissProfilePinPrompt(profileId)
                replaceProfileInState(updated)
            }
            onDone()
        }
    }

    fun createProfile(
        name: String,
        avatar: String,
        language: String,
        country: String,
        onComplete: (Boolean) -> Unit,
    ) {
        saveProfile(null, name, avatar, language, country, onComplete)
    }

    fun updateProfile(
        profile: Profile,
        name: String,
        avatar: String,
        language: String,
        country: String,
        onComplete: (Boolean) -> Unit,
    ) {
        saveProfile(profile, name, avatar, language, country, onComplete)
    }

    private fun saveProfile(
        existing: Profile?,
        name: String,
        avatar: String,
        language: String,
        country: String,
        onComplete: (Boolean) -> Unit,
    ) {
        if (_profileBusy.value) return
        viewModelScope.launch {
            _profileBusy.value = true
            try {
                val saved = if (existing == null) {
                    api.createProfile(name, avatar, language, country)
                } else {
                    api.updateProfile(existing.id, name, avatar, language, country)
                }
                val refreshed = api.profiles()
                _profiles.value = sortProfiles(refreshed.profiles)
                _profileAvatars.value = refreshed.avatars.ifEmpty { DEFAULT_AVATARS }
                _profileLanguages.value = refreshed.languages.ifEmpty { DEFAULT_LANGUAGES }
                val wasActive = existing == null || existing.id == _activeProfile.value?.id
                if (existing != null && existing.country != saved.country) {
                    prefs.edit().remove(tvCountryKey(saved.id)).apply()
                }
                if (wasActive) {
                    activateProfile(saved)
                }
                showMessage(
                    localize(
                        saved.language,
                        if (existing == null) "Profilo creato" else "Profilo aggiornato",
                        if (existing == null) "Profile created" else "Profile updated",
                        if (existing == null) "Perfil creado" else "Perfil actualizado",
                    ),
                )
                onComplete(true)
            } catch (error: Exception) {
                showMessage(humanError(error))
                onComplete(false)
            } finally {
                _profileBusy.value = false
            }
        }
    }

    fun deleteProfile(profile: Profile, onComplete: (Boolean) -> Unit) {
        if (_profileBusy.value) return
        viewModelScope.launch {
            _profileBusy.value = true
            try {
                api.deleteProfile(profile.id)
                prefs.edit().remove(tvCountryKey(profile.id)).apply()
                val refreshed = api.profiles()
                _profiles.value = sortProfiles(refreshed.profiles)
                if (_activeProfile.value?.id == profile.id) {
                    val next = refreshed.profiles.firstOrNull()
                    if (next != null) {
                        activateProfile(next)
                    } else {
                        _activeProfile.value = null
                        _profileGate.value = true
                    }
                }
                showMessage(localize(language, "Profilo eliminato", "Profile deleted", "Perfil eliminado"))
                onComplete(true)
            } catch (error: Exception) {
                showMessage(humanError(error))
                onComplete(false)
            } finally {
                _profileBusy.value = false
            }
        }
    }

    private suspend fun activateProfile(profile: Profile, rollbackProfileId: String? = _activeProfile.value?.id) {
        api.useProfile(profile.id)
        val serverConfig = try {
            api.config()
        } catch (error: Exception) {
            api.useProfile(rollbackProfileId)
            throw error
        }
        favoritesJob?.cancel()
        searchJob?.cancel()
        zapJob?.cancel()
        applyServerConfig(serverConfig)
        _activeProfile.value = serverConfig.activeProfile ?: profile
        prefs.edit().putString(KEY_PROFILE_ID, profile.id).apply()
        runCatching { api.profiles() }.onSuccess { refreshed ->
            _profiles.value = sortProfiles(refreshed.profiles)
            _profileAvatars.value = refreshed.avatars.ifEmpty { DEFAULT_AVATARS }
            _profileLanguages.value = refreshed.languages.ifEmpty { DEFAULT_LANGUAGES }
            refreshed.profiles.firstOrNull { it.id == profile.id }?.let {
                _activeProfile.value = it
            }
        }
        val active = _activeProfile.value ?: profile
        _savedProfileId.value = active.id
        prefs.edit()
            .putString(KEY_PROFILE_ID, active.id)
            .putString(KEY_LANGUAGE, active.language)
            .apply()
        Presence.profileName = active.name
        Presence.idle()
        api.setPlayback("idle")

        val country = preferredTvCountry(profile)
        _tvCountry.value = country
        _profileGate.value = false
        _playback.value = null
        resetMixState(clearPool = true)
        zapMoreJob?.cancel()
        zapMoreJob = null
        zapOffset = 0
        zapCountryCode = null
        _tvTotal.value = 0
        _tvHasMore.value = false
        _tvLoadingMore.value = false
        _zapQueue.value = emptyList()
        _tvLoading.value = true
        _tvError.value = null
        _tvFallback.value = false
        _tvInitialized.value = false
        _favorites.value = emptyList()
        _favoritesError.value = null
        loadZapQueue(country)
        loadFavorites()
    }

    private fun preferredTvCountry(profile: Profile): String {
        val saved = prefs.getString(tvCountryKey(profile.id), null)
        return normalizeCountryCode(saved)
            ?: normalizeCountryCode(profile.country)
            ?: "IT"
    }

    fun setTvSortMode(mode: String) {
        val norm = if (mode in setOf("famous", "most_watched", "name")) mode else "famous"
        if (_tvSortMode.value == norm && _zapQueue.value.isNotEmpty()) return
        _tvSortMode.value = norm
        prefs.edit().putString(KEY_TV_SORT_MODE, norm).apply()
        channelsScrollIndex = 0
        channelsScrollOffset = 0
        deckSelectedChannelId = null
        _zapQueue.value = emptyList()
        _tvTotal.value = 0
        _tvHasMore.value = false
        _tvLoading.value = true
        loadZapQueue()
    }

    fun setTvCountry(country: String) {
        val profile = _activeProfile.value ?: return
        val code = normalizeCountryCode(country) ?: return
        _tvCountry.value = code
        channelsScrollIndex = 0
        channelsScrollOffset = 0
        deckSelectedChannelId = null
        _zapQueue.value = emptyList()
        _tvTotal.value = 0
        _tvHasMore.value = false
        _tvLoading.value = true
        prefs.edit().putString(tvCountryKey(profile.id), code).apply()
        loadZapQueue(code)
        if (_vodItems.value.isNotEmpty()) {
            _vodSelectedCategory.value = null
            loadVodCatalog(reset = true)
        }
        val name = countryDisplayName(code)
        showMessage(
            localize(
                profile.language,
                "Modalità TV: canali di $name",
                "TV mode: channels from $name",
                "Modo TV: canales de $name",
            ),
        )
    }

    private fun countryDisplayName(code: String): String = countryName(code, language)

    fun loadDiscovery(source: String = _discoveryFilter.value) {
        if (_serverUrl.value.isNullOrBlank()) return
        viewModelScope.launch {
            _discoveryLoading.value = true
            runCatching { api.getDiscoveryItems(source = source, limit = 120) }
                .onSuccess { res ->
                    _discoveryStatus.value = res.status
                    _discoveryItems.value = res.items
                }
                .onFailure { err ->
                    showMessage("Errore scoperte: ${err.message ?: "rete"}")
                }
            _discoveryLoading.value = false
        }
    }

    fun setDiscoveryFilter(source: String) {
        _discoveryFilter.value = source
        loadDiscovery(source)
    }

    fun triggerDiscoveryScan() {
        viewModelScope.launch {
            runCatching { api.triggerDiscoveryScan() }
                .onSuccess { res ->
                    _discoveryStatus.value = res.status
                    showMessage(
                        if (res.started) "Scansione profonda avviata in background..."
                        else "Scansione già in corso (${res.status.phase})",
                    )
                }
                .onFailure { err ->
                    showMessage("Errore avvio scansione: ${err.message}")
                }
        }
    }

    fun approveDiscoveryItem(item: DiscoveryItem) {
        viewModelScope.launch {
            runCatching { api.approveDiscoveryItem(item.id) }
                .onSuccess { res ->
                    _discoveryStatus.value = res.status
                    _discoveryItems.value = _discoveryItems.value.map {
                        if (it.id == item.id) it.copy(status = "approved") else it
                    }
                    showMessage("Verificato e approvato: ${item.title}")
                }
        }
    }

    fun rejectDiscoveryItem(item: DiscoveryItem) {
        viewModelScope.launch {
            runCatching { api.rejectDiscoveryItem(item.id) }
                .onSuccess { res ->
                    _discoveryStatus.value = res.status
                    _discoveryItems.value = _discoveryItems.value.filterNot { it.id == item.id }
                    showMessage("Scartato: ${item.title}")
                }
        }
    }

    fun playDiscoveryItem(item: DiscoveryItem) {
        val queue = _discoveryItems.value.map { it.toChannel() }
        val target = item.toChannel()
        val preloaded = listOf(
            StreamSource(
                id = item.id,
                url = item.streamUrl,
                quality = item.quality.ifBlank { "HD" },
            ),
        )
        startPlayback(
            channel = target,
            queue = queue,
            preloadedSources = preloaded,
            initialSourceIndex = 0,
            updateVodFocus = false,
        )
    }

    fun loadZapQueue(country: String = _tvCountry.value ?: _activeProfile.value?.country.orEmpty()) {
        if (_config.value == null || _activeProfile.value == null) {
            _tvLoading.value = false
            val saved = _serverUrl.value
            if (!saved.isNullOrBlank()) {
                _isServerDisconnected.value = true
                discovery.start()
                startReconnectionPoll()
            }
            return
        }
        zapJob?.cancel()
        zapMoreJob?.cancel()
        zapMoreJob = null
        zapOffset = 0
        _tvLoadingMore.value = false
        val sortParam = _tvSortMode.value
        val reqCode = normalizeCountryCode(country)
        if (zapCountryCode != reqCode) {
            _zapQueue.value = emptyList()
            _tvTotal.value = 0
            _tvHasMore.value = false
        }
        zapJob = viewModelScope.launch {
            _tvLoading.value = true
            _tvError.value = null
            try {
                val code = normalizeCountryCode(country)
                val pageSize = if (it.casatv.tv.CasaTvApplication.isLowRamDevice(getApplication())) 80 else 120
                val cap = maxTvZapQueue
                var fallback = false
                var effectiveCode: String? = code
                var page = if (code != null) {
                    api.channels(country = code, type = "live", limit = pageSize, offset = 0, sort = sortParam, paginated = true)
                } else {
                    api.channels(type = "live", limit = pageSize, offset = 0, sort = sortParam, paginated = true)
                }

                // A playlist without country metadata must not leave the TV
                // screen empty: show the whole catalog, clearly marked.
                if (code != null && page.items.isEmpty()) {
                    page = api.channels(type = "live", limit = pageSize, offset = 0, sort = sortParam, paginated = true)
                    fallback = page.items.isNotEmpty()
                    effectiveCode = null
                }

                val collected = ArrayList<Channel>(page.items.size)
                val seenIds = HashSet<String>(page.items.size)
                page.items.forEach { if (seenIds.add(it.id)) collected.add(it) }
                val nextOffset = page.items.size
                val lastHasMore = page.hasMore
                val totalCount = page.total

                val items = if (sortParam == "number") collected.sortedWith(channelOrder) else collected
                zapCountryCode = effectiveCode
                zapOffset = nextOffset
                _tvTotal.value = totalCount.coerceAtLeast(items.size)
                _tvHasMore.value = lastHasMore && items.size < cap
                _zapQueue.value = items
                _tvFallback.value = fallback
                _tvInitialized.value = true
                _isServerDisconnected.value = false
                viewModelScope.launch(Dispatchers.IO) {
                    offlineCache.update(channels = items.take(200))
                }
                _playback.value?.takeIf { !it.isMixMode }?.let { session ->
                    val index = items.indexOfFirst { it.id == session.channel.id }
                    if (index >= 0) {
                        _playback.value = session.copy(queue = items, index = index)
                    } else if (items.isNotEmpty()) {
                        _playback.value = session.copy(
                            queue = listOf(session.channel) + items,
                            index = 0,
                        )
                    }
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                serverConnectedLive = false
                _isServerDisconnected.value = true
                startReconnectionPoll()
                val cached = offlineCache.cachedData.channels
                if (cached.isEmpty()) {
                    _tvError.value = humanError(error)
                    _tvInitialized.value = true
                } else {
                    val code = normalizeCountryCode(country)
                    val fallbackItems = offlineCache.getChannels(country = code).ifEmpty { cached }
                    _zapQueue.value = fallbackItems
                    _tvTotal.value = fallbackItems.size
                    _tvHasMore.value = false
                    _tvInitialized.value = true
                    _tvError.value = null
                }
            } finally {
                _tvLoading.value = false
            }
        }
    }

    fun loadMoreZapQueue() {
        if (_config.value == null || _activeProfile.value == null) return
        if (_tvLoading.value || _tvLoadingMore.value || !_tvHasMore.value) return
        val cap = maxTvZapQueue
        if (_zapQueue.value.size >= cap) {
            _tvHasMore.value = false
            return
        }
        zapMoreJob = viewModelScope.launch {
            _tvLoadingMore.value = true
            try {
                val pageSize = 120
                val page = api.channels(
                    country = zapCountryCode,
                    type = "live",
                    limit = pageSize,
                    offset = zapOffset,
                    sort = _tvSortMode.value,
                    paginated = true,
                )
                val existing = _zapQueue.value
                val seenIds = HashSet<String>(existing.size + page.items.size)
                existing.forEach { seenIds.add(it.id) }
                val fresh = page.items.filter { seenIds.add(it.id) }
                val nextList = (existing + fresh).take(cap)
                zapOffset += page.items.size
                _zapQueue.value = nextList
                _tvTotal.value = page.total.coerceAtLeast(nextList.size)
                _tvHasMore.value = page.hasMore && page.items.isNotEmpty() && nextList.size < cap
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
            } finally {
                _tvLoadingMore.value = false
            }
        }
    }

    fun ensureVodLoaded() {
        if (_config.value == null || _activeProfile.value == null) return
        if (_vodLoading.value || _vodItems.value.isNotEmpty()) return
        loadVodCatalog(reset = true)
    }

    fun setVodFilterType(type: String) {
        if (_vodFilterType.value == type) return
        _vodFilterType.value = type
        vodScrollIndex = 0
        vodScrollOffset = 0
        _vodSelectedCategory.value = null
        _vodSelectedGenre.value = null
        _vodSelectedPlatform.value = null
        loadVodCatalog(reset = true)
    }

    fun setVodCategory(category: String?) {
        val clean = category?.takeIf { it.isNotBlank() }
        if (_vodSelectedCategory.value == clean) return
        vodScrollIndex = 0
        vodScrollOffset = 0
        _vodSelectedCategory.value = clean
        loadVodCatalog(reset = true)
    }

    fun setVodGenre(genreId: String?) {
        val clean = genreId?.takeIf { it.isNotBlank() }
        vodScrollIndex = 0
        vodScrollOffset = 0
        _vodSelectedGenre.value = clean
        _vodSelectedPlatform.value = null
        _vodSelectedCategory.value = null
        loadVodCatalog(reset = true)
    }

    fun setVodPlatform(platformId: String?) {
        val clean = platformId?.takeIf { it.isNotBlank() }
        vodScrollIndex = 0
        vodScrollOffset = 0
        _vodSelectedPlatform.value = clean
        if (clean != null) _vodSelectedGenre.value = null
        _vodSelectedCategory.value = null
        loadVodCatalog(reset = true)
    }

    fun setVodLanguage(langCode: String?) {
        val clean = langCode?.takeIf { it.isNotBlank() }
        if (_vodSelectedLanguage.value == clean) return
        vodScrollIndex = 0
        vodScrollOffset = 0
        _vodSelectedLanguage.value = clean
        _vodSelectedGenre.value = null
        _vodSelectedPlatform.value = null
        _vodSelectedCategory.value = null
        loadVodCatalog(reset = true)
    }

    fun removeVodFromContinue(channelId: String) {
        _vodContinue.value = _vodContinue.value.filterNot { it.id == channelId }
        _vodItems.value = _vodItems.value.map { if (it.id == channelId) it.copy(positionMs = 0L) else it }
        viewModelScope.launch {
            api.removeVodContinue(channelId)
        }
    }

    fun loadVodCatalog(reset: Boolean = true) {
        if (_config.value == null || _activeProfile.value == null) return
        if (!reset && (_vodLoading.value || !_vodHasMore.value)) return
        val mySeq = if (reset) vodLoadSeq.incrementAndGet() else vodLoadSeq.get()
        if (reset) {
            vodJob?.cancel()
            vodOffset = 0
            _vodItems.value = emptyList()
            _vodHasMore.value = false
            _vodError.value = null
            _vodLoading.value = true
        }
        vodJob = viewModelScope.launch {
            _vodLoading.value = true
            _vodError.value = null
            try {
                val type = _vodFilterType.value
                val cat = _vodSelectedCategory.value
                val genre = _vodSelectedGenre.value
                val platform = _vodSelectedPlatform.value
                val vodLang = _vodSelectedLanguage.value
                if (reset) {
                    launch {
                        runCatching {
                            val cont = api.vodContinue(20).items
                            if (mySeq == vodLoadSeq.get()) _vodContinue.value = cont
                        }
                    }
                    launch {
                        runCatching {
                            val tax = api.vodCategories(country = null, type = type, lang = vodLang)
                            if (mySeq == vodLoadSeq.get()) {
                                val genresList = tax.genres.ifEmpty { tax.categories }
                                _vodGenres.value = genresList
                                _vodPlatforms.value = tax.platforms
                                if (tax.languages.isNotEmpty() || vodLang == null) {
                                    _vodLanguages.value = tax.languages
                                }
                                _vodCategories.value = genresList
                            }
                        }
                    }
                }
                val pageSize = 180
                val page = api.channels(
                    country = null,
                    category = cat,
                    genre = genre,
                    platform = platform,
                    lang = vodLang,
                    type = type,
                    limit = pageSize,
                    offset = if (reset) 0 else vodOffset,
                    sort = "name",
                    paginated = true,
                )
                if (mySeq != vodLoadSeq.get()) return@launch
                vodCountryUsed = null
                val next = if (reset) page.items else {
                    val seen = _vodItems.value.map { it.id }.toHashSet()
                    _vodItems.value + page.items.filter { seen.add(it.id) }
                }
                vodOffset = (if (reset) 0 else vodOffset) + page.items.size
                _vodItems.value = next
                _vodTotal.value = page.total.coerceAtLeast(next.size)
                _vodHasMore.value = page.hasMore && page.items.isNotEmpty()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (mySeq == vodLoadSeq.get()) {
                    _vodError.value = humanError(e)
                }
            } finally {
                if (mySeq == vodLoadSeq.get()) {
                    _vodLoading.value = false
                }
            }
        }
    }

    fun loadRecordings() {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            _recordingsLoading.value = true
            runCatching { api.listRecordings().recordings }
                .onSuccess { _recordings.value = it }
            _recordingsLoading.value = false
        }
    }

    fun toggleLiveRecordingAsync(
        channel: Channel,
        streamUrl: String,
        activeRec: RecordingDto?,
        onComplete: (Result<Pair<Boolean, RecordingDto>>) -> Unit,
    ) {
        viewModelScope.launch {
            if (activeRec != null && activeRec.channelId == channel.id && activeRec.status == "recording") {
                val res = stopLiveRecording(activeRec.id).map { false to it }
                onComplete(res)
            } else {
                val res = startLiveRecording(channel, streamUrl).map { true to it }
                onComplete(res)
            }
        }
    }

    suspend fun startLiveRecording(channel: Channel, streamUrl: String): Result<RecordingDto> {
        val srv = _serverUrl.value ?: return Result.failure(IllegalStateException("Server non connesso"))
        api.use(srv)
        return runCatching {
            val res = api.startRecording(
                channelId = channel.id,
                streamUrl = streamUrl,
                channelName = channel.name,
                country = channel.country,
                logo = channel.logo,
            )
            val dto = res.recording ?: error("Risposta registrazione non valida")
            loadRecordings()
            dto
        }
    }

    suspend fun stopLiveRecording(id: String): Result<RecordingDto> {
        val srv = _serverUrl.value ?: return Result.failure(IllegalStateException("Server non connesso"))
        api.use(srv)
        return runCatching {
            val res = api.stopRecording(id)
            val dto = res.recording ?: error("Registrazione non trovata")
            loadRecordings()
            dto
        }
    }

    suspend fun fetchRecordingStatus(id: String): RecordingDto? =
        runCatching { api.recordingStatus(id).recording }.getOrNull()

    fun deleteRecording(id: String) {
        _recordings.value = _recordings.value.filterNot { it.id == id }
        viewModelScope.launch {
            api.deleteRecording(id)
        }
    }

    fun playRecording(rec: RecordingDto) {
        val playUrl = api.resolveUrl(rec.playUrl.ifBlank { "/api/recordings/${rec.id}/master.m3u8" })
        val vodCh = Channel(
            id = "rec_${rec.id}",
            name = rec.channelName.ifBlank { "Registrazione" },
            country = rec.country.takeIf { it.isNotBlank() },
            logo = rec.logo?.let { api.resolveUrl(it) },
            streamUrl = playUrl,
            contentType = "movie",
            isVod = true,
            vodStreamUrl = playUrl,
            durationMs = rec.recordedMs,
        )
        startPlayback(vodCh, listOf(vodCh))
    }

    fun downloadRecording(rec: RecordingDto) {
        val url = api.resolveUrl(rec.downloadUrl.ifBlank { "/api/recordings/${rec.id}/download" })
        runCatching {
            val dm = getApplication<Application>().getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
            val safeName = rec.channelName.replace(Regex("""[^A-Za-z0-9._-]+"""), "_").trim('_').ifBlank { "CasaTV" }.take(36)
            val fileName = "CasaTV_${safeName}_${rec.id}.ts"
            val req = android.app.DownloadManager.Request(Uri.parse(url))
                .setTitle("CasaTV · ${rec.channelName}")
                .setDescription("Registrazione salvata (7 giorni)")
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, "CasaTV/$fileName")
            dm.enqueue(req)
            showMessage("Download avviato in Downloads/CasaTV")
        }.onFailure { err ->
            showMessage(err.message ?: "Download non riuscito")
        }
    }

    fun saveVodProgressAsync(channelId: String, positionMs: Long, durationMs: Long) {
        viewModelScope.launch {
            api.saveVodProgress(channelId, positionMs, durationMs)
        }
    }

    suspend fun fetchVodRelated(channelId: String): it.casatv.tv.data.VodRelatedResponse =
        runCatching { api.vodRelated(channelId, 60) }.getOrDefault(it.casatv.tv.data.VodRelatedResponse())

    private var vodDetailJob: Job? = null
    private var vodDetailRequestSeq: Long = 0L
    private var openChannelJob: Job? = null

    fun openVodItem(channel: Channel, contextQueue: List<Channel> = emptyList()) {
        vodDetailJob?.cancel()
        openChannelJob?.cancel()
        val reqId = ++vodDetailRequestSeq
        _lastPlayedChannelId.value = channel.id
        _lastVodFocusId.value = channel.id
        deckPendingFocusRestore = true
        val srv = _serverUrl.value
        if (channel.isVodContent && !srv.isNullOrBlank()) {
            api.use(srv)
            val initialTitle = channel.seriesTitle?.takeIf { it.isNotBlank() } ?: channel.name
            _activeSeriesDetail.value = null
            _activeVodDetail.value = it.casatv.tv.data.VodDetailResponse(
                item = channel,
                watched = channel.watched,
                metadata = it.casatv.tv.data.VodMetadataDto(
                    title = initialTitle,
                    posterUrl = channel.logo.orEmpty(),
                ),
                showTitle = initialTitle,
            )
            _seriesDetailLoading.value = true
            vodDetailJob = viewModelScope.launch {
                try {
                    val detail = runCatching { api.vodDetails(channel.id) }
                        .onFailure { err -> if (err is CancellationException) throw err }
                        .getOrNull()
                    if (reqId != vodDetailRequestSeq || _activeVodDetail.value?.item?.id != channel.id) return@launch
                    if (detail != null) {
                        _activeVodDetail.value = detail
                    } else if (channel.contentType == "series") {
                        val legacy = runCatching { api.vodSeriesDetail(channel.id) }
                            .onFailure { err -> if (err is CancellationException) throw err }
                            .getOrNull()
                        if (reqId != vodDetailRequestSeq || _activeVodDetail.value?.item?.id != channel.id) return@launch
                        if (legacy != null && legacy.seasons.any { it.episodes.isNotEmpty() }) {
                            _activeVodDetail.value = null
                            _activeSeriesDetail.value = legacy
                        }
                    }
                } finally {
                    if (reqId == vodDetailRequestSeq) {
                        _seriesDetailLoading.value = false
                    }
                }
            }
        } else {
            _seriesDetailLoading.value = false
            startPlayback(channel, contextQueue.ifEmpty { listOf(channel) })
        }
    }

    fun closeVodDetail() {
        vodDetailRequestSeq++
        vodDetailJob?.cancel()
        _seriesDetailLoading.value = false
        _activeVodDetail.value = null
        _activeSeriesDetail.value = null
    }

    fun closeSeriesDetail() {
        vodDetailRequestSeq++
        vodDetailJob?.cancel()
        _seriesDetailLoading.value = false
        _activeSeriesDetail.value = null
        _activeVodDetail.value = null
    }

    fun toggleVodWatchedAsync(channelId: String, watched: Boolean) {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            runCatching { api.setVodWatched(channelId, watched) }
                .onSuccess {
                    _activeVodDetail.value = _activeVodDetail.value?.let { cur ->
                        val updatedItem = if (cur.item.id == channelId) cur.item.copy(watched = watched) else cur.item
                        val updatedSeasons = cur.seasons.map { s ->
                            s.copy(episodes = s.episodes.map { ep -> if (ep.id == channelId) ep.copy(watched = watched) else ep })
                        }
                        val overallWatched = if (cur.item.id == channelId) watched else cur.watched
                        cur.copy(item = updatedItem, watched = overallWatched, seasons = updatedSeasons)
                    }
                    _vodItems.value = _vodItems.value.map { if (it.id == channelId) it.copy(watched = watched) else it }
                    _favorites.value = _favorites.value.map { if (it.id == channelId) it.copy(watched = watched) else it }
                    showMessage(if (watched) "Segnato come visto" else "Segnato come non visto")
                }
                .onFailure { err -> showMessage(err.message ?: "Errore") }
        }
    }

    suspend fun fetchSimilarChannels(channelId: String): it.casatv.tv.data.SimilarChannelsResponse {
        val srv = _serverUrl.value ?: return it.casatv.tv.data.SimilarChannelsResponse()
        api.use(srv)
        return runCatching { api.similarChannels(channelId, 120) }
            .getOrDefault(it.casatv.tv.data.SimilarChannelsResponse())
    }

    fun loadWatchHistory(showLoading: Boolean = true) {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            if (showLoading) _watchHistoryLoading.value = true
            runCatching { api.getWatchHistory(120) }
                .onSuccess { _watchHistory.value = it.items }
            _watchHistoryLoading.value = false
        }
    }

    fun clearWatchHistory() {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            runCatching { api.clearWatchHistory() }
                .onSuccess {
                    _watchHistory.value = emptyList()
                    showMessage("Cronologia cancellata")
                }
        }
    }

    fun startWatchHistoryAsync(channelId: String) {
        if (channelId.isBlank() || channelId.startsWith("rec_")) return
        val srv = _serverUrl.value ?: return
        api.use(srv)
        val prevHid = activeHistoryId
        val prevCid = activeHistoryChannelId
        viewModelScope.launch {
            if (prevHid != null && prevCid != null) {
                runCatching { api.stopWatchHistory(prevHid, prevCid) }
            }
            activeHistoryId = runCatching { api.startWatchHistory(channelId) }.getOrNull()
            activeHistoryChannelId = channelId
        }
    }

    fun heartbeatWatchHistoryAsync(channelId: String) {
        if (channelId.isBlank() || channelId.startsWith("rec_")) return
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            val hid = runCatching { api.heartbeatWatchHistory(activeHistoryId, channelId) }.getOrNull()
            if (hid != null) activeHistoryId = hid
            activeHistoryChannelId = channelId
        }
    }

    fun stopWatchHistoryAsync(channelId: String? = null) {
        val hid = activeHistoryId
        val cid = channelId ?: activeHistoryChannelId
        activeHistoryId = null
        activeHistoryChannelId = null
        if (hid == null && cid.isNullOrBlank()) return
        val srv = _serverUrl.value ?: return
        api.use(srv)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { api.stopWatchHistory(hid, cid.orEmpty()) }
        }
    }

    fun openChannelById(itemId: String, onDone: () -> Unit = {}) {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        openChannelJob?.cancel()
        openChannelJob = viewModelScope.launch {
            val ch = try {
                api.channel(itemId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (!isActive || ch == null) return@launch
            onDone()
            if (ch.isVodContent) openVodItem(ch, listOf(ch))
            else startPlayback(ch, listOf(ch))
        }
    }

    fun ensureTvLoaded() {
        if (_config.value == null || _activeProfile.value == null) {
            _tvLoading.value = false
            return
        }
        if (_tvLoading.value) return
        if (_tvInitialized.value && _zapQueue.value.isNotEmpty()) return
        loadZapQueue()
    }

    fun reloadTv() {
        _tvInitialized.value = false
        loadZapQueue()
    }

    @Volatile
    private var mixPoolFullLoaded: Boolean = false

    private fun resetMixState(clearPool: Boolean = false, resetRegions: Boolean = true) {
        clearVerifiedMixQueue()
        _showMixRegionPicker.value = false
        synchronized(mixHistory) {
            mixHistory.clear()
            mixIndex = -1
        }
        deadMixChannelIds.clear()
        if (resetRegions) {
            _selectedMixRegions.value = setOf(MixRegion.ALL_WORLD)
            _selectedMixLanguages.value = emptySet()
            _selectedMixGenres.value = emptySet()
        }
        if (clearPool) {
            mixPoolJob?.cancel()
            mixPoolJob = null
            mixPoolFullLoaded = false
            indexedMixEntries = emptyList()
            _mixChannels.value = emptyList()
            _mixLoading.value = false
        }
        if (resetRegions || clearPool) {
            recomputeMixPickerStats()
        }
    }

    @Volatile
    private var cachedMixSourceRef: List<Channel>? = null
    @Volatile
    private var cachedMixIncludeAudioOnly: Boolean? = null
    @Volatile
    private var cachedMixHttpAll: List<Channel> = emptyList()
    @Volatile
    private var cachedMixBuckets: Map<MixRegion, List<Channel>> = emptyMap()

    private fun isHttpUrl(raw: String): Boolean {
        val clean = raw.trim().lowercase()
        return clean.startsWith("http://") || clean.startsWith("https://")
    }

    private fun isMixChannelExcludedAsAudioOnly(ch: Channel): Boolean =
        !_mixIncludeAudioOnly.value && (ch.id in runtimeAudioOnlyMixIds || isLikelyAudioOnlyChannel(ch))

    private fun hasActiveMixFilters(): Boolean =
        _selectedMixLanguages.value.isNotEmpty() || _selectedMixGenres.value.isNotEmpty()

    private fun matchesActiveMixFilters(ch: Channel): Boolean =
        matchesMixLanguages(ch, _selectedMixLanguages.value) &&
            matchesMixGenres(ch, _selectedMixGenres.value)

    private fun ensureMixBucketsIndexed() {
        val rawSource = _mixChannels.value
            .ifEmpty { _zapQueue.value }
            .ifEmpty { offlineCache.cachedData.channels }
        val includeAudio = _mixIncludeAudioOnly.value
        if (rawSource === cachedMixSourceRef && includeAudio == cachedMixIncludeAudioOnly) return
        val httpAll = ArrayList<Channel>(rawSource.size)
        val buckets = java.util.EnumMap<MixRegion, MutableList<Channel>>(MixRegion::class.java)
        rawSource.forEach { ch ->
            if (!isPlayableMixLiveUrl(ch.streamUrl)) return@forEach
            if (!includeAudio && isLikelyAudioOnlyChannel(ch)) return@forEach
            httpAll.add(ch)
            resolveMixRegion(ch.country)?.let { region ->
                buckets.getOrPut(region) { ArrayList() }.add(ch)
            }
        }
        cachedMixHttpAll = httpAll
        cachedMixBuckets = buckets
        cachedMixSourceRef = rawSource
        cachedMixIncludeAudioOnly = includeAudio
    }

    private fun regionalPoolFor(regions: Set<MixRegion>): List<Channel> {
        ensureMixBucketsIndexed()
        if (regions.isEmpty() || MixRegion.ALL_WORLD in regions) return cachedMixHttpAll
        if (regions.size == 1) return cachedMixBuckets[regions.first()].orEmpty()
        val combined = ArrayList<Channel>()
        regions.forEach { region ->
            cachedMixBuckets[region]?.let { combined.addAll(it) }
        }
        return combined
    }

    private fun currentMixPool(): List<Channel> {
        val regions = _selectedMixRegions.value
        val langMask = languageCodesToMask(_selectedMixLanguages.value)
        val genreMask = genreIdsToMask(_selectedMixGenres.value)
        val hasFilters = langMask != 0L || genreMask != 0L
        val index = indexedMixEntries
        if (index.isNotEmpty()) {
            val allWorld = regions.isEmpty() || MixRegion.ALL_WORLD in regions
            val includeAudio = _mixIncludeAudioOnly.value
            val result = ArrayList<Channel>(index.size / 4 + 16)
            for (i in index.indices) {
                val e = index[i]
                if (!includeAudio && e.isAudioOnly) continue
                if (!allWorld && (e.region == null || e.region !in regions)) continue
                if (langMask != 0L && (e.langMask and langMask) == 0L) continue
                if (genreMask != 0L && (e.genreMask and genreMask) == 0L) continue
                result.add(e.channel)
            }
            if (result.isNotEmpty() || hasFilters || allWorld) return result
        }
        val regional = regionalPoolFor(regions)
        if (!hasFilters) return regional.ifEmpty { cachedMixHttpAll }
        return regional.filter { matchesActiveMixFilters(it) }
    }

    private fun consumeVerifiedNextMixChannel(): Channel? {
        val regions = _selectedMixRegions.value
        val currentId = _playback.value?.channel?.id
        val visitedIds = synchronized(mixHistory) { mixHistory.mapTo(hashSetOf()) { it.id } }
        val chosen = synchronized(verifiedMixQueueLock) {
            var match: Channel? = null
            while (verifiedMixQueue.isNotEmpty() && match == null) {
                val cand = verifiedMixQueue.removeFirst()
                if (cand.id != currentId &&
                    cand.id !in visitedIds &&
                    cand.id !in deadMixChannelIds &&
                    matchesMixRegions(cand.country, regions) &&
                    !isMixChannelExcludedAsAudioOnly(cand) &&
                    matchesActiveMixFilters(cand)
                ) {
                    match = cand
                }
            }
            match
        }
        if (hasVerifiedMixHead()) {
            prewarmMixHead()
        }
        return chosen
    }

    private fun pickRandomUnvisitedMixChannel(pool: List<Channel>): Channel? {
        if (pool.isEmpty()) return null
        val currentCh = _playback.value?.channel
        val currentId = currentCh?.id
        val currentCountry = currentCh?.country?.trim()?.uppercase()
        val visitedIds = synchronized(mixHistory) { mixHistory.mapTo(hashSetOf()) { it.id } }
        val recentSnapshot = synchronized(recentMixPlayedIds) { recentMixPlayedIds.toHashSet() }
        val eligiblePool = if (_mixIncludeAudioOnly.value) {
            pool
        } else {
            pool.filter { !isMixChannelExcludedAsAudioOnly(it) }.ifEmpty { pool }
        }
        val completelyFresh = eligiblePool.filter {
            it.id !in visitedIds && it.id !in recentSnapshot && it.id !in deadMixChannelIds && it.id != currentId
        }
        val fresh = completelyFresh.ifEmpty {
            eligiblePool.filter { it.id !in visitedIds && it.id !in deadMixChannelIds && it.id != currentId }
        }
        if (fresh.isNotEmpty()) {
            val diffCountry = if (!currentCountry.isNullOrBlank()) {
                fresh.filter { it.country?.trim()?.uppercase() != currentCountry }
            } else {
                emptyList()
            }
            return (diffCountry.ifEmpty { fresh }).random()
        }
        val unvisited = eligiblePool.filter { it.id !in visitedIds && it.id != currentId }
        if (unvisited.isNotEmpty()) return unvisited.random()
        val others = eligiblePool.filter { it.id != currentId }
        return (if (others.isNotEmpty()) others else eligiblePool).randomOrNull()
    }

    private suspend fun fetchAllRemoteMixChannels(): List<Channel> {
        val all = mutableListOf<Channel>()
        var offset = 0
        val pageSize = 2000
        while (offset < 8000) {
            val page = runCatching {
                api.channels(country = null, type = "live", limit = pageSize, offset = offset, sort = "number", paginated = true)
            }.getOrNull() ?: break
            if (page.items.isEmpty()) break
            all.addAll(page.items)
            offset += page.items.size
            if (!page.hasMore || page.items.size < pageSize) break
        }
        return all
    }

    private fun recomputeMixPickerStats() {
        mixStatsJob?.cancel()
        val index = indexedMixEntries
        val fallback = _config.value?.facets?.countries.orEmpty()
        val includeAudio = _mixIncludeAudioOnly.value
        val regions = _selectedMixRegions.value
        val langMask = languageCodesToMask(_selectedMixLanguages.value)
        val genreMask = genreIdsToMask(_selectedMixGenres.value)
        if ((langMask == 0L && genreMask == 0L) || index.isEmpty()) {
            _mixPickerStats.value = computeIndexedMixPickerStats(
                index = index,
                fallbackCountries = fallback,
                includeAudioOnly = includeAudio,
                selectedRegions = regions,
                selectedLangMask = langMask,
                selectedGenreMask = genreMask,
            )
            return
        }
        mixStatsJob = viewModelScope.launch(Dispatchers.Default) {
            val stats = computeIndexedMixPickerStats(
                index = index,
                fallbackCountries = fallback,
                includeAudioOnly = includeAudio,
                selectedRegions = regions,
                selectedLangMask = langMask,
                selectedGenreMask = genreMask,
            )
            _mixPickerStats.value = stats
        }
    }

    private fun ensureMixPoolLoaded() {
        if (mixPoolFullLoaded || mixPoolJob?.isActive == true) return
        mixPoolJob = viewModelScope.launch(Dispatchers.IO) {
            val remote = fetchAllRemoteMixChannels()
            val combined = withContext(Dispatchers.Default) {
                val sourcePool = if (remote.isNotEmpty()) remote else (_zapQueue.value + offlineCache.cachedData.channels)
                sourcePool
                    .filter { isPlayableMixLiveUrl(it.streamUrl) }
                    .distinctBy { it.streamUrl }
                    .shuffled()
            }
            if (combined.isNotEmpty()) {
                val builtIndex = withContext(Dispatchers.Default) { buildMixIndex(combined) }
                indexedMixEntries = builtIndex
                _mixChannels.value = combined
                mixPoolFullLoaded = remote.isNotEmpty()
                recomputeMixPickerStats()
                if ((_playback.value?.isMixMode == true || _showMixRegionPicker.value) && verifiedMixSize() < 3) {
                    preverifyNextMixChannel()
                }
            }
        }
    }

    private fun pickDistinctHostBatch(candidates: List<Channel>, maxCount: Int): List<Channel> {
        if (candidates.isEmpty() || maxCount <= 0) return emptyList()
        val picked = ArrayList<Channel>(maxCount)
        val usedIndices = HashSet<Int>(maxCount * 2)
        val usedHosts = HashSet<String>(maxCount * 2)
        val fallbackPool = ArrayList<Channel>(maxCount)
        val attempts = minOf(candidates.size * 2, maxCount * 6)
        for (i in 0 until attempts) {
            if (picked.size >= maxCount) break
            val idx = kotlin.random.Random.nextInt(candidates.size)
            if (!usedIndices.add(idx)) continue
            val ch = candidates[idx]
            val host = runCatching { java.net.URI(ch.streamUrl.trim()).host?.lowercase() }.getOrNull().orEmpty()
            if (host.isNotBlank() && usedHosts.add(host)) {
                picked.add(ch)
            } else if (fallbackPool.size < maxCount) {
                fallbackPool.add(ch)
            }
        }
        for (ch in fallbackPool) {
            if (picked.size >= maxCount) break
            picked.add(ch)
        }
        return picked
    }

    private fun preverifyNextMixChannel() {
        if (verifiedMixSize() >= 6) {
            prewarmMixHead()
            return
        }
        if (mixPreloadJob?.isActive == true) return
        mixPreloadJob = viewModelScope.launch(Dispatchers.IO) {
            val currentId = _playback.value?.channel?.id
            val visitedIds = synchronized(mixHistory) { mixHistory.mapTo(hashSetOf()) { it.id } }
            val exclude = buildMixExcludeIds(currentId = currentId, includeQueued = true)
            val regs = _selectedMixRegions.value.map { it.name }.filter { it != "ALL_WORLD" }.toSet()
            val neededReady = (6 - verifiedMixSize()).coerceIn(1, 8)
            val wasEmptyHead = !hasVerifiedMixHead()
            val readyResp = api.fetchMixReady(
                regions = regs,
                languages = _selectedMixLanguages.value,
                genres = _selectedMixGenres.value,
                excludeIds = exclude,
                includeAudioOnly = _mixIncludeAudioOnly.value,
                limit = neededReady,
                prewarm = _serverRelayEnabled.value && wasEmptyHead,
            )
            if (readyResp != null && readyResp.items.isNotEmpty()) {
                synchronized(verifiedMixQueueLock) {
                    val existingIds = verifiedMixQueue.mapTo(hashSetOf()) { it.id }
                    for (ch in readyResp.items) {
                        if (ch.id != currentId &&
                            ch.id !in visitedIds &&
                            ch.id !in deadMixChannelIds &&
                            verifiedMixQueue.size < 6 &&
                            existingIds.add(ch.id)
                        ) {
                            verifiedMixQueue.addLast(ch)
                        }
                    }
                }
                if (!readyResp.prewarmedId.isNullOrBlank()) {
                    lastPrewarmedMixId = readyResp.prewarmedId
                } else {
                    prewarmMixHead()
                }
                if (verifiedMixSize() >= 4) return@launch
            }

            var rounds = 0
            while (isActive && verifiedMixSize() < 6 && rounds < 5) {
                rounds++
                val pool = currentMixPool()
                if (pool.isEmpty()) break
                val curVisited = synchronized(mixHistory) { mixHistory.mapTo(hashSetOf()) { it.id } }
                val curQueued = synchronized(verifiedMixQueueLock) { verifiedMixQueue.mapTo(hashSetOf()) { it.id } }
                val eligiblePool = if (_mixIncludeAudioOnly.value) {
                    pool
                } else {
                    pool.filter { !isMixChannelExcludedAsAudioOnly(it) }.ifEmpty { pool }
                }
                var candidates = eligiblePool.filter { ch ->
                    ch.id !in curVisited && ch.id !in curQueued && ch.id !in deadMixChannelIds && ch.id != currentId
                }
                if (candidates.isEmpty()) {
                    deadMixChannelIds.clear()
                    candidates = eligiblePool.filter { it.id !in curVisited && it.id !in curQueued && it.id != currentId }
                }
                if (candidates.isEmpty()) {
                    candidates = eligiblePool.filter { it.id !in curQueued && it.id != currentId }.ifEmpty { eligiblePool }
                }
                val batch = pickDistinctHostBatch(candidates, 8)
                if (batch.isEmpty()) break

                val needed = (6 - verifiedMixSize()).coerceIn(1, 5)
                val wasEmpty = !hasVerifiedMixHead()
                val serverResult = api.probeMixCandidates(
                    candidates = batch,
                    maxWinners = needed,
                    prewarm = _serverRelayEnabled.value && wasEmpty,
                )

                val winners = ArrayList<Channel>(needed)
                if (serverResult != null) {
                    deadMixChannelIds.addAll(serverResult.dead)
                    val byId = batch.associateBy { it.id }
                    for (id in serverResult.winners) {
                        byId[id]?.let { winners.add(it) }
                    }
                    if (!serverResult.prewarmedId.isNullOrBlank()) {
                        lastPrewarmedMixId = serverResult.prewarmedId
                    }
                } else {
                    val foundWinners = java.util.Collections.synchronizedList(mutableListOf<Channel>())
                    val sem = kotlinx.coroutines.sync.Semaphore(6)
                    coroutineScope {
                        val jobs = batch.map { candidate ->
                            launch {
                                if (foundWinners.size >= needed) return@launch
                                val available = sem.withPermit {
                                    if (foundWinners.size >= needed) false
                                    else api.isStreamAvailable(candidate.streamUrl)
                                }
                                if (!isActive) return@launch
                                if (available) {
                                    synchronized(foundWinners) {
                                        if (foundWinners.size < needed) foundWinners.add(candidate)
                                    }
                                } else {
                                    deadMixChannelIds.add(candidate.id)
                                }
                            }
                        }
                        jobs.forEach { it.join() }
                    }
                    winners.addAll(foundWinners)
                }

                if (winners.isNotEmpty()) {
                    synchronized(verifiedMixQueueLock) {
                        val existingIds = verifiedMixQueue.mapTo(hashSetOf()) { it.id }
                        for (w in winners) {
                            if (verifiedMixQueue.size < 6 && existingIds.add(w.id)) {
                                verifiedMixQueue.addLast(w)
                            }
                        }
                    }
                    prewarmMixHead()
                }
                if (verifiedMixSize() >= 6) break
                delay(150L)
            }
        }
    }

    private fun setMixPlaybackChannel(
        target: Channel,
        queueSnapshot: List<Channel>,
        index: Int,
        sources: List<StreamSource> = emptyList(),
        sourceIndex: Int = -1,
        nextToken: Int? = null,
    ) {
        // Mix mode intentionally skips watch history (_lastPlayedChannelId and markPlayed).
        markJob?.cancel()
        markJob = null
        val prev = _playback.value
        _playback.value = PlaybackSession(
            channel = target,
            queue = queueSnapshot,
            index = index,
            sources = sources,
            sourceIndex = sourceIndex,
            playToken = nextToken ?: ((prev?.playToken ?: -1) + 1),
            isMixMode = true,
        )
        Presence.playing(target.name)
        api.setPlayback("playing", target.name)
        prefetchSources(target.id)
    }

    private fun <T> pickRandomCandidates(list: List<T>, count: Int): List<T> {
        if (list.size <= count) return list
        val picked = ArrayList<T>(count)
        val usedIndices = HashSet<Int>(count * 2)
        while (picked.size < count) {
            val idx = kotlin.random.Random.nextInt(list.size)
            if (usedIndices.add(idx)) {
                picked.add(list[idx])
            }
        }
        return picked
    }

    fun openMixSection() {
        if (_playback.value?.isMixMode != true) {
            resetMixState(clearPool = false, resetRegions = true)
        }
        ensureMixPoolLoaded()
        recomputeMixPickerStats()
        _showMixRegionPicker.value = true
        if (verifiedMixSize() < 3) {
            preverifyNextMixChannel()
        }
    }

    fun dismissMixRegionPicker() {
        _showMixRegionPicker.value = false
        if (_playback.value?.isMixMode != true) {
            resetMixState(clearPool = false, resetRegions = true)
        }
    }

    fun toggleMixRegion(region: MixRegion) {
        val current = _selectedMixRegions.value
        val next: Set<MixRegion> = if (region == MixRegion.ALL_WORLD) {
            setOf(MixRegion.ALL_WORLD)
        } else {
            val withoutWorld = current - MixRegion.ALL_WORLD
            val toggled = if (region in withoutWorld) withoutWorld - region else withoutWorld + region
            toggled.ifEmpty { setOf(MixRegion.ALL_WORLD) }
        }
        _selectedMixRegions.value = next
        recomputeMixPickerStats()
        synchronized(verifiedMixQueueLock) {
            verifiedMixQueue.removeAll { !matchesMixRegions(it.country, next) || !matchesActiveMixFilters(it) }
        }
        if (!hasVerifiedMixHead()) {
            mixPreloadJob?.cancel()
            mixPreloadJob = null
            lastPrewarmedMixId = null
        }
        if ((_playback.value?.isMixMode == true || _showMixRegionPicker.value) && verifiedMixSize() < 3 && currentMixPool().isNotEmpty()) {
            preverifyNextMixChannel()
        }
    }

    fun toggleMixLanguage(code: String) {
        val current = _selectedMixLanguages.value
        _selectedMixLanguages.value = if (code in current) current - code else current + code
        invalidateVerifiedMixAfterFilterChange()
    }

    fun toggleMixGenre(genreId: String) {
        val current = _selectedMixGenres.value
        _selectedMixGenres.value = if (genreId in current) current - genreId else current + genreId
        invalidateVerifiedMixAfterFilterChange()
    }

    fun clearMixFilters() {
        if (!hasActiveMixFilters()) return
        _selectedMixLanguages.value = emptySet()
        _selectedMixGenres.value = emptySet()
        invalidateVerifiedMixAfterFilterChange()
    }

    private fun invalidateVerifiedMixAfterFilterChange() {
        recomputeMixPickerStats()
        clearVerifiedMixQueue()
        if ((_playback.value?.isMixMode == true || _showMixRegionPicker.value) && currentMixPool().isNotEmpty()) {
            preverifyNextMixChannel()
        }
    }

    fun startMixFromSelectedRegions() {
        _showMixRegionPicker.value = false
        val regions = _selectedMixRegions.value
        synchronized(verifiedMixQueueLock) {
            verifiedMixQueue.removeAll { !matchesMixRegions(it.country, regions) || !matchesActiveMixFilters(it) }
        }
        if (!hasVerifiedMixHead()) {
            mixPreloadJob?.cancel()
            mixPreloadJob = null
            lastPrewarmedMixId = null
        }
        synchronized(mixHistory) {
            mixHistory.clear()
            mixIndex = -1
        }
        deadMixChannelIds.clear()
        playRandomMixChannel()
    }

    fun startMixForCountry(countryCode: String) {
        val region = resolveMixRegion(countryCode) ?: MixRegion.ALL_WORLD
        _selectedMixRegions.value = setOf(region)
        _selectedMixLanguages.value = emptySet()
        _selectedMixGenres.value = emptySet()
        ensureMixPoolLoaded()
        recomputeMixPickerStats()
        startMixFromSelectedRegions()
    }

    fun refreshMixChannels() {
        ensureMixPoolLoaded()
    }

    private fun startMixWithPoolChannel(nextChannel: Channel) {
        recordMixPlayed(nextChannel.id)
        val snapshot = synchronized(mixHistory) {
            mixHistory.add(nextChannel)
            mixIndex = mixHistory.lastIndex
            mixHistory.toList() to mixIndex
        }
        setMixPlaybackChannel(
            target = nextChannel,
            queueSnapshot = snapshot.first,
            index = snapshot.second,
        )
        preverifyNextMixChannel()
    }

    fun playRandomMixChannel() {
        val immediateVerified = consumeVerifiedNextMixChannel()
        if (immediateVerified != null) {
            ensureMixPoolLoaded()
            startMixWithPoolChannel(immediateVerified)
            return
        }

        viewModelScope.launch {
            _mixLoading.value = true
            try {
                // Always query the server's pre-verified global pool FIRST so Mix starts fast with
                // truly random working worldwide streams rather than falling back to current-country channels.
                val regs = _selectedMixRegions.value.map { it.name }.filter { it != "ALL_WORLD" }.toSet()
                val exclude = buildMixExcludeIds(currentId = null, includeQueued = false)
                val readyResp = withContext(Dispatchers.IO) {
                    api.fetchMixReady(
                        regions = regs,
                        languages = _selectedMixLanguages.value,
                        genres = _selectedMixGenres.value,
                        excludeIds = exclude,
                        includeAudioOnly = _mixIncludeAudioOnly.value,
                        limit = 8,
                        prewarm = _serverRelayEnabled.value,
                    )
                }
                if (readyResp != null && readyResp.items.isNotEmpty()) {
                    val chosen = readyResp.items.first()
                    synchronized(verifiedMixQueueLock) {
                        val existingIds = verifiedMixQueue.mapTo(hashSetOf()) { it.id }
                        for (extra in readyResp.items.drop(1)) {
                            if (verifiedMixQueue.size < 6 && existingIds.add(extra.id)) {
                                verifiedMixQueue.addLast(extra)
                            }
                        }
                    }
                    if (!readyResp.prewarmedId.isNullOrBlank()) {
                        lastPrewarmedMixId = readyResp.prewarmedId
                    }
                    ensureMixPoolLoaded()
                    startMixWithPoolChannel(chosen)
                    return@launch
                }

                val filteredPool = if (indexedMixEntries.isNotEmpty()) currentMixPool() else emptyList()
                if (filteredPool.isNotEmpty() || mixPoolFullLoaded) {
                    ensureMixPoolLoaded()
                    if (filteredPool.isEmpty()) {
                        showMessage(
                            localize(
                                language,
                                "Nessun canale corrisponde ai filtri selezionati",
                                "No channels match the selected filters",
                                "Ningún canal coincide con los filtros seleccionados",
                            ),
                        )
                        return@launch
                    }
                    val nextChannel = consumeVerifiedNextMixChannel() ?: pickRandomUnvisitedMixChannel(filteredPool)
                        ?: return@launch
                    startMixWithPoolChannel(nextChannel)
                    return@launch
                }

                val remote = withContext(Dispatchers.IO) { fetchAllRemoteMixChannels() }
                val combined = withContext(Dispatchers.Default) {
                    val fallbackPool = if (remote.isNotEmpty()) remote else (_zapQueue.value + offlineCache.cachedData.channels)
                    fallbackPool
                        .filter { isPlayableMixLiveUrl(it.streamUrl) }
                        .distinctBy { it.streamUrl }
                        .shuffled()
                }
                if (combined.isEmpty()) {
                    showMessage(
                        localize(
                            language,
                            "Nessun canale disponibile",
                            "No channels available",
                            "No hay canales disponibles",
                        ),
                    )
                    return@launch
                }
                indexedMixEntries = withContext(Dispatchers.Default) { buildMixIndex(combined) }
                _mixChannels.value = combined
                mixPoolFullLoaded = remote.isNotEmpty()
                recomputeMixPickerStats()
                val pool = currentMixPool()
                if (pool.isEmpty()) {
                    showMessage(
                        localize(
                            language,
                            "Nessun canale corrisponde ai filtri selezionati",
                            "No channels match the selected filters",
                            "Ningún canal coincide con los filtros seleccionados",
                        ),
                    )
                    return@launch
                }
                val nextChannel = consumeVerifiedNextMixChannel()
                    ?: pickRandomUnvisitedMixChannel(pool)
                    ?: pool.first()
                startMixWithPoolChannel(nextChannel)
            } finally {
                _mixLoading.value = false
            }
        }
    }

    fun skipAudioOnlyMixChannel(channelId: String): Boolean {
        runtimeAudioOnlyMixIds.add(channelId)
        synchronized(verifiedMixQueueLock) {
            verifiedMixQueue.removeAll { it.id in runtimeAudioOnlyMixIds }
        }
        if (lastPrewarmedMixId == channelId) lastPrewarmedMixId = null
        val session = _playback.value ?: return false
        if (!session.isMixMode || session.channel.id != channelId || _mixIncludeAudioOnly.value) {
            return false
        }
        val pool = currentMixPool().filter { !isMixChannelExcludedAsAudioOnly(it) && it.id != channelId }
        val nextChannel = consumeVerifiedNextMixChannel()?.takeIf { it.id != channelId }
            ?: pickRandomUnvisitedMixChannel(pool)?.takeIf { it.id != channelId }
            ?: return false
        synchronized(mixHistory) {
            if (mixHistory.lastOrNull()?.id == channelId) {
                mixHistory.removeAt(mixHistory.lastIndex)
                mixIndex = (mixHistory.lastIndex).coerceAtLeast(-1)
            }
        }
        startMixWithPoolChannel(nextChannel)
        return true
    }

    fun loadFavorites(showLoading: Boolean = true) {
        if (_config.value == null || _activeProfile.value == null) return
        favoritesJob?.cancel()
        favoritesJob = viewModelScope.launch {
            if (showLoading) _favoritesLoading.value = true
            _favoritesError.value = null
            try {
                val page = api.channels(favorite = true, limit = 500, sort = "number")
                _favorites.value = page.items
                viewModelScope.launch(Dispatchers.IO) {
                    offlineCache.update(favorites = page.items)
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                val cached = offlineCache.cachedData.favorites
                if (cached.isNotEmpty()) {
                    _favorites.value = cached
                    _favoritesError.value = null
                } else {
                    _favoritesError.value = humanError(error)
                }
            } finally {
                _favoritesLoading.value = false
            }
        }
    }


    fun tuneToChannel(channelId: String) {
        viewModelScope.launch {
            val found = runCatching { api.channel(channelId) }.getOrNull()
            if (found != null) {
                val q = _zapQueue.value.ifEmpty { listOf(found) }
                startPlayback(found, q)
            } else {
                showMessage(localize(language, "Canale non trovato", "Channel not found", "Canal no encontrado"))
            }
        }
    }

    suspend fun fetchChannelSources(channelId: String): List<StreamSource> =
        runCatching { api.channelSources(channelId).sources.filter { it.url.isNotBlank() } }
            .getOrDefault(emptyList())

    private val failedSessionSourceUrls = java.util.Collections.synchronizedSet(HashSet<String>())

    fun startPlayback(
        channel: Channel,
        queue: List<Channel>,
        preloadedSources: List<StreamSource> = emptyList(),
        initialSourceIndex: Int = -1,
        updateVodFocus: Boolean = true,
    ) {
        failedSessionSourceUrls.clear()
        vodDetailRequestSeq++
        vodDetailJob?.cancel()
        _seriesDetailLoading.value = false
        _lastPlayedChannelId.value = channel.id
        if (updateVodFocus && channel.isVodContent) {
            _lastVodFocusId.value = channel.id
        } else if (!channel.isVodContent) {
            deckSelectedChannelId = channel.id
        }
        deckPendingFocusRestore = true
        if (channel.streamUrl.isBlank() && preloadedSources.isEmpty()) {
            showMessage(
                localize(
                    language,
                    "Questo canale non ha un flusso disponibile",
                    "This channel has no available stream",
                    "Este canal no tiene un flujo disponible",
                ),
            )
            return
        }
        // The caller's list is the visible one (genre, category, language,
        // country row): zapping must stay inside it. Only fall back to the TV
        // mode queue when the caller did not provide a usable list.
        val callerQueue = queue.filter { it.streamUrl.isNotBlank() }
        val source = when {
            callerQueue.isNotEmpty() && callerQueue.any { it.id == channel.id } -> callerQueue
            callerQueue.isEmpty() && queue.isNotEmpty() -> queue
            _zapQueue.value.any { it.id == channel.id } -> _zapQueue.value
            queue.isNotEmpty() -> listOf(channel) + queue.filterNot { it.id == channel.id }
            _zapQueue.value.isNotEmpty() ->
                listOf(channel) + _zapQueue.value.filterNot { it.id == channel.id }
            else -> listOf(channel)
        }
        val index = source.indexOfFirst { it.id == channel.id }
        val normalizedQueue = if (index >= 0) source else listOf(channel) + source
        val playIndex = if (index >= 0) index else 0
        val validSrcIdx = if (initialSourceIndex in preloadedSources.indices) initialSourceIndex else -1
        _playback.value = PlaybackSession(
            channel = normalizedQueue[playIndex],
            queue = normalizedQueue,
            index = playIndex,
            sources = preloadedSources,
            sourceIndex = validSrcIdx,
            pinSource = validSrcIdx >= 0,
        )
        Presence.playing(normalizedQueue[playIndex].name)
        api.setPlayback("playing", normalizedQueue[playIndex].name)
        markPlayed(channel.id)
        if (preloadedSources.isEmpty()) {
            prefetchSources(channel.id)
        }
    }

    fun selectSource(sourceIndex: Int) {
        val current = _playback.value ?: return
        if (sourceIndex !in current.sources.indices) return
        val selectedUrl = current.sources[sourceIndex].url
        _playback.value = current.copy(
            sourceIndex = sourceIndex,
            playToken = current.playToken + 1,
            pinSource = true,
        )
        if (selectedUrl.isNotBlank()) {
            reportChannelSourceAsync(current.channel.id, selectedUrl, "manual_select")
        }
    }

    fun reportChannelSourceAsync(
        channelId: String,
        url: String,
        event: String,
        latencyMs: Long = -1L,
    ) {
        if (channelId.isBlank() || url.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            api.reportChannelSource(channelId, url, event, latencyMs)
        }
    }

    fun playRelative(offset: Int) {
        val session = _playback.value ?: return
        if (session.isMixMode) {
            playMixRelative(session, offset)
            return
        }
        val playable = session.queue.filter { it.streamUrl.isNotBlank() }
        if (playable.isEmpty()) return
        val currentIdx = playable.indexOfFirst { it.id == session.channel.id }.coerceAtLeast(0)
        val size = playable.size
        val nextIndex = ((currentIdx + offset) % size + size) % size
        val nextChannel = playable[nextIndex]
        val fullIndex = session.queue.indexOfFirst { it.id == nextChannel.id }.coerceAtLeast(0)
        _playback.value = session.copy(
            channel = nextChannel,
            index = fullIndex,
            sources = emptyList(),
            sourceIndex = -1,
            playToken = session.playToken + 1,
        )
        Presence.playing(nextChannel.name)
        api.setPlayback("playing", nextChannel.name)
        markPlayed(nextChannel.id)
        prefetchSources(nextChannel.id)
    }

    private fun playMixRelative(session: PlaybackSession, offset: Int) {
        if (offset == 0) return
        if (offset < 0) {
            val pair = synchronized(mixHistory) {
                if (mixIndex <= 0 || mixHistory.isEmpty()) return
                mixIndex = (mixIndex + offset).coerceAtLeast(0)
                mixHistory[mixIndex] to mixHistory.toList()
            }
            setMixPlaybackChannel(
                target = pair.first,
                queueSnapshot = pair.second,
                index = mixIndex,
                nextToken = session.playToken + 1,
            )
            if (verifiedMixSize() < 3) {
                preverifyNextMixChannel()
            }
            return
        }

        val existingPair: Pair<Channel, List<Channel>>? = synchronized(mixHistory) {
            if (mixIndex >= 0 && mixIndex < mixHistory.lastIndex) {
                mixIndex = (mixIndex + offset).coerceAtMost(mixHistory.lastIndex)
                mixHistory[mixIndex] to mixHistory.toList()
            } else {
                null
            }
        }
        if (existingPair != null) {
            setMixPlaybackChannel(
                target = existingPair.first,
                queueSnapshot = existingPair.second,
                index = mixIndex,
                nextToken = session.playToken + 1,
            )
            if (verifiedMixSize() < 3) {
                preverifyNextMixChannel()
            }
            return
        }

        val immediate = consumeVerifiedNextMixChannel()
        if (immediate != null) {
            recordMixPlayed(immediate.id)
            val snapshot = synchronized(mixHistory) {
                mixHistory.add(immediate)
                mixIndex = mixHistory.lastIndex
                mixHistory.toList() to mixIndex
            }
            setMixPlaybackChannel(
                target = immediate,
                queueSnapshot = snapshot.first,
                index = snapshot.second,
                nextToken = session.playToken + 1,
            )
            if (verifiedMixSize() < 5) {
                preverifyNextMixChannel()
            }
            return
        }

        viewModelScope.launch {
            _mixLoading.value = true
            try {
                val regs = _selectedMixRegions.value.map { it.name }.filter { it != "ALL_WORLD" }.toSet()
                val exclude = buildMixExcludeIds(currentId = session.channel.id, includeQueued = false)
                val readyResp = withContext(Dispatchers.IO) {
                    api.fetchMixReady(
                        regions = regs,
                        languages = _selectedMixLanguages.value,
                        genres = _selectedMixGenres.value,
                        excludeIds = exclude,
                        includeAudioOnly = _mixIncludeAudioOnly.value,
                        limit = 8,
                        prewarm = _serverRelayEnabled.value,
                    )
                }
                val nextChannel = if (readyResp != null && readyResp.items.isNotEmpty()) {
                    val fresh = readyResp.items.firstOrNull { it.id !in exclude } ?: readyResp.items.first()
                    synchronized(verifiedMixQueueLock) {
                        val existingIds = verifiedMixQueue.mapTo(hashSetOf()) { it.id }
                        for (extra in readyResp.items) {
                            if (extra.id != fresh.id && extra.id !in exclude && verifiedMixQueue.size < 6 && existingIds.add(extra.id)) {
                                verifiedMixQueue.addLast(extra)
                            }
                        }
                    }
                    fresh
                } else {
                    pickRandomUnvisitedMixChannel(currentMixPool())
                } ?: return@launch
                recordMixPlayed(nextChannel.id)
                val snapshot = synchronized(mixHistory) {
                    mixHistory.add(nextChannel)
                    mixIndex = mixHistory.lastIndex
                    mixHistory.toList() to mixIndex
                }
                val latestSession = _playback.value ?: return@launch
                setMixPlaybackChannel(
                    target = nextChannel,
                    queueSnapshot = snapshot.first,
                    index = snapshot.second,
                    nextToken = latestSession.playToken + 1,
                )
                preverifyNextMixChannel()
            } finally {
                _mixLoading.value = false
            }
        }
    }

    fun playChannelAtQueueIndex(targetIndex: Int) {
        val session = _playback.value ?: return
        val target = session.queue.getOrNull(targetIndex) ?: return
        if (target.id == session.channel.id && targetIndex == session.index) return
        if (session.isMixMode) {
            synchronized(mixHistory) {
                mixIndex = targetIndex.coerceIn(0, (mixHistory.lastIndex).coerceAtLeast(0))
            }
            setMixPlaybackChannel(
                target = target,
                queueSnapshot = session.queue,
                index = targetIndex,
                nextToken = session.playToken + 1,
            )
            if (verifiedMixSize() < 3) {
                preverifyNextMixChannel()
            }
            return
        }

        _lastPlayedChannelId.value = target.id
        _playback.value = session.copy(
            channel = target,
            index = targetIndex,
            sources = emptyList(),
            sourceIndex = -1,
            playToken = session.playToken + 1,
            pinSource = false,
        )
        Presence.playing(target.name)
        api.setPlayback("playing", target.name)
        markPlayed(target.id)
        prefetchSources(target.id)
    }

    suspend fun tuneToNumber(number: Int): Channel? {
        if (number <= 0) return null
        val channel = try {
            api.channelByNumber(number)
        } catch (_: Exception) {
            offlineCache.findChannelByNumber(number)
                ?: _zapQueue.value.firstOrNull { it.number == number }
                ?: return null
        }
        val current = _playback.value
        val regionQueue = _zapQueue.value
        val queue = when {
            current != null && current.queue.any { it.id == channel.id } -> current.queue
            regionQueue.any { it.id == channel.id } -> regionQueue
            // Keep zapping alive even when tuning a channel outside the
            // region queue: continue with the current region afterwards.
            else -> listOf(channel) + regionQueue.filterNot { it.id == channel.id }
        }.map { item ->
            if (item.id == channel.id) mergeChannel(item, channel) else item
        }
        val index = queue.indexOfFirst { it.id == channel.id }.coerceAtLeast(0)
        _playback.value = PlaybackSession(
            channel = queue.getOrElse(index) { channel },
            queue = queue,
            index = index,
        )
        Presence.playing(channel.name)
        api.setPlayback("playing", channel.name)
        markPlayed(channel.id)
        prefetchSources(channel.id)
        return channel
    }

    private var prefetchJob: Job? = null
    private fun prefetchSources(channelId: String) {
        prefetchJob?.cancel()
        prefetchJob = viewModelScope.launch {
            delay(350)
            runCatching { api.channelSources(channelId) }.onSuccess { result ->
                val current = _playback.value
                if (current != null && current.channel.id == channelId && current.sources.isEmpty()) {
                    val sources = result.sources.filter { it.url.isNotBlank() }.take(8)
                    if (sources.isNotEmpty()) {
                        _playback.value = current.copy(sources = sources)
                    }
                }
            }
        }
    }

    suspend fun tryNextSource(failedUrl: String? = null): Boolean {
        val initial = _playback.value ?: return false
        val channelId = initial.channel.id
        val token = initial.playToken
        failedUrl?.trim()?.takeIf { it.isNotBlank() }?.let { failedSessionSourceUrls.add(it) }
        initial.sources.getOrNull(initial.sourceIndex)?.url?.trim()?.takeIf { it.isNotBlank() }?.let {
            failedSessionSourceUrls.add(it)
        }
        initial.channel.streamUrl.trim().takeIf { initial.sourceIndex < 0 && it.isNotBlank() }?.let {
            failedSessionSourceUrls.add(it)
        }
        var session = initial
        if (session.sources.isEmpty()) {
            val loaded = runCatching { api.channelSources(channelId) }
                .getOrNull()
                ?.sources
                ?.filter { it.url.isNotBlank() }
                ?.take(12)
                .orEmpty()
            val latest = _playback.value ?: return false
            if (latest.channel.id != channelId || latest.playToken != token) return false
            if (loaded.isEmpty()) {
                if (latest.isMixMode) {
                    deadMixChannelIds.add(channelId)
                    viewModelScope.launch(Dispatchers.IO) { api.reportMixDead(channelId) }
                }
                return false
            }
            session = latest.copy(sources = loaded)
        }
        val currentCheck = _playback.value ?: return false
        if (currentCheck.channel.id != channelId || currentCheck.playToken != token) return false

        fun colorRank(color: String): Int = when (color.lowercase()) {
            "green" -> 0
            "yellow" -> 1
            "red" -> 2
            else -> 3
        }
        val candidates = session.sources.indices.filter { idx ->
            idx != session.sourceIndex &&
                session.sources[idx].url.trim() !in failedSessionSourceUrls
        }
        val next = candidates
            .sortedWith(compareBy<Int>({ colorRank(session.sources[it].healthColor) }, { it }))
            .firstOrNull()
        if (next == null) {
            if (session.isMixMode) {
                deadMixChannelIds.add(channelId)
                viewModelScope.launch(Dispatchers.IO) { api.reportMixDead(channelId) }
            }
            _playback.value = session
            return false
        }
        showMessage("Cambio automatico a sorgente ${next + 1}/${session.sources.size}")
        _playback.value = session.copy(
            sourceIndex = next,
            playToken = session.playToken + 1,
            pinSource = false,
        )
        return true
    }

    /** Restart the current channel from the server's default source order. */
    fun restartPlaybackSource() {
        val session = _playback.value ?: return
        _playback.value = session.copy(
            sourceIndex = -1,
            playToken = session.playToken + 1,
        )
    }

    private val _playlists = MutableStateFlow<List<it.casatv.tv.data.PlaylistDto>>(emptyList())
    val playlists: StateFlow<List<it.casatv.tv.data.PlaylistDto>> = _playlists.asStateFlow()

    private val _localM3uStatus = MutableStateFlow(it.casatv.tv.data.LocalM3uStatus())
    val localM3uStatus: StateFlow<it.casatv.tv.data.LocalM3uStatus> = _localM3uStatus.asStateFlow()

    fun loadPlaylists() {
        if (!_adminUnlocked.value) return
        viewModelScope.launch {
            _playlists.value = api.getPlaylists()
        }
    }

    fun checkAdminAuthStatus() {
        if ((_serverUrl.value ?: "").isBlank()) return
        viewModelScope.launch {
            runCatching { api.getAdminAuthStatus() }.onSuccess { (authorized, isDefault) ->
                _adminIsDefaultPin.value = isDefault
                if (authorized && isDefault) {
                    _adminUnlocked.value = false
                    _adminMustChangePin.value = true
                } else {
                    _adminUnlocked.value = authorized
                    _adminMustChangePin.value = false
                    if (authorized) {
                        loadPlaylists()
                        refreshSystem()
                    }
                }
            }
        }
    }

    fun unlockAdmin(pin: String) {
        val clean = pin.trim()
        if (clean.isEmpty()) {
            _adminAuthError.value = "Inserisci la password"
            return
        }
        viewModelScope.launch {
            _adminAuthBusy.value = true
            _adminAuthError.value = null
            val res = api.verifyAdminPin(clean)
            _adminAuthBusy.value = false
            res.onSuccess { mustChange ->
                if (mustChange) {
                    adminVerifiedOldPin = clean
                    _adminMustChangePin.value = true
                    _adminIsDefaultPin.value = true
                    _adminUnlocked.value = false
                } else {
                    api.adminPin = clean
                    _adminMustChangePin.value = false
                    _adminIsDefaultPin.value = false
                    _adminUnlocked.value = true
                    loadPlaylists()
                    refreshSystem()
                }
            }.onFailure { err ->
                _adminAuthError.value = err.message ?: "Password non valida"
            }
        }
    }

    fun changeAdminPin(oldPin: String?, newPin: String, confirmPin: String) {
        val cleanOld = (oldPin ?: adminVerifiedOldPin.ifBlank { "0000" }).trim()
        val cleanNew = newPin.trim()
        val cleanConfirm = confirmPin.trim()
        if (cleanNew.length !in 4..32) {
            _adminAuthError.value = "La nuova password deve avere almeno 4 caratteri"
            return
        }
        if (cleanNew == "0000") {
            _adminAuthError.value = "Scegli una password diversa da 0000"
            return
        }
        if (cleanNew != cleanConfirm) {
            _adminAuthError.value = "Le password non coincidono"
            return
        }
        viewModelScope.launch {
            _adminAuthBusy.value = true
            _adminAuthError.value = null
            val res = api.changeAdminPin(cleanOld, cleanNew)
            _adminAuthBusy.value = false
            res.onSuccess {
                api.adminPin = cleanNew
                adminVerifiedOldPin = ""
                _adminMustChangePin.value = false
                _adminIsDefaultPin.value = false
                _adminUnlocked.value = true
                showMessage("Password amministratore aggiornata")
                loadPlaylists()
                refreshSystem()
            }.onFailure { err ->
                _adminAuthError.value = err.message ?: "Errore aggiornamento password"
            }
        }
    }

    fun lockAdmin() {
        api.adminPin = null
        adminVerifiedOldPin = ""
        _adminUnlocked.value = false
        _adminMustChangePin.value = false
        _adminAuthError.value = null
        _system.value = null
        _playlists.value = emptyList()
    }

    fun addPlaylist(name: String, url: String, onComplete: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val dto = api.addPlaylist(name, url)
            if (dto != null) {
                if (dto.status == "error" || dto.channelCount == 0) {
                    showMessage("${dto.name}: non funziona (${dto.lastError.ifBlank { "nessun canale" }})")
                } else {
                    showMessage("Playlist aggiunta con successo (${dto.channelCount} canali)")
                }
                loadPlaylists()
                reloadTv()
                onComplete(dto.status != "error" && dto.channelCount > 0)
            } else {
                showMessage("Impossibile contattare il server")
                onComplete(false)
            }
        }
    }

    fun uploadServerPlaylistUri(uri: Uri) {
        viewModelScope.launch {
            try {
                val app = getApplication<Application>()
                val (fileName, bytes) = withContext(Dispatchers.IO) {
                    var displayName = ""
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
                                if (idx >= 0) displayName = c.getString(idx).orEmpty().trim()
                            }
                        }
                    }
                    if (displayName.isBlank()) {
                        displayName = uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "playlist.m3u" }
                    }
                    val data = app.contentResolver.openInputStream(uri)?.use { readStreamBytesBounded(it) }
                        ?: error("Impossibile leggere il file selezionato")
                    displayName to data
                }
                val dto = api.uploadPlaylistFile(fileName, fileName, bytes)
                if (dto != null) {
                    if (dto.status == "error" || dto.channelCount == 0) {
                        showMessage("${dto.name}: non funziona (${dto.lastError.ifBlank { "nessun canale" }})")
                    } else {
                        showMessage("File '${dto.name}' caricato (${dto.channelCount} canali)")
                    }
                    loadPlaylists()
                    reloadTv()
                } else {
                    showMessage("Impossibile caricare il file sul server")
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                showMessage("Errore lettura file: ${e.message}")
            }
        }
    }

    fun checkPlaylist(id: String) {
        viewModelScope.launch {
            showMessage("Verifica playlist...")
            val dto = api.checkPlaylist(id)
            if (dto != null) {
                if (dto.status == "error" || dto.channelCount == 0) {
                    showMessage("${dto.name}: non funziona (${dto.lastError.ifBlank { "nessun canale" }})")
                } else {
                    showMessage("${dto.name}: attiva (${dto.channelCount} canali)")
                }
                loadPlaylists()
            } else {
                showMessage("Errore verifica playlist")
            }
        }
    }

    fun deletePlaylist(id: String) {
        viewModelScope.launch {
            val success = api.deletePlaylist(id)
            if (success) {
                showMessage("Playlist rimossa")
                loadPlaylists()
                reloadTv()
            }
        }
    }

    fun refreshPlaylist(id: String) {
        viewModelScope.launch {
            showMessage("Aggiornamento playlist...")
            val dto = api.refreshPlaylist(id)
            if (dto != null) {
                if (dto.status == "error" || dto.channelCount == 0) {
                    showMessage("${dto.name}: non funziona (${dto.lastError.ifBlank { "errore aggiornamento" }})")
                } else {
                    showMessage("Playlist aggiornata (${dto.channelCount} canali)")
                }
                loadPlaylists()
                reloadTv()
            } else {
                showMessage("Errore nell'aggiornamento")
            }
        }
    }

    fun toggleFavorite(channel: Channel) {
        val id = channel.id
        synchronized(favoriteBusy) {
            if (!favoriteBusy.add(id)) return
        }
        viewModelScope.launch {
            try {
                val updated = try {
                    api.setFavorite(id, !channel.favorite)
                } catch (_: java.io.IOException) {
                    _isServerDisconnected.value = true
                    startReconnectionPoll()
                    channel.copy(favorite = !channel.favorite)
                }
                applyChannelUpdate(updated)
                viewModelScope.launch(Dispatchers.IO) {
                    val currentFavs = _favorites.value
                    offlineCache.update(favorites = currentFavs)
                }
                showMessage(
                    localize(
                        language,
                        if (updated.favorite) "Aggiunto ai preferiti" else "Rimosso dai preferiti",
                        if (updated.favorite) "Added to favorites" else "Removed from favorites",
                        if (updated.favorite) "Añadido a favoritos" else "Eliminado de favoritos",
                    ),
                )
            } catch (error: Exception) {
                showMessage(humanError(error))
            } finally {
                synchronized(favoriteBusy) { favoriteBusy.remove(id) }
            }
        }
    }

    private suspend fun applyChannelUpdate(updated: Channel) = withContext(Dispatchers.Default) {
        val historyMatch = synchronized(mixHistory) {
            mixHistory.firstOrNull { it.id == updated.id }
        }
        val merged = mergeChannel(
            _playback.value?.channel?.takeIf { it.id == updated.id }
                ?: _favorites.value.firstOrNull { it.id == updated.id }
                ?: _zapQueue.value.firstOrNull { it.id == updated.id }
                ?: historyMatch
                ?: updated,
            updated,
        )

        val nextFavorites = if (merged.favorite) {
            (_favorites.value.filterNot { it.id == merged.id } + merged).sortedWith(channelOrder)
        } else {
            _favorites.value.filterNot { it.id == merged.id }
        }
        val nextZap = _zapQueue.value.map {
            if (it.id == merged.id) mergeChannel(it, updated) else it
        }
        val nextMix = _mixChannels.value.map {
            if (it.id == merged.id) mergeChannel(it, updated) else it
        }
        val currentEntries = indexedMixEntries
        val nextEntries = if (currentEntries.isNotEmpty()) {
            currentEntries.map { entry ->
                if (entry.channel.id == merged.id) {
                    entry.copy(channel = mergeChannel(entry.channel, updated))
                } else {
                    entry
                }
            }
        } else null
        val curSearch = _searchResults.value
        val nextSearch = if (curSearch.isNotEmpty()) {
            curSearch.map { res ->
                if (res is GlobalSearchResult.ChannelResult && res.channel.id == merged.id) {
                    res.copy(channel = mergeChannel(res.channel, updated))
                } else {
                    res
                }
            }
        } else null

        synchronized(mixHistory) {
            for (i in mixHistory.indices) {
                if (mixHistory[i].id == merged.id) {
                    mixHistory[i] = mergeChannel(mixHistory[i], updated)
                }
            }
        }

        synchronized(verifiedMixQueueLock) {
            for (i in verifiedMixQueue.indices) {
                if (verifiedMixQueue[i].id == merged.id) {
                    verifiedMixQueue[i] = mergeChannel(verifiedMixQueue[i], updated)
                }
            }
        }

        val nextPlayback = _playback.value?.let { session ->
            session.copy(
                channel = if (session.channel.id == merged.id) {
                    mergeChannel(session.channel, updated)
                } else {
                    session.channel
                },
                queue = session.queue.map {
                    if (it.id == merged.id) mergeChannel(it, updated) else it
                },
            )
        }

        _favorites.value = nextFavorites
        _zapQueue.value = nextZap
        _mixChannels.value = nextMix
        if (nextEntries != null) indexedMixEntries = nextEntries
        if (nextSearch != null) _searchResults.value = nextSearch
        if (nextPlayback != null) _playback.value = nextPlayback
    }

    private fun mergeChannel(old: Channel, new: Channel): Channel =
        new.copy(
            now = new.now ?: old.now,
            next = new.next ?: old.next,
            lastPlayedAt = new.lastPlayedAt ?: old.lastPlayedAt,
        )

    private var markJob: Job? = null
    private fun markPlayed(channelId: String) {
        markJob?.cancel()
        markJob = viewModelScope.launch {
            delay(2000)
            runCatching { api.markPlayed(channelId) }
        }
    }

    fun stopPlayback() {
        val current = _playback.value ?: return
        markJob?.cancel()
        markJob = null
        _playback.value = null
        Presence.idle()
        api.setPlayback("idle")
        if (current.isMixMode) {
            resetMixState(clearPool = false, resetRegions = true)
        }
        if (current.channel.isVodContent) {
            viewModelScope.launch {
                delay(150L)
                runCatching { _vodContinue.value = api.vodContinue(20).items }
            }
        }
    }

    fun startSystemPolling() {
        systemJob?.cancel()
        systemJob = viewModelScope.launch {
            while (isActive) {
                loadSystem()
                delay(20_000)
            }
        }
    }

    private fun isNewerVersion(latest: String, current: String): Boolean {
        if (latest.isBlank() || current.isBlank()) return false
        val lParts = latest.split('.').mapNotNull { it.toIntOrNull() }
        val cParts = current.split('.').mapNotNull { it.toIntOrNull() }
        for (i in 0 until maxOf(lParts.size, cParts.size)) {
            val l = lParts.getOrElse(i) { 0 }
            val c = cParts.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }

    fun setUpdateFrequency(freq: TvUpdateFrequency) {
        githubUpdater.setFrequency(freq)
        _updateFrequency.value = freq
    }

    fun checkGitHubUpdates(force: Boolean = false) {
        if (BuildConfig.IS_PREVIEW_DECK) {
            if (force) showMessage("Versione Preview: aggiornamenti automatici disattivati")
            return
        }
        viewModelScope.launch {
            val ghUpdate = githubUpdater.checkForUpdate(force = force)
            if (ghUpdate != null) {
                _updateInfo.value = ghUpdate
            } else if (force) {
                _messages.emit("Nessun nuovo aggiornamento trovato su GitHub.")
            }
        }
    }

    fun importLocalM3uUrl(url: String) {
        viewModelScope.launch {
            val clean = url.trim()
            if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
                _localM3uStatus.value = it.casatv.tv.data.LocalM3uStatus(label = clean.ifBlank { "URL M3U" }, count = 0, error = "URL non valido (richiesto http:// o https://)")
                _messages.emit("Inserisci un URL http:// o https:// valido")
                return@launch
            }
            try {
                val text = withContext(Dispatchers.IO) {
                    val req = Request.Builder().url(clean).build()
                    localM3uHttpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        resp.body?.byteStream()?.use { readStreamUtf8Bounded(it) } ?: error("Risposta vuota")
                    }
                }
                applyLocalM3uText(text, clean)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: "Errore caricamento URL"
                _localM3uStatus.value = it.casatv.tv.data.LocalM3uStatus(label = clean, count = 0, error = msg)
                _messages.emit("Errore caricamento M3U: $msg")
            }
        }
    }

    fun importLocalM3uUri(uri: Uri) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val displayName = withContext(Dispatchers.IO) {
                var n = ""
                runCatching {
                    app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) n = c.getString(idx).orEmpty().trim()
                        }
                    }
                }
                n.ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty().ifBlank { "File locale" } }
            }
            try {
                val text = withContext(Dispatchers.IO) {
                    app.contentResolver.openInputStream(uri)?.use { readStreamUtf8Bounded(it) }
                        ?: error("Impossibile leggere il file selezionato")
                }
                applyLocalM3uText(text, displayName)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: "Errore lettura file"
                _localM3uStatus.value = it.casatv.tv.data.LocalM3uStatus(label = displayName, count = 0, error = msg)
                _messages.emit("Errore lettura file M3U: $msg")
            }
        }
    }

    private fun readStreamUtf8Bounded(input: java.io.InputStream): String =
        readStreamBytesBounded(input).toString(Charsets.UTF_8)

    private fun readStreamBytesBounded(input: java.io.InputStream): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read > 0) out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private suspend fun applyLocalM3uText(text: String, label: String) {
        val channels = withContext(Dispatchers.Default) { LocalM3uParser.parse(text) }
        if (channels.isEmpty()) {
            _localM3uStatus.value = it.casatv.tv.data.LocalM3uStatus(
                label = label,
                count = 0,
                error = "Nessun canale IPTV valido trovato (#EXTINF o PLS)",
            )
            _messages.emit("Nessun canale valido trovato nella lista M3U")
            return
        }
        offlineCache.update(channels = channels)
        _zapQueue.value = channels
        _tvInitialized.value = true
        _tvError.value = null
        _localM3uStatus.value = it.casatv.tv.data.LocalM3uStatus(label = label, count = channels.size, error = "")
        _messages.emit("Caricati ${channels.size} canali M3U in locale")
    }

    fun clearLocalM3u() {
        _localM3uStatus.value = it.casatv.tv.data.LocalM3uStatus()
        reloadTv()
    }

    fun checkForUpdates(silent: Boolean = true) {
        if (BuildConfig.IS_PREVIEW_DECK) {
            if (!silent) showMessage("Versione Preview: aggiornamenti automatici disattivati")
            return
        }
        viewModelScope.launch {
            val currentVersion = it.casatv.tv.BuildConfig.VERSION_NAME
            val ghInfo = githubUpdater.checkForUpdate(force = !silent)
            val lanInfo = if (!_serverUrl.value.isNullOrBlank()) {
                try {
                    val info = api.versionInfo()
                    val isNewer = isNewerVersion(info.latest, currentVersion)
                    if ((info.updateAvailable || isNewer) && !info.downloadUrl.isNullOrBlank()) info else null
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }

            val best = when {
                ghInfo != null && lanInfo != null ->
                    if (isNewerVersion(lanInfo.latest, ghInfo.latest)) lanInfo else ghInfo
                ghInfo != null -> ghInfo
                lanInfo != null -> lanInfo
                else -> null
            }

            val existing = _updateInfo.value
            val chosen = when {
                best != null && existing != null && silent && isNewerVersion(existing.latest, best.latest) -> existing
                best != null -> best
                !silent -> null
                else -> existing
            }
            _updateInfo.value = chosen
            if (chosen == null && !silent) {
                _messages.emit("L'app è già aggiornata all'ultima versione disponibile ($currentVersion).")
            }
        }
    }

    fun dismissUpdate() {
        _updateInfo.value = null
    }

    fun installUpdate() {
        val info = _updateInfo.value ?: return
        val downloadUrl = info.downloadUrl ?: return
        if (_updateDownloading.value) return
        _updateDownloading.value = true
        _updateProgress.value = 0f
        _updateError.value = null
        viewModelScope.launch {
            try {
                val updatesDir = File(getApplication<Application>().cacheDir, "updates").apply { mkdirs() }
                val apkFile = File(updatesDir, "update.apk")
                if (apkFile.exists()) apkFile.delete()
                if (downloadUrl.startsWith("http://") || downloadUrl.startsWith("https://")) {
                    githubUpdater.downloadApk(downloadUrl, apkFile) { progress ->
                        _updateProgress.value = progress
                    }
                } else {
                    api.downloadFile(downloadUrl, apkFile) { progress ->
                        _updateProgress.value = progress
                    }
                }
                var inspected = withContext(Dispatchers.IO) { inspectApk(apkFile) }
                val isLanUrl = !downloadUrl.contains("github.com", ignoreCase = true)
                if ((inspected == null || inspected.first <= BuildConfig.VERSION_CODE) && isLanUrl) {
                    val ghFallback = githubUpdater.checkForUpdate(force = true)
                    val ghUrl = ghFallback?.downloadUrl
                    if (!ghUrl.isNullOrBlank()) {
                        if (apkFile.exists()) apkFile.delete()
                        _updateProgress.value = 0f
                        githubUpdater.downloadApk(ghUrl, apkFile) { progress ->
                            _updateProgress.value = progress
                        }
                        inspected = withContext(Dispatchers.IO) { inspectApk(apkFile) }
                    }
                }
                if (inspected == null || inspected.first <= BuildConfig.VERSION_CODE) {
                    if (apkFile.exists()) apkFile.delete()
                    _updateDownloading.value = false
                    val foundLabel = inspected?.second ?: "?"
                    _updateError.value = "APK scaricato obsoleto o non valido ($foundLabel <= ${BuildConfig.VERSION_NAME})"
                    return@launch
                }
                _updateDownloading.value = false
                launchApkInstaller(apkFile)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _updateDownloading.value = false
                _updateError.value = e.message ?: "Errore durante il download dell'aggiornamento"
            }
        }
    }

    private fun inspectApk(apkFile: File): Pair<Long, String>? {
        val context = getApplication<Application>()
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        }.getOrNull() ?: return null
        if (info.packageName != context.packageName) return null
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        val versionName = info.versionName.orEmpty().ifBlank { versionCode.toString() }
        return versionCode to versionName
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val context = getApplication<Application>()
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            _updateError.value = "Impossibile avviare l'installazione: ${e.message}"
        }
    }

    fun refreshSystem() {
        if (_systemBusy.value) return
        viewModelScope.launch {
            _systemBusy.value = true
            try {
                loadSystem()
            } finally {
                _systemBusy.value = false
            }
        }
    }

    private suspend fun loadSystem() {
        val currentBase = _serverUrl.value ?: return
        var reachable = false
        try {
            val health = api.health(currentBase)
            if (health.ok) reachable = true
        } catch (_: Exception) {
            val alternates = offlineCache.cachedData.serverUrls
                .map { it.url }
                .filter { it.isNotBlank() && it != currentBase }
            for (alt in alternates) {
                try {
                    val h = api.health(alt)
                    if (h.ok) {
                        api.use(alt)
                        _serverUrl.value = alt
                        prefs.edit().putString(KEY_SERVER_URL, alt).apply()
                        reachable = true
                        break
                    }
                } catch (_: Exception) {}
            }
        }

        if (reachable) {
            consecutiveHealthFailures = 0
            _isServerDisconnected.value = false
        } else {
            consecutiveHealthFailures += 1
            if (consecutiveHealthFailures >= 3) {
                _isServerDisconnected.value = true
                startReconnectionPoll()
            }
            return
        }

        runCatching { api.heartbeat() }
        if (_adminUnlocked.value) {
        runCatching { api.system() }.onSuccess { status ->
            _system.value = status
            val worst = status.alerts
                .filter { it.level == "critical" || it.level == "warning" }
                .maxByOrNull { if (it.level == "critical") it.value + 1000.0 else it.value }
            if (worst != null) {
                val signature = "${worst.kind}:${worst.level}"
                val now = System.currentTimeMillis()
                if (signature != lastAlertSignature || now - lastAlertShownAt > 180_000L) {
                    lastAlertSignature = signature
                    lastAlertShownAt = now
                    _resourceAlert.value = worst
                }
            } else {
                lastAlertSignature = null
                _resourceAlert.value = null
            }
        }
        }
    }

    fun dismissResourceAlert() {
        _resourceAlert.value = null
    }

    fun refreshCatalog() {
        viewModelScope.launch {
            try {
                api.refreshCatalog()
                showMessage(
                    localize(
                        language,
                        "Aggiornamento del catalogo avviato",
                        "Catalog update started",
                        "Actualización del catálogo iniciada",
                    ),
                )
            } catch (error: Exception) {
                showMessage(humanError(error))
            }
        }
    }


    fun reloadServer() {
        val base = _serverUrl.value ?: return
        viewModelScope.launch {
            try {
                val serverConfig = api.config(base)
                applyServerConfig(serverConfig)
                showMessage(
                    localize(
                        language,
                        "Dati del server aggiornati",
                        "Server data refreshed",
                        "Datos del servidor actualizados",
                    ),
                )
                loadZapQueue()
                loadFavorites(showLoading = false)
            } catch (error: Exception) {
                showMessage(humanError(error))
            }
        }
    }

    fun showMessage(text: String) {
        _messages.tryEmit(text)
    }

    fun reportDiagnostic(
        code: String,
        severity: String = "warn",
        channelId: String = "",
        channelName: String = "",
        playbackMode: String = "",
        relayKey: String = "",
        streamUrl: String = "",
        message: String = "",
        details: Map<String, Any?> = emptyMap(),
        throttleMs: Long = 0L,
    ) {
        diagnostics.report(
            code = code,
            severity = severity,
            channelId = channelId,
            channelName = channelName,
            playbackMode = playbackMode,
            relayKey = relayKey,
            streamUrl = streamUrl,
            message = message,
            details = details,
            throttleMs = throttleMs,
        )
    }

    private fun humanError(error: Exception): String = when (error) {
        is ApiException -> error.message ?: localize(language, "Errore del server", "Server error", "Error del servidor")
        is java.net.SocketTimeoutException -> localize(
            language,
            "La richiesta ha impiegato troppo tempo. Riprova tra qualche secondo.",
            "The request timed out. Please try again in a few seconds.",
            "La solicitud tardó demasiado. Inténtalo de nuevo en unos segundos.",
        )
        is IOException -> localize(
            language,
            "Server non raggiungibile. Controlla che CasaTV sia acceso e sulla stessa rete.",
            "Server unreachable. Make sure CasaTV is on and on the same network.",
            "Servidor no disponible. Comprueba que CasaTV esté encendido y en la misma red.",
        )
        is IllegalArgumentException -> error.message
            ?: localize(language, "Indirizzo del server non valido", "Invalid server address", "Dirección del servidor no válida")
        else -> error.message
            ?: localize(language, "Si è verificato un errore", "Something went wrong", "Se ha producido un error")
    }

    private val channelOrder = compareBy<Channel>(
        { it.number == null },
        { it.number ?: Int.MAX_VALUE },
        { it.name.lowercase() },
    )

    fun loadEpgCountries() {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            runCatching { api.epgCountries() }
                .onSuccess { res ->
                    _epgCountries.value = res
                    _epgRefreshing.value = res.refreshing
                }
        }
    }

    fun loadEpgGuide(countries: List<String>? = null, hours: Int = 6) {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        epgLoadJob?.cancel()
        epgLoadJob = viewModelScope.launch {
            _epgLoading.value = true
            _epgError.value = null
            try {
                val res = api.epgDeckGuide(countries = countries, hours = hours, limit = 60)
                _epgGuide.value = res
                _epgRefreshing.value = res.refreshing
                if (_epgCountries.value == null) {
                    runCatching { api.epgCountries() }.onSuccess { _epgCountries.value = it }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _epgError.value = humanError(e)
            } finally {
                _epgLoading.value = false
            }
        }
    }

    fun toggleEpgCountry(code: String) {
        val norm = code.trim().uppercase()
        val current = _epgCountries.value?.selected
            ?: _epgGuide.value?.selectedCountries
            ?: listOf("IT", "US")
        val next = if (norm in current) {
            if (current.size <= 1) {
                showMessage("Seleziona almeno un paese per la Guida TV")
                return
            }
            current.filterNot { it == norm }
        } else {
            current + norm
        }
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            _epgRefreshing.value = true
            runCatching { api.setEpgCountries(next) }
                .onSuccess { updated ->
                    _epgCountries.value = updated
                    _epgRefreshing.value = updated.refreshing
                    loadEpgGuide()
                }
                .onFailure { err ->
                    _epgRefreshing.value = false
                    showMessage(err.message ?: "Errore aggiornamento paesi EPG")
                }
        }
    }

    fun refreshEpgNow() {
        val srv = _serverUrl.value ?: return
        api.use(srv)
        viewModelScope.launch {
            _epgRefreshing.value = true
            runCatching { api.triggerEpgRefresh() }
                .onSuccess {
                    showMessage("Aggiornamento Guida TV avviato sul server")
                    kotlinx.coroutines.delay(2500L)
                    loadEpgCountries()
                    loadEpgGuide()
                }
                .onFailure { err ->
                    _epgRefreshing.value = false
                    showMessage(err.message ?: "Errore aggiornamento Guida TV")
                }
        }
    }

    fun playEpgChannel(entry: EpgGuideChannelDto, queueEntries: List<EpgGuideChannelDto>) {
        val queue = queueEntries.map { it.toChannel() }
        val target = queue.firstOrNull { it.id == entry.id } ?: entry.toChannel()
        startPlayback(target, queue.ifEmpty { listOf(target) })
    }

    private fun tvCountryKey(profileId: String) = "tv_country_$profileId"

    override fun onCleared() {
        diagnostics.flushAsync()
        diagnostics.close()
        if (_activeProfile.value?.id == "guest" || prefs.getString(KEY_PROFILE_ID, null) == "guest") {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { api.clearGuestProfile() }
            }
        }
        super.onCleared()
        discovery.close()
    }

    companion object {
        private const val PREFS_NAME = "casatv"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_PROFILE_ID = "active_profile_id"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_LANGUAGE = "active_language"
        private const val KEY_ASPECT_RATIO_MODE = "aspect_ratio_mode"
        private const val KEY_MULTI_TV_SYNC = "multi_tv_sync"
        private const val KEY_LIVE_SAFETY_BUFFER = "live_safety_buffer_enabled"
        private const val KEY_MIX_INCLUDE_AUDIO_ONLY = "mix_include_audio_only"
        private const val KEY_SHOW_REMOTE_HINTS_BANNER = "show_remote_hints_banner"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_TIMESHIFT_MAX_HOURS = "timeshift_max_hours"
        private const val KEY_SERVER_RELAY_ENABLED = "server_relay_enabled"
        private const val KEY_FAVORITES_FILTER = "favorites_filter"
        private const val KEY_SUB_COLOR = "sub_color"
        private const val KEY_SUB_BG_ALPHA = "sub_bg_alpha"
        private const val KEY_SUB_SIZE_SCALE = "sub_size_scale"
        private const val KEY_TV_SORT_MODE = "tv_sort_mode"

        private val DEFAULT_AVATARS = (1..30).map { "avatar_%02d".format(it) }
        private val DEFAULT_LANGUAGES = listOf(
            ProfileLanguage("it", "Italiano"),
            ProfileLanguage("en", "English"),
            ProfileLanguage("es", "Español"),
        )
    }
}
