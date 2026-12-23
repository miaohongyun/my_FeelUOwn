package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope

typealias SearchFeatureController = SearchFeatureOwner<MusicTrack, ProviderSearchResults>
typealias SearchUiState = SearchFeatureState<MusicTrack, ProviderSearchResults>

/** Preserves the existing application-facing state constructor while ownership lives in :feature:search. */
@Suppress("FunctionName")
fun SearchUiState(
    query: String = "",
    searchScope: SearchScope = SearchScope.All,
    selectedSearchProviderId: String? = null,
    searchResults: List<MusicTrack> = emptyList(),
    providerSearchResults: ProviderSearchResults = ProviderSearchResults(),
    providerSearchTab: ProviderSearchTab = ProviderSearchTab.Comprehensive,
    isLoading: Boolean = false,
    message: String? = null,
): SearchUiState = SearchFeatureState(
    providerSearchResults = providerSearchResults,
    query = query,
    searchScope = searchScope,
    selectedSearchProviderId = selectedSearchProviderId,
    searchResults = searchResults,
    providerSearchTab = providerSearchTab,
    isLoading = isLoading,
    message = message,
)

/** Composition-root binding from application repositories to the physical Search feature module. */
fun createSearchFeatureController(
    providerRepository: ProviderSearchRepository,
    localRepository: LocalMusicRepository,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    providerExists: (String) -> Boolean,
    openSearch: () -> Unit,
    onPreferencesChanged: (SearchScope, String?) -> Unit,
    initialState: SearchUiState = SearchUiState(),
): SearchFeatureController = createSearchFeatureOwner(
    providerRepository = SearchProviderRepository { keyword, providerId ->
        providerRepository.searchAll(keyword, providerId)
    },
    localRepository = SearchLocalRepository(localRepository::search),
    resultOperations = AppSearchResultOperations,
    scope = scope,
    providerIdsForSearch = providerIdsForSearch,
    providerExists = providerExists,
    openSearch = openSearch,
    onPreferencesChanged = onPreferencesChanged,
    failureMessage = { throwable, providerId ->
        throwable.providerFailureOrNull(providerId)?.userMessage
            ?: throwable.toUserFacingMessage("搜索失败，请稍后重试")
    },
    initialState = initialState,
)

/** Keeps Recognition -> Search integration primitive at the physical feature boundary. */
fun SearchFeatureController.searchRecognizedSong(song: RecognizedSong) {
    searchRecognitionResult(song.title, song.artists)
}

/**
 * K6.14 生产来源能力注册表。
 *
 * 只把当前新安装默认启用的来源声明为可解析播放且提供完整曲目；其他来源仍按保守声明处理，
 * 用户显式开启后如果实际具备能力，可在后续专项按真实证据补充注册。这里不改变默认集合，
 * 也不把“搜索命中”或“HTTP 200”当作播放能力。
 */
fun createProductionSourceCapabilityRegistry(): SourceCapabilityRegistry = SourceCapabilityRegistry(
    DEFAULT_ENABLED_PROVIDER_IDS.map { providerId ->
        SourceCapabilityDeclaration(
            providerId = providerId,
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideLicenseInfo = true,
            healthStatus = SourceHealthStatus.HEALTHY,
        )
    } + listOf(
        // 已知 30 秒试听来源：可解析但不是完整曲目，统一路由不得把它们当完整播放候选。
        SourceCapabilityDeclaration(
            providerId = "nianxin-preview",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "apple-music-preview",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        // K6.19：星澜/全豆要合规聚合适配器。仅部分平台有经解码验证的完整曲目后端，
        // 高音质声明未获无损证据、许可未核实，故保守声明；二者默认不启用。
        SourceCapabilityDeclaration(
            providerId = "stellarwave-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        SourceCapabilityDeclaration(
            providerId = "quandouya-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
        // K6.20：公开网络音源（xunhuisi / bileizhen / xinghai）。底层上游与 K6.19 不同，
        // 但公开条款未核实、质量仅声明级，仍按保守声明处理，默认不启用。
        SourceCapabilityDeclaration(
            providerId = "publicweb-aggregate",
            canSearch = true,
            canProvideMetadata = true,
            canResolvePlayback = true,
            canProvideFullTrack = true,
            canProvideHighQuality = false,
            canProvideLicenseInfo = false,
            canDownload = false,
            healthStatus = SourceHealthStatus.UNKNOWN,
        ),
    ),
)

/**
 * K6.13 组合根入口：创建统一曲库搜索服务。
 *
 * 复用现有 ProviderSearchRepository / LocalMusicRepository；能力声明由调用方显式注册，
 * 未注册来源保持保守不可播放。该服务不修改既有 SearchFeature 的全关语义与偏好设置。
 */
fun createUnifiedCatalogSearchService(
    providerRepository: ProviderSearchRepository,
    localRepository: LocalMusicRepository,
    capabilities: SourceCapabilityRegistry,
    scope: CoroutineScope,
    providerIdsForSearch: () -> List<String>,
    enabledProviderIds: () -> Set<String>? = { null },
    scopeProvider: () -> SearchScope = { SearchScope.All },
    selectedProviderId: () -> String? = { null },
    timeoutMillis: Long = 12_000L,
    qualityResolver: (MusicTrack) -> QualityEvidence = { QualityEvidence() },
): UnifiedCatalogSearchService = UnifiedCatalogSearchService(
    providerRepository = providerRepository,
    localRepository = localRepository,
    capabilities = capabilities,
    providerIdsForSearch = providerIdsForSearch,
    enabledProviderIds = enabledProviderIds,
    scopeProvider = scopeProvider,
    selectedProviderId = selectedProviderId,
    scope = scope,
    timeoutMillis = timeoutMillis,
    qualityResolver = qualityResolver,
)

private object AppSearchResultOperations : SearchResultOperations<MusicTrack, ProviderSearchResults> {
    override fun empty(errorMessage: String?): ProviderSearchResults = ProviderSearchResults(errorMessage = errorMessage)

    override fun tracks(results: ProviderSearchResults): List<MusicTrack> =
        buildList {
            results.bestMatches.forEach { hit ->
                if (hit is ProviderSearchHit.Track) add(hit.value)
            }
            addAll(results.tracks)
        }.distinctBy { it.id }

    override fun merge(results: List<ProviderSearchResults>): ProviderSearchResults = ProviderSearchResults(
        tracks = roundRobin(results.map { it.tracks }).distinctBy { it.id },
        playlists = roundRobin(results.map { it.playlists }).distinctBy { it.id },
        artists = roundRobin(results.map { it.artists }).distinctBy { it.id },
        albums = roundRobin(results.map { it.albums }).distinctBy { it.id },
        videos = roundRobin(results.map { it.videos }).distinctBy { it.id },
        bestMatches = results.flatMap { it.bestMatches }.distinctBy(::searchHitKey),
        errorMessage = results.mapNotNull { it.errorMessage }
            .distinct()
            .joinToString("；")
            .takeIf(String::isNotBlank),
    )

    override fun totalCount(results: ProviderSearchResults): Int =
        tracks(results).size +
            results.playlists.size +
            results.artists.size +
            results.albums.size +
            results.videos.size

    override fun errorMessage(results: ProviderSearchResults): String? = results.errorMessage

    override fun trackId(track: MusicTrack): String = track.id
}

private fun <T> roundRobin(groups: List<List<T>>): List<T> {
    if (groups.isEmpty()) return emptyList()
    val maxSize = groups.maxOfOrNull { it.size } ?: 0
    return buildList {
        repeat(maxSize) { index ->
            groups.forEach { group -> group.getOrNull(index)?.let(::add) }
        }
    }
}

private fun searchHitKey(hit: ProviderSearchHit): String = when (hit) {
    is ProviderSearchHit.Track -> "track:${hit.value.id}"
    is ProviderSearchHit.Artist -> "artist:${hit.value.id}"
    is ProviderSearchHit.Album -> "album:${hit.value.id}"
    is ProviderSearchHit.Playlist -> "playlist:${hit.value.id}"
    is ProviderSearchHit.Video -> "video:${hit.value.id}"
}
