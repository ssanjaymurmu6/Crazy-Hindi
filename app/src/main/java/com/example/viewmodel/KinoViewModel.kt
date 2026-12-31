package com.example.viewmodel

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.io.File
import com.example.data.ai.CuratorAiService
import com.example.data.cloud.CloudActivityRepository
import com.example.data.cloud.CloudAdminHistoryDoc
import com.example.data.cloud.CloudAuthEventDoc
import com.example.data.cloud.CloudCatalogRepository
import kotlinx.coroutines.withTimeoutOrNull
import com.example.data.cloud.CloudPaymentRequestDoc
import com.example.data.cloud.CloudSyncStatus
import com.example.data.cloud.CloudUserDownloadDoc
import com.example.data.cloud.CloudUserProfileDoc
import com.example.data.cloud.CloudWatchHistoryDoc
import com.example.data.cloud.QualityCloudSyncState
import com.example.data.cloud.UserQualityCloudRepository
import com.example.data.local.AccountSessionState
import com.example.data.local.DeviceStorageMonitor
import com.example.data.local.EpisodeEntity
import com.example.data.local.KinoRepository
import com.example.data.local.LocalVideoUploadHelper
import android.util.Patterns
import com.example.data.local.VideoEntity
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.example.data.model.AccountRole
import com.example.data.model.AdminHistoryEntry
import com.example.data.model.AiCuratorState
import com.example.data.model.AuthMode
import com.example.data.model.BillingCycle
import com.example.data.model.CatalogSeed
import com.example.data.model.CategoryItem
import com.example.data.model.ContentType
import com.example.data.model.DownloadHistoryEntry
import com.example.data.model.DownloadQuality
import com.example.data.model.DownloadStatus
import com.example.data.model.EpisodeItem
import com.example.data.model.MemberProfile
import com.example.data.model.MembershipPlan
import com.example.data.model.MembershipTier
import com.example.data.model.PaymentRequest
import com.example.data.model.PaymentRequestStatus
import com.example.data.model.PaymentSettings
import com.example.data.model.PlaybackPreferences
import com.example.data.model.SupportSettings
import com.example.data.model.UserAccount
import com.example.data.model.VideoComment
import com.example.data.model.VideoDownload
import com.example.data.model.VideoItem
import com.example.data.model.VideoQuality
import com.example.data.model.VideoReaction
import com.example.data.model.WatchProgress
import com.example.data.model.computeMembershipExpiryMillis
import com.example.data.model.formatMembershipExpiry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

private const val TAG = "KinoViewModel"

enum class KinoTab {
    HOME,
    DISCOVER,
    LIBRARY,
    DOWNLOADS,
    PROFILE
}

data class ActivePlaybackSession(
    val video: VideoItem,
    val episode: EpisodeItem? = null,
    val streamUrl: String,
    val startPositionMs: Long,
    val isPreviewOnly: Boolean,
    val isOfflinePlayback: Boolean = false
)

data class KinoUiState(
    val isLoading: Boolean = true,
    val videos: List<VideoItem> = emptyList(),
    val watchlistIds: Set<String> = emptySet(),
    val progressMap: Map<String, WatchProgress> = emptyMap(),
    val profile: MemberProfile = CatalogSeed.defaultProfile.toDomain(),
    val preferences: PlaybackPreferences = PlaybackPreferences(),
    val currentTab: KinoTab = KinoTab.HOME,
    val selectedVideoId: String? = null,
    val activePlayback: ActivePlaybackSession? = null,
    val showUpgradeSheet: Boolean = false,
    val upgradeHighlightTier: MembershipTier? = null,
    val showAdminPanel: Boolean = false,
    val searchQuery: String = "",
    val selectedGenre: String = "All",
    val selectedHomeCategory: String = "All",
    val categories: List<CategoryItem> = emptyList(),
    val curatorPrompt: String = ""
) {
    val featuredVideo: VideoItem?
        get() = videos.firstOrNull { it.isFeatured } ?: videos.firstOrNull()

    val continueWatching: List<Pair<VideoItem, WatchProgress>>
        get() = progressMap.values
            .filter { !it.completed && it.positionMs > 1500L }
            .sortedByDescending { it.lastWatchedAt }
            .mapNotNull { progress ->
                videos.firstOrNull { it.id == progress.videoId }?.let { it to progress }
            }

    val watchHistory: List<Pair<VideoItem, WatchProgress>>
        get() = progressMap.values
            .sortedByDescending { it.lastWatchedAt }
            .mapNotNull { progress ->
                videos.firstOrNull { it.id == progress.videoId }?.let { it to progress }
            }

    val watchlistVideos: List<VideoItem>
        get() = videos.filter { it.id in watchlistIds }

    val completedCount: Int
        get() = progressMap.values.count { it.completed }

    val totalMinutesWatched: Int
        get() = (progressMap.values.sumOf { it.positionMs } / 60_000L).toInt()

    val selectedVideo: VideoItem?
        get() = selectedVideoId?.let { id -> videos.firstOrNull { it.id == id } }

    val visibleCategories: List<CategoryItem>
        get() = categories.filter { it.isVisible }

    val genres: List<String>
        get() {
            val orderedVisible = visibleCategories.map { it.name }
            val hiddenNamesLower = categories.filter { !it.isVisible }.map { it.name.lowercase() }.toSet()
            val extraFromVideos = videos.map { it.genre }.distinct().filter { videoGenre ->
                val lower = videoGenre.lowercase()
                orderedVisible.none { it.equals(videoGenre, ignoreCase = true) } && lower !in hiddenNamesLower
            }.sorted()
            return listOf("All") + orderedVisible + extraFromVideos
        }

    val filteredDiscoverVideos: List<VideoItem>
        get() = videos.filter { video ->
            val genreMatch = selectedGenre == "All" || video.genre.equals(selectedGenre, ignoreCase = true)
            val q = searchQuery.trim()
            val queryMatch = q.isEmpty() ||
                video.title.contains(q, ignoreCase = true) ||
                video.director.contains(q, ignoreCase = true) ||
                video.genre.contains(q, ignoreCase = true) ||
                video.synopsis.contains(q, ignoreCase = true) ||
                video.type.label.contains(q, ignoreCase = true) ||
                video.cast.any { it.contains(q, ignoreCase = true) } ||
                video.tags.any { it.contains(q, ignoreCase = true) }
            genreMatch && queryMatch
        }

    fun isUnlocked(video: VideoItem): Boolean =
        KinoRepository.canPlayFull(profile.activeTier, video)
}

@OptIn(ExperimentalCoroutinesApi::class)
class KinoViewModel(
    private val repository: KinoRepository,
    private val curatorAiService: CuratorAiService,
    private val cloudCatalog: CloudCatalogRepository? = null,
    private val userQualityCloud: UserQualityCloudRepository? = null,
    private val cloudActivity: CloudActivityRepository? = null
) : ViewModel() {

    private val _currentTab = MutableStateFlow(KinoTab.HOME)
    private val _selectedVideoId = MutableStateFlow<String?>(null)
    private val _activePlayback = MutableStateFlow<ActivePlaybackSession?>(null)
    private val _showUpgradeSheet = MutableStateFlow(false)
    private val _upgradeHighlightTier = MutableStateFlow<MembershipTier?>(null)
    private val _showAdminPanel = MutableStateFlow(false)
    private val _searchQuery = MutableStateFlow("")
    private val _selectedGenre = MutableStateFlow("All")
    private val _selectedHomeCategory = MutableStateFlow("All")
    private val _curatorPrompt = MutableStateFlow("")
    private val _curatorState = MutableStateFlow<AiCuratorState>(AiCuratorState.Idle)
    val curatorState: StateFlow<AiCuratorState> = _curatorState.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _authMode = MutableStateFlow<AuthMode?>(null)
    val authMode: StateFlow<AuthMode?> = _authMode.asStateFlow()

    private val _authBusy = MutableStateFlow(false)
    val authBusy: StateFlow<Boolean> = _authBusy.asStateFlow()

    private val _authError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = _authError.asStateFlow()

    private val _discoverSearchFocusTrigger = MutableStateFlow(0)
    val discoverSearchFocusTrigger: StateFlow<Int> = _discoverSearchFocusTrigger.asStateFlow()

    private val _cloudSyncStatus = MutableStateFlow<CloudSyncStatus>(
        if (cloudCatalog?.currentUserUid != null) CloudSyncStatus.Connecting
        else CloudSyncStatus.NeedsGoogleSignIn
    )
    val cloudSyncStatus: StateFlow<CloudSyncStatus> = _cloudSyncStatus.asStateFlow()

    private val _cloudBusy = MutableStateFlow(false)
    val cloudBusy: StateFlow<Boolean> = _cloudBusy.asStateFlow()

    private val _qualitySyncState = MutableStateFlow<QualityCloudSyncState>(
        if (userQualityCloud?.currentUserUid != null) QualityCloudSyncState.Connecting
        else QualityCloudSyncState.NeedsGoogleSignIn
    )
    val qualitySyncState: StateFlow<QualityCloudSyncState> = _qualitySyncState.asStateFlow()

    private val _cloudDownloadsMap = MutableStateFlow<Map<String, CloudUserDownloadDoc>>(emptyMap())
    val cloudDownloadsMap: StateFlow<Map<String, CloudUserDownloadDoc>> = _cloudDownloadsMap.asStateFlow()

    private val _ownCloudProfile = MutableStateFlow<CloudUserProfileDoc?>(null)
    val ownCloudProfile: StateFlow<CloudUserProfileDoc?> = _ownCloudProfile.asStateFlow()

    private val _cloudMemberProfiles = MutableStateFlow<List<CloudUserProfileDoc>>(emptyList())
    val cloudMemberProfiles: StateFlow<List<CloudUserProfileDoc>> = _cloudMemberProfiles.asStateFlow()

    private val _cloudPaymentRequests = MutableStateFlow<List<CloudPaymentRequestDoc>>(emptyList())
    val cloudPaymentRequests: StateFlow<List<CloudPaymentRequestDoc>> = _cloudPaymentRequests.asStateFlow()

    private val _cloudAdminHistory = MutableStateFlow<List<AdminHistoryEntry>>(emptyList())

    private val _selectedUserWatchHistory = MutableStateFlow<List<CloudWatchHistoryDoc>>(emptyList())
    val selectedUserWatchHistory: StateFlow<List<CloudWatchHistoryDoc>> = _selectedUserWatchHistory.asStateFlow()

    private val _ownAuthEvents = MutableStateFlow<List<CloudAuthEventDoc>>(emptyList())
    val ownAuthEvents: StateFlow<List<CloudAuthEventDoc>> = _ownAuthEvents.asStateFlow()

    private val _selectedUserAuthEvents = MutableStateFlow<List<CloudAuthEventDoc>>(emptyList())
    val selectedUserAuthEvents: StateFlow<List<CloudAuthEventDoc>> = _selectedUserAuthEvents.asStateFlow()

    private val _selectedUserHistoryLoading = MutableStateFlow(false)
    val selectedUserHistoryLoading: StateFlow<Boolean> = _selectedUserHistoryLoading.asStateFlow()

    val adminHistory: StateFlow<List<AdminHistoryEntry>> = combine(
        repository.adminHistory,
        _cloudAdminHistory
    ) { local, cloud ->
        if (cloud.isEmpty()) local
        else (cloud + local.filter { !it.syncedToCloud })
            .sortedByDescending { it.createdAt }
            .take(250)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var cloudSyncJob: Job? = null
    private var adminUserHistoryJob: Job? = null
    private var adminUserAuthEventsJob: Job? = null
    private var lastAuthEventLoggedUid: String? = null
    private var lastCloudWatchSyncAtMs = 0L
    private var lastCloudWatchVideoId = ""
    private var syncedCloudVideoCount = 0
    private var syncedCloudEpisodeCount = 0
    private var syncedCloudCategoryCount = 0
    private var syncedCloudDownloadsCount = 0
    private var authStateListener: FirebaseAuth.AuthStateListener? = null

    val sessionState: StateFlow<AccountSessionState> = repository.sessionState
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AccountSessionState.Loading)

    val currentAccount: StateFlow<UserAccount?> = repository.currentAccount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val hasAdminAccount: StateFlow<Boolean> = repository.hasAdminAccount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val allAccounts: StateFlow<List<UserAccount>> = repository.allAccounts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val membershipPlans: StateFlow<List<MembershipPlan>> = repository.membershipPlans
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            MembershipTier.entries.map { MembershipPlan.fromDefault(it) }
        )

    val paymentSettings: StateFlow<PaymentSettings> = repository.paymentSettings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), PaymentSettings())

    val supportSettings: StateFlow<SupportSettings> = repository.supportSettings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SupportSettings())

    val verifiedEmails: StateFlow<Set<String>> = repository.verifiedEmails
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptySet())

    val profilePhotoUri: StateFlow<String?> = combine(
        currentAccount,
        repository.profilePhotoUris
    ) { account, uriMap ->
        val key = account?.id?.toString() ?: "guest"
        uriMap[key]?.takeIf { path ->
            val parsed = runCatching { Uri.parse(path) }.getOrNull()
            if (parsed?.scheme == "file") {
                parsed.path?.let { File(it).exists() } == true
            } else {
                path.isNotBlank()
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val paymentRequests: StateFlow<List<PaymentRequest>> = repository.paymentRequests
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val videoQuality: StateFlow<VideoQuality> = repository.videoQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), VideoQuality.AUTO)

    val downloadQuality: StateFlow<DownloadQuality> = repository.downloadQuality
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DownloadQuality.HD_720P)

    val captionsEnabled: StateFlow<Boolean> = repository.captionsEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val captionsLanguage: StateFlow<String> = repository.captionsLanguage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "auto")

    val appLanguage: StateFlow<String> = repository.appLanguage
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "en")

    val videoReactions: StateFlow<Map<String, VideoReaction>> = repository.videoReactions
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val downloadsMap: StateFlow<Map<String, VideoDownload>> = repository.downloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())

    val downloadHistory: StateFlow<List<DownloadHistoryEntry>> = repository.downloadHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allEpisodes: StateFlow<List<EpisodeItem>> = repository.allEpisodes
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val selectedEpisodes: StateFlow<List<EpisodeItem>> = _selectedVideoId
        .flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else repository.observeEpisodes(id)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeVideoComments: StateFlow<List<VideoComment>> = combine(_activePlayback, _selectedVideoId) { play, detailId ->
        play?.video?.id ?: detailId
    }.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else repository.observeComments(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val navFilterFlow = combine(
        combine(_currentTab, _selectedVideoId, _activePlayback) { tab, id, play -> Triple(tab, id, play) },
        combine(_showUpgradeSheet, _upgradeHighlightTier, _showAdminPanel) { sheet, tier, admin -> Triple(sheet, tier, admin) }
    ) { main, overlays ->
        NavState(main.first, main.second, main.third, overlays.first, overlays.second, overlays.third)
    }

    private val searchFlow = combine(
        _searchQuery,
        _selectedGenre,
        _selectedHomeCategory,
        _curatorPrompt,
        repository.categories
    ) { query, genre, homeCategory, prompt, categories ->
        SearchState(query, genre, homeCategory, prompt, categories)
    }

    private val dataFlow = combine(
        repository.videos,
        repository.watchlistIds,
        repository.progressMap,
        repository.currentAccount,
        repository.playbackPreferences
    ) { videos, watchlist, progress, account, prefs ->
        // Membership tier & identity strictly follow the signed-in user account (no shared guest tier leakage)
        val scopedProfile = if (account != null) {
            MemberProfile(
                id = account.id,
                displayName = account.displayName,
                activeTier = account.activeTier,
                billingCycle = account.billingCycle,
                memberSince = account.createdAt
            )
        } else {
            MemberProfile(
                id = 0,
                displayName = "",
                activeTier = MembershipTier.FREE,
                billingCycle = BillingCycle.MONTHLY,
                memberSince = 0L
            )
        }
        DataSnapshot(videos, watchlist, progress, scopedProfile, prefs)
    }

    val uiState: StateFlow<KinoUiState> = combine(
        dataFlow,
        navFilterFlow,
        searchFlow
    ) { data, nav, search ->
        KinoUiState(
            isLoading = data.videos.isEmpty(),
            videos = data.videos,
            watchlistIds = data.watchlistIds,
            progressMap = data.progressMap,
            profile = data.profile,
            preferences = data.preferences,
            currentTab = nav.tab,
            selectedVideoId = nav.selectedVideoId,
            activePlayback = nav.activePlayback,
            showUpgradeSheet = nav.showUpgradeSheet,
            upgradeHighlightTier = nav.upgradeHighlightTier,
            showAdminPanel = nav.showAdminPanel,
            searchQuery = search.query,
            selectedGenre = search.genre,
            selectedHomeCategory = search.homeCategory,
            categories = search.categories,
            curatorPrompt = search.prompt
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = KinoUiState()
    )

    init {
        viewModelScope.launch {
            repository.ensureSeeded()
        }
        if (cloudCatalog != null || userQualityCloud != null) {
            val listener = FirebaseAuth.AuthStateListener { firebaseAuth ->
                if (firebaseAuth.currentUser != null) {
                    startCloudSync()
                } else {
                    stopCloudSync()
                }
            }
            authStateListener = listener
            Firebase.auth.addAuthStateListener(listener)
            if (Firebase.auth.currentUser != null) {
                startCloudSync()
            }
        }
    }

    override fun onCleared() {
        authStateListener?.let { Firebase.auth.removeAuthStateListener(it) }
        cloudSyncJob?.cancel()
        adminUserHistoryJob?.cancel()
        super.onCleared()
    }

    fun refreshCloudSync() {
        if (cloudCatalog == null && userQualityCloud == null && cloudActivity == null) return
        if (Firebase.auth.currentUser != null) {
            startCloudSync()
        } else {
            stopCloudSync()
        }
    }

    private fun stopCloudSync() {
        cloudSyncJob?.cancel()
        cloudSyncJob = null
        adminUserHistoryJob?.cancel()
        adminUserHistoryJob = null
        syncedCloudVideoCount = 0
        syncedCloudEpisodeCount = 0
        syncedCloudCategoryCount = 0
        syncedCloudDownloadsCount = 0
        _cloudDownloadsMap.value = emptyMap()
        _ownCloudProfile.value = null
        _cloudMemberProfiles.value = emptyList()
        _cloudPaymentRequests.value = emptyList()
        _cloudAdminHistory.value = emptyList()
        _selectedUserWatchHistory.value = emptyList()
        _ownAuthEvents.value = emptyList()
        _selectedUserAuthEvents.value = emptyList()
        lastAuthEventLoggedUid = null
        _cloudSyncStatus.value = CloudSyncStatus.NeedsGoogleSignIn
        _qualitySyncState.value = QualityCloudSyncState.NeedsGoogleSignIn
    }

    private fun startCloudSync() {
        val catalog = cloudCatalog
        val qualityCloud = userQualityCloud
        val activity = cloudActivity
        val email = catalog?.currentUserEmail ?: Firebase.auth.currentUser?.email.orEmpty()
        val isCloudAdmin = email.equals(KinoRepository.SOLE_ADMIN_EMAIL, ignoreCase = true) &&
            Firebase.auth.currentUser?.isEmailVerified == true
        cloudSyncJob?.cancel()
        if (catalog != null) _cloudSyncStatus.value = CloudSyncStatus.Connecting
        if (qualityCloud != null) _qualitySyncState.value = QualityCloudSyncState.Connecting
        cloudSyncJob = viewModelScope.launch {
            if (activity != null && activity.currentUserUid != null) {
                val activeUid = activity.currentUserUid!!
                launch {
                    val shouldLogSessionLogin = lastAuthEventLoggedUid != activeUid
                    lastAuthEventLoggedUid = activeUid
                    val displayName = currentAccount.value?.displayName
                        ?: Firebase.auth.currentUser?.displayName
                        ?: email.substringBefore("@")
                    activity.syncOwnUserProfile(
                        displayName = displayName,
                        recordAuthEventIfNeeded = shouldLogSessionLogin
                    ).onSuccess { syncRes ->
                        if (currentAccount.value?.role != AccountRole.ADMIN) {
                            repository.applyCloudMembershipToCurrentUser(
                                tier = syncRes.activeTier,
                                cycle = syncRes.billingCycle,
                                expiresAtMillis = syncRes.membershipExpiresAtMillis,
                                cloudDisplayName = syncRes.displayName
                            )
                        }
                    }
                    val localStorage = repository.getDeviceStorageStatus()
                    activity.syncDeviceStorageStatus(localStorage).onFailure { err ->
                        Log.w(TAG, "Initial device storage sync failed: ${err.message}")
                    }
                }
                launch {
                    try {
                        activity.observeOwnProfile().collect { profileDoc ->
                            _ownCloudProfile.value = profileDoc
                            if (profileDoc != null && currentAccount.value?.role != AccountRole.ADMIN) {
                                val expired = repository.applyCloudMembershipToCurrentUser(
                                    tier = profileDoc.tier,
                                    cycle = profileDoc.cycle,
                                    expiresAtMillis = profileDoc.membershipExpiresAtMillis,
                                    cloudDisplayName = profileDoc.displayName
                                )
                                if (expired) {
                                    _snackbarMessage.value = "Your membership expired and switched back to Free."
                                }
                            }
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(TAG, "Own cloud profile listener failed: ${e.message}")
                    }
                }
                launch {
                    try {
                        activity.observeAuthEvents(activeUid).collect { events ->
                            _ownAuthEvents.value = events
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(TAG, "Own auth events listener failed: ${e.message}")
                    }
                }
                launch {
                    try {
                        val flow = if (isCloudAdmin) activity.observeAllPaymentRequests()
                        else activity.observeOwnPaymentRequests()
                        flow.collect { list ->
                            _cloudPaymentRequests.value = list
                        }
                    } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        Log.w(TAG, "Cloud payment requests listener failed: ${e.message}")
                    }
                }
                if (isCloudAdmin) {
                    launch {
                        try {
                            activity.observeAllMemberProfiles().collect { profiles ->
                                _cloudMemberProfiles.value = profiles
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(TAG, "Admin member directory listener failed: ${e.message}")
                        }
                    }
                    launch {
                        try {
                            activity.observeAdminHistory().collect { events ->
                                _cloudAdminHistory.value = events
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            Log.w(TAG, "Admin history listener failed: ${e.message}")
                        }
                    }
                }
            }
            if (catalog != null) {
                launch {
                    try {
                        catalog.observeCategories().collect { update ->
                            syncedCloudCategoryCount = update.items.size
                            repository.upsertCategoriesFromCloud(update.items, update.removedIds)
                            _cloudSyncStatus.value = CloudSyncStatus.Live(
                                onlineVideos = syncedCloudVideoCount,
                                onlineEpisodes = syncedCloudEpisodeCount,
                                userEmail = email,
                                onlineCategories = syncedCloudCategoryCount,
                                lastSyncedAtMillis = update.syncedAtMillis
                            )
                        }
                    } catch (e: Exception) {
                        handleCloudStreamFailure(e)
                    }
                }
                launch {
                    try {
                        catalog.observeVideos().collect { update ->
                            syncedCloudVideoCount = update.items.size
                            repository.upsertVideosFromCloud(update.items, update.removedIds)
                            if (update.addedTitles.isNotEmpty() && currentAccount.value?.role != AccountRole.ADMIN) {
                                _snackbarMessage.value = if (update.addedTitles.size == 1) {
                                    "New video live: \"${update.addedTitles.first()}\""
                                } else {
                                    "${update.addedTitles.size} new videos live now!"
                                }
                            }
                            if (update.removedIds.contains(_selectedVideoId.value)) {
                                _selectedVideoId.value = null
                            }
                            _cloudSyncStatus.value = CloudSyncStatus.Live(
                                onlineVideos = syncedCloudVideoCount,
                                onlineEpisodes = syncedCloudEpisodeCount,
                                userEmail = email,
                                onlineCategories = syncedCloudCategoryCount,
                                lastSyncedAtMillis = update.syncedAtMillis
                            )
                        }
                    } catch (e: Exception) {
                        handleCloudStreamFailure(e)
                    }
                }
                launch {
                    try {
                        catalog.observeEpisodes().collect { update ->
                            syncedCloudEpisodeCount = update.items.size
                            repository.upsertEpisodesFromCloud(update.items, update.removedIds)
                            if (update.addedTitles.isNotEmpty() && currentAccount.value?.role != AccountRole.ADMIN) {
                                _snackbarMessage.value = if (update.addedTitles.size == 1) {
                                    "New episode live: \"${update.addedTitles.first()}\""
                                } else {
                                    "${update.addedTitles.size} new episodes live now!"
                                }
                            }
                            _cloudSyncStatus.value = CloudSyncStatus.Live(
                                onlineVideos = syncedCloudVideoCount,
                                onlineEpisodes = syncedCloudEpisodeCount,
                                userEmail = email,
                                onlineCategories = syncedCloudCategoryCount,
                                lastSyncedAtMillis = update.syncedAtMillis
                            )
                        }
                    } catch (e: Exception) {
                        handleCloudStreamFailure(e)
                    }
                }
            }
            if (qualityCloud != null) {
                launch {
                    try {
                        qualityCloud.observePlaybackQualityPrefs().collect { cloudPrefs ->
                            if (cloudPrefs != null) {
                                val remoteVideoQ = cloudPrefs.toVideoQuality()
                                val remoteDownloadQ = cloudPrefs.toDownloadQuality()
                                if (remoteVideoQ != videoQuality.value) {
                                    repository.setVideoQuality(remoteVideoQ)
                                }
                                if (remoteDownloadQ != downloadQuality.value) {
                                    repository.setDownloadQuality(remoteDownloadQ)
                                }
                            }
                            _qualitySyncState.value = QualityCloudSyncState.Live(syncedCloudDownloadsCount)
                        }
                    } catch (e: Exception) {
                        handleQualityCloudFailure(e)
                    }
                }
                launch {
                    try {
                        qualityCloud.observeUserDownloads().collect { records ->
                            syncedCloudDownloadsCount = records.size
                            _cloudDownloadsMap.value = records.associateBy { it.videoId }
                            _qualitySyncState.value = QualityCloudSyncState.Live(syncedCloudDownloadsCount)
                        }
                    } catch (e: Exception) {
                        handleQualityCloudFailure(e)
                    }
                }
            }
        }
    }

    private fun handleQualityCloudFailure(error: Throwable) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val message = firestoreError?.message ?: error.message ?: "Unable to sync quality preferences."
        Log.e(TAG, "Quality cloud sync failed: $message", error)
        _qualitySyncState.value = QualityCloudSyncState.Error(message)
    }

    private fun handleCloudStreamFailure(error: Throwable) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val message = firestoreError?.message ?: error.message ?: "Unable to connect to live cloud catalog."
        Log.e(TAG, "Cloud catalog sync failed: $message", error)
        _cloudSyncStatus.value = CloudSyncStatus.Error(message)
    }

    fun publishAllCatalogToCloud() {
        val catalog = cloudCatalog ?: return
        if (catalog.currentUserUid == null) {
            _cloudSyncStatus.value = CloudSyncStatus.NeedsGoogleSignIn
            _snackbarMessage.value = "Connect your Google admin account first to publish online."
            return
        }
        if (_cloudBusy.value) return
        viewModelScope.launch {
            _cloudBusy.value = true
            try {
                val videos = repository.getAllVideosOnce()
                val episodes = repository.getAllEpisodesOnce()
                val categories = repository.getAllCategoriesOnce().map { it.toDomain() }
                catalog.publishCatalogBatch(videos, episodes, categories)
                    .onSuccess { result ->
                        val skippedNote = if (result.skippedLocalOnly > 0) {
                            " (${result.skippedLocalOnly} device-only skipped)"
                        } else {
                            ""
                        }
                        _snackbarMessage.value =
                            "Published online: ${result.videosPublished} titles, ${result.episodesPublished} episodes, ${result.categoriesPublished} categories$skippedNote"
                        recordAdminEvent(
                            actionType = "CATALOG_PUBLISHED",
                            title = "Published catalog online",
                            details = "${result.videosPublished} videos, ${result.episodesPublished} episodes, ${result.categoriesPublished} categories$skippedNote"
                        )
                    }
                    .onFailure { err ->
                        _cloudSyncStatus.value = CloudSyncStatus.Error(
                            err.message ?: "Failed to publish catalog online."
                        )
                        _snackbarMessage.value = err.message ?: "Cloud publish failed. Check admin Google account."
                    }
            } finally {
                _cloudBusy.value = false
            }
        }
    }

    private fun mirrorVideoToCloud(video: VideoEntity, notifyIfLocal: Boolean = false) {
        val catalog = cloudCatalog ?: return
        if (LocalVideoUploadHelper.isLocalStream(video.streamUrl)) {
            if (notifyIfLocal) {
                _snackbarMessage.value = "Saved \"${video.title}\" on this device only. Paste an https:// URL to stream online."
            }
            return
        }
        if (catalog.currentUserUid == null) {
            if (notifyIfLocal) {
                _snackbarMessage.value = "Saved \"${video.title}\" locally. Connect Google in Admin to stream live to all users."
            }
            return
        }
        viewModelScope.launch {
            catalog.upsertVideo(video)
                .onSuccess {
                    if (notifyIfLocal) {
                        _snackbarMessage.value = "Live now for all online users: \"${video.title}\""
                    }
                }
                .onFailure { err ->
                    _snackbarMessage.value = "Saved locally, cloud sync failed: ${err.message ?: "Admin Google sign-in required."}"
                }
        }
    }

    private fun mirrorEpisodeToCloud(episode: EpisodeEntity, notifyIfLocal: Boolean = false) {
        val catalog = cloudCatalog ?: return
        if (LocalVideoUploadHelper.isLocalStream(episode.streamUrl)) {
            if (notifyIfLocal) {
                _snackbarMessage.value = "Saved episode \"${episode.title}\" on this device only. Paste an https:// URL to stream online."
            }
            return
        }
        if (catalog.currentUserUid == null) {
            if (notifyIfLocal) {
                _snackbarMessage.value = "Saved episode \"${episode.title}\" locally. Connect Google in Admin to stream live to all users."
            }
            return
        }
        viewModelScope.launch {
            catalog.upsertEpisode(episode)
                .onSuccess {
                    if (notifyIfLocal) {
                        _snackbarMessage.value = "Episode live now for all online users: \"${episode.title}\""
                    }
                }
                .onFailure { err ->
                    _snackbarMessage.value = "Saved locally, cloud sync failed: ${err.message ?: "Admin Google sign-in required."}"
                }
        }
    }

    private fun mirrorCategoryToCloud(category: CategoryItem) {
        val catalog = cloudCatalog ?: return
        if (catalog.currentUserUid == null) return
        viewModelScope.launch {
            catalog.upsertCategory(category)
                .onFailure { err ->
                    Log.w(TAG, "Cloud category sync failed: ${err.message}")
                }
        }
    }

    fun selectTab(tab: KinoTab) {
        _currentTab.value = tab
    }

    fun openDetail(videoId: String) {
        _selectedVideoId.value = videoId
    }

    fun closeDetail() {
        _selectedVideoId.value = null
    }

    fun openDiscoverWithSearch() {
        _currentTab.value = KinoTab.DISCOVER
        _discoverSearchFocusTrigger.value += 1
    }

    fun startPlayback(video: VideoItem, episode: EpisodeItem? = null, forcePreview: Boolean = false) {
        val state = uiState.value
        val unlocked = state.isUnlocked(video)
        val previewOnly = forcePreview || !unlocked
        val savedPos = if (previewOnly) {
            0L
        } else {
            val existing = state.progressMap[video.id]
            if (existing != null && !existing.completed) existing.positionMs else 0L
        }
        val offlineRecord = if (episode == null && !previewOnly) {
            downloadsMap.value[video.id]
        } else {
            null
        }
        val offlineFile = offlineRecord
            ?.takeIf { it.status == DownloadStatus.COMPLETED && it.localFilePath.isNotBlank() }
            ?.let { File(it.localFilePath) }
            ?.takeIf { it.exists() && it.length() > 0L }

        val targetUrl = offlineFile?.let { Uri.fromFile(it).toString() } ?: (episode?.streamUrl ?: video.streamUrl)
        val isLocal = offlineFile != null || targetUrl.trim().lowercase().startsWith("file://")

        _activePlayback.value = ActivePlaybackSession(
            video = video,
            episode = episode,
            streamUrl = targetUrl,
            startPositionMs = savedPos,
            isPreviewOnly = previewOnly,
            isOfflinePlayback = isLocal
        )

        viewModelScope.launch {
            repository.recordVideoView(video.id)
            if (!previewOnly) {
                repository.touchWatchHistory(video.id, video.durationSeconds)
            }
        }
    }

    fun startAdminPreviewStream(video: VideoItem, episode: EpisodeItem? = null) {
        val targetUrl = episode?.streamUrl ?: video.streamUrl
        val isLocal = targetUrl.trim().lowercase().startsWith("file://")
        _activePlayback.value = ActivePlaybackSession(
            video = video,
            episode = episode,
            streamUrl = targetUrl,
            startPositionMs = 0L,
            isPreviewOnly = false,
            isOfflinePlayback = isLocal
        )
    }

    fun setDownloadQuality(quality: DownloadQuality) {
        viewModelScope.launch {
            repository.setDownloadQuality(quality)
            val qualityCloud = userQualityCloud
            if (qualityCloud != null && qualityCloud.currentUserUid != null) {
                qualityCloud.savePlaybackQuality(
                    videoQuality = videoQuality.value,
                    downloadQuality = quality,
                    lastVideoId = _activePlayback.value?.video?.id.orEmpty()
                ).onFailure { err ->
                    Log.w(TAG, "Cloud download quality sync failed: ${err.message}")
                }
                _snackbarMessage.value = "Download quality synced live: ${quality.fullLabel}"
            } else {
                _snackbarMessage.value = "Download quality set to ${quality.fullLabel}"
            }
        }
    }

    fun startDownload(video: VideoItem, quality: DownloadQuality = downloadQuality.value) {
        if (video.streamUrl.trim().lowercase().startsWith("file://")) {
            _snackbarMessage.value = "\"${video.title}\" is already stored locally on this device"
            return
        }
        val activeTier = uiState.value.profile.activeTier
        if (!activeTier.canDownloadOffline) {
            _snackbarMessage.value = "Offline downloads require a Plus or Premier membership"
            openUpgradeSheet(MembershipTier.PLUS)
            return
        }
        if (!uiState.value.isUnlocked(video)) {
            _snackbarMessage.value = "Upgrade to ${video.requiredTier.label} to download \"${video.title}\""
            openUpgradeSheet(video.requiredTier)
            return
        }
        if (!quality.isUnlockedFor(activeTier)) {
            _snackbarMessage.value = "${quality.shortLabel} downloads require a ${quality.requiredTier.label} membership"
            openUpgradeSheet(quality.requiredTier)
            return
        }
        val existing = downloadsMap.value[video.id]
        val isSwitchingQuality = existing?.status == DownloadStatus.COMPLETED &&
            !existing.qualityLabel.equals(quality.shortLabel, ignoreCase = true)
        if (existing?.status == DownloadStatus.DOWNLOADING && existing.qualityLabel.equals(quality.shortLabel, ignoreCase = true)) {
            return
        }
        if (existing?.status == DownloadStatus.COMPLETED && !isSwitchingQuality && File(existing.localFilePath).exists()) {
            _snackbarMessage.value = "\"${video.title}\" is already saved offline (${existing.qualityLabel})"
            return
        }
        val storage = repository.getDeviceStorageStatus()
        val estimatedBytes = DeviceStorageMonitor.estimateDownloadBytes(video.durationSeconds, quality)
        if (!storage.canFitDownload(estimatedBytes)) {
            val recommended = storage.recommendedQuality(activeTier)
            val estLabel = VideoDownload.formatBytes(estimatedBytes)
            val suggestion = if (recommended != quality &&
                storage.canFitDownload(DeviceStorageMonitor.estimateDownloadBytes(video.durationSeconds, recommended))
            ) {
                " Try ${recommended.shortLabel} or delete old downloads."
            } else {
                " Delete old downloads or free device space."
            }
            _snackbarMessage.value = "Low device storage: need ~$estLabel (+200 MB free), ${storage.freeLabel} available.$suggestion"
            return
        }
        _snackbarMessage.value = if (isSwitchingQuality) {
            "Re-downloading \"${video.title}\" in ${quality.shortLabel}…"
        } else {
            "Downloading \"${video.title}\" in ${quality.shortLabel}…"
        }
        val qualityCloud = userQualityCloud
        repository.startVideoDownload(
            video = video,
            quality = quality,
            forceReplace = isSwitchingQuality || existing?.status == DownloadStatus.DOWNLOADING,
            onStatusUpdate = { vidId, title, dlQuality, status, downloadedBytes, totalBytes ->
                if (qualityCloud != null && qualityCloud.currentUserUid != null) {
                    viewModelScope.launch {
                        qualityCloud.syncDownloadRecord(
                            videoId = vidId,
                            videoTitle = title,
                            quality = dlQuality,
                            status = status,
                            downloadedBytes = downloadedBytes,
                            totalBytes = totalBytes
                        ).onFailure { err ->
                            Log.w(TAG, "Cloud download status sync failed: ${err.message}")
                        }
                    }
                }
            }
        ) { _, msg ->
            _snackbarMessage.value = msg
            syncDeviceStorageToCloud(showToast = false)
        }
    }

    fun syncDeviceStorageToCloud(showToast: Boolean = false) {
        val activity = cloudActivity ?: return
        if (activity.currentUserUid == null) {
            if (showToast) {
                _snackbarMessage.value = "Storage refreshed locally (connect Google for live sync)"
            }
            return
        }
        viewModelScope.launch {
            val status = repository.getDeviceStorageStatus()
            activity.syncDeviceStorageStatus(status)
                .onSuccess {
                    if (showToast) {
                        _snackbarMessage.value = "Storage synced live (${status.freeLabel} free · ${status.health.label})"
                    }
                }
                .onFailure { err ->
                    Log.w(TAG, "Device storage cloud sync failed: ${err.message}")
                    if (showToast) {
                        _snackbarMessage.value = "Storage refreshed locally (${status.freeLabel} free)"
                    }
                }
        }
    }

    fun removeDownload(videoId: String, videoTitle: String? = null) {
        val genre = uiState.value.videos.firstOrNull { it.id == videoId }?.genre.orEmpty()
        repository.cancelOrDeleteDownload(videoId, videoTitle, genre)
        val qualityCloud = userQualityCloud
        if (qualityCloud != null && qualityCloud.currentUserUid != null) {
            viewModelScope.launch {
                qualityCloud.deleteDownloadRecord(videoId).onFailure { err ->
                    Log.w(TAG, "Cloud delete download failed: ${err.message}")
                }
            }
        }
        syncDeviceStorageToCloud(showToast = false)
        _snackbarMessage.value = if (videoTitle != null) {
            "Removed offline copy of \"$videoTitle\""
        } else {
            "Removed offline download"
        }
    }

    fun deleteDownloadHistoryEntry(id: Int) {
        viewModelScope.launch {
            repository.deleteDownloadHistoryEntry(id)
        }
    }

    fun clearDownloadHistory() {
        viewModelScope.launch {
            repository.clearDownloadHistory()
            _snackbarMessage.value = "Cleared download history"
        }
    }

    fun closePlayback() {
        _activePlayback.value = null
    }

    fun saveProgress(videoId: String, positionMs: Long, durationMs: Long) {
        viewModelScope.launch {
            repository.saveProgress(videoId, positionMs, durationMs)
            val activity = cloudActivity
            if (activity != null && activity.currentUserUid != null) {
                val now = System.currentTimeMillis()
                val completed = durationMs > 0L && positionMs.toFloat() / durationMs.toFloat() >= 0.90f
                val shouldSync = completed || videoId != lastCloudWatchVideoId || (now - lastCloudWatchSyncAtMs) >= 15_000L
                if (shouldSync) {
                    lastCloudWatchSyncAtMs = now
                    lastCloudWatchVideoId = videoId
                    val video = uiState.value.videos.firstOrNull { it.id == videoId }
                    activity.syncWatchHistoryEntry(
                        videoId = videoId,
                        videoTitle = video?.title ?: videoId,
                        genre = video?.genre.orEmpty(),
                        positionMs = positionMs,
                        durationMs = durationMs,
                        completed = completed
                    )
                }
            }
        }
    }

    fun loadCloudUserWatchHistory(targetUid: String) {
        val activity = cloudActivity ?: return
        adminUserHistoryJob?.cancel()
        adminUserAuthEventsJob?.cancel()
        _selectedUserHistoryLoading.value = true
        _selectedUserWatchHistory.value = emptyList()
        _selectedUserAuthEvents.value = emptyList()
        adminUserHistoryJob = viewModelScope.launch {
            try {
                activity.observeWatchHistory(targetUid).collect { docs ->
                    _selectedUserWatchHistory.value = docs
                    _selectedUserHistoryLoading.value = false
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                _selectedUserHistoryLoading.value = false
                _snackbarMessage.value = e.message ?: "Could not load member watch history."
            }
        }
        adminUserAuthEventsJob = viewModelScope.launch {
            try {
                activity.observeAuthEvents(targetUid).collect { events ->
                    _selectedUserAuthEvents.value = events
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.w(TAG, "Could not load member auth events: ${e.message}")
            }
        }
    }

    fun clearSelectedUserWatchHistory() {
        adminUserHistoryJob?.cancel()
        adminUserHistoryJob = null
        adminUserAuthEventsJob?.cancel()
        adminUserAuthEventsJob = null
        _selectedUserWatchHistory.value = emptyList()
        _selectedUserAuthEvents.value = emptyList()
        _selectedUserHistoryLoading.value = false
    }

    fun adminUpdateCloudMemberMembership(
        member: CloudUserProfileDoc,
        tier: MembershipTier,
        cycle: BillingCycle,
        durationDays: Int
    ) {
        val activity = cloudActivity ?: return
        val expiresAt = if (tier == MembershipTier.FREE) 0L else {
            System.currentTimeMillis() + durationDays.coerceAtLeast(1).toLong() * 86_400_000L
        }
        viewModelScope.launch {
            activity.adminUpdateMemberMembership(
                targetUid = member.ownerUid.ifBlank { member.id },
                displayName = member.displayName,
                tier = tier,
                cycle = cycle,
                expiresAtMillis = expiresAt
            ).onSuccess {
                val expLabel = if (tier == MembershipTier.FREE) "Free (no expiry)" else "until ${formatMembershipExpiry(expiresAt)}"
                _snackbarMessage.value = "Updated ${member.email} → ${tier.label} ($expLabel)"
                recordAdminEvent(
                    actionType = "MEMBERSHIP_UPDATED",
                    title = "${member.displayName} → ${tier.label}",
                    details = "${cycle.name} · $expLabel",
                    targetUserEmail = member.email
                )
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Connect Admin Google account to update cloud membership."
            }
        }
    }

    fun adminReviewCloudPayment(
        payment: CloudPaymentRequestDoc,
        approve: Boolean
    ) {
        val activity = cloudActivity ?: return
        val status = if (approve) PaymentRequestStatus.APPROVED else PaymentRequestStatus.REJECTED
        val tier = MembershipTier.fromName(payment.requestedTier)
        val cycle = BillingCycle.fromName(payment.billingCycle)
        val expiresAt = if (approve) computeMembershipExpiryMillis(cycle) else 0L
        viewModelScope.launch {
            activity.adminReviewPayment(payment.id, status, expiresAt)
                .onSuccess {
                    if (approve && payment.ownerUid.isNotBlank()) {
                        activity.adminUpdateMemberMembership(
                            targetUid = payment.ownerUid,
                            displayName = payment.userName,
                            tier = tier,
                            cycle = cycle,
                            expiresAtMillis = expiresAt
                        )
                    }
                    val detail = if (approve) {
                        "${payment.amountDisplay} · ${tier.label} until ${formatMembershipExpiry(expiresAt)}"
                    } else {
                        "${payment.amountDisplay} · Ref ${payment.upiRefId}"
                    }
                    _snackbarMessage.value = if (approve) {
                        "Approved ${payment.userName} → ${tier.label} (${formatMembershipExpiry(expiresAt)})"
                    } else {
                        "Rejected payment from ${payment.userName}"
                    }
                    recordAdminEvent(
                        actionType = if (approve) "PAYMENT_APPROVED" else "PAYMENT_REJECTED",
                        title = "${if (approve) "Approved" else "Rejected"} ${payment.userName}",
                        details = detail,
                        targetUserEmail = payment.userEmail
                    )
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.message ?: "Failed to review cloud payment."
                }
        }
    }

    fun adminDeleteCloudPayment(payment: CloudPaymentRequestDoc) {
        val activity = cloudActivity ?: return
        viewModelScope.launch {
            activity.adminDeletePayment(payment.id)
                .onSuccess {
                    _snackbarMessage.value = "Removed cloud payment record"
                    recordAdminEvent(
                        actionType = "PAYMENT_DELETED",
                        title = "Deleted payment record",
                        details = "${payment.userName} · ${payment.amountDisplay}",
                        targetUserEmail = payment.userEmail
                    )
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.message ?: "Failed to delete cloud payment."
                }
        }
    }

    fun adminClearLocalHistory() {
        viewModelScope.launch {
            repository.clearAdminHistory()
            _snackbarMessage.value = "Cleared local admin history"
        }
    }

    private fun recordAdminEvent(
        actionType: String,
        title: String,
        details: String,
        targetUserEmail: String = ""
    ) {
        viewModelScope.launch {
            val actor = cloudActivity?.currentUserEmail
                ?: currentAccount.value?.email
                ?: KinoRepository.SOLE_ADMIN_EMAIL
            val synced = cloudActivity?.logAdminEvent(
                actionType = actionType,
                title = title,
                details = details,
                targetUserEmail = targetUserEmail
            )?.isSuccess == true
            repository.logAdminHistory(
                actionType = actionType,
                title = title,
                details = details,
                actorEmail = actor,
                targetUserEmail = targetUserEmail,
                syncedToCloud = synced
            )
        }
    }

    fun removeProgress(videoId: String) {
        viewModelScope.launch {
            repository.clearProgress(videoId)
            _snackbarMessage.value = "Removed from Watch History"
        }
    }

    fun clearWatchHistory() {
        viewModelScope.launch {
            repository.clearAllProgress()
            _snackbarMessage.value = "Watch history cleared"
        }
    }

    fun setCaptionsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.setCaptionsEnabled(enabled)
        }
    }

    fun setCaptionsLanguage(languageCode: String) {
        viewModelScope.launch {
            repository.setCaptionsLanguage(languageCode)
            repository.setCaptionsEnabled(true)
        }
    }

    fun setAppLanguage(languageCode: String) {
        viewModelScope.launch {
            repository.setAppLanguage(languageCode)
        }
    }

    fun saveProfilePhotoUri(fileUri: String) {
        val accountKey = currentAccount.value?.id?.toString() ?: "guest"
        val previous = profilePhotoUri.value
        viewModelScope.launch {
            repository.setProfilePhotoUri(accountKey, fileUri)
            if (previous != null && previous != fileUri) {
                LocalVideoUploadHelper.deleteProfilePhotoFile(previous)
            }
            _snackbarMessage.value = "Profile photo updated"
        }
    }

    fun removeProfilePhoto() {
        val accountKey = currentAccount.value?.id?.toString() ?: "guest"
        val previous = profilePhotoUri.value
        viewModelScope.launch {
            repository.setProfilePhotoUri(accountKey, null)
            LocalVideoUploadHelper.deleteProfilePhotoFile(previous)
            _snackbarMessage.value = "Profile photo removed"
        }
    }

    fun toggleWatchlist(video: VideoItem) {
        val saved = video.id in uiState.value.watchlistIds
        viewModelScope.launch {
            repository.toggleWatchlist(video.id, currentlySaved = saved)
            _snackbarMessage.value = if (saved) {
                "Removed ${video.title} from My List"
            } else {
                "Added ${video.title} to My List"
            }
        }
    }

    fun openUpgradeSheet(highlightTier: MembershipTier? = null) {
        _upgradeHighlightTier.value = highlightTier
        _showUpgradeSheet.value = true
    }

    fun closeUpgradeSheet() {
        _showUpgradeSheet.value = false
        _upgradeHighlightTier.value = null
    }

    fun openUserLogin() {
        _authError.value = null
        _authMode.value = AuthMode.USER_LOGIN
    }

    fun openUserSignUp() {
        _authError.value = null
        _authMode.value = AuthMode.USER_SIGNUP
    }

    fun openAdminPanel() {
        if (currentAccount.value?.role == AccountRole.ADMIN) {
            _showAdminPanel.value = true
        } else {
            _authError.value = null
            _authMode.value = AuthMode.ADMIN_LOGIN
        }
    }

    fun switchAuthMode(mode: AuthMode) {
        _authError.value = null
        _authMode.value = mode
    }

    fun closeAuthScreen() {
        _authError.value = null
        _authMode.value = null
    }

    fun submitUserLogin(email: String, password: String) {
        if (!isValidEmail(email)) {
            _authError.value = "Please enter a valid email address."
            return
        }
        if (password.isBlank()) {
            _authError.value = "Please enter your password."
            return
        }
        runAuthAction(onSuccess = { account ->
            _authMode.value = null
            _snackbarMessage.value = "Welcome back, ${account.displayName}!"
            recordAdminEvent(
                actionType = "USER_LOGIN",
                title = "User logged in: ${account.displayName}",
                details = "Password login (PBKDF2 verified)",
                targetUserEmail = account.email
            )
        }) {
            repository.loginUser(email, password)
        }
    }

    fun submitUserSignUp(name: String, email: String, password: String, confirm: String) {
        if (name.trim().length < 2) {
            _authError.value = "Please enter your full name."
            return
        }
        if (!isValidEmail(email)) {
            _authError.value = "Please enter a valid email address."
            return
        }
        if (password.length < 6) {
            _authError.value = "Password must be at least 6 characters."
            return
        }
        if (password != confirm) {
            _authError.value = "Passwords do not match."
            return
        }
        runAuthAction(onSuccess = { account ->
            _authMode.value = null
            _snackbarMessage.value = "Account created! Welcome, ${account.displayName}."
            recordAdminEvent(
                actionType = "USER_SIGNUP",
                title = "New user signed up: ${account.displayName}",
                details = "Password protected (PBKDF2)",
                targetUserEmail = account.email
            )
        }) {
            repository.signUpUser(name, email, password)
        }
    }

    fun submitAdminLogin(email: String, password: String) {
        if (!isValidEmail(email)) {
            _authError.value = "Please enter a valid admin email."
            return
        }
        if (password.isBlank()) {
            _authError.value = "Please enter the admin password."
            return
        }
        _authBusy.value = true
        _authError.value = null
        viewModelScope.launch {
            val hasConfiguredPassword = repository.isAdminPasswordConfiguredAndPresent()
            if (!hasConfiguredPassword) {
                if (password.length < 8) {
                    _authBusy.value = false
                    _authError.value = "Admin password must be at least 8 characters."
                    return@launch
                }
                repository.setupAdmin("Admin", email, password)
                    .onSuccess { account ->
                        _authBusy.value = false
                        _authMode.value = null
                        _showAdminPanel.value = true
                        _snackbarMessage.value = "Admin unlocked (${account.displayName})"
                        recordAdminEvent("ADMIN_LOGIN", "Admin claimed & logged in", account.email, account.email)
                    }
                    .onFailure { err ->
                        _authBusy.value = false
                        _authError.value = err.message ?: "Unable to set up Admin password."
                    }
                return@launch
            }
            repository.loginAdmin(email, password)
                .onSuccess { account ->
                    _authBusy.value = false
                    _authMode.value = null
                    _showAdminPanel.value = true
                    _snackbarMessage.value = "Admin unlocked (${account.displayName})"
                    recordAdminEvent("ADMIN_LOGIN", "Admin logged in", account.email, account.email)
                }
                .onFailure { err ->
                    _authBusy.value = false
                    _authError.value = err.message ?: "Incorrect Admin password."
                }
        }
    }

    fun submitAdminSetup(name: String, email: String, password: String, confirm: String) {
        if (name.trim().length < 2) {
            _authError.value = "Please enter an admin name."
            return
        }
        if (!isValidEmail(email)) {
            _authError.value = "Please enter a valid email address."
            return
        }
        if (password.length < 8) {
            _authError.value = "Admin password must be at least 8 characters."
            return
        }
        if (password != confirm) {
            _authError.value = "Passwords do not match."
            return
        }
        runAuthAction(onSuccess = { account ->
            _authMode.value = null
            _showAdminPanel.value = true
            _snackbarMessage.value = "Admin account created (${account.displayName})"
            recordAdminEvent(
                actionType = "ADMIN_LOGIN",
                title = "Admin created & logged in",
                details = account.email,
                targetUserEmail = account.email
            )
        }) {
            repository.setupAdmin(name, email, password)
        }
    }

    fun completeGoogleVerification(email: String, displayName: String) {
        val fromAdminMode = _authMode.value == AuthMode.ADMIN_LOGIN || _authMode.value == AuthMode.ADMIN_SETUP
        if (fromAdminMode && !email.trim().equals(KinoRepository.SOLE_ADMIN_EMAIL, ignoreCase = true)) {
            _authError.value = "Only ${KinoRepository.SOLE_ADMIN_EMAIL} can access the Admin Panel."
            return
        }
        _authBusy.value = true
        _authError.value = null
        viewModelScope.launch {
            repository.signInOrCreateWithGoogle(email, displayName)
                .onSuccess { (account, isNewLocal) ->
                    _authBusy.value = false
                    _authMode.value = null
                    val activity = cloudActivity
                    val uid = activity?.currentUserUid
                    val syncResult = if (activity != null && uid != null) {
                        lastAuthEventLoggedUid = uid
                        activity.syncOwnUserProfile(
                            displayName = account.displayName,
                            recordAuthEventIfNeeded = true
                        ).getOrNull()
                    } else null
                    val isNewAccount = syncResult?.isNewCloudAccount ?: isNewLocal
                    if (syncResult != null && account.role != AccountRole.ADMIN) {
                        repository.applyCloudMembershipToCurrentUser(
                            tier = syncResult.activeTier,
                            cycle = syncResult.billingCycle,
                            expiresAtMillis = syncResult.membershipExpiresAtMillis,
                            cloudDisplayName = syncResult.displayName
                        )
                    }
                    refreshCloudSync()
                    val resolvedName = syncResult?.displayName ?: account.displayName
                    if (fromAdminMode && account.role == AccountRole.ADMIN) {
                        _showAdminPanel.value = true
                        _snackbarMessage.value = "Admin unlocked (${account.email})"
                        recordAdminEvent("ADMIN_LOGIN", "Admin logged in with Google", account.email, account.email)
                    } else {
                        recordAdminEvent(
                            actionType = if (isNewAccount) "USER_SIGNUP" else "USER_LOGIN",
                            title = if (isNewAccount) {
                                "Cloud user signed up: $resolvedName"
                            } else {
                                "Cloud user logged in: $resolvedName"
                            },
                            details = if (isNewAccount) {
                                "Permanent Google cloud account created"
                            } else {
                                "Login #${syncResult?.loginCount ?: 1} · synced from cloud"
                            },
                            targetUserEmail = account.email
                        )
                        _snackbarMessage.value = if (isNewAccount) {
                            "Permanent account created for $resolvedName!"
                        } else {
                            "Welcome back, $resolvedName! Synced from cloud."
                        }
                    }
                }
                .onFailure { err ->
                    _authBusy.value = false
                    _authError.value = err.message ?: "Could not finish Google verification."
                }
        }
    }

    fun markEmailVerified(email: String) {
        viewModelScope.launch {
            repository.markEmailVerified(email)
            _snackbarMessage.value = "Gmail verified with Google: $email"
        }
    }

    fun unlockAdminPasswordWithOwnerGoogle(email: String) {
        viewModelScope.launch {
            repository.unlockAdminPasswordSetupAfterOwnerVerified(email)
                .onSuccess {
                    _authError.value = null
                    _snackbarMessage.value = "Owner Gmail verified! Enter your Admin password (8+ chars) and tap Login Admin."
                }
                .onFailure { err ->
                    _authError.value = err.message ?: "Only ${KinoRepository.SOLE_ADMIN_EMAIL} can reset the Admin password."
                }
        }
    }

    fun setAuthError(message: String?) {
        _authError.value = message
    }

    fun recordSignOutBeforeAuthClear(onDone: () -> Unit) {
        val activity = cloudActivity
        val name = currentAccount.value?.displayName ?: uiState.value.profile.displayName
        if (activity?.currentUserUid == null) {
            onDone()
            return
        }
        viewModelScope.launch {
            withTimeoutOrNull(1500L) {
                activity.recordAuthEvent("SIGNOUT", name)
            }
            lastAuthEventLoggedUid = null
            onDone()
        }
    }

    fun logout() {
        viewModelScope.launch {
            lastAuthEventLoggedUid = null
            _ownAuthEvents.value = emptyList()
            _activePlayback.value = null
            _selectedVideoId.value = null
            _showUpgradeSheet.value = false
            _showAdminPanel.value = false
            _authError.value = null
            _authMode.value = AuthMode.USER_LOGIN
            repository.logout()
            _snackbarMessage.value = "Signed out"
        }
    }

    fun adminUpdateUserTier(account: UserAccount, tier: MembershipTier) {
        viewModelScope.launch {
            val expiresAt = repository.updateAccountTierByAdmin(account.id, tier)
            val expLabel = if (tier == MembershipTier.FREE) "Free" else "until ${formatMembershipExpiry(expiresAt)}"
            _snackbarMessage.value = "${account.displayName} set to ${tier.label} ($expLabel)"
            recordAdminEvent("MEMBERSHIP_UPDATED", "${account.displayName} → ${tier.label}", expLabel, account.email)
        }
    }

    fun adminUpdateUser(
        accountId: Int,
        displayName: String,
        email: String,
        role: AccountRole,
        tier: MembershipTier,
        cycle: BillingCycle,
        newPassword: String?,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (!isValidEmail(email)) {
            onError("Please enter a valid email address.")
            return
        }
        viewModelScope.launch {
            repository.updateAccountByAdmin(
                accountId = accountId,
                displayName = displayName,
                email = email,
                role = role,
                activeTier = tier,
                billingCycle = cycle,
                newPassword = newPassword
            )
                .onSuccess {
                    _snackbarMessage.value = "Updated user \"$displayName\""
                    recordAdminEvent(
                        actionType = "MEMBERSHIP_UPDATED",
                        title = "Updated member $displayName",
                        details = "Gmail: ${email.trim()} · ${tier.label} (${cycle.label})",
                        targetUserEmail = email.trim()
                    )
                    onSuccess()
                }
                .onFailure { err ->
                    onError(err.message ?: "Could not update account.")
                }
        }
    }

    fun adminUpdateVideoTier(video: VideoItem, tier: MembershipTier) {
        viewModelScope.launch {
            val updated = repository.updateVideoRequiredTier(video.id, tier)
            _snackbarMessage.value = "\"${video.title}\" set to ${tier.label}"
            if (updated != null) {
                mirrorVideoToCloud(updated)
            }
        }
    }

    fun adminSavePlan(plan: MembershipPlan) {
        viewModelScope.launch {
            repository.saveMembershipPlan(plan)
            _snackbarMessage.value = "Saved \"${plan.displayName}\" plan"
        }
    }

    fun adminResetPlans() {
        viewModelScope.launch {
            repository.resetMembershipPlans()
            _snackbarMessage.value = "Membership plans reset to default (INR)"
        }
    }

    fun adminSavePaymentSettings(settings: PaymentSettings) {
        viewModelScope.launch {
            repository.savePaymentSettings(settings)
            _snackbarMessage.value = "Payment settings saved (${settings.currencyCode})"
        }
    }

    fun adminSaveSupportSettings(settings: SupportSettings) {
        viewModelScope.launch {
            repository.saveSupportSettings(settings)
            _snackbarMessage.value = "Help & support contacts saved"
        }
    }

    fun showSnackbar(message: String) {
        _snackbarMessage.value = message
    }

    fun submitUpiPayment(
        plan: MembershipPlan,
        cycle: BillingCycle,
        upiRefId: String,
        autoApprove: Boolean
    ) {
        val amountDisplay = if (cycle == BillingCycle.MONTHLY) plan.monthlyPrice else plan.annualPrice
        viewModelScope.launch {
            val activity = cloudActivity
            val uid = activity?.currentUserUid.orEmpty()
            val canCloudSubmit = uid.isNotBlank()
            val isAdminCloud = activity?.currentUserEmail?.equals(KinoRepository.SOLE_ADMIN_EMAIL, ignoreCase = true) == true
            val effectiveAutoApprove = if (canCloudSubmit && !isAdminCloud) false else autoApprove
            val localReq = repository.submitPaymentRequest(
                account = currentAccount.value,
                profile = uiState.value.profile,
                tier = plan.tier,
                cycle = cycle,
                amountDisplay = amountDisplay,
                currencyCode = paymentSettings.value.currencyCode,
                upiRefId = upiRefId,
                autoApprove = effectiveAutoApprove,
                ownerUid = uid
            )
            if (canCloudSubmit && activity != null) {
                activity.createPaymentRequest(
                    userName = localReq.userName,
                    userEmail = activity.currentUserEmail ?: localReq.userEmail,
                    tier = plan.tier,
                    cycle = cycle,
                    amountDisplay = amountDisplay,
                    currencyCode = paymentSettings.value.currencyCode,
                    upiRefId = localReq.upiRefId,
                    status = if (effectiveAutoApprove) PaymentRequestStatus.APPROVED else PaymentRequestStatus.PENDING,
                    expiresAtMillis = localReq.membershipExpiresAt
                ).onSuccess { cloudId ->
                    repository.updatePaymentCloudMetadata(localReq.id, cloudId, uid)
                }
            }
            _showUpgradeSheet.value = false
            _upgradeHighlightTier.value = null
            _snackbarMessage.value = if (effectiveAutoApprove) {
                "Payment recorded! ${plan.displayName} active until ${formatMembershipExpiry(localReq.membershipExpiresAt)}."
            } else {
                "Payment sent in real time for Admin approval!"
            }
        }
    }

    fun adminApprovePayment(request: PaymentRequest) {
        viewModelScope.launch {
            val updated = repository.approvePaymentRequest(request.id)
            val expiresAt = updated?.membershipExpiresAt ?: computeMembershipExpiryMillis(request.billingCycle)
            if (request.cloudId.isNotBlank()) {
                cloudActivity?.adminReviewPayment(request.cloudId, PaymentRequestStatus.APPROVED, expiresAt)
                if (request.ownerUid.isNotBlank()) {
                    cloudActivity?.adminUpdateMemberMembership(
                        targetUid = request.ownerUid,
                        displayName = request.userName,
                        tier = request.requestedTier,
                        cycle = request.billingCycle,
                        expiresAtMillis = expiresAt
                    )
                }
            }
            val expLabel = formatMembershipExpiry(expiresAt)
            _snackbarMessage.value = "Approved ${request.userName} → ${request.requestedTier.label} (until $expLabel)"
            recordAdminEvent(
                actionType = "PAYMENT_APPROVED",
                title = "Approved ${request.userName}",
                details = "${request.amountDisplay} · ${request.requestedTier.label} until $expLabel",
                targetUserEmail = request.userEmail
            )
        }
    }

    fun adminRejectPayment(request: PaymentRequest) {
        viewModelScope.launch {
            repository.rejectPaymentRequest(request.id)
            if (request.cloudId.isNotBlank()) {
                cloudActivity?.adminReviewPayment(request.cloudId, PaymentRequestStatus.REJECTED, 0L)
            }
            _snackbarMessage.value = "Rejected payment from ${request.userName}"
            recordAdminEvent(
                actionType = "PAYMENT_REJECTED",
                title = "Rejected ${request.userName}",
                details = "${request.amountDisplay} · Ref ${request.upiRefId}",
                targetUserEmail = request.userEmail
            )
        }
    }

    fun adminDeletePayment(request: PaymentRequest) {
        viewModelScope.launch {
            repository.deletePaymentRequest(request.id)
            if (request.cloudId.isNotBlank()) {
                cloudActivity?.adminDeletePayment(request.cloudId)
            }
            _snackbarMessage.value = "Removed payment record"
            recordAdminEvent(
                actionType = "PAYMENT_DELETED",
                title = "Deleted payment",
                details = "${request.userName} · ${request.amountDisplay}",
                targetUserEmail = request.userEmail
            )
        }
    }

    fun adminAddPaymentRecord(
        account: UserAccount?,
        userName: String,
        userEmail: String,
        tier: MembershipTier,
        cycle: BillingCycle,
        amountDisplay: String,
        referenceId: String,
        status: PaymentRequestStatus,
        applyMembership: Boolean
    ) {
        viewModelScope.launch {
            val saved = repository.recordManualPayment(
                accountId = account?.id,
                userName = userName,
                userEmail = userEmail,
                tier = tier,
                cycle = cycle,
                amountDisplay = amountDisplay,
                currencyCode = paymentSettings.value.currencyCode,
                referenceId = referenceId,
                status = status,
                applyMembership = applyMembership
            )
            cloudActivity?.createPaymentRequest(
                userName = saved.userName,
                userEmail = saved.userEmail,
                tier = tier,
                cycle = cycle,
                amountDisplay = saved.amountDisplay,
                currencyCode = saved.currencyCode,
                upiRefId = saved.upiRefId,
                status = status,
                expiresAtMillis = saved.membershipExpiresAt
            )?.onSuccess { cloudId ->
                repository.updatePaymentCloudMetadata(saved.id, cloudId, cloudActivity.currentUserUid.orEmpty())
            }
            val expNote = if (saved.membershipExpiresAt > 0L) " (until ${formatMembershipExpiry(saved.membershipExpiresAt)})" else ""
            _snackbarMessage.value = if (applyMembership && status == PaymentRequestStatus.APPROVED) {
                "Recorded $amountDisplay payment & switched ${userName.trim()} to ${tier.label}$expNote"
            } else {
                "Added $amountDisplay payment history entry for ${userName.trim()}"
            }
            recordAdminEvent(
                actionType = "PAYMENT_RECORDED",
                title = "Recorded ${saved.amountDisplay} (${status.label})",
                details = "${saved.userName} · ${tier.label}$expNote",
                targetUserEmail = saved.userEmail
            )
        }
    }

    fun adminDeleteUser(account: UserAccount) {
        viewModelScope.launch {
            repository.deleteAccountByAdmin(account.id)
                .onSuccess {
                    if (currentAccount.value?.id == account.id) {
                        _showAdminPanel.value = false
                    }
                    _snackbarMessage.value = "Removed account ${account.email}"
                    recordAdminEvent(
                        actionType = "USER_DELETED",
                        title = "Removed member ${account.displayName}",
                        details = "Gmail: ${account.email} · Was ${account.activeTier.label}",
                        targetUserEmail = account.email
                    )
                }
                .onFailure { err ->
                    _snackbarMessage.value = err.message ?: "Could not delete account"
                }
        }
    }

    private fun runAuthAction(
        onSuccess: (UserAccount) -> Unit,
        block: suspend () -> Result<UserAccount>
    ) {
        if (_authBusy.value) return
        viewModelScope.launch {
            _authBusy.value = true
            _authError.value = null
            val result = block()
            _authBusy.value = false
            result
                .onSuccess(onSuccess)
                .onFailure { err ->
                    _authError.value = err.message ?: "Authentication failed. Please try again."
                }
        }
    }

    private fun isValidEmail(email: String): Boolean =
        Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()

    fun closeAdminPanel() {
        _showAdminPanel.value = false
    }

    fun adminSaveVideo(video: VideoEntity) {
        viewModelScope.launch {
            repository.saveVideo(video)
            _snackbarMessage.value = "Saved \"${video.title}\""
            mirrorVideoToCloud(video, notifyIfLocal = true)
            recordAdminEvent("VIDEO_SAVED", "Saved video: ${video.title}", "${video.genre} · ${video.requiredTier}")
        }
    }

    fun adminDeleteVideo(video: VideoItem) {
        viewModelScope.launch {
            repository.deleteVideo(video.id)
            if (_selectedVideoId.value == video.id) {
                _selectedVideoId.value = null
            }
            _snackbarMessage.value = "Deleted \"${video.title}\""
            val catalog = cloudCatalog
            if (catalog != null && catalog.currentUserUid != null) {
                catalog.deleteVideo(video.id).onFailure { err ->
                    Log.w(TAG, "Cloud delete video failed: ${err.message}")
                }
            }
            recordAdminEvent("VIDEO_DELETED", "Deleted video: ${video.title}", video.genre)
        }
    }

    fun adminSetFeatured(video: VideoItem) {
        viewModelScope.launch {
            repository.setFeaturedHero(video.id)
            _snackbarMessage.value = "\"${video.title}\" set as Home Hero"
            val updated = repository.getVideoByIdOnce(video.id)
            if (updated != null) {
                mirrorVideoToCloud(updated)
            }
        }
    }

    fun adminSaveEpisode(episode: EpisodeEntity) {
        viewModelScope.launch {
            repository.saveEpisode(episode)
            _snackbarMessage.value = "Saved episode \"${episode.title}\""
            mirrorEpisodeToCloud(episode, notifyIfLocal = true)
            recordAdminEvent("EPISODE_SAVED", "Saved Ep ${episode.episodeNumber}: ${episode.title}", "Series: ${episode.seriesId}")
        }
    }

    fun adminDeleteEpisode(episode: EpisodeItem) {
        viewModelScope.launch {
            repository.deleteEpisode(episode.id)
            _snackbarMessage.value = "Deleted episode \"${episode.title}\""
            val catalog = cloudCatalog
            if (catalog != null && catalog.currentUserUid != null) {
                catalog.deleteEpisode(episode.id).onFailure { err ->
                    Log.w(TAG, "Cloud delete episode failed: ${err.message}")
                }
            }
            recordAdminEvent("EPISODE_DELETED", "Deleted Ep ${episode.episodeNumber}: ${episode.title}", "Series: ${episode.seriesId}")
        }
    }

    fun adminClearAllProgress() {
        viewModelScope.launch {
            repository.clearAllProgress()
            _snackbarMessage.value = "All watch progress cleared"
        }
    }

    fun adminClearAllWatchlist() {
        viewModelScope.launch {
            repository.clearAllWatchlist()
            _snackbarMessage.value = "Watchlist cleared"
        }
    }

    fun adminRestoreDefaultCatalog() {
        viewModelScope.launch {
            repository.restoreDefaultCatalog()
            _snackbarMessage.value = "Default catalog restored"
        }
    }

    fun selectHomeCategory(categoryName: String) {
        _selectedHomeCategory.value = categoryName
    }

    fun adminSaveCategory(
        existing: CategoryItem?,
        name: String,
        description: String,
        sortOrder: Int,
        isVisible: Boolean,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanName = name.trim()
        val id = existing?.id ?: "cat_${UUID.randomUUID().toString().take(8)}"
        val item = CategoryItem(
            id = id,
            name = cleanName,
            description = description.trim(),
            sortOrder = sortOrder,
            isVisible = isVisible
        )
        viewModelScope.launch {
            repository.saveCategory(item, previousName = existing?.name)
                .onSuccess {
                    if (existing != null && _selectedHomeCategory.value.equals(existing.name, ignoreCase = true)) {
                        _selectedHomeCategory.value = cleanName
                    }
                    if (existing != null && _selectedGenre.value.equals(existing.name, ignoreCase = true)) {
                        _selectedGenre.value = cleanName
                    }
                    _snackbarMessage.value = if (existing == null) {
                        "Added category \"$cleanName\""
                    } else {
                        "Updated category \"$cleanName\""
                    }
                    mirrorCategoryToCloud(item)
                    recordAdminEvent(
                        actionType = "CATALOG_UPDATED",
                        title = if (existing == null) "Added category $cleanName" else "Updated category $cleanName",
                        details = if (isVisible) "Visible on Home & Discover" else "Hidden"
                    )
                    onSuccess()
                }
                .onFailure { err ->
                    onError(err.message ?: "Could not save category.")
                }
        }
    }

    fun adminToggleCategoryVisibility(category: CategoryItem) {
        viewModelScope.launch {
            val next = !category.isVisible
            repository.toggleCategoryVisibility(category.id, next)
            if (!next) {
                if (_selectedHomeCategory.value.equals(category.name, ignoreCase = true)) {
                    _selectedHomeCategory.value = "All"
                }
                if (_selectedGenre.value.equals(category.name, ignoreCase = true)) {
                    _selectedGenre.value = "All"
                }
            }
            _snackbarMessage.value = if (next) {
                "\"${category.name}\" is now visible"
            } else {
                "\"${category.name}\" hidden from Home & Discover"
            }
            mirrorCategoryToCloud(category.copy(isVisible = next))
        }
    }

    fun adminMoveCategory(category: CategoryItem, moveUp: Boolean) {
        viewModelScope.launch {
            repository.moveCategoryOrder(category.id, moveUp)
            val updated = repository.getAllCategoriesOnce().map { it.toDomain() }
            if (cloudCatalog?.currentUserUid != null) {
                updated.forEach { cloudCatalog.upsertCategory(it) }
            }
        }
    }

    fun adminDeleteCategory(category: CategoryItem) {
        viewModelScope.launch {
            repository.deleteCategory(category.id)
            if (_selectedHomeCategory.value.equals(category.name, ignoreCase = true)) {
                _selectedHomeCategory.value = "All"
            }
            if (_selectedGenre.value.equals(category.name, ignoreCase = true)) {
                _selectedGenre.value = "All"
            }
            _snackbarMessage.value = "Deleted category \"${category.name}\""
            val catalog = cloudCatalog
            if (catalog != null && catalog.currentUserUid != null) {
                catalog.deleteCategory(category.id).onFailure { err ->
                    Log.w(TAG, "Cloud delete category failed: ${err.message}")
                }
            }
            recordAdminEvent(
                actionType = "CATALOG_UPDATED",
                title = "Deleted category ${category.name}",
                details = "Removed from catalog"
            )
        }
    }

    fun adminRestoreDefaultCategories() {
        viewModelScope.launch {
            repository.restoreDefaultCategories()
            _snackbarMessage.value = "Default categories restored"
        }
    }

    fun selectPlan(tier: MembershipTier, cycle: BillingCycle) {
        viewModelScope.launch {
            repository.updateMembershipTier(tier, cycle)
            _showUpgradeSheet.value = false
            _upgradeHighlightTier.value = null
            _snackbarMessage.value = "Membership updated to ${tier.label}"
        }
    }

    fun updateDisplayName(name: String) {
        viewModelScope.launch {
            repository.updateDisplayName(name)
            _snackbarMessage.value = "Profile name updated"
        }
    }

    fun updateOwnAccount(
        displayName: String,
        email: String,
        currentPassword: String,
        newPassword: String,
        confirmPassword: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanName = displayName.trim()
        val cleanEmail = email.trim()
        if (cleanName.length < 2) {
            onError("Display name must be at least 2 characters.")
            return
        }
        if (!isValidEmail(cleanEmail)) {
            onError("Please enter a valid email / Gmail address.")
            return
        }
        if (newPassword.isNotEmpty() && newPassword != confirmPassword) {
            onError("New passwords do not match.")
            return
        }
        viewModelScope.launch {
            repository.updateOwnAccount(
                displayName = cleanName,
                newEmail = cleanEmail,
                currentPassword = currentPassword,
                newPassword = newPassword.ifEmpty { null }
            )
                .onSuccess { updated ->
                    if (cloudActivity?.currentUserUid != null) {
                        cloudActivity.updateCloudDisplayName(updated.displayName)
                    }
                    if (newPassword.isNotEmpty()) {
                        recordAdminEvent(
                            actionType = if (updated.role == AccountRole.ADMIN) "ADMIN_PASSWORD_CHANGED" else "USER_PASSWORD_CHANGED",
                            title = if (updated.role == AccountRole.ADMIN) "Admin password updated" else "User password updated: ${updated.displayName}",
                            details = "Updated in Edit Profile (PBKDF2 re-hashed)",
                            targetUserEmail = updated.email
                        )
                    }
                    _snackbarMessage.value = if (newPassword.isNotEmpty()) {
                        "Profile & password updated (${updated.email})"
                    } else {
                        "Profile updated (${updated.email})"
                    }
                    onSuccess()
                }
                .onFailure { err ->
                    onError(err.message ?: "Could not update profile.")
                }
        }
    }

    fun switchUserAccount(
        account: UserAccount,
        password: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (password.isBlank()) {
            onError("Enter password for ${account.email}.")
            return
        }
        viewModelScope.launch {
            repository.loginUser(account.email, password)
                .onSuccess { switched ->
                    _showAdminPanel.value = false
                    _snackbarMessage.value = "Switched to ${switched.displayName}"
                    onSuccess()
                }
                .onFailure { err ->
                    onError(err.message ?: "Incorrect password.")
                }
        }
    }

    fun setAutoplayNext(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoplayNext(enabled) }
    }

    fun setShowHdBadge(enabled: Boolean) {
        viewModelScope.launch { repository.setShowHdBadge(enabled) }
    }

    fun setShowPreviewCountdown(enabled: Boolean) {
        viewModelScope.launch { repository.setShowPreviewCountdown(enabled) }
    }

    fun setVideoQuality(quality: VideoQuality) {
        viewModelScope.launch {
            repository.setVideoQuality(quality)
            val qualityCloud = userQualityCloud
            if (qualityCloud != null && qualityCloud.currentUserUid != null) {
                qualityCloud.savePlaybackQuality(
                    videoQuality = quality,
                    downloadQuality = downloadQuality.value,
                    lastVideoId = _activePlayback.value?.video?.id.orEmpty()
                ).onFailure { err ->
                    Log.w(TAG, "Cloud video quality sync failed: ${err.message}")
                }
                _snackbarMessage.value = "Video quality synced live: ${quality.fullLabel}"
            } else {
                _snackbarMessage.value = "Video quality set to ${quality.fullLabel}"
            }
        }
    }

    fun toggleVideoLike(videoId: String) {
        viewModelScope.launch { repository.toggleVideoLike(videoId) }
    }

    fun toggleVideoDislike(videoId: String) {
        viewModelScope.launch { repository.toggleVideoDislike(videoId) }
    }

    fun addVideoComment(videoId: String, text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val account = currentAccount.value
        val author = account?.displayName ?: uiState.value.profile.displayName
        val isAdmin = account?.role == AccountRole.ADMIN
        viewModelScope.launch {
            repository.addComment(videoId, author, isAdmin, clean)
            _snackbarMessage.value = "Comment posted"
        }
    }

    fun likeVideoComment(commentId: Int) {
        viewModelScope.launch { repository.likeComment(commentId) }
    }

    fun deleteVideoComment(commentId: Int) {
        viewModelScope.launch {
            repository.deleteComment(commentId)
            _snackbarMessage.value = "Comment deleted"
        }
    }

    fun updateSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun selectGenre(genre: String) {
        _selectedGenre.value = genre
    }

    fun updateCuratorPrompt(prompt: String) {
        _curatorPrompt.value = prompt
    }

    fun askCurator(overrideQuery: String? = null) {
        val query = (overrideQuery ?: _curatorPrompt.value).trim()
        if (query.isEmpty()) {
            _curatorState.value = AiCuratorState.Error("Enter a mood or pick a chip so Curator can recommend titles.")
            return
        }
        _curatorPrompt.value = query
        val snapshot = uiState.value
        if (snapshot.videos.isEmpty()) return

        val recentTitles = snapshot.continueWatching.take(3).map { it.first.title }
        val watchlistTitles = snapshot.watchlistVideos.take(4).map { it.title }

        viewModelScope.launch {
            _curatorState.value = AiCuratorState.Loading
            try {
                val result = curatorAiService.curate(
                    userQuery = query,
                    catalog = snapshot.videos,
                    recentTitles = recentTitles,
                    watchlistTitles = watchlistTitles,
                    onStreamingStatus = { status ->
                        _curatorState.value = AiCuratorState.Streaming(status)
                    }
                )
                _curatorState.value = AiCuratorState.Success(
                    query = query,
                    headline = result.headline,
                    recommendations = result.recommendations
                )
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "AI curation timed out", e)
                _curatorState.value = AiCuratorState.Error("Curator timed out. Please try again.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "AI curation failed", e)
                _curatorState.value = AiCuratorState.Error(
                    e.localizedMessage ?: "Could not reach Crazy Hindi Curator. Check your connection and retry."
                )
            }
        }
    }

    fun clearCurator() {
        _curatorState.value = AiCuratorState.Idle
        _curatorPrompt.value = ""
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    private data class NavState(
        val tab: KinoTab,
        val selectedVideoId: String?,
        val activePlayback: ActivePlaybackSession?,
        val showUpgradeSheet: Boolean,
        val upgradeHighlightTier: MembershipTier?,
        val showAdminPanel: Boolean
    )

    private data class SearchState(
        val query: String,
        val genre: String,
        val homeCategory: String,
        val prompt: String,
        val categories: List<CategoryItem>
    )

    private data class DataSnapshot(
        val videos: List<VideoItem>,
        val watchlistIds: Set<String>,
        val progressMap: Map<String, WatchProgress>,
        val profile: MemberProfile,
        val preferences: PlaybackPreferences
    )

    class Factory(
        private val repository: KinoRepository,
        private val curatorAiService: CuratorAiService,
        private val cloudCatalog: CloudCatalogRepository? = null,
        private val userQualityCloud: UserQualityCloudRepository? = null,
        private val cloudActivity: CloudActivityRepository? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return KinoViewModel(repository, curatorAiService, cloudCatalog, userQualityCloud, cloudActivity) as T
        }
    }
}
