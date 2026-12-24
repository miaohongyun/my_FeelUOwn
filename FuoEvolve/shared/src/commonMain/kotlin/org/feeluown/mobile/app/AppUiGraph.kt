package org.feeluown.mobile

import org.feeluown.mobile.feature.community.CommunityDiscoveryController
import org.feeluown.mobile.playback.api.PlaybackSession

/** App-shell composition wiring. This graph owns no business state or lifecycle policy. */
interface AppUiGraph {
    val playbackSession: PlaybackSession
    val playback: PlaybackUiGraph
    val providerDetail: ProviderDetailUiGraph
    val home: HomeFeatureUiGraph
    val search: SearchRouteGraph
    val recognition: RecognitionRouteGraph
    val debugLogs: DebugLogFeatureController
    val providerCatalog: ProviderCatalogFeatureController
    val providerAuth: ProviderAuthFeatureController
    val settings: SettingsFeatureController
    val onboarding: OnboardingFeatureController?
    val localMusic: LocalMusicFeatureController
    val localPlaylist: LocalPlaylistFeatureController
    val sharedResources: SharedResourceActionPort
    /** The picker that guards downloads, so the user can choose the quality tier per download. */
    val downloadQuality: DownloadQualitySelectionPort get() = NoOpDownloadQualitySelectionPort
    /** The controller that pushes the current track to a renderer on the local network. */
    val castController: CastControllerPort get() = NoOpCastControllerPort
    /** The platform container, not an individual screen, owns the long-lived migration runner. */
    val playlistMigration: PlaylistMigrationFeatureController?
        get() = null
    /** Community source discovery / review center (阶段 D). Null on platforms that do not wire it. */
    val communityDiscovery: CommunityDiscoveryController?
        get() = null
    /** K6.22-K：歌曲级收藏 UI 契约，平台提供真实持久化仓储。 */
    val songFavorites: SongFavoritesUiPort
        get() = NoOpSongFavoritesUiPort
}

data class SearchRouteGraph(
    val controller: SearchFeatureController,
    val appPort: SearchAppPort,
    /** K6.14：真实参与搜索页的统一曲库服务；不再是未接入的组合层原型。 */
    val unifiedCatalog: UnifiedCatalogSearchService,
)

data class RecognitionRouteGraph(
    val controller: RecognitionFeatureController,
    val appPort: RecognitionAppPort,
)

fun createAppUiGraph(
    playbackSession: PlaybackSession,
    playbackNavigationPort: PlaybackNavigationPort,
    playbackPresentationPort: PlaybackPresentationPort,
    playbackQueueUiPort: PlaybackQueueUiPort,
    playbackSleepTimerPort: PlaybackSleepTimerPort,
    downloadActionPort: DownloadActionPort,
    playlistActionPort: PlaylistActionPort,
    providerTrackActionPort: ProviderTrackActionPort,
    localMusicActionPort: LocalMusicActionPort,
    playbackLyricsPort: PlaybackLyricsPort,
    replacementActionPort: ReplacementActionPort,
    debugLogFeatureController: DebugLogFeatureController,
    providerCatalogFeatureController: ProviderCatalogFeatureController,
    providerAuthFeatureController: ProviderAuthFeatureController,
    settingsFeatureController: SettingsFeatureController,
    onboardingFeatureController: OnboardingFeatureController?,
    providerDetailOwners: ProviderDetailOwners,
    localMusicFeatureController: LocalMusicFeatureController,
    localPlaylistFeatureController: LocalPlaylistFeatureController,
    homeFeatureController: HomeFeatureController,
    sharedResourceActionPort: SharedResourceActionPort,
    searchController: SearchFeatureController,
    searchAppPort: SearchAppPort,
    unifiedCatalogSearchService: UnifiedCatalogSearchService,
    recognitionController: RecognitionFeatureController,
    recognitionAppPort: RecognitionAppPort,
    downloadQuality: DownloadQualitySelectionPort = NoOpDownloadQualitySelectionPort,
    castController: CastControllerPort = NoOpCastControllerPort,
    playlistMigrationFeatureController: PlaylistMigrationFeatureController? = null,
    communityDiscoveryController: CommunityDiscoveryController? = null,
    songFavorites: SongFavoritesUiPort = NoOpSongFavoritesUiPort,
): AppUiGraph = EagerAppUiGraph(
    playbackSession = playbackSession,
    playback = createPlaybackUiGraph(
        navigation = playbackNavigationPort,
        presentation = playbackPresentationPort,
        queue = playbackQueueUiPort,
        sleepTimer = playbackSleepTimerPort,
        downloads = downloadActionPort,
        playlists = playlistActionPort,
        providerTrackActions = providerTrackActionPort,
        localMusicActions = localMusicActionPort,
        lyrics = playbackLyricsPort,
        replacement = replacementActionPort,
        cast = castController,
    ),
    providerDetail = createProviderDetailUiGraph(
        owners = providerDetailOwners,
        playbackQueue = playbackQueueUiPort,
        downloads = downloadActionPort,
        playlists = playlistActionPort,
        providerTrackActions = providerTrackActionPort,
    ),
    home = createHomeUiGraph(
        home = homeFeatureController,
        providerCatalog = providerCatalogFeatureController,
        playbackQueue = playbackQueueUiPort,
        downloads = downloadActionPort,
        playlists = playlistActionPort,
        providerTrackActions = providerTrackActionPort,
        localPlaylist = localPlaylistFeatureController,
        localMusic = localMusicFeatureController,
    ),
    search = SearchRouteGraph(searchController, searchAppPort, unifiedCatalogSearchService),
    recognition = RecognitionRouteGraph(recognitionController, recognitionAppPort),
    debugLogs = debugLogFeatureController,
    providerCatalog = providerCatalogFeatureController,
    providerAuth = providerAuthFeatureController,
    settings = settingsFeatureController,
    onboarding = onboardingFeatureController,
    localMusic = localMusicFeatureController,
    localPlaylist = localPlaylistFeatureController,
    sharedResources = sharedResourceActionPort,
    downloadQuality = downloadQuality,
    castController = castController,
    playlistMigration = playlistMigrationFeatureController,
    communityDiscovery = communityDiscoveryController,
    songFavorites = songFavorites,
)

/**
 * Creates a graph whose feature owners are resolved only when the corresponding UI surface reads
 * them. Desktop uses this to keep onboarding and the initial loading screen small.
 */
internal fun createLazyAppUiGraph(
    playbackSession: () -> PlaybackSession,
    playback: () -> PlaybackUiGraph,
    providerDetail: () -> ProviderDetailUiGraph,
    home: () -> HomeFeatureUiGraph,
    search: () -> SearchRouteGraph,
    recognition: () -> RecognitionRouteGraph,
    debugLogs: () -> DebugLogFeatureController,
    providerCatalog: () -> ProviderCatalogFeatureController,
    providerAuth: () -> ProviderAuthFeatureController,
    settings: () -> SettingsFeatureController,
    onboarding: () -> OnboardingFeatureController?,
    localMusic: () -> LocalMusicFeatureController,
    localPlaylist: () -> LocalPlaylistFeatureController,
    sharedResources: () -> SharedResourceActionPort,
    downloadQuality: () -> DownloadQualitySelectionPort = { NoOpDownloadQualitySelectionPort },
    castController: () -> CastControllerPort = { NoOpCastControllerPort },
    playlistMigration: () -> PlaylistMigrationFeatureController? = { null },
    communityDiscovery: () -> CommunityDiscoveryController? = { null },
    songFavorites: () -> SongFavoritesUiPort = { NoOpSongFavoritesUiPort },
): AppUiGraph = LazyAppUiGraph(
    playbackSession = playbackSession,
    playback = playback,
    providerDetail = providerDetail,
    home = home,
    search = search,
    recognition = recognition,
    debugLogs = debugLogs,
    providerCatalog = providerCatalog,
    providerAuth = providerAuth,
    settings = settings,
    onboarding = onboarding,
    localMusic = localMusic,
    localPlaylist = localPlaylist,
    sharedResources = sharedResources,
    downloadQuality = downloadQuality,
    castController = castController,
    playlistMigration = playlistMigration,
    communityDiscovery = communityDiscovery,
    songFavorites = songFavorites,
)

private data class EagerAppUiGraph(
    override val playbackSession: PlaybackSession,
    override val playback: PlaybackUiGraph,
    override val providerDetail: ProviderDetailUiGraph,
    override val home: HomeFeatureUiGraph,
    override val search: SearchRouteGraph,
    override val recognition: RecognitionRouteGraph,
    override val debugLogs: DebugLogFeatureController,
    override val providerCatalog: ProviderCatalogFeatureController,
    override val providerAuth: ProviderAuthFeatureController,
    override val settings: SettingsFeatureController,
    override val onboarding: OnboardingFeatureController?,
    override val localMusic: LocalMusicFeatureController,
    override val localPlaylist: LocalPlaylistFeatureController,
    override val sharedResources: SharedResourceActionPort,
    override val downloadQuality: DownloadQualitySelectionPort,
    override val castController: CastControllerPort,
    override val playlistMigration: PlaylistMigrationFeatureController?,
    override val communityDiscovery: CommunityDiscoveryController?,
    override val songFavorites: SongFavoritesUiPort,
) : AppUiGraph

private class LazyAppUiGraph(
    playbackSession: () -> PlaybackSession,
    playback: () -> PlaybackUiGraph,
    providerDetail: () -> ProviderDetailUiGraph,
    home: () -> HomeFeatureUiGraph,
    search: () -> SearchRouteGraph,
    recognition: () -> RecognitionRouteGraph,
    debugLogs: () -> DebugLogFeatureController,
    providerCatalog: () -> ProviderCatalogFeatureController,
    providerAuth: () -> ProviderAuthFeatureController,
    settings: () -> SettingsFeatureController,
    onboarding: () -> OnboardingFeatureController?,
    localMusic: () -> LocalMusicFeatureController,
    localPlaylist: () -> LocalPlaylistFeatureController,
    sharedResources: () -> SharedResourceActionPort,
    downloadQuality: () -> DownloadQualitySelectionPort,
    castController: () -> CastControllerPort,
    playlistMigration: () -> PlaylistMigrationFeatureController?,
    communityDiscovery: () -> CommunityDiscoveryController?,
    songFavorites: () -> SongFavoritesUiPort,
) : AppUiGraph {
    override val playbackSession: PlaybackSession by lazy(playbackSession)
    override val playback: PlaybackUiGraph by lazy(playback)
    override val providerDetail: ProviderDetailUiGraph by lazy(providerDetail)
    override val home: HomeFeatureUiGraph by lazy(home)
    override val search: SearchRouteGraph by lazy(search)
    override val recognition: RecognitionRouteGraph by lazy(recognition)
    override val debugLogs: DebugLogFeatureController by lazy(debugLogs)
    override val providerCatalog: ProviderCatalogFeatureController by lazy(providerCatalog)
    override val providerAuth: ProviderAuthFeatureController by lazy(providerAuth)
    override val settings: SettingsFeatureController by lazy(settings)
    override val onboarding: OnboardingFeatureController? by lazy(onboarding)
    override val localMusic: LocalMusicFeatureController by lazy(localMusic)
    override val localPlaylist: LocalPlaylistFeatureController by lazy(localPlaylist)
    override val sharedResources: SharedResourceActionPort by lazy(sharedResources)
    override val downloadQuality: DownloadQualitySelectionPort by lazy(downloadQuality)
    override val castController: CastControllerPort by lazy(castController)
    override val playlistMigration: PlaylistMigrationFeatureController? by lazy(playlistMigration)
    override val communityDiscovery: CommunityDiscoveryController? by lazy(communityDiscovery)
    override val songFavorites: SongFavoritesUiPort by lazy(songFavorites)
}
