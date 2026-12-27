package org.feeluown.mobile

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.feeluown.mobile.lossless.LosslessDownloadQualityResolver
import org.feeluown.mobile.lossless.LosslessEnhancer
import org.feeluown.mobile.lossless.LosslessPlaybackProvider
import org.feeluown.mobile.persistence.listening.AndroidListeningHistoryDriverFactory
import org.feeluown.mobile.persistence.listening.SqlDelightListeningHistoryStore
import org.feeluown.mobile.playback.api.PlaybackSession
import org.feeluown.mobile.playback.api.PlaybackSessionStatus
import org.feeluown.mobile.feature.community.CommunityDiscoveryFactory
import org.feeluown.mobile.feature.community.RealCommunityDiscoveryController
import org.feeluown.mobile.source.SourceCatalogRuntime
import org.feeluown.mobile.source.SourceUpdateHost

internal class AndroidAppContainer(
    private val application: Application,
) : AutoCloseable {
    private val context: Context = application.applicationContext
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var lyriconLyricsPublisher: LyriconLyricsPublisher? = null
    private var bydInstrumentLyricsPublisher: BydInstrumentLyricsPublisher? = null
    private var bluetoothLyricsPublisher: BluetoothLyricsPublisher? = null

    init {
        // K6.25-C8：生产注入真实 suspend 系统 DNS 解析（Dispatchers.IO + 1.5s 超时），
        // 供 AggregateUrlPolicy 拦截解析到私网/回环/ULA 的域名（防 DNS 重绑定）。
        AndroidDnsInjection.install()
        // MediaSessionService can be the process entry point after process recreation. When the
        // compatibility feature was already enabled, restore the process-scoped playback runtime
        // after the current service/activity initialization stack has completed.
        appScope.launch {
            yield()
            if (settingsRepository.awaitSettings().bluetoothLyricsEnabled) playbackSession
        }
        // K6.25-D：仅当用户启用脚本类来源时才调度后台脚本发现/更新 Worker；
        // 默认 4 源不后台跑社区脚本发现。
        appScope.launch {
            yield()
            val settings = settingsRepository.awaitSettings()
            AndroidBackgroundWorkerPolicy.scheduleScriptWorkersIfNeeded(
                enabledProviderIds = settings.enabledProviderIds,
                enqueueUpdate = { AndroidSourceUpdateWorker.enqueue(context) },
                enqueueDiscovery = { AndroidCommunityDiscoveryWorker.enqueue(context) },
            )
        }
        // 启动补查：距上次成功检查超过 24 小时时立刻在后台跑一次，不阻塞首屏。
        // 仅在已启用脚本来源时才做脚本目录补查，避免默认新装触发脚本更新。
        appScope.launch {
            yield()
            val settings = settingsRepository.awaitSettings()
            if (AndroidBackgroundWorkerPolicy.shouldScheduleScriptWorkers(settings.enabledProviderIds)) {
                runCatching { sourceUpdateHost.checkIfDue() }
            }
        }
    }

    private val providerCredentialStore: AndroidProviderCredentialStore by lazy {
        AndroidProviderCredentialStore(context)
    }

    /** 受控音源目录：安装状态、签名校验、脚本执行都从这一个入口走。 */
    val sourceCatalogRuntime: SourceCatalogRuntime by lazy {
        SourceCatalogRuntime(
            quarantine = { settingsRepository.state.value.settings.quarantinedScriptIds },
        )
    }

    val sourceUpdateHost: SourceUpdateHost by lazy {
        SourceUpdateHost(
            runtime = sourceCatalogRuntime,
            settings = settingsRepository,
            providerRegistry = providerGraph.registry,
        )
    }

    /**
     * 社区音源发现与审核中心（阶段 D）：与受控目录 sourceUpdateHost 严格分开。
     * Repository 只构造一次，UI Controller 与后台 Worker 共用同一实例与同一持久化状态。
     */
    val communityDiscoveryRepository by lazy {
        CommunityDiscoveryFactory.createRepository()
    }

    val communityDiscoveryController: RealCommunityDiscoveryController by lazy {
        RealCommunityDiscoveryController(
            repository = communityDiscoveryRepository,
            scope = appScope,
            downloader = CommunityDiscoveryFactory.createDownloader(),
        )
    }

    private val dynamicProviders: DynamicProviderDependencies by lazy {
        DynamicProviderDependencies(
            scriptSource = sourceCatalogRuntime.scripts,
            jamendoClientId = {
                settingsRepository.state.value.settings.jamendoClientId.takeIf(String::isNotBlank)
            },
        )
    }

    private val providerGraph: FuoProviderGraph by lazy {
        createFuoProviderGraph(
            credentials = providerCredentialStore,
            persistentCache = AndroidProviderCacheStore(context),
            isCellularConnection = ::isCellularConnection,
            dynamicProviders = dynamicProviders,
        )
    }

    private val losslessEnhancer: LosslessEnhancer by lazy {
        LosslessEnhancer(
            context = context,
            settingsRepository = settingsRepository,
            isCellularConnection = ::isCellularConnection,
        )
    }

    private val basePlaybackProvider: PlaybackProviderPort by lazy {
        createAppPlaybackProviderPort(
            providerRegistry = providerGraph.registry,
            providerSearch = providerGraph.search,
            providerCatalog = providerGraph.content,
            providerPlaybackSource = providerGraph.playbackSource,
            sourceCapabilities = createProductionSourceCapabilityRegistry(),
            enabledProviderIds = { settingsRepository.state.value.settings.effectiveEnabledProviderIds() },
            providerOrder = { DEFAULT_PROVIDER_ORDER_IDS },
        )
    }

    /** 播放服务与 UI 都通过该入口解析音源，这里统一挂上无损替换能力。 */
    val playbackProvider: PlaybackProviderPort by lazy {
        LosslessPlaybackProvider(delegate = basePlaybackProvider, enhancer = losslessEnhancer)
    }

    val providerCredentialBackup: AndroidProviderCredentialBackup by lazy {
        AndroidProviderCredentialBackup(
            credentialStore = providerCredentialStore,
            providerRegistry = providerGraph.registry,
            providerAuth = providerGraph.auth,
        )
    }

    private fun isCellularConnection(): Boolean {
        val connectivityManager = application.getSystemService(ConnectivityManager::class.java)
        val network = connectivityManager.activeNetwork ?: return false
        val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    }

    private val offlineAssetStore: AndroidOfflineAssetStore by lazy { AndroidOfflineAssetStore(context) }
    private val indexedLocalRepository: LocalMusicRepository by lazy {
        AndroidIndexedLocalMusicRepository(context = context, assetStore = offlineAssetStore)
    }
    private val localRepository: LocalMusicRepository by lazy {
        AndroidCoalescingLocalMusicRepository(
            delegate = indexedLocalRepository,
            assetStore = offlineAssetStore,
        )
    }
    private val localPlaylistRepository: AndroidLocalPlaylistRepository by lazy { AndroidLocalPlaylistRepository(context) }
    private val rawDownloadRepository: AndroidDownloadRepository by lazy {
        AndroidDownloadRepository(
            context = context,
            providerRepository = playbackProvider,
            onBackgroundWorkChanged = { tasks -> FuoDownloadService.update(context, tasks) },
        )
    }
    private val downloadRepository: DownloadRepository by lazy {
        AndroidOfflineAwareDownloadRepository(delegate = rawDownloadRepository, assetStore = offlineAssetStore, scope = appScope)
    }
    private val playbackEngine: AndroidNativeAudioEngine by lazy { AndroidNativeAudioEngine(context, appScope) }
    val settingsRepository: AppSettingsRepository by lazy { createAndroidAppSettingsRepository(context, appScope) }
    private val appUpdateController: AppUpdateController by lazy {
        AndroidAppUpdateController(
            context = context,
            settingsRepository = settingsRepository,
            scope = appScope,
        )
    }
    private val providerSessionRepository: ProviderSessionRepository by lazy { DefaultProviderSessionRepository(providerGraph.auth) }
    private val navigator by lazy { AppNavigator() }
    private val trackNavigationPort: TrackNavigationPort by lazy { createTrackNavigationPort(navigator) }
    private val homeRefreshPort: HomeRefreshPort by lazy { createHomeRefreshPort { homeFeatureController } }
    private val oauthDeviceCodeAssistant: OAuthDeviceCodeAssistant by lazy { AndroidOAuthDeviceCodeAssistant(context) }

    private val playbackQueueStore: AndroidPlaybackQueueStore by lazy { AndroidPlaybackQueueStore(context) }
    internal val currentRepeatMode: RepeatMode get() = playbackQueueStore.latestRepeatMode()
    private val listeningHistorySink: ListeningHistorySink by lazy {
        SqlDelightListeningHistoryStore(AndroidListeningHistoryDriverFactory(context))
    }
    private val playbackResumeStore: AndroidPlaybackResumeStore by lazy { AndroidPlaybackResumeStore(context) }
    private val resourceCacheRepository: AndroidResourceCacheRepository by lazy { AndroidResourceCacheRepository(context) }
    private val debugLogRepository: AndroidDebugLogRepository by lazy {
        AndroidDebugLogRepository(context, (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
    }
    private val debugLogFeatureController: DebugLogFeatureController by lazy {
        createDebugLogFeatureController(debugLogRepository, appScope)
    }
    private val audioRecognitionRepository: AndroidAudioRecognitionRepository by lazy { AndroidAudioRecognitionRepository(context) }

    private val searchController: SearchFeatureController by lazy {
        val initialSettings = settingsRepository.state.value.settings
        createSearchFeatureController(
            providerRepository = providerGraph.search,
            localRepository = localRepository,
            scope = appScope,
            providerIdsForSearch = {
                val registeredProviderIds = providerGraph.registry.availableProviderIds()
                settingsRepository.state.value.settings.comprehensiveSearchProviderIdsForFeature().filter(registeredProviderIds::contains)
            },
            providerExists = { it in providerGraph.registry.availableProviderIds() },
            openSearch = { navigator.navigate(AppRoute.Search) },
            onPreferencesChanged = { searchScope, selectedProviderId ->
                appScope.launch {
                    settingsRepository.update { settings ->
                        settings.copy(searchScope = searchScope, selectedSearchProviderId = selectedProviderId)
                    }
                }
            },
            initialState = SearchUiState(
                searchScope = initialSettings.searchScope,
                selectedSearchProviderId = initialSettings.selectedSearchProviderId,
            ),
        )
    }

    private val unifiedCatalogSearchService: UnifiedCatalogSearchService by lazy {
        createUnifiedCatalogSearchService(
            providerRepository = providerGraph.search,
            localRepository = localRepository,
            capabilities = createProductionSourceCapabilityRegistry(),
            scope = appScope,
            providerIdsForSearch = {
                val registeredProviderIds = providerGraph.registry.availableProviderIds()
                settingsRepository.state.value.settings.comprehensiveSearchProviderIdsForFeature().filter(registeredProviderIds::contains)
            },
            enabledProviderIds = { settingsRepository.state.value.settings.effectiveEnabledProviderIds() },
            scopeProvider = { searchController.uiState.value.searchScope },
            selectedProviderId = { searchController.uiState.value.selectedSearchProviderId },
        )
    }

    private val recognitionController: RecognitionFeatureController by lazy {
        createRecognitionFeatureController(
            repository = audioRecognitionRepository,
            scope = appScope,
            isPlaybackActive = { playbackEngine.state.value.status == PlayerStatus.Playing },
            pausePlayback = playbackEngine::pause,
            resumePlayback = playbackEngine::resume,
        )
    }

    private val providerCatalogFeatureController: ProviderCatalogFeatureController by lazy {
        createProviderCatalogFeatureController(
            providerRegistry = providerGraph.registry,
            providerCatalog = providerGraph.content,
            sessionRepository = providerSessionRepository,
            settingsRepository = settingsRepository,
            scope = appScope,
            onHomeRefreshNeeded = { section ->
                when (section) {
                    null -> homeRefreshPort.markAllStale()
                    ProviderDisplaySection.Recommend -> homeRefreshPort.markHomeSectionStale(HomeSection.Recommend)
                    ProviderDisplaySection.Explore -> homeRefreshPort.markHomeSectionStale(HomeSection.Music)
                    ProviderDisplaySection.Mine -> homeRefreshPort.markHomeSectionStale(HomeSection.Mine)
                    ProviderDisplaySection.Search,
                    ProviderDisplaySection.Replace -> Unit
                }
            },
        )
    }

    private val playlistMigrationFeatureController: PlaylistMigrationFeatureController by lazy {
        createPlaylistMigrationFeatureController(
            storage = createAndroidMigrationDocumentStorage(context),
            registry = providerGraph.registry,
            catalog = providerGraph.content,
            library = providerGraph.content,
            search = providerGraph.search,
            candidateProvider = createPlaylistMigrationCandidateProvider(playbackProvider),
            scope = appScope,
        )
    }

    private val localPlaylistFeatureController: LocalPlaylistFeatureController by lazy {
        createLocalPlaylistFeatureController(
            repository = localPlaylistRepository,
            navigator = navigator,
            scope = appScope,
            providers = { providerCatalogFeatureController.uiState.value.providers },
            enabledProviderIds = { settingsRepository.state.value.settings.effectiveEnabledProviderIds() },
            providerSearch = providerGraph.search,
            playbackQueue = playbackFeatureOwner.transport,
        )
    }

    private val localMusicFeatureController: LocalMusicFeatureController by lazy {
        createLocalMusicFeatureController(
            repository = localRepository,
            providerSearch = providerGraph.search,
            providerPlaybackSource = providerGraph.playbackSource,
            navigator = navigator,
            settingsRepository = settingsRepository,
            providers = { providerCatalogFeatureController.uiState.value.providers },
            isLocalMusicSectionActive = {
                val settings = settingsRepository.state.value.settings
                settings.homeSection == HomeSection.Mine && settings.mineSection == MineSection.LocalMusic
            },
            scope = appScope,
            onTrackUpdated = { trackId, track -> playbackFeatureOwner.updateTrackCopies(trackId, track) },
        )
    }

    private val downloadActionPort: DownloadFeaturePorts by lazy {
        createDownloadActionPort(
            playbackProvider = playbackProvider,
            downloadRepository = downloadRepository,
            localRepository = localRepository,
            localMusicController = localMusicFeatureController,
            settingsRepository = settingsRepository,
            scope = appScope,
            isLocalMusicSectionActive = {
                val settings = settingsRepository.state.value.settings
                settings.homeSection == HomeSection.Mine && settings.mineSection == MineSection.LocalMusic
            },
            qualityResolver = LosslessDownloadQualityResolver(
                delegate = providerGraph.qualityResolver,
                enhancer = losslessEnhancer,
            ),
        )
    }

    private val playbackFeatureOwner: PlaybackFeatureOwner by lazy {
        createPlaybackFeatureOwner(
            playbackProvider = playbackProvider,
            playbackEngine = playbackEngine,
            playbackQueueStore = playbackQueueStore,
            settingsRepository = settingsRepository,
            downloadActions = downloadActionPort,
            scope = appScope,
            openTrackDetail = trackNavigationPort::open,
            listeningHistorySink = listeningHistorySink,
        ).also(::startLosslessPrefetch)
    }

    /**
     * 当前歌曲一开始播放，就为队列里的下一首预取无损音源。
     *
     * 预取只在后台进行：命中缓存的歌曲会在下一首开始前就准备好本地 FLAC，
     * 这样连播时不会每首都等一次检索/下载。
     */
    private fun startLosslessPrefetch(owner: PlaybackFeatureOwner) {
        appScope.launch {
            owner.playbackState
                .map { state -> state.currentTrack?.id to state.queue }
                .distinctUntilChanged()
                .collect { (currentTrackId, queue) ->
                    if (currentTrackId == null) return@collect
                    val index = queue.indexOfFirst { it.id == currentTrackId }
                    if (index < 0) return@collect
                    losslessEnhancer.prefetch(queue.getOrNull(index + 1))
                }
        }
    }

    private val providerDetailOwners: ProviderDetailOwners by lazy {
        createProviderDetailOwners(
            providerRepository = providerGraph.content,
            playbackQueue = playbackFeatureOwner.transport,
            settingsRepository = settingsRepository,
            providerCatalog = providerCatalogFeatureController,
            navigator = navigator,
            scope = appScope,
            onProviderMutation = { homeRefreshPort.refreshMine() },
        )
    }

    private val homeFeatureController: HomeFeatureController by lazy {
        createHomeFeatureController(
            providerRepository = providerGraph.content,
            providerCatalog = providerCatalogFeatureController,
            providerDetails = providerDetailOwners,
            playbackQueue = playbackFeatureOwner.transport,
            localPlaylist = localPlaylistFeatureController,
            localMusic = localMusicFeatureController,
            settingsRepository = settingsRepository,
            navigator = navigator,
            scope = appScope,
        )
    }

    private val playlistActionPort: PlaylistActionPort by lazy {
        createPlaylistActionPort(
            providerLibrary = providerGraph.content,
            providerCatalog = providerCatalogFeatureController,
            providerDetails = providerDetailOwners,
            localPlaylist = localPlaylistFeatureController,
            scope = appScope,
            onProviderMutation = { homeRefreshPort.refreshMine() },
        )
    }

    private val providerTrackActionPort: ProviderTrackActionPort by lazy {
        createProviderTrackActionPort(
            providerCatalogRepository = providerGraph.content,
            providerLibrary = providerGraph.content,
            providerCatalog = providerCatalogFeatureController,
            providerDetails = providerDetailOwners,
            searchController = searchController,
            playbackNavigation = playbackFeatureOwner.navigation,
            playbackQueue = playbackFeatureOwner.transport,
            scope = appScope,
            refreshMineContent = homeRefreshPort::refreshMine,
        )
    }

    private val providerAuthFeatureController: ProviderAuthFeatureController by lazy {
        createProviderAuthFeatureController(
            providerAuth = providerGraph.auth,
            sessionRepository = providerSessionRepository,
            oauthDeviceCodeAssistant = oauthDeviceCodeAssistant,
            scope = appScope,
            providerName = { providerId ->
                providerCatalogFeatureController.uiState.value.availableProviders
                    .firstOrNull { it.providerId == providerId }?.providerName ?: providerId
            },
            onSessionChanged = homeRefreshPort::markAllStale,
        )
    }

    private val settingsFeatureController: SettingsFeatureController by lazy {
        createSettingsFeatureController(
            settingsRepository = settingsRepository,
            providerAudioQuality = providerGraph.audioQuality,
            downloadRepository = downloadRepository,
            resourceCacheRepository = resourceCacheRepository,
            localMusicController = localMusicFeatureController,
            debugLogViewerAvailable = debugLogFeatureController.isAvailable,
            navigator = navigator,
            scope = appScope,
            bydInstrumentLyricsAvailable = isBydInstrumentLyricsAvailable(),
            appUpdateController = appUpdateController,
            sourceUpdateHost = sourceUpdateHost,
        )
    }

    private val onboardingFeatureController: OnboardingFeatureController by lazy {
        createOnboardingFeatureController(
            providerRegistry = providerGraph.registry,
            settingsRepository = settingsRepository,
            providerCatalog = providerCatalogFeatureController,
            scope = appScope,
        )
    }

    private val sharedResourceActionPort: SharedResourceActionPort by lazy {
        createSharedResourceActionPort(
            providerRegistry = providerGraph.registry,
            providerCatalog = providerCatalogFeatureController,
            providerDetails = providerDetailOwners,
            searchController = searchController,
            settingsRepository = settingsRepository,
            scope = appScope,
            onProviderConfigurationChanged = homeRefreshPort::markAllStale,
        )
    }

    private val searchAppPort: SearchAppPort by lazy {
        DefaultSearchAppPort(
            searchController = searchController,
            providerSessions = { providerSessionRepository.state.value },
            playbackQueue = playbackFeatureOwner.transport,
            downloads = downloadActionPort,
            playlists = playlistActionPort,
            providerTrackActions = providerTrackActionPort,
            navigator = navigator,
            onSearchClosed = { unifiedCatalogSearchService.clear() },
            settingsState = { settingsRepository.state.value },
        )
    }

    private val recognitionAppPort: RecognitionAppPort by lazy {
        DefaultRecognitionAppPort(
            isProviderEnabled = { providerId -> providerSessionRepository.state.value.providers.any { it.providerId == providerId } },
            loadTrackDetail = providerGraph.content::trackDetail,
            navigator = navigator,
        )
    }

    private val playbackPresentationPort: PlaybackPresentationPort by lazy {
        DefaultPlaybackPresentationPort(
            playbackEngine = playbackEngine,
            queuePort = playbackFeatureOwner.transport,
            settingsRepository = settingsRepository,
            scope = appScope,
        )
    }

    private val playbackSession: PlaybackSession by lazy(::wirePlaybackRuntime)

    /** The local proxy that re-publishes the provider stream for the renderer. */
    private val castStreamServer = AndroidCastStreamServer()

    private val castController: CastControllerPort by lazy {
        createCastControllerPort(
            discovery = AndroidCastDiscovery(context),
            transport = AndroidCastTransport(),
            stream = castStreamServer,
            playbackSource = providerGraph.playbackSource,
            playbackSession = playbackSession,
            presentation = playbackPresentationPort,
            queue = playbackFeatureOwner.transport,
            scope = appScope,
        )
    }

    val appUiGraph: AppUiGraph by lazy {
        createAppUiGraph(
            playbackSession = playbackSession,
            playbackNavigationPort = playbackFeatureOwner.navigation,
            playbackPresentationPort = playbackPresentationPort,
            playbackQueueUiPort = playbackFeatureOwner.transport,
            playbackSleepTimerPort = playbackFeatureOwner.sleepTimer,
            downloadActionPort = downloadActionPort,
            downloadQuality = downloadActionPort,
            playlistActionPort = playlistActionPort,
            providerTrackActionPort = providerTrackActionPort,
            localMusicActionPort = localMusicFeatureController,
            playbackLyricsPort = playbackFeatureOwner.lyrics,
            replacementActionPort = playbackFeatureOwner.replacement,
            debugLogFeatureController = debugLogFeatureController,
            providerCatalogFeatureController = providerCatalogFeatureController,
            providerAuthFeatureController = providerAuthFeatureController,
            settingsFeatureController = settingsFeatureController,
            onboardingFeatureController = onboardingFeatureController,
            providerDetailOwners = providerDetailOwners,
            localMusicFeatureController = localMusicFeatureController,
            localPlaylistFeatureController = localPlaylistFeatureController,
            homeFeatureController = homeFeatureController,
            sharedResourceActionPort = sharedResourceActionPort,
            searchController = searchController,
            searchAppPort = searchAppPort,
            unifiedCatalogSearchService = unifiedCatalogSearchService,
            recognitionController = recognitionController,
            recognitionAppPort = recognitionAppPort,
            castController = castController,
            playlistMigrationFeatureController = playlistMigrationFeatureController,
            communityDiscoveryController = communityDiscoveryController,
            songFavorites = DefaultSongFavoritesUiPort(createSongFavoritesRepository(context)),
        )
    }

    private val appBackCoordinator: AppBackCoordinator by lazy {
        createAppBackCoordinator(
            navigator = navigator,
            playbackNavigationPort = playbackFeatureOwner.navigation,
            playlistActionPort = playlistActionPort,
            providerTrackActionPort = providerTrackActionPort,
            localMusicFeatureController = localMusicFeatureController,
            providerDetailOwners = providerDetailOwners,
            searchAppPort = searchAppPort,
            recognitionController = recognitionController,
            settingsFeatureController = settingsFeatureController,
            localPlaylistFeatureController = localPlaylistFeatureController,
        )
    }

    val appViewModel: FuoAppViewModel by lazy {
        FuoAppViewModel(
            settingsRepository = settingsRepository,
            navigator = navigator,
            recognitionController = recognitionController,
            backCoordinator = appBackCoordinator,
        )
    }

    private fun wirePlaybackRuntime(): PlaybackSession {
        val session = createPlaybackRuntimeSession(
            playbackState = playbackFeatureOwner.playbackState,
            playbackEngine = playbackEngine,
            transportCoordinator = playbackFeatureOwner.transport,
            startFailureSource = playbackFeatureOwner.startFailureSource,
            scope = appScope,
            onUserPause = playbackFeatureOwner::notifyUserPauseRequested,
            onUserResume = playbackFeatureOwner::notifyUserResumeRequested,
        )
        settingsFeatureController.setStatusBarLyricsAvailability(isLyriconInstalled(context))
        settingsFeatureController.setBluetoothLyricsAvailability(true)
        lyriconLyricsPublisher = LyriconLyricsPublisher(
            context = context,
            playbackSession = session,
            statusBarLyricsEnabled = settingsRepository.state
                .map { state -> state.settings.statusBarLyricsEnabled }
                .distinctUntilChanged(),
            scope = appScope,
        ).also(LyriconLyricsPublisher::start)
        bluetoothLyricsPublisher = BluetoothLyricsPublisher(
            context = context,
            playbackSession = session,
            enabled = settingsRepository.state
                .map { state -> state.settings.bluetoothLyricsEnabled }
                .distinctUntilChanged(),
        ).also(BluetoothLyricsPublisher::start)
        if (isBydInstrumentLyricsAvailable()) {
            bydInstrumentLyricsPublisher = BydInstrumentLyricsPublisher(
                context = context,
                playbackSession = session,
                enabled = settingsRepository.state
                    .map { state -> state.settings.bydInstrumentLyricsEnabled }
                    .distinctUntilChanged(),
                scope = appScope,
            ).also(BydInstrumentLyricsPublisher::start)
        }

        FuoPlaybackService.transportControls = object : FuoPlaybackService.TransportControls {
            override fun toggle() = session.toggle()
            override fun play() = session.play()
            override fun pause() = session.pause()
            override fun previous() = session.previous()
            override fun next() = session.next()
        }

        appScope.launch {
            session.state.map { state ->
                Triple(state.currentTrack?.id, state.lyrics, state.lyricsAlignmentOffsetMs)
            }.distinctUntilChanged().collect { (trackId, lyrics, alignmentOffsetMs) ->
                if (trackId != null) {
                    playbackEngine.publishLockScreenLyrics(trackId, lyrics, alignmentOffsetMs)
                }
            }
        }
        appScope.launch {
            session.state.map { state ->
                Triple(state.currentTrack?.id, state.status, state.queueTrackIds to state.queueIndex)
            }.distinctUntilChanged().collect { (trackId, status, _) ->
                playbackEngine.republishRestoredState()
                if (trackId != null && (status == PlaybackSessionStatus.Playing || status == PlaybackSessionStatus.Paused)) {
                    // Keep synchronous durable commits, but perform them off the main thread in order.
                    withContext(Dispatchers.IO) {
                        playbackQueueStore.flushLatest()
                        playbackResumeStore.flush()
                    }
                }
            }
        }
        return session
    }

    override fun close() {
        FuoPlaybackService.transportControls = null
        castStreamServer.close()
        bluetoothLyricsPublisher?.close()
        bluetoothLyricsPublisher = null
        bydInstrumentLyricsPublisher?.close()
        bydInstrumentLyricsPublisher = null
        lyriconLyricsPublisher?.close()
        lyriconLyricsPublisher = null
        appScope.cancel()
    }
}
