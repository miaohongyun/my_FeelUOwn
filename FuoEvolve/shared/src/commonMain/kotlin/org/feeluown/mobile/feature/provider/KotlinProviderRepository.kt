package org.feeluown.mobile

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.KotlinMusicProvider
import org.feeluown.mobile.provider.core.ProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderDeviceAuthorizationCapability
import org.feeluown.mobile.provider.core.splitResourceId
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.ProviderPersistentCache
import org.feeluown.mobile.provider.community.resolveInternetArchivePlaybackUrl
import org.feeluown.mobile.provider.lx.LxScriptMusicProvider
import org.feeluown.mobile.provider.stellarwave.StellarWaveProvider
import org.feeluown.mobile.provider.stellarwave.toPlaybackSourceResolveException

/**
 * Concrete application-side implementation of the provider capability interfaces. It intentionally
 * does not expose an aggregate repository contract; composition roots pass the narrow capability a
 * consumer needs. Smart-replacement policy is owned by :feature:playback.
 */
class KotlinProviderRepository :
    ProviderRegistryRepository,
    ProviderSearchRepository,
    ProviderAuthRepository,
    ProviderCatalogRepository,
    ProviderLibraryRepository,
    ProviderPlaybackReportingRepository,
    PlaybackProviderSourcePort,
    ProviderAudioQualityPort,
    DownloadQualityResolver {
    private val stateMutex = Mutex()
    private val http: ProviderHttpClient
    private val credentials: ProviderCredentialStore
    private val isCellularConnection: () -> Boolean
    private val providerMap: Map<String, Lazy<KotlinMusicProvider>>
    private val dynamicProviders: DynamicProviderDependencies
    /** 单源搜索超时（K6.24）：任一源挂起也不拖垮整体并发搜索。 */
    private val searchTimeoutMillis: Long
    private var enabledProviderIds: Set<String> = DEFAULT_ENABLED_PROVIDER_IDS
    private var initialized = false
    private var wifiAudioQualityPolicy = DEFAULT_WIFI_AUDIO_QUALITY_POLICY
    private var cellularAudioQualityPolicy = DEFAULT_CELLULAR_AUDIO_QUALITY_POLICY

    /**
     * K6.10：Internet Archive 播放地址必须经 `followRedirects = false` 的受控客户端逐跳校验，
     * 不能沿用 ProviderHttpClient 默认自动跟随重定向的客户端。
     */
    private val internetArchivePlaybackClient: HttpClient by lazy {
        http.client.config { followRedirects = false }
    }

    constructor(searchTimeoutMillis: Long = DEFAULT_SEARCH_TIMEOUT_MILLIS) {
        http = ProviderHttpClient()
        credentials = InMemoryProviderCredentialStore()
        isCellularConnection = { false }
        dynamicProviders = DynamicProviderDependencies()
        this.searchTimeoutMillis = searchTimeoutMillis
        providerMap = createProviderMap(http, credentials, dynamicProviders)
    }

    internal constructor(
        http: ProviderHttpClient,
        credentials: ProviderCredentialStore,
        isCellularConnection: () -> Boolean = { false },
        dynamicProviders: DynamicProviderDependencies = DynamicProviderDependencies(),
        searchTimeoutMillis: Long = DEFAULT_SEARCH_TIMEOUT_MILLIS,
    ) {
        this.http = http
        this.credentials = credentials
        this.isCellularConnection = isCellularConnection
        this.dynamicProviders = dynamicProviders
        this.searchTimeoutMillis = searchTimeoutMillis
        providerMap = createProviderMap(http, credentials, dynamicProviders)
    }

    /** K6.24：同步返回全部已注册 Provider ID，供组合根判断搜索源可用性，不依赖异步 session。 */
    override fun availableProviderIds(): Set<String> = providerMap.keys

    override suspend fun initialize() {
        stateMutex.withLock {
            if (initialized) return
            credentials.migrateLegacyIfNeeded()
            enabledProviderIds.forEach { providerMap[it]?.value?.initialize() }
            initialized = true
        }
    }

    override suspend fun availableProviders(): List<ProviderInfo> =
        ProviderComposition.providerInfos(dynamicProviders)

    /**
     * 设置实际启用的音源集合。
     *
     * K6.2.2：**空集合就是空集合**，不再回退默认集。
     * 以前传空集会悄悄变回 `DEFAULT_ENABLED_PROVIDER_IDS`，
     * 用户关掉全部音源后重启又被打开，就是这个回退造成的。
     */
    override suspend fun updateEnabledProviders(providerIds: Set<String>) {
        val next = providerIds.intersect(providerMap.keys)
        stateMutex.withLock {
            enabledProviderIds = next
            initialized = false
        }
        initialize()
    }

    /** 仅供测试断言「空集合确实是空」用，不参与任何业务判断。 */
    internal fun enabledProviderIdsSnapshot(): Set<String> = enabledProviderIds

    override suspend fun providers(): List<ProviderInfo> {
        initialize()
        return enabledProviderIds.mapNotNull { providerMap[it]?.value?.info }
    }

    override suspend fun releaseDynamicScriptRuntime(scriptId: String) {
        // 只释放已经实例化的 Provider： Lazy.value 会顺带创建从未用过的 Provider，
        // 用户停用脚本时没必要为了"释放"而先把一个空 Provider 造出来。
        val lazyProvider = providerMap[LxScriptMusicProvider.ID] ?: return
        if (!lazyProvider.isInitialized()) return
        (lazyProvider.value as? LxScriptMusicProvider)?.releaseScript(scriptId)
    }

    override suspend fun providerCapabilities(): List<ProviderCapabilities> {
        initialize()
        return enabledProviderIds.mapNotNull { providerMap[it]?.value?.capabilities }
    }

    override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> =
        searchAll(keyword, providerId).tracks

    override suspend fun searchAll(keyword: String, providerId: String?): ProviderSearchResults {
        initialize()
        // Search enabled providers concurrently. A single upstream outage must not hide
        // successful results from the other providers.
        val results = supervisorScope {
            selectedProviders(providerId).map { provider ->
                async {
                    val singleSearch: suspend () -> ProviderSearchResults = {
                        try {
                            provider.search(keyword)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            val knownFailure = (error as? ProviderOperationException)?.failure
                            ProviderSearchResults(
                                failure = knownFailure?.copy(
                                    providerId = knownFailure.providerId ?: provider.info.providerId,
                                ) ?: ProviderFailure(
                                    kind = ProviderFailureKind.Unknown,
                                    providerId = provider.info.providerId,
                                    technicalMessage = error.message,
                                ),
                            )
                        }
                    }
                    // 单源超时：返回带超时失败信息的空结果，其余正常源照常合并；取消正常上抛。
                    // searchTimeoutMillis <= 0 表示禁用超时（供 runTest 虚拟时钟 + MockEngine 的确定性测试使用）。
                    val outcome = if (searchTimeoutMillis > 0) {
                        withTimeoutOrNull(searchTimeoutMillis) { singleSearch() }
                    } else {
                        singleSearch()
                    }
                    outcome ?: ProviderSearchResults(
                        failure = ProviderFailure(
                            kind = ProviderFailureKind.Network,
                            providerId = provider.info.providerId,
                            technicalMessage = "search timed out",
                        ),
                    )
                }
            }.awaitAll()
        }
        return ProviderSearchResults(
            tracks = results.flatMap { it.tracks }.distinctBy { it.id },
            playlists = results.flatMap { it.playlists }.distinctBy { it.id },
            artists = results.flatMap { it.artists }.distinctBy { it.id },
            albums = results.flatMap { it.albums }.distinctBy { it.id },
            videos = results.flatMap { it.videos }.distinctBy { it.id },
            bestMatches = results.flatMap { it.bestMatches }.distinctBy(::searchHitKey),
            failure = results.firstNotNullOfOrNull { it.failure },
        )
    }

    override suspend fun trackDetail(trackId: String): MusicTrack {
        initialize()
        val (providerId, identifier) = splitResourceId(trackId)
        return requireProvider(providerId).trackDetail(identifier)?.copy(
            id = trackId,
            providerId = trackId,
        ) ?: error("track not found: $trackId")
    }

    override suspend fun resolveTrack(track: MusicTrack): PlaybackPayload? =
        resolveTrackExcluding(track, emptySet())

    override suspend fun resolveTrackExcluding(track: MusicTrack, excludedBackendKeys: Set<String>): PlaybackPayload? =
        resolveTrackExcludingInternal(track, excludedBackendKeys, propagateStructured = false)

    /**
     * K6.29-A1：解析主体。
     *
     * [propagateStructured] 为 true 时（仅播放链路 resolveTrackForPlayback 使用），
     * StellarWave 走 [StellarWaveProvider.resolveForPlayback] / [StellarWaveProvider.resolveUsingAggregatePoolForPlayback]
     * 直通路径，聚合失败直接抛 [PlaybackSourceResolveException]，
     * 不再被 catch(Exception) 吞成 null 后在旁路 Map 无记录的情况下塌缩成 NO_SOURCE；
     * 为 false 时保持原可空返回契约（投屏/下载/诊断 Runner 等调用方不受影响）。
     */
    private suspend fun resolveTrackExcludingInternal(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
        propagateStructured: Boolean,
    ): PlaybackPayload? {
        initialize()
        val quality = if (isCellularConnection()) cellularAudioQualityPolicy.policy else wifiAudioQualityPolicy.policy
        val sourceId = providerIdFor(track)
        val provider = providerMap[sourceId]?.value ?: return null
        // K6.25-B：原生网易/QQ 曲目匿名 VIP 解析常返回 null（或抛非致命异常），
        // 此时直接用其已知平台 ID 走主聚合后端池，不重搜关键词、不虚构身份。
        // 用户显式关闭主聚合源时不做兜底，尊重其选择。
        val directPayload = try {
            when {
                propagateStructured && provider is StellarWaveProvider ->
                    provider.resolveForPlayback(track, quality, excludedBackendKeys)
                provider is BackendExcludingPlaybackProvider && excludedBackendKeys.isNotEmpty() ->
                    provider.resolveWithExcludedBackends(track, quality, excludedBackendKeys)
                else -> provider.resolve(track, quality)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (structured: PlaybackSourceResolveException) {
            if (propagateStructured) throw structured else null
        } catch (error: Exception) {
            null
        }
        val payload = directPayload ?: run {
            // 仅原生网易/QQ 曲目允许走主聚合池的平台 ID 直解兜底；bilibili/本地曲库等不触发兜底。
            if (sourceId !in AGGREGATE_FALLBACK_SOURCE_IDS ||
                sourceId == StellarWaveProvider.ID ||
                StellarWaveProvider.ID !in enabledProviderIds
            ) {
                return null
            }
            val fallback = providerMap[StellarWaveProvider.ID]?.value as? ChineseBackendFallbackResolver
                ?: return null
            try {
                if (propagateStructured && fallback is StellarWaveProvider) {
                    fallback.resolveUsingAggregatePoolForPlayback(
                        track = track,
                        excludedBackendKeys = excludedBackendKeys,
                        qualityPolicy = quality,
                        startPositionMs = 0L,
                        budgetMs = AGGREGATE_FALLBACK_BUDGET_MS,
                    )
                } else {
                    fallback.resolveUsingAggregatePool(
                        track = track,
                        excludedBackendKeys = excludedBackendKeys,
                        qualityPolicy = quality,
                        // K6.26-D：显式传入起始位置与总预算，不再依赖接口默认值 0L；
                        // 8_000L 与 AggregateSchedulerConfig().totalBudgetMs 对齐。
                        startPositionMs = 0L,
                        budgetMs = AGGREGATE_FALLBACK_BUDGET_MS,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (structured: PlaybackSourceResolveException) {
                if (propagateStructured) throw structured else null
            } catch (error: Exception) {
                null
            }
        } ?: return null
        // K6.10：实际播放边界再次经受控网络层逐跳校验并固定 Internet Archive 最终地址；
        // 校验失败直接返回 null，不把未验证重定向链交给播放器。
        return resolveInternetArchivePlaybackUrl(internetArchivePlaybackClient, payload)
    }

    /**
     * K6.29-A1：播放链路解析入口，把聚合失败的结构化原因向上抛给播放层，
     * 不让 `AggregateFailureKind` 在 `catch { null }` 中塌缩成裸 `null` / `NO_SOURCE`。
     *
     * 保留 [resolveTrack] / [resolveTrackExcluding] 的可空返回契约供投屏、下载与诊断 Runner 使用。
     * 结构化异常由 [resolveTrackExcludingInternal] 的 propagateStructured 分支直通抛出；
     * 旁路 Map（lastResolveFailureFor）仅作兜底，不再作为主通道。
     */
    override suspend fun resolveTrackForPlayback(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
    ): PlaybackPayload? {
        initialize()
        val sourceId = providerIdFor(track)
        if (sourceId !in enabledProviderIds || providerMap[sourceId] == null) {
            throw PlaybackSourceResolveException(
                PlaybackSourceFailureKind.USER_DISABLED_SOURCE,
                message = "已关闭该音乐来源，请先在设置中开启",
            )
        }
        val payload = resolveTrackExcludingInternal(track, excludedBackendKeys, propagateStructured = true)
        if (payload != null) return payload
        val stellarwave = providerMap[StellarWaveProvider.ID]?.value as? StellarWaveProvider
        val failure = stellarwave?.lastResolveFailureFor(track)
        if (failure != null) throw failure.toPlaybackSourceResolveException()
        throw PlaybackSourceResolveException(
            PlaybackSourceFailureKind.NO_SOURCE,
            message = "没有可播放的来源",
        )
    }

    /**
     * K6.28-D1：Mode B 证据诊断——读取跨源兜底解析时实际送入调度器的 platformIds（平台 id → songId）。
     * 仅用于桌面验证 runner 逐条输出，不参与任何业务判定；未走聚合兜底时返回空映射。
     */
    internal suspend fun aggregatePlatformIdsUsedFor(track: MusicTrack): Map<String, String> {
        val provider = providerMap[StellarWaveProvider.ID]?.value as? StellarWaveProvider ?: return emptyMap()
        return provider.platformIdsUsedFor(track).mapKeys { it.key.id }
    }

    /**
     * Resolves a track with an explicit quality policy, ignoring the app-wide policy.
     *
     * This is what the download quality picker uses: the user picked a tier for this download, so
     * the wifi/cellular policy must not override it. Providers still fall back to the closest
     * available tier when the requested one is unavailable for the track.
     */
    override suspend fun resolveWithQualityPolicy(track: MusicTrack, qualityPolicy: String): PlaybackPayload? {
        initialize()
        val payload = providerMap[providerIdFor(track)]?.value?.resolve(track, qualityPolicy) ?: return null
        return resolveInternetArchivePlaybackUrl(internetArchivePlaybackClient, payload)
    }

    /** Reports the tiers the track's provider says it can actually resolve. */
    override suspend fun availableQualities(track: MusicTrack): List<String>? {
        initialize()
        return providerMap[providerIdFor(track)]?.value?.availableQualities(track)
    }

    private fun providerIdFor(track: MusicTrack): String = track.source.ifBlank {
        splitResourceId(track.providerId ?: track.id).first
    }

    override suspend fun lyrics(track: MusicTrack): String? {
        initialize()
        track.lyrics?.takeIf { it.isNotBlank() }?.let { return it }
        val providerId = track.source.ifBlank {
            splitResourceId(track.providerId ?: track.id).first
        }
        return providerMap[providerId]?.value?.lyrics(track)?.takeIf { it.isNotBlank() }
    }

    override suspend fun lyricsSearchKeyword(track: MusicTrack): String? {
        initialize()
        val providerId = track.source.ifBlank {
            splitResourceId(track.providerId ?: track.id).first
        }
        return providerMap[providerId]?.value?.lyricsSearchKeyword(track)?.takeIf { it.isNotBlank() }
    }

    override suspend fun authState(providerId: String): ProviderAuthState = requireProvider(providerId).authState()

    override suspend fun refreshAuthState(providerId: String): ProviderAuthState = requireProvider(providerId).authState()

    override suspend fun loginWithCookies(providerId: String, cookiesJson: String): ProviderAuthState =
        requireProvider(providerId).loginWithCookies(cookiesJson)

    override suspend fun loginWithHeaders(
        providerId: String,
        authorization: String,
        cookie: String,
    ): ProviderAuthState = requireProvider(providerId).loginWithHeaders(authorization, cookie)

    override suspend fun loginWithHeaderFile(providerId: String, headerFileJson: String): ProviderAuthState =
        requireProvider(providerId).loginWithHeaderFile(headerFileJson)

    override suspend fun beginDeviceAuthorization(
        providerId: String,
        clientId: String,
        clientSecret: String,
    ): ProviderDeviceAuthorization = requireDeviceAuthorizationProvider(providerId)
        .beginDeviceAuthorization(clientId, clientSecret)

    override suspend fun pollDeviceAuthorization(
        providerId: String,
        deviceCode: String,
        clientId: String,
        clientSecret: String,
    ): ProviderDeviceAuthorizationPollResult = requireDeviceAuthorizationProvider(providerId)
        .pollDeviceAuthorization(deviceCode, clientId, clientSecret)

    override suspend fun loginWithOAuth(
        providerId: String,
        accessToken: String,
        refreshToken: String,
        expiresAtMillis: Long?,
        scope: String?,
        clientId: String,
        clientSecret: String,
    ): ProviderAuthState = requireProvider(providerId).loginWithOAuth(
        accessToken = accessToken,
        refreshToken = refreshToken,
        expiresAtMillis = expiresAtMillis,
        scope = scope,
        clientId = clientId,
        clientSecret = clientSecret,
    )

    override suspend fun loginWithOAuthJson(
        providerId: String,
        oauthJson: String,
        clientId: String,
        clientSecret: String,
    ): ProviderAuthState = requireDeviceAuthorizationProvider(providerId)
        .loginWithOAuthJson(oauthJson, clientId, clientSecret)

    override suspend fun logout(providerId: String): ProviderAuthState = requireProvider(providerId).logout()

    override suspend fun updateAudioQualityPolicies(wifiPolicy: AudioQualityPolicy, cellularPolicy: AudioQualityPolicy) {
        wifiAudioQualityPolicy = wifiPolicy
        cellularAudioQualityPolicy = cellularPolicy
    }

    override suspend fun reportPlayback(providerId: String, report: ProviderPlaybackReport) {
        initialize()
        val capability = providerMap[providerId]?.value as? ProviderPlaybackReportingCapability ?: return
        capability.reportPlayback(report)
    }

    override suspend fun features(): List<ProviderFeature> {
        initialize()
        return enabledProviderIds
            .flatMap { providerMap[it]?.value?.features.orEmpty() }
            .filterNot { feature ->
                feature.providerId == NETEASE_PROVIDER_ID && feature.id == NETEASE_LEGACY_TOP_ARTISTS_FEATURE_ID
            }
    }

    override suspend fun loadFeature(feature: ProviderFeature): ProviderContentSection =
        loadFeaturePage(feature, 0, PROVIDER_PAGE_SIZE)

    override suspend fun loadFeaturePage(feature: ProviderFeature, offset: Int, limit: Int): ProviderContentSection =
        requireProvider(feature.providerId).loadFeature(feature, offset, limit)

    override suspend fun loadMoreFeatureTracks(feature: ProviderFeature): List<MusicTrack> =
        loadFeature(feature).tracks

    override suspend fun playlistDetail(playlist: ProviderPlaylist): ProviderPlaylistDetail =
        playlistDetailPage(playlist, 0, PROVIDER_PAGE_SIZE)

    override suspend fun playlistDetailPage(
        playlist: ProviderPlaylist,
        offset: Int,
        limit: Int,
    ): ProviderPlaylistDetail = requireProvider(playlist.providerId).playlistDetail(playlist, offset, limit)

    override suspend fun playlistTracks(playlist: ProviderPlaylist): List<MusicTrack> =
        requireProvider(playlist.providerId).playlistTracks(playlist)

    override suspend fun mediaItemDetail(item: ProviderMediaItem): ProviderMediaItemDetail =
        mediaItemDetailPage(item, 0, 0, PROVIDER_PAGE_SIZE)

    override suspend fun mediaItemDetailPage(
        item: ProviderMediaItem,
        tracksOffset: Int,
        albumsOffset: Int,
        limit: Int,
    ): ProviderMediaItemDetail = requireProvider(item.providerId)
        .mediaItemDetail(item, tracksOffset, albumsOffset, limit)

    override suspend fun mediaItemTracks(item: ProviderMediaItem): List<MusicTrack> =
        requireProvider(item.providerId).mediaItemTracks(item)

    override suspend fun similarTracks(track: MusicTrack): List<MusicTrack> =
        requireProvider(track.source).similarTracks(track)

    override suspend fun hotComments(track: MusicTrack): List<ProviderComment> =
        requireProvider(track.source).hotComments(track)

    override suspend fun trackVideo(track: MusicTrack): ProviderVideo? =
        requireProvider(track.source).trackVideo(track)

    override suspend fun videoPlaybackPayload(video: ProviderVideo): VideoPlaybackPayload =
        requireProvider(video.providerId).videoPlaybackPayload(video)

    override suspend fun playlistOperationTargets(track: MusicTrack): List<ProviderPlaylist> =
        requireProvider(track.source).playlistOperationTargets(track)

    override suspend fun addTrackToPlaylist(playlist: ProviderPlaylist, track: MusicTrack): ProviderMutationResult =
        requireProvider(playlist.providerId).addTrackToPlaylist(playlist, track)

    override suspend fun removeTrackFromPlaylist(playlist: ProviderPlaylist, track: MusicTrack): ProviderMutationResult =
        requireProvider(playlist.providerId).removeTrackFromPlaylist(playlist, track)

    override suspend fun createPlaylist(providerId: String, name: String): ProviderMutationResult =
        requireProvider(providerId).createPlaylist(name)

    override suspend fun deletePlaylist(playlist: ProviderPlaylist): ProviderMutationResult =
        requireProvider(playlist.providerId).deletePlaylist(playlist)

    override suspend fun setSongDisliked(track: MusicTrack, disliked: Boolean): ProviderMutationResult =
        requireProvider(track.source).setSongDisliked(track, disliked)

    override suspend fun resourceState(resourceType: String, resourceId: String): ProviderResourceState {
        val providerId = providerIdForResource(resourceType, resourceId)
        return providerMap[providerId]?.value?.resourceState(resourceType, resourceId)
            ?: ProviderResourceState(providerId = providerId, resourceId = resourceId)
    }

    override suspend fun setResourceFavorite(
        resourceType: String,
        resourceId: String,
        favorite: Boolean,
    ): ProviderMutationResult {
        val providerId = providerIdForResource(resourceType, resourceId)
        return providerMap[providerId]?.value?.setResourceFavorite(resourceType, resourceId, favorite)
            ?: ProviderMutationResult(false, "当前音源不支持该收藏操作")
    }

    private fun selectedProviders(providerId: String?): List<KotlinMusicProvider> {
        if (!providerId.isNullOrBlank()) return listOf(requireProvider(providerId))
        return enabledProviderIds.mapNotNull { providerMap[it]?.value }
    }

    private fun requireProvider(providerId: String): KotlinMusicProvider =
        providerMap[providerId]?.value ?: error("unknown provider: $providerId")

    private fun requireDeviceAuthorizationProvider(providerId: String): ProviderDeviceAuthorizationCapability =
        requireProvider(providerId) as? ProviderDeviceAuthorizationCapability
            ?: throw UnsupportedOperationException("provider does not support device authorization: $providerId")

    private fun providerIdForResource(resourceType: String, resourceId: String): String {
        val expectedPrefix = when (resourceType.lowercase()) {
            "playlist", "playlists" -> "playlist"
            "video", "videos" -> "video"
            "artist", "artists" -> "artist"
            "album", "albums" -> "album"
            else -> null
        }
        return splitResourceId(resourceId, expectedPrefix).first
    }
}

private fun createProviderMap(
    http: ProviderHttpClient,
    credentials: ProviderCredentialStore,
    dynamicProviders: DynamicProviderDependencies,
): Map<String, Lazy<KotlinMusicProvider>> = ProviderComposition
    .createProviderFactories(http, credentials, dynamicProviders)
    .mapValues { (_, factory) -> lazy(factory) }

private fun searchHitKey(hit: ProviderSearchHit): String = when (hit) {
    is ProviderSearchHit.Track -> "track:${hit.value.id}"
    is ProviderSearchHit.Artist -> "artist:${hit.value.id}"
    is ProviderSearchHit.Album -> "album:${hit.value.id}"
    is ProviderSearchHit.Playlist -> "playlist:${hit.value.id}"
    is ProviderSearchHit.Video -> "video:${hit.value.id}"
}

private val AGGREGATE_FALLBACK_SOURCE_IDS = setOf("netease", "qqmusic")

/** K6.26-D：原生曲目跨源兜底的总预算，与 AggregateSchedulerConfig().totalBudgetMs 对齐。 */
private const val AGGREGATE_FALLBACK_BUDGET_MS = 8_000L

private const val NETEASE_PROVIDER_ID = "netease"
private const val NETEASE_LEGACY_TOP_ARTISTS_FEATURE_ID = "netease_top_artists"

/**
 * K6.24 / K6.25-B 单源搜索默认超时（毫秒）；通过构造参数可覆盖。
 * K6.25-B：主聚合内部单平台上限 3.2s，外层 6s 给足部分结果返回时间，消除 4.5s < 5.5s 超时倒挂。
 */
const val DEFAULT_SEARCH_TIMEOUT_MILLIS = 6_000L

fun createKotlinProviderRepository(
    credentials: ProviderCredentialStore,
    persistentCache: ProviderPersistentCache? = null,
    isCellularConnection: () -> Boolean = { false },
    dynamicProviders: DynamicProviderDependencies = DynamicProviderDependencies(),
    searchTimeoutMillis: Long = DEFAULT_SEARCH_TIMEOUT_MILLIS,
): KotlinProviderRepository = createKotlinProviderRepository(
    http = ProviderHttpClient(persistentCache = persistentCache),
    credentials = credentials,
    isCellularConnection = isCellularConnection,
    dynamicProviders = dynamicProviders,
    searchTimeoutMillis = searchTimeoutMillis,
)

internal fun createKotlinProviderRepository(
    http: ProviderHttpClient,
    credentials: ProviderCredentialStore,
    isCellularConnection: () -> Boolean = { false },
    dynamicProviders: DynamicProviderDependencies = DynamicProviderDependencies(),
    searchTimeoutMillis: Long = DEFAULT_SEARCH_TIMEOUT_MILLIS,
): KotlinProviderRepository = KotlinProviderRepository(
    http = http,
    credentials = credentials,
    isCellularConnection = isCellularConnection,
    dynamicProviders = dynamicProviders,
    searchTimeoutMillis = searchTimeoutMillis,
)
