package org.feeluown.mobile.provider.stellarwave

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.selects.onTimeout
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.BackendExcludingPlaybackProvider
import org.feeluown.mobile.ChineseBackendFallbackResolver
import org.feeluown.mobile.AudioQualityProfile
import org.feeluown.mobile.AudioQualityTier
import org.feeluown.mobile.CatalogTextNormalizer
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.ProviderCapabilities
import org.feeluown.mobile.ProviderFailure
import org.feeluown.mobile.ProviderFailureKind
import org.feeluown.mobile.ProviderInfo
import org.feeluown.mobile.ProviderSearchResults
import org.feeluown.mobile.SongVersionKind
import org.feeluown.mobile.SongVersionMatcher
import org.feeluown.mobile.TrackIdentityAnchor
import org.feeluown.mobile.provider.core.BaseKotlinProvider
import org.feeluown.mobile.provider.core.KotlinMusicProvider
import org.feeluown.mobile.provider.core.KotlinProviderFactory
import org.feeluown.mobile.provider.core.ProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendScheduler
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateQualityEvidenceLevel
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateSchedulerConfig
import org.feeluown.mobile.provider.core.aggregate.AggregateSongHit
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.aggregate.KtorStreamPreflightProbe
import org.feeluown.mobile.provider.core.network.ProviderCachePolicies
import org.feeluown.mobile.provider.core.network.currentTimeMillis

/**
 * K6.26-B：跨平台 ID 补搜的脱敏诊断记录（只含曲名/歌手查询词与计数，绝不含 URL 或签名 query）。
 */
data class PlatformEnrichmentDiagnostic(
    val query: String,
    val hitCount: Int,
    val bindableByPlatform: Map<AggregatePlatform, Int>,
    val topRejectionReason: String?,
)

/**
 * K6.19 / K6.24 / K6.25 星澜（StellarWave）聚合音源 FuoEvolve 适配器。
 *
 * 与历史 `stellarwave-independent`（ccMixter 开放曲库替代）是完全不同的 Provider ID：
 * 本适配器接入星澜聚合源中经审计、无内嵌凭据、HTTPS、可核实完整曲目的部分。
 * 搜索与播放解析分开评价：搜索走四平台公开接口，播放解析走独立后端调度器。
 * K6.25-A：搜索按身份锚点评分排序、跨平台 ID 经绑定门禁入库，翻唱不占用原唱平台 ID。
 * 未接入用户关闭来源的自动启用逻辑；本 Provider 不在默认启用集合中。
 */
class StellarWaveProvider(
    providerCredentials: ProviderCredentialStore,
    dependencies: ProviderRuntimeDependencies,
    private val schedulerConfig: AggregateSchedulerConfig = AggregateSchedulerConfig(),
    // K6.27-B2：渐进搜索流的可选注入点，仅供虚拟时钟时序测试用 fake 替换，生产保持 null。
    private val progressiveSearchOverride: ((String) -> Flow<AggregatePlatformSearch.PlatformSearchOutcome>)? = null,
    // K6.27-B2：追赶窗口时钟注入点，仅供虚拟时钟时序测试，生产用系统时钟。
    private val clock: () -> Long = { currentTimeMillis() },
    // K6.28-B1.2：后台迟到搜索补缓存作用域注入点，仅供虚拟时钟时序测试，生产用默认后台作用域。
    private val backgroundScopeOverride: CoroutineScope? = null,
    // K6.28-B1.3：调度器上游执行器注入点，仅供记录 resolveDetailed 实际透传的 platformIds 单测，生产为 null。
    private val schedulerExecutorOverride: (
        suspend (org.feeluown.mobile.provider.core.aggregate.AggregateBackendSpec,
            AggregateResolveRequest, String) -> org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome
    )? = null,
) : BaseKotlinProvider(
    http = dependencies.http,
    credentials = providerCredentials,
    id = ID,
    name = NAME,
    info = INFO,
    capabilities = CAPABILITIES,
    features = emptyList(),
), BackendExcludingPlaybackProvider, ChineseBackendFallbackResolver {
    private val searchClient = AggregatePlatformSearch(dependencies.http.client, schedulerConfig)
    private fun progressiveSearch(
        keyword: String,
        limit: Int = 20,
    ): Flow<AggregatePlatformSearch.PlatformSearchOutcome> =
        progressiveSearchOverride?.invoke(keyword) ?: searchClient.searchProgressively(keyword, limit = limit)
    // K6.26-B：跨平台 ID 缓存改为「按稳定逻辑身份聚合的增量映射表」：
    // groupPlatformIdsByKey[groupKey] = {平台 → 歌曲 ID}，identityToGroupKey["tx:mid"] = groupKey。
    // 分组键不含专辑名与时长，括号别名经歌手 key 交集归入同一组，缺失平台可增量补齐。
    private val platformIdsCacheMutex = Mutex()
    private val groupPlatformIdsByKey = LinkedHashMap<String, MutableMap<AggregatePlatform, String>>()
    private val identityToGroupKey = LinkedHashMap<String, String>()
    private val groupArtistKeysByKey = LinkedHashMap<String, MutableSet<String>>()
    private val inFlightEnrichmentKeys = mutableSetOf<String>()
    private val enrichmentDiagnostics = ArrayDeque<PlatformEnrichmentDiagnostic>()
    // K6.26-B：后台增量补搜作用域（已有可解析平台 ID 时立即起播，缺失平台在后台补全写缓存）。
    private val backgroundScope = backgroundScopeOverride ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // K6.28-B1.2：首屏搜索后台迟到平台（尤其 QQ）补缓存 job，按规范化查询词去重，防止串查询。
    private val backgroundSearchMutex = Mutex()
    private val inFlightSearchCacheJobs = mutableMapOf<String, InFlightSearchCache>()
    // K6.28-B1.3：最近一次 resolveDetailed 实际送入调度器的 platformIds 诊断（按 track 身份键隔离，避免并发串扰）。
    private val resolvePlatformIdsDiagnostics = mutableMapOf<String, Map<AggregatePlatform, String>>()

    /** K6.28-B1.2：同一次后台补缓存收集的状态，供并发相同查询共享迟到结果。 */
    private data class InFlightSearchCache(
        val channel: Channel<AggregatePlatformSearch.PlatformSearchOutcome>,
        val priorityFirstReturnedAt: CompletableDeferred<Long>,
        val job: Job,
    )
    // K6.24-A：统一中文后端池（gdstudio/vkeys/巡回寺/北雷镇/星海），由单一主源承载。
    private val backendExecutor = ChineseAggregateBackendPool.Executor(dependencies.http.client)
    // K6.24-C：流预检作为竞速胜出条件；只带清洗后的 CDN 头与 Range，不下载整曲。
    private val preflightProbe = KtorStreamPreflightProbe(dependencies.http.client.config { followRedirects = false })
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    val scheduler = AggregateBackendScheduler(
        specs = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS,
        config = schedulerConfig,
        executor = { spec, request, quality ->
            schedulerExecutorOverride?.invoke(spec, request, quality) ?: backendExecutor.execute(spec, request, quality)
        },
        preflight = preflightProbe,
    )

    /**
     * K6.28-B1.2：为本次查询键发起独立后台收集 job，首屏窗口到点不取消它，
     * 让迟到的 QQ（~2.7s）等平台结果继续增量写入跨平台 ID 缓存。
     *
     * 去重键为规范化查询词；每个 job 只收集自身 `progressiveSearch(keyword)` 的输出，
     * 不复用其它关键词的结果，天然防止串查询与覆盖竞态。
     */
    private suspend fun launchBackgroundSearchCache(
        keyword: String,
        queryKey: String,
        dispatcher: CoroutineDispatcher,
    ): InFlightSearchCache = backgroundSearchMutex.withLock {
        val existing = inFlightSearchCacheJobs[queryKey]
        if (existing != null && existing.job.isActive) return@withLock existing
        val outcomeChannel = Channel<AggregatePlatformSearch.PlatformSearchOutcome>(Channel.UNLIMITED)
        val priorityFirstReturnedAt = CompletableDeferred<Long>()
        // 未注入后台作用域时继承调用方 dispatcher（仅取 dispatcher、用独立 SupervisorJob），
        // 这样虚拟时钟单测不会因后台 job 落在别的调度器而错过首屏窗口；生产不受首屏 scope 取消影响。
        val effectiveScope = backgroundScopeOverride ?: CoroutineScope(SupervisorJob() + dispatcher)
        val job = effectiveScope.launch {
            val state = InFlightSearchCache(outcomeChannel, priorityFirstReturnedAt, coroutineContext[Job]!!)
            try {
                withTimeoutOrNull(SEARCH_COLLECT_MAX_MS) {
                    progressiveSearch(keyword).collect { outcome ->
                        outcomeChannel.send(outcome)
                        if (outcome.hits.isNotEmpty()) {
                            // 边收边增量写缓存：首屏已写入的 {kg,kw} 不会因 QQ 迟到 {tx} 合并而丢失。
                            cachePlatformIds(outcome.hits)
                            if (!priorityFirstReturnedAt.isCompleted &&
                                (outcome.platform == AggregatePlatform.QQMusic ||
                                    outcome.platform == AggregatePlatform.Kugou)
                            ) {
                                priorityFirstReturnedAt.complete(clock())
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 后台补缓存失败不阻断首屏上屏
            } finally {
                outcomeChannel.close()
                backgroundSearchMutex.withLock {
                    if (inFlightSearchCacheJobs[queryKey] === state) {
                        inFlightSearchCacheJobs.remove(queryKey)
                    }
                }
            }
        }
        val state = InFlightSearchCache(outcomeChannel, priorityFirstReturnedAt, job)
        inFlightSearchCacheJobs[queryKey] = state
        state
    }

    /**
     * K6.26-D / K6.28-B1.2：主聚合渐进上屏搜索。
     *
     * 首屏收集 [AggregatePlatformSearch.searchProgressively] 至「优先平台首回 + 800ms」追赶窗口
     * 即返回；与 K6.27 不同，窗口到点只停止等待上屏，**不再 cancel 后台收集**，
     * 迟到的 QQ `tx` 等平台结果继续由独立 job 增量写入跨平台 ID 缓存，消除 QQ ID 饥饿。
     */
    @OptIn(kotlin.ExperimentalStdlibApi::class)
    override suspend fun search(keyword: String): ProviderSearchResults {
        val queryKey = CatalogTextNormalizer.normalizeTitle(keyword.trim())
        val outcomes = mutableListOf<AggregatePlatformSearch.PlatformSearchOutcome>()
        val startedAt = clock()
        val dispatcher = coroutineContext[CoroutineDispatcher] ?: Dispatchers.Default
        val cache = launchBackgroundSearchCache(keyword, queryKey, dispatcher)
        // 追赶窗口：优先平台首回后最多再等 800ms；若优先平台迟迟不回，最多等 3_200ms 兜底。
        // 只等待上屏，不取消后台补缓存 job；单次 receive 超时只代表暂无新结果，必须继续轮询至窗口到点。
        while (true) {
            val now = clock()
            val stopAt = if (cache.priorityFirstReturnedAt.isCompleted) {
                cache.priorityFirstReturnedAt.getCompleted() + FIRST_SCREEN_CATCHUP_MS
            } else {
                startedAt + SEARCH_COLLECT_MAX_MS
            }
            val remaining = stopAt - now
            if (remaining <= 0L) break
            val received = try {
                // 用 select 的原子 onReceive/onTimeout，绝不让超时取消 receive() 时吞掉已缓冲的 outcome。
                select<AggregatePlatformSearch.PlatformSearchOutcome?> {
                    cache.channel.onReceive { item -> item }
                    onTimeout(minOf(remaining, 50L).coerceAtLeast(1L)) { null }
                }
            } catch (_: ClosedReceiveChannelException) {
                break
            }
            if (received != null) {
                outcomes += received
            } else if (cache.channel.isClosedForReceive && cache.channel.isEmpty) {
                break
            }
        }
        while (true) {
            val buffered = cache.channel.tryReceive().getOrNull() ?: break
            outcomes += buffered
        }
        var hits = outcomes.flatMap { it.hits }
        cachePlatformIds(hits)
        val queryAnchor = TrackIdentityAnchor.fromQuery(keyword)
        val hasExplicitArtistAnchor = queryAnchor.artistKeys.isNotEmpty()
        // K6.26-B：单词查询（如「晴天」）先按跨平台共识自举有效歌手锚点，仅作排序参考，
        // K6.28-B4：绝不拿自举歌手给非自举歌手的干净原唱贴「翻唱」标签。
        var effectiveAnchor = bootstrapEffectiveAnchor(queryAnchor, hits)
        var rankedHits = rankSearchHits(hits, effectiveAnchor, hasExplicitArtistAnchor)
        // K6.27-B3 / K6.28-B4：若首条是翻唱/合辑/非原唱，用剩余预算做一次限时原唱定向补搜；
        // 纯歌名且 Top1 已是干净录音时不再补搜，避免多余延迟。
        val top = rankedHits.firstOrNull()
        val topKinds = top?.let { SongVersionMatcher.kindsOf(it.title, it.album) }.orEmpty()
        val topClean = top != null &&
            !SongVersionMatcher.isCoverAnnotation(top.title, top.artist) &&
            SongVersionKind.COVER !in topKinds && SongVersionKind.LIVE !in topKinds &&
            SongVersionKind.INSTRUMENTAL !in topKinds && SongVersionKind.KARAOKE !in topKinds &&
            !TrackIdentityAnchor.isCompilationOrMultiArtistEntry(top.title, top.artist, effectiveAnchor.artistKeys)
        val rescueAnchor = if (hasExplicitArtistAnchor || !topClean) effectiveAnchor else queryAnchor
        val rescue = rescueOriginalCandidates(keyword, rankedHits, rescueAnchor)
        if (rescue.isNotEmpty()) {
            val merged = (hits + rescue).distinctBy { it.identity }
            if (merged.size != hits.size) {
                hits = merged
                cachePlatformIds(rescue)
                effectiveAnchor = bootstrapEffectiveAnchor(queryAnchor, hits)
                rankedHits = rankSearchHits(hits, effectiveAnchor, hasExplicitArtistAnchor)
            }
        }
        val tracks = rankedHits.map { hit ->
            val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(hit.title).trim()
                .ifBlank { hit.title }
            val versionTag = versionTagOf(hit.title, hit.artist, hit.album)
            // K6.26-B / K6.27-B1：无「(原唱 XXX)」注记但歌手与已确认原唱锚点无有效交集、
            // 或多歌手合辑/直播串沾边即过的条目，同样打「翻唱」/「合辑」标签，供 runner 与 UI 识别。
            val compilation = TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                hit.title, hit.artist, effectiveAnchor.artistKeys,
            )
            // K6.28-B4：仅「用户显式指定歌手」或「条目自身带翻唱注记/版本词」才贴翻唱标签；
            // 纯歌名查询的自举共识歌手（如周深/白静晨）绝不能反手把真原唱贴成翻唱。
            val coverMismatch = (hasExplicitArtistAnchor &&
                effectiveAnchor.match(hit.title, hit.artist, hit.album, hit.durationMs).isCoverMismatch) ||
                versionTag == "翻唱"
            val tag = when {
                compilation -> "合辑"
                coverMismatch -> "翻唱"
                else -> versionTag
            }
            val mapped = track(
                identifier = hit.identity,
                title = cleanTitle,
                artists = hit.artist,
                album = hit.album,
                coverUrl = hit.coverUrl,
                durationMs = hit.durationMs,
            )
            if (tag != null) mapped.copy(providerTags = mapped.providerTags + tag) else mapped
        }
        val failure = outcomes.firstNotNullOfOrNull { it.failureKind }?.let { kind ->
            ProviderFailure(
                kind = when (kind) {
                    AggregateFailureKind.RejectedByPolicy -> ProviderFailureKind.Network
                    AggregateFailureKind.ParseError -> ProviderFailureKind.UpstreamContractChanged
                    AggregateFailureKind.RateLimited -> ProviderFailureKind.RateLimited
                    else -> ProviderFailureKind.Network
                },
                providerId = ID,
                technicalMessage = "在线音乐搜索：${outcomes.firstOrNull { it.failureKind != null }?.reason}",
            )
        }
        return ProviderSearchResults(tracks = tracks, failure = failure)
    }

    override suspend fun resolve(track: MusicTrack, qualityPolicy: String): PlaybackPayload? =
        resolveWithExcludedBackends(track, qualityPolicy, emptySet())

    override suspend fun resolveWithExcludedBackends(
        track: MusicTrack,
        qualityPolicy: String,
        excludedBackendKeys: Set<String>,
    ): PlaybackPayload? = toPlaybackPayload(
        track = track,
        result = resolveDetailed(
            track = track,
            qualityPolicy = qualityPolicy,
            excludedBackendIds = excludedBackendKeys,
        ),
    )

    /**
     * K6.25-B：原生网易/QQ 曲目解析失败时，直接用已知平台 ID 走主聚合后端池（不重搜关键词）。
     * 只把该曲目自身平台的 ID 交给后端池，绝不拿其他平台 ID 冒充。
     */
    suspend fun resolveFromKnownPlatformIds(
        track: MusicTrack,
        platform: AggregatePlatform,
        songId: String,
        qualityPolicy: String,
        excludedBackendKeys: Set<String> = emptySet(),
        totalBudgetMs: Long = 0L,
    ): PlaybackPayload? {
        if (songId.isBlank()) return null
        val result = scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = platform,
                songId = songId,
                requestedQuality = qualityPolicy,
                title = track.originalTitle ?: track.title,
                artist = track.originalArtists ?: track.artists,
                artists = track.originalArtists ?: track.artists,
                durationMs = track.durationMs,
                platformIds = mapOf(platform to songId),
                disabledBackendIds = excludedBackendKeys,
                totalBudgetMs = totalBudgetMs,
            ),
        )
        return toPlaybackPayload(track, result)
    }

    /**
     * K6.25-B：实现 [ChineseBackendFallbackResolver]。
     *
     * 从原生网易 `netease:<songId>` / QQ `qqmusic:<songmid>` 或聚合自身
     * `<platform.id>:<songId>` 中提取已知平台 ID，直接交给统一后端池解析；
     * 只有确实拿不到任何平台 ID 时才做带歌手词的轻量补搜（绝不重跑关键词公开搜索）。
     */
    override suspend fun resolveUsingAggregatePool(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
        qualityPolicy: String,
        startPositionMs: Long,
        budgetMs: Long,
    ): PlaybackPayload? {
        val rawIdentifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val known = knownPlatformId(track)
        val cached = cachedPlatformIdsFor(rawIdentifier, track)
        val platformIds = LinkedHashMap<AggregatePlatform, String>()
        if (known != null) platformIds[known.first] = known.second
        cached.forEach { (platform, songId) ->
            if (platform !in platformIds) platformIds[platform] = songId
        }
        // K6.26-B：无平台 ID 时做限时渐进补搜（边收边存，不再整批超时丢弃）。
        // K6.27-C3：原生网易/QQ 曲目自带 1 个平台 ID 时，若未覆盖全部后端支持平台，
        // 也做一次 ≤1s 的「快速部分收获」跨平台补全，拿齐 ≥2 后端支持平台或 QQ+Kugou 即提前返回，
        // 让 6 后端跨平台竞争而不是只查本家平台；补搜走包 B 收紧后的 isBindable 严防补成翻唱/合辑 ID。
        val startedAt = currentTimeMillis()
        val anchor = TrackIdentityAnchor.fromTrack(track).let {
            if (it.artistKeys.isEmpty()) {
                TrackIdentityAnchor.fromMetadata(
                    track.originalTitle ?: track.title,
                    track.artists,
                    track.originalAlbum ?: track.album,
                    track.durationMs,
                )
            } else {
                it
            }
        }
        val missingBackendPlatforms = BACKEND_SUPPORTED_PLATFORMS.any { it !in platformIds }
        if (platformIds.isEmpty() || missingBackendPlatforms) {
            val totalBudget = budgetMs.takeIf { it > 0L } ?: schedulerConfig.totalBudgetMs
            val enrichBudgetMs = if (platformIds.isEmpty()) {
                minOf(2_000L, totalBudget)
            } else {
                minOf(1_200L, (totalBudget * 15 / 100).coerceAtLeast(400L))
            }
            // K6.28-B1.3：不再以「平台个数 >=2」提前返回（可能两个平台都落到慢/坏上游），
            // 改以「可触达独立 upstreamKey >=3 或已覆盖全部后端支持平台」为准。
            val earlyReturn: (Map<AggregatePlatform, String>) -> Boolean = { collected ->
                countReachableBackendsAndUpstreams(collected, excludedBackendKeys).second >= 3 ||
                    BACKEND_SUPPORTED_PLATFORMS.all { it in collected }
            }
            enrichPlatformIds(track, anchor, platformIds, enrichBudgetMs, earlyReturn)
                .forEach { (platform, songId) ->
                    if (platform !in platformIds) platformIds[platform] = songId
                }
        }
        val primary = known ?: platformIds.entries.firstOrNull()?.let { it.key to it.value } ?: return null
        // 补全已耗时间从总预算扣减，避免 1s + 8s 变 9s。
        val remainingBudgetMs = budgetMs.takeIf { it > 0L }?.let {
            (it - (currentTimeMillis() - startedAt)).coerceAtLeast(1_000L)
        } ?: 0L
        // K6.28-D1：记录本次跨源兜底实际送入调度器的 platformIds 集合（供 Mode B 证据逐条输出，不参与业务判定）。
        platformIdsCacheMutex.withLock {
            if (resolvePlatformIdsDiagnostics.size >= 512) resolvePlatformIdsDiagnostics.clear()
            resolvePlatformIdsDiagnostics[rawIdentifier] = platformIds.toMap()
        }
        val result = scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = primary.first,
                songId = primary.second,
                requestedQuality = qualityPolicy,
                title = track.originalTitle ?: track.title,
                artist = track.originalArtists ?: track.artists,
                artists = track.originalArtists ?: track.artists,
                durationMs = track.durationMs,
                platformIds = platformIds,
                disabledBackendIds = excludedBackendKeys,
                totalBudgetMs = remainingBudgetMs,
            ),
        )
        return toPlaybackPayload(track, result)?.copy(
            startPositionMs = startPositionMs.takeIf { it > 0L },
        )
    }

    /** 从原生中文平台曲目 ID 提取确定的平台与歌曲 ID；不猜测、不伪造。 */
    private fun knownPlatformId(track: MusicTrack): Pair<AggregatePlatform, String>? {
        val identifier = (track.providerId ?: track.id)
        val (provider, songId) = when {
            identifier.startsWith("netease:") -> AggregatePlatform.Netease to identifier.removePrefix("netease:")
            identifier.startsWith("qqmusic:") -> AggregatePlatform.QQMusic to identifier.removePrefix("qqmusic:")
            identifier.startsWith("$ID:") -> {
                val parts = identifier.removePrefix("$ID:").split(':', limit = 2)
                val platform = AggregatePlatform.fromId(parts.getOrNull(0).orEmpty())
                platform to parts.getOrNull(1).orEmpty()
            }
            else -> null to ""
        }
        return if (songId.isNotBlank()) provider?.let { it to songId } else null
    }

    private fun toPlaybackPayload(
        track: MusicTrack,
        result: AggregateResolutionResult,
    ): PlaybackPayload? = (result as? AggregateResolutionResult.Success)?.let { success ->
        val audio = success.audio
        val provenLevel = audio.quality.evidenceLevel.rank >= AggregateQualityEvidenceLevel.DecodeVerified.rank
        val lossless = audio.quality.isLosslessClaim
        PlaybackPayload(
            url = audio.url,
            title = track.title,
            artists = track.artists,
            album = track.album,
            source = ID,
            headers = audio.cdnHeaders.ifEmpty { audio.headers },
            coverUrl = track.coverUrl,
            durationMs = track.durationMs,
            // K6.25-B：对外只输出标准展示文案，不透传 flac/lossless 原始声明。
            audioQuality = if (lossless) "无损" else audio.quality.declaredQuality,
            qualityProfile = AudioQualityProfile.of(
                tier = if (provenLevel) AudioQualityTier.fromBitrateKbps(audio.quality.declaredBitrateKbps) else null,
                bitrateKbps = audio.quality.declaredBitrateKbps,
                isLossless = lossless,
                evidence = AudioQualityEvidence.ProviderDeclared,
                rawLabel = if (lossless) "无损" else audio.quality.declaredQuality,
            ),
            providerName = NAME,
            backendId = audio.backendId,
            upstreamKey = audio.upstreamKey,
            lineAttemptKey = "$ID:${audio.backendId}:${++lineAttemptSequence}",
        )
    }

    @Volatile
    private var lineAttemptSequence: Long = 0L

    /**
     * K6.26-B：搜索结果跨平台交错/打分排序。
     *
     * 第一梯队：歌手匹配有效锚点、非翻唱、非 Live（查询本身要 Live 除外），且同录音组内
     * 至少含一个后端支持平台的 ID（网易 / QQ / 酷狗）；只有酷我 ID 的同名条目与翻唱
     * 排到第二梯队，不抢占 Top1。未自举出歌手锚点时保守放第二梯队，绝不冒充原唱。
     */
    private fun rankSearchHits(
        hits: List<AggregateSongHit>,
        anchor: TrackIdentityAnchor,
        hasExplicitArtistAnchor: Boolean = true,
    ): List<AggregateSongHit> {
        if (hits.isEmpty()) return hits
        val effectiveAnchor = bootstrapEffectiveAnchor(anchor, hits)
        val groups = LinkedHashMap<String, MutableList<AggregateSongHit>>()
        hits.forEach { hit ->
            // K6.26-B：分组键先剥离「(原唱 XXX)」注记再规范化；翻唱组因歌手不同自成一组，不与原唱共享映射。
            val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(hit.title)
            val key = CatalogTextNormalizer.normalizeTitle(cleanTitle) + "|" +
                CatalogTextNormalizer.normalizeArtist(hit.artist)
            groups.getOrPut(key) { mutableListOf() }.add(hit)
        }
        // K6.28-B4：记录每个平台结果内的原始排名，供纯歌名「跨平台 Top1 共识」打分。
        val platformRankByIdentity = HashMap<String, Int>()
        val perPlatformSeen = HashMap<AggregatePlatform, Int>()
        hits.forEach { hit ->
            val rank = perPlatformSeen[hit.platform] ?: 0
            // Kotlin/Native 无 java.util.Map.putIfAbsent，用显式 containsKey 保持跨端一致且保留首次排名。
            if (!platformRankByIdentity.containsKey(hit.identity)) {
                platformRankByIdentity[hit.identity] = rank
            }
            perPlatformSeen[hit.platform] = rank + 1
        }
        data class RankedGroup(
            val tier: Int,
            val score: Double,
            val representative: AggregateSongHit,
            val hits: List<AggregateSongHit>,
        )
        val queryWantsLive = SongVersionKind.LIVE in effectiveAnchor.versionKinds
        val artistConfirmed = effectiveAnchor.artistKeys.isNotEmpty()
        // 纯歌名查询下不使用翻唱堆量当第一信号，也不因自举歌手把真原唱打成 tier 2。
        val ranked = groups.values.map { group ->
            val scored = group.map { hit ->
                hit to effectiveAnchor.match(hit.title, hit.artist, hit.album, hit.durationMs)
            }
            val best = scored.maxByOrNull { it.second.score } ?: (group.first() to scored.first().second)
            val representative = best.first
            val match = best.second
            val kinds = SongVersionMatcher.kindsOf(representative.title, representative.album)
            val explicitCover = SongVersionMatcher.isCoverAnnotation(representative.title, representative.artist) ||
                SongVersionKind.COVER in kinds
            val compilation = TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                representative.title, representative.artist, effectiveAnchor.artistKeys,
            )
            val live = SongVersionKind.LIVE in kinds
            val hasBackendPlatform = group.any { it.platform in BACKEND_SUPPORTED_PLATFORMS }
            val versionClean = !(live && !queryWantsLive) &&
                SongVersionKind.INSTRUMENTAL !in kinds && SongVersionKind.KARAOKE !in kinds
            if (!hasExplicitArtistAnchor) {
                // K6.28-B4：纯歌名——只有自身带翻唱/合辑注记或版本冲突才算 cover，
                // 自举共识歌手（如周深/白静晨）不得反手把王菲/田馥甄/买辣椒也用券原版打成翻唱。
                val cover = explicitCover || compilation
                val durations = group.mapNotNull { it.durationMs?.takeIf { d -> d > 0L } }.sorted()
                val medianDuration = durations.getOrNull(durations.size / 2)
                val durationReasonable = medianDuration == null ||
                    durations.all { kotlin.math.abs(it - medianDuration) <= medianDuration * 0.25 }
                val platforms = group.map { it.platform }.toSet()
                val topRankScore = platforms.maxOfOrNull { platform ->
                    val bestRank = group.filter { it.platform == platform }
                        .minOfOrNull { platformRankByIdentity[it.identity] ?: 20 } ?: 20
                    (20 - bestRank.coerceAtMost(19)) / 20.0
                } ?: 0.0
                val originalAnnotationBonus = if (SongVersionMatcher.originalArtistAnnotation(representative.title) != null) {
                    2.0
                } else 0.0
                val score = originalAnnotationBonus + platforms.size * 1.2 + topRankScore +
                    (if (durationReasonable) 0.5 else -0.5) + (if (versionClean) 0.5 else 0.0)
                val tier = when {
                    !cover && versionClean && durationReasonable && hasBackendPlatform -> 0
                    !cover && versionClean -> 1
                    else -> 2
                }
                RankedGroup(tier, score, representative, group)
            } else {
                // K6.27-B1/B3：显式歌手锚点保持原有严格身份门禁，防止翻唱/歌名撞车/合辑回归。
                val cover = match.isCoverMismatch || compilation
                val artistMatched = artistConfirmed &&
                    effectiveAnchor.effectiveArtistIntersection(representative.title, representative.artist).isNotEmpty()
                val tier = when {
                    !cover && artistMatched && versionClean && hasBackendPlatform -> 0
                    !cover && artistMatched && versionClean -> 1
                    !cover && !artistConfirmed && versionClean && hasBackendPlatform -> 1
                    else -> 2
                }
                RankedGroup(tier, match.score, representative, group)
            }
        }.sortedWith(
            compareBy<RankedGroup> { it.tier }
                .thenByDescending { it.score }
                .thenBy { platformOrder(it.representative.platform) },
        )
        val ordered = mutableListOf<AggregateSongHit>()
        ranked.forEach { rankedGroup ->
            rankedGroup.hits
                .sortedWith(
                    compareBy<AggregateSongHit> {
                        if (SongVersionMatcher.originalArtistAnnotation(it.title) != null) 1 else 0
                    }.thenBy { platformOrder(it.platform) },
                )
                .distinctBy { it.platform }
                .forEach { ordered += it }
        }
        return ordered
    }

    /**
     * K6.27-B3：Top1 非干净原唱时的限时原唱定向补搜。
     *
     * 仅当排名最靠前的条目是翻唱/合辑/非原唱时才触发；用「查询词 + 目标歌手」重跑一轮
     * [AggregatePlatformSearch.searchProgressively]，预算 ≤[ORIGINAL_RESCUE_BUDGET_MS]，
     * 只保留通过 [TrackIdentityAnchor.isBindable] 的干净原唱候选，用于把原唱顶回 Top1。
     * 全都是翻唱时仍原样返回这些翻唱（不伪造 tag、不假装 tier 0），避免只搜翻唱的用户搜不到结果。
     */
    private suspend fun rescueOriginalCandidates(
        keyword: String,
        rankedHits: List<AggregateSongHit>,
        anchor: TrackIdentityAnchor,
    ): List<AggregateSongHit> {
        val top = rankedHits.firstOrNull() ?: return emptyList()
        val topMatch = anchor.match(top.title, top.artist, top.album, top.durationMs)
        val topIsNonOriginal = topMatch.isCoverMismatch ||
            TrackIdentityAnchor.isCompilationOrMultiArtistEntry(top.title, top.artist, anchor.artistKeys)
        if (!topIsNonOriginal) return emptyList()
        val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(top.title).trim()
            .ifBlank { anchor.normalizedTitle }
        val artist = anchor.artistKeys.firstOrNull().orEmpty()
        val rescueQuery = listOf(cleanTitle, artist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { keyword }
        if (rescueQuery == keyword.trim()) return emptyList()
        val budget = ORIGINAL_RESCUE_BUDGET_MS.coerceAtLeast(0L)
        if (budget <= 0L) return emptyList()
        val collected = mutableListOf<AggregateSongHit>()
        withTimeoutOrNull(budget) {
            progressiveSearch(rescueQuery).collect { outcome ->
                outcome.hits.forEach { hit ->
                    if (anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)) {
                        collected += hit
                    }
                }
            }
        }
        return collected
    }

    /**
     * K6.26-B：查询词未带歌手锚点时，用整批搜索结果自举有效歌手锚点。
     *
     * 仅当某个歌手在 ≥2 个不同平台上都出现「剥离原唱注记后标题与查询目标一致、非原唱注记翻唱、
     * 时长 ≥60s」的条目时才回填歌手 key；单平台翻唱（如 Lucky小爱/舟子）不会因此自举成功。
     */
    private fun bootstrapEffectiveAnchor(
        anchor: TrackIdentityAnchor,
        hits: List<AggregateSongHit>,
    ): TrackIdentityAnchor {
        if (anchor.artistKeys.isNotEmpty()) return anchor
        val targetTitle = anchor.normalizedTitle
        if (targetTitle.isBlank() || hits.isEmpty()) return anchor
        data class ArtistConsensus(
            val keys: Set<String>,
            val platforms: MutableSet<AggregatePlatform>,
            var hits: Int,
        )
        val consensus = LinkedHashMap<String, ArtistConsensus>()
        hits.forEach { hit ->
            val cleanTitle = CatalogTextNormalizer.normalizeTitle(
                SongVersionMatcher.stripOriginalArtistAnnotation(hit.title),
            )
            if (cleanTitle != targetTitle) return@forEach
            if (SongVersionMatcher.isCoverAnnotation(hit.title, hit.artist)) return@forEach
            val durationMs = hit.durationMs ?: return@forEach
            if (durationMs < MIN_BOOTSTRAP_DURATION_MS) return@forEach
            val keys = TrackIdentityAnchor.artistKeysOf(hit.artist)
            if (keys.isEmpty()) return@forEach
            val consensusId = keys.sorted().joinToString(",")
            val entry = consensus.getOrPut(consensusId) { ArtistConsensus(keys, linkedSetOf(), 0) }
            entry.platforms += hit.platform
            entry.hits += 1
        }
        val winner = consensus.values
            .filter { it.platforms.size >= MIN_BOOTSTRAP_PLATFORMS }
            .maxWithOrNull(compareBy<ArtistConsensus> { it.platforms.size }.thenBy { it.hits })
            ?: return anchor
        return anchor.copy(artistKeys = winner.keys)
    }

    private fun versionTagOf(title: String, artist: String, album: String): String? {
        if (SongVersionMatcher.isCoverAnnotation(title, artist)) return "翻唱"
        val kinds = SongVersionMatcher.kindsOf(title, album)
        return when {
            SongVersionKind.COVER in kinds -> "翻唱"
            SongVersionKind.LIVE in kinds -> "Live"
            SongVersionKind.INSTRUMENTAL in kinds -> "伴奏"
            SongVersionKind.REMIX in kinds -> "Remix"
            else -> null
        }
    }

    /** K6.26-B：缓存归组用的单条命中预处理结果。 */
    private data class PreparedHit(
        val hit: AggregateSongHit,
        val cleanTitle: String,
        val versionTag: String,
        val artistKeys: Set<String>,
    )

    /**
     * K6.26-B / K6.27-B4：把一批搜索结果按「干净标题 + 版本族 + 歌手 key 聚类」增量写入跨平台 ID 缓存。
     *
     * - 分组键不含专辑名与时长，专辑名多一个 "(Album)" 或空字符串不会拆组丢 ID；
     * - 括号别名（如 `冯沁苑(买辣椒也用券)` 与 `买辣椒也用券`）通过歌手 key 交集归入同一组；
     * - 组内主条目无条件写入，其它平台条目逐条过 [TrackIdentityAnchor.isBindable] 门禁，
     *   同平台多条取与锚点时长最接近且非 Live 的一条；
     * - 组内命中通过 `identityToGroupKey` 反查，供解析时读取完整 platformIds。
     * - K6.27-B4：合辑/直播剪辑/多陌生主名串条目（如 `船长—每晚8点弹唱直播,孙燕姿`、
     *   `Jxbb;刘若英`、`吃一颗糖,房东的猫`）一律不进入原唱聚类，绝不与原唱组共享 groupKey、
     *   不写入原唱组 mapping，防止原唱组 songId 被合辑 ID 污染。
     */
    private suspend fun cachePlatformIds(hits: List<AggregateSongHit>) {
        if (hits.isEmpty()) return
        val prepared = hits.mapNotNull { hit ->
            val cleanTitle = CatalogTextNormalizer.normalizeTitle(
                SongVersionMatcher.stripOriginalArtistAnnotation(hit.title),
            )
            if (cleanTitle.isBlank() || hit.songId.isBlank()) return@mapNotNull null
            // K6.27-B4：按本组干净标题聚合出的主歌手 key 做合辑判别，避免合辑条目成为聚类种子。
            val effectiveKeys = TrackIdentityAnchor.effectiveArtistKeysOf(hit.title, hit.artist)
            PreparedHit(
                hit = hit,
                cleanTitle = cleanTitle,
                versionTag = primaryVersionKindTag(hit),
                artistKeys = effectiveKeys,
            )
        }
        if (prepared.isEmpty()) return
        platformIdsCacheMutex.withLock {
            prepared.groupBy { it.cleanTitle + "|" + it.versionTag }.values.forEach { bucket ->
                val prefix = bucket.first().cleanTitle + "|" + bucket.first().versionTag + "|"
                // K6.27-B4：核心歌手集合优先取缓存中已有干净原唱组的歌手 key（最可信锚点），
                // 避免跨批写入时「Jxbb;孙燕姿」这类多陌生主名串在无本批干净锚点时自证清白。
                val cachedCoreKeys = groupPlatformIdsByKey.keys
                    .filter { it.startsWith(prefix) }
                    .flatMap { groupArtistKeysByKey[it].orEmpty() }
                    .toSet()
                // 本批只有「单片段歌手」条目才贡献核心 key，多歌手串不得把陌生主名并进核心集合。
                val batchCoreKeys = bucket.asSequence()
                    .filter { item ->
                        !TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                            item.hit.title, item.hit.artist, cachedCoreKeys,
                        ) && TrackIdentityAnchor.artistKeysOf(item.hit.artist).size <= 1
                    }
                    .flatMap { it.artistKeys }
                    .toSet()
                val coreArtistKeys = cachedCoreKeys + batchCoreKeys
                val cleanBucket = bucket.filterNot { item ->
                    TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                        item.hit.title, item.hit.artist, coreArtistKeys,
                    )
                }
                val remaining = cleanBucket.toMutableList()
                while (remaining.isNotEmpty()) {
                    val seed = remaining.removeAt(0)
                    val cluster = mutableListOf(seed)
                    var changed = true
                    while (changed) {
                        changed = false
                        val clusterKeys = cluster.flatMap { it.artistKeys }.toSet()
                        val iterator = remaining.iterator()
                        while (iterator.hasNext()) {
                            val candidate = iterator.next()
                            // K6.27-B4：聚类要求核心主歌手 key 相交，且候选本身不是合辑异主名条目。
                            if (clusterKeys.intersect(candidate.artistKeys).isNotEmpty() &&
                                !TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                                    candidate.hit.title, candidate.hit.artist, coreArtistKeys,
                                )
                            ) {
                                cluster += candidate
                                iterator.remove()
                                changed = true
                            }
                        }
                    }
                    mergeClusterIntoCache(cluster)
                }
            }
            trimPlatformCacheLocked()
        }
    }

    /** K6.26-B / K6.27-B4：把一个歌手 key 聚类增量合并进缓存分组（组键稳定、同平台择优更新）。 */
    private fun mergeClusterIntoCache(cluster: List<PreparedHit>) {
        if (cluster.isEmpty()) return
        // K6.27-B4：合辑/多陌生主名条目绝不作为 primary，也不得写入干净原唱组 mapping。
        val cleanCluster = cluster.filterNot {
            TrackIdentityAnchor.isCompilationOrMultiArtistEntry(it.hit.title, it.hit.artist, emptySet())
        }
        if (cleanCluster.isEmpty()) return
        val primary = cleanCluster.maxByOrNull { scorePrimaryHit(it) } ?: return
        val anchor = TrackIdentityAnchor.fromMetadata(
            primary.hit.title,
            primary.hit.artist,
            primary.hit.album,
            primary.hit.durationMs,
        )
        val primaryKeys = primary.artistKeys
        val existingKey = cleanCluster.asSequence()
            .mapNotNull { identityToGroupKey[it.hit.identity] }
            .firstOrNull { key ->
                val stored = groupArtistKeysByKey[key].orEmpty()
                stored.isEmpty() || primaryKeys.isEmpty() || stored.intersect(primaryKeys).isNotEmpty()
            }
            ?: groupPlatformIdsByKey.keys.firstOrNull { key ->
                val stored = groupArtistKeysByKey[key].orEmpty()
                key.startsWith(primary.cleanTitle + "|" + primary.versionTag + "|") &&
                    (stored.isEmpty() || primaryKeys.isEmpty() || stored.intersect(primaryKeys).isNotEmpty())
            }
        val groupKey = existingKey ?: buildString {
            append(primary.cleanTitle).append('|').append(primary.versionTag).append('|')
            val keyToken = primaryKeys.ifEmpty {
                setOf(CatalogTextNormalizer.normalizeArtist(primary.hit.artist))
            }
            append(keyToken.sorted().joinToString(","))
        }
        val mapping = groupPlatformIdsByKey.getOrPut(groupKey) { LinkedHashMap() }
        // K6.27-B4：只把干净主歌手 key 存进 groupArtistKeysByKey，绝不写入合辑异主名并集。
        groupArtistKeysByKey.getOrPut(groupKey) { LinkedHashSet() }.also { it += primaryKeys }

        val bindableHits = cleanCluster.filter { item ->
            item.hit === primary.hit ||
                anchor.isBindable(item.hit.title, item.hit.artist, item.hit.album, item.hit.durationMs)
        }
        // 同平台多条：取与锚点时长最接近且非 Live、无原唱注记的一条。
        val chosenByPlatform = LinkedHashMap<AggregatePlatform, AggregateSongHit>()
        bindableHits.forEach { item ->
            val hit = item.hit
            val current = chosenByPlatform[hit.platform]
            if (current == null || isBetterPlatformHit(hit, current, anchor.expectedDurationMs)) {
                chosenByPlatform[hit.platform] = hit
            }
        }
        // 主条目平台始终以主条目为准；此处主条目已保证干净。
        chosenByPlatform[primary.hit.platform] = primary.hit
        chosenByPlatform.forEach { (platform, hit) -> mapping[platform] = hit.songId }
        bindableHits.forEach { item -> identityToGroupKey[item.hit.identity] = groupKey }
    }

    /** K6.26-B：主条目打分——干净原版、非注记翻唱、后端支持平台（QQ/酷狗优先）、时长已知者优先。 */
    private fun scorePrimaryHit(item: PreparedHit): Double {
        val hit = item.hit
        var score = when (item.versionTag) {
            "STUDIO" -> 2.0
            "LIVE" -> 0.5
            else -> -1.0
        }
        if (!SongVersionMatcher.isCoverAnnotation(hit.title, hit.artist)) score += 0.5
        if (hit.platform in BACKEND_SUPPORTED_PLATFORMS) score += 0.4
        if (hit.platform == AggregatePlatform.QQMusic || hit.platform == AggregatePlatform.Kugou) score += 0.3
        if ((hit.durationMs ?: 0L) > 0L) score += 0.2
        return score
    }

    /** K6.26-B：同平台两条候选命中择优（非 Live > 时长更接近锚点 > 无原唱注记）。 */
    private fun isBetterPlatformHit(
        candidate: AggregateSongHit,
        current: AggregateSongHit,
        expectedDurationMs: Long?,
    ): Boolean {
        val candidateLive = SongVersionKind.LIVE in SongVersionMatcher.kindsOf(candidate.title, candidate.album)
        val currentLive = SongVersionKind.LIVE in SongVersionMatcher.kindsOf(current.title, current.album)
        if (candidateLive != currentLive) return !candidateLive
        val candidateDelta = durationDistance(candidate.durationMs, expectedDurationMs)
        val currentDelta = durationDistance(current.durationMs, expectedDurationMs)
        if (candidateDelta != currentDelta) return candidateDelta < currentDelta
        val candidateAnnotated = SongVersionMatcher.isCoverAnnotation(candidate.title, candidate.artist)
        val currentAnnotated = SongVersionMatcher.isCoverAnnotation(current.title, current.artist)
        if (candidateAnnotated != currentAnnotated) return !candidateAnnotated
        return false
    }

    private fun durationDistance(durationMs: Long?, expectedDurationMs: Long?): Long {
        if (durationMs == null || durationMs <= 0L) return Long.MAX_VALUE
        if (expectedDurationMs == null || expectedDurationMs <= 0L) return 0L
        return kotlin.math.abs(expectedDurationMs - durationMs)
    }

    /** K6.26-B：缓存分组用的版本族：COVER / INSTRUMENTAL 硬版本归一类，Live 与干净录音分开。 */
    private fun primaryVersionKindTag(hit: AggregateSongHit): String {
        val kinds = SongVersionMatcher.kindsOf(hit.title, hit.album)
        return when {
            SongVersionMatcher.isCoverAnnotation(hit.title, hit.artist) ||
                SongVersionKind.COVER in kinds -> "COVER"
            SongVersionKind.INSTRUMENTAL in kinds || SongVersionKind.KARAOKE in kinds -> "INSTRUMENTAL"
            SongVersionKind.LIVE in kinds -> "LIVE"
            else -> "STUDIO"
        }
    }

    /** K6.26-B：有界裁剪缓存（保留最近使用的分组并同步清理 identity 索引）。 */
    private fun trimPlatformCacheLocked() {
        if (groupPlatformIdsByKey.size <= MAX_PLATFORM_GROUPS) return
        val excess = groupPlatformIdsByKey.size - (MAX_PLATFORM_GROUPS / 2)
        val removed = HashSet<String>()
        val iterator = groupPlatformIdsByKey.keys.iterator()
        repeat(excess) {
            if (iterator.hasNext()) {
                val key = iterator.next()
                iterator.remove()
                removed += key
            }
        }
        if (removed.isEmpty()) return
        removed.forEach { key -> groupArtistKeysByKey.remove(key) }
        val identityIterator = identityToGroupKey.entries.iterator()
        while (identityIterator.hasNext()) {
            if (identityIterator.next().value in removed) identityIterator.remove()
        }
    }

    /**
     * K6.26-B：读取某平台身份对应的整组跨平台 ID 映射（副本）。
     * 缓存未命中该 identity 时，用曲目身份（干净标题 + 版本族 + 歌手交集）匹配已有分组。
     */
    private suspend fun cachedPlatformIdsFor(
        identifier: String,
        track: MusicTrack? = null,
    ): Map<AggregatePlatform, String> = platformIdsCacheMutex.withLock {
        val directGroup = identityToGroupKey[identifier]
        val direct = directGroup?.let { groupPlatformIdsByKey[it] }
        if (!direct.isNullOrEmpty()) return@withLock direct.toMap()
        if (track == null) return@withLock emptyMap()
        val rawTitle = track.originalTitle ?: track.title
        val cleanTitle = CatalogTextNormalizer.normalizeTitle(
            SongVersionMatcher.stripOriginalArtistAnnotation(rawTitle),
        )
        if (cleanTitle.isBlank()) return@withLock emptyMap()
        val versionTag = primaryVersionKindTag(
            AggregateSongHit(
                platform = AggregatePlatform.Netease,
                songId = "-",
                title = rawTitle,
                artist = track.originalArtists ?: track.artists,
                album = track.originalAlbum ?: track.album.orEmpty(),
                durationMs = track.durationMs,
            ),
        )
        val effectiveAnchorKeys = TrackIdentityAnchor.effectiveArtistKeysOf(
            track.originalTitle ?: track.title,
            track.originalArtists ?: track.artists,
        )
        val matchedKey = groupPlatformIdsByKey.keys.firstOrNull { key ->
            if (!key.startsWith("$cleanTitle|$versionTag|")) return@firstOrNull false
            val stored = groupArtistKeysByKey[key].orEmpty()
            // K6.27-B4：兜底匹配要求有效歌手（剔除歌名撞车）交集非空，且组键与有效歌手一致，
            // 不再靠「任意交集非空」把干净原唱错配进合辑/多陌生主名组。
            if (stored.isEmpty() || effectiveAnchorKeys.isEmpty()) return@firstOrNull false
            val keyArtists = key.substringAfter('|', "").substringAfter('|', "")
                .split(',').filter { it.isNotBlank() }.toSet()
            val hasForeignGroupArtist = keyArtists.isNotEmpty() &&
                TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                    rawTitle, track.originalArtists ?: track.artists, keyArtists,
                )
            !hasForeignGroupArtist && stored.intersect(effectiveAnchorKeys).isNotEmpty()
        } ?: return@withLock emptyMap()
        groupPlatformIdsByKey[matchedKey]?.toMap().orEmpty()
    }

    /** K6.28-D1：读取本次 resolveDetailed 实际送入调度器的 platformIds 键集合（用于区分缓存值与实际使用值）。 */
    suspend fun platformIdsUsedFor(track: MusicTrack): Map<AggregatePlatform, String> {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        return platformIdsCacheMutex.withLock { resolvePlatformIdsDiagnostics[identifier].orEmpty() }
    }

    /** K6.26-B：诊断/测试用：读取当前缓存中该曲目的跨平台 ID 映射副本。 */
    suspend fun cachedPlatformIds(track: MusicTrack): Map<AggregatePlatform, String> {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        return cachedPlatformIdsFor(identifier, track)
    }

    /** K6.26-B：读取最近的跨平台 ID 补搜脱敏诊断（供 runner/测试输出拒绝原因统计）。 */
    suspend fun enrichmentDiagnosticsSnapshot(): List<PlatformEnrichmentDiagnostic> =
        platformIdsCacheMutex.withLock { enrichmentDiagnostics.toList() }

    /** 供桌面真实网络验证与诊断读取完整后端轨迹（含失败分类、健康与质量证据）。 */
    suspend fun resolveDetailed(
        track: MusicTrack,
        qualityPolicy: String,
        allowedBackendIds: Set<String> = emptySet(),
        excludedBackendIds: Set<String> = emptySet(),
        totalBudgetMs: Long = 0L,
    ): AggregateResolutionResult {
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val parts = identifier.split(':', limit = 2)
        val platform = AggregatePlatform.fromId(parts.getOrNull(0).orEmpty()) ?: return failedResult(
            track, qualityPolicy, AggregateFailureKind.UnsupportedPlatform, "无法识别平台身份：$identifier",
        )
        val songId = parts.getOrNull(1).orEmpty()
        if (songId.isBlank()) return failedResult(
            track, qualityPolicy, AggregateFailureKind.EmptyResult, "缺少平台歌曲 ID",
        )
        // K6.26-B：显式保证当前卡片自身的平台 ID 一定在映射里（即使缓存未命中或缓存组缺该平台）。
        val platformIds = LinkedHashMap<AggregatePlatform, String>()
        platformIds[platform] = songId
        cachedPlatformIdsFor(identifier, track).forEach { (cachedPlatform, cachedSongId) ->
            if (cachedPlatform !in platformIds) platformIds[cachedPlatform] = cachedSongId
        }
        val anchor = TrackIdentityAnchor.fromTrack(track)
        val totalBudgetEffective = totalBudgetMs.takeIf { it > 0L } ?: schedulerConfig.totalBudgetMs
        // K6.28-B1.3：真正决定竞速冗余的是可触达独立 upstreamKey 数（调度器按 upstreamKey 去重）。
        val initialUpstreamCount = countReachableBackendsAndUpstreams(
            platformIds, excludedBackendIds, allowedBackendIds,
        ).second
        var syncEnrichElapsedMs = 0L
        if (initialUpstreamCount < 2) {
            // 窄池（典型只有 {kg,kw} 落到 xinghai-kg 独苗）：起播前做一次同步限时补全，
            // 一旦 QQ 或网易补进来让独立上游数 >= 2 即提前返回开始竞速。
            // K6.28-B1.3 修正：Ktor 同连接池实测 QQ P90=2781ms，原 2240ms 预算总在 QQ 回来前超时；
            // 现在预算覆盖 QQ P90（8s 总预算取 45%=3600ms，5s 自然推进取 55%=2750ms），
            // 并优先等待搜索阶段已发起的后台补缓存 job（含迟到 QQ 写缓存），避免重复请求与额外等待。
            val syncEnrichBudgetMs = if (totalBudgetMs > 0L) {
                minOf(3_600L, (totalBudgetMs * 55 / 100).coerceAtLeast(800L))
            } else {
                minOf(3_600L, (totalBudgetEffective * 45 / 100).coerceAtLeast(800L))
            }
            val startedAt = currentTimeMillis()
            val earlyReturn: (Map<AggregatePlatform, String>) -> Boolean = { collected ->
                countReachableBackendsAndUpstreams(collected, excludedBackendIds, allowedBackendIds).second >= 2
            }
            val deadline = startedAt + syncEnrichBudgetMs
            // 1) 若搜索阶段的后台 job 仍在跑，轮询缓存等待其迟到结果（不重复发起搜索）。
            val primaryQueryKey = buildEnrichmentQueries(track).firstOrNull()
                ?.let { CatalogTextNormalizer.normalizeTitle(it.trim()) }
            val inFlightJob = primaryQueryKey?.let { key ->
                backgroundSearchMutex.withLock { inFlightSearchCacheJobs[key]?.job }
            }
            if (inFlightJob != null && inFlightJob.isActive) {
                while (currentTimeMillis() < deadline) {
                    cachedPlatformIdsFor(identifier, track).forEach { (p, id) ->
                        if (p !in platformIds) platformIds[p] = id
                    }
                    if (earlyReturn(platformIds) || !inFlightJob.isActive) break
                    delay(40L)
                }
            }
            // 2) 缓存仍不足则用剩余预算同步补搜（覆盖冷点击/后台 job 已结束的场景）。
            val remainingEnrichMs = deadline - currentTimeMillis()
            if (!earlyReturn(platformIds) && remainingEnrichMs >= MIN_ENRICH_QUERY_BUDGET_MS) {
                enrichPlatformIds(
                    track = track,
                    anchor = anchor,
                    existing = platformIds,
                    budgetMs = remainingEnrichMs,
                    earlyReturn = earlyReturn,
                ).forEach { (p, id) ->
                    if (p !in platformIds) platformIds[p] = id
                }
            }
            syncEnrichElapsedMs = currentTimeMillis() - startedAt
        } else {
            // 已有 >=2 个独立上游参与竞速：毫秒级起播，缺失平台走后台增量补全写缓存。
            val missingPlatforms = BACKEND_SUPPORTED_PLATFORMS.filter { it !in platformIds }
            if (missingPlatforms.isNotEmpty()) {
                scheduleBackgroundEnrichment(identifier, track, anchor, platformIds.toMap())
            }
        }
        // 同步补全耗时从总预算扣减：外层硬预算优先，默认 8s 时至少保留 3s 给竞速（实际约 5.6s）。
        val remainingBudgetMs = if (totalBudgetMs > 0L) {
            (totalBudgetMs - syncEnrichElapsedMs).coerceAtLeast(1_000L)
        } else {
            (totalBudgetEffective - syncEnrichElapsedMs).coerceAtLeast(3_000L)
        }
        platformIdsCacheMutex.withLock {
            if (resolvePlatformIdsDiagnostics.size >= 512) resolvePlatformIdsDiagnostics.clear()
            resolvePlatformIdsDiagnostics[identifier] = platformIds.toMap()
        }
        return scheduler.resolve(
            AggregateResolveRequest(
                sourceId = ID,
                platform = platform,
                songId = songId,
                requestedQuality = qualityPolicy,
                title = track.originalTitle ?: track.title,
                artist = track.originalArtists ?: track.artists,
                artists = track.originalArtists ?: track.artists,
                durationMs = track.durationMs,
                platformIds = platformIds,
                allowedBackendIds = allowedBackendIds,
                disabledBackendIds = excludedBackendIds,
                totalBudgetMs = remainingBudgetMs,
            ),
        )
    }

    /**
     * K6.28-B1.3：按生产 [ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS] 规则统计
     * 给定 platformIds 可触达的后端数与独立 upstreamKey 数（与调度器 candidates 同口径）。
     *
     * 只统计首批主力线路（priority < 50，即 vkeys / xunhuisi / bileizhen）：K6.28 矩阵实测
     * xinghai-kg/xinghai-wy 0/5、gdstudio-wy 长期超时，均已降权为第二梯队兜底，
     * 不应把“只挂了降权兜底源”误判成有多上游冗余而跳过跨平台补全。
     */
    private fun countReachableBackendsAndUpstreams(
        platformIds: Map<AggregatePlatform, String>,
        excludedBackendKeys: Set<String>,
        allowedBackendIds: Set<String> = emptySet(),
    ): Pair<Int, Int> {
        val backends = HashSet<String>()
        val upstreams = HashSet<String>()
        ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.forEach { spec ->
            if (spec.disposition != AggregateBackendDisposition.Enabled) return@forEach
            if (spec.priority >= FIRST_TIER_BACKEND_PRIORITY_CUTOFF) return@forEach
            if (spec.backendId in excludedBackendKeys) return@forEach
            if (allowedBackendIds.isNotEmpty() && spec.backendId !in allowedBackendIds) return@forEach
            if (spec.effectivePlatforms.any { !platformIds[it].isNullOrBlank() }) {
                backends += spec.backendId
                upstreams += spec.upstreamKey
            }
        }
        return backends.size to upstreams.size
    }

    /**
     * K6.26-B：缓存未命中或缺失平台时的限时渐进补搜（替代旧版整批 `withTimeoutOrNull` 2s 丢弃）。
     */
    private suspend fun recoverPlatformIds(track: MusicTrack, budgetMs: Long = 2_000L): Map<AggregatePlatform, String> =
        enrichPlatformIds(track, TrackIdentityAnchor.fromTrack(track), emptyMap(), budgetMs)

    /**
     * K6.26-B：渐进式补搜缺失平台 ID，边收边存。
     *
     * 查询词优先 `歌名 + 歌手`；若仍缺酷狗或 QQ 且剩余预算 > 1.2s，用括号别名/主名/纯歌名兜底再查。
     * 每个平台结果到达即通过 [TrackIdentityAnchor.isBindable] 门禁写入缓存与返回映射，
     * 超时只取消未完成的平台请求，已收到的平台 ID 不再丢失。
     */
    private suspend fun enrichPlatformIds(
        track: MusicTrack,
        anchor: TrackIdentityAnchor,
        existing: Map<AggregatePlatform, String>,
        budgetMs: Long,
        /** K6.27-C3：快速部分收获提前返回条件（如已拿齐 ≥2 个后端支持平台）。 */
        earlyReturn: (Map<AggregatePlatform, String>) -> Boolean = { false },
    ): Map<AggregatePlatform, String> {
        val collected = LinkedHashMap<AggregatePlatform, String>()
        existing.forEach { (platform, id) -> collected[platform] = id }
        if (earlyReturn(collected)) return collected
        val queries = buildEnrichmentQueries(track)
        if (queries.isEmpty() || budgetMs <= 0L) return collected
        val deadline = currentTimeMillis() + budgetMs
        for ((index, query) in queries.withIndex()) {
            val remaining = deadline - currentTimeMillis()
            if (remaining < MIN_ENRICH_QUERY_BUDGET_MS) break
            // 还有兜底查询词时给本次查询保留出至少 1.2s，避免第一次查询吃光全部预算。
            val queryBudget = if (index < queries.lastIndex) {
                (remaining - MIN_SECOND_QUERY_BUDGET_MS).coerceAtLeast(MIN_ENRICH_QUERY_BUDGET_MS)
            } else {
                remaining
            }
            var hitCount = 0
            val bindableCounts = LinkedHashMap<AggregatePlatform, Int>()
            var topRejection: String? = null
            try {
                withTimeoutOrNull(queryBudget) {
                    progressiveSearch(query, limit = 10).transformWhile { outcome ->
                        emit(outcome)
                        if (outcome.hits.isNotEmpty()) {
                            hitCount += outcome.hits.size
                            // 边收边存：单个平台结果一到就写入缓存，即使后续超时也不丢已收到的平台 ID。
                            cachePlatformIds(outcome.hits)
                            outcome.hits.forEach { hit ->
                                val match = anchor.match(hit.title, hit.artist, hit.album, hit.durationMs)
                                if (anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)) {
                                    bindableCounts[hit.platform] = (bindableCounts[hit.platform] ?: 0) + 1
                                    if (hit.platform !in collected) {
                                        collected[hit.platform] = hit.songId
                                    }
                                } else if (topRejection == null && match.reason.isNotBlank()) {
                                    topRejection = "${hit.platform.id}:${match.reason}"
                                }
                            }
                        }
                        // K6.27-C3：快速部分收获——拿到足够后端支持平台即提前终止上游收集，不傻等满预算。
                        !earlyReturn(collected)
                    }.collect {}
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 单个查询词补搜异常不阻断后续兜底查询
            }
            recordEnrichmentDiagnostic(
                PlatformEnrichmentDiagnostic(
                    query = query.take(MAX_DIAGNOSTIC_QUERY_CHARS),
                    hitCount = hitCount,
                    bindableByPlatform = bindableCounts.toMap(),
                    topRejectionReason = topRejection,
                ),
            )
            if (earlyReturn(collected)) break
            val missingKeyPlatform = AggregatePlatform.QQMusic !in collected ||
                AggregatePlatform.Kugou !in collected
            if (!missingKeyPlatform) break
            if (index == queries.lastIndex) break
            if (deadline - currentTimeMillis() < MIN_SECOND_QUERY_BUDGET_MS) break
        }
        return collected
    }

    /** K6.26-B：构造补搜查询词（歌名+歌手、括号别名/主名、纯歌名），去重后最多 3 个。 */
    private fun buildEnrichmentQueries(track: MusicTrack): List<String> {
        val rawTitle = track.originalTitle ?: track.title
        val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(rawTitle).trim()
        val artists = (track.originalArtists ?: track.artists).trim()
        val queries = LinkedHashSet<String>()
        val primary = listOf(cleanTitle, artists).filter { it.isNotBlank() }.joinToString(" ")
        if (primary.isNotBlank()) queries += primary
        if (cleanTitle.isNotBlank()) {
            val bracket = TRAILING_ARTIST_BRACKET_REGEX.matchEntire(artists)
            if (bracket != null) {
                val mainName = bracket.groupValues[1].trim()
                val alias = bracket.groupValues[2].trim()
                listOf(alias, mainName).forEach { name ->
                    if (name.isNotBlank()) queries += listOf(cleanTitle, name).joinToString(" ")
                }
            }
            queries += cleanTitle
        }
        return queries.filter { it.isNotBlank() }.take(MAX_ENRICHMENT_QUERIES)
    }

    /** K6.26-B：已有可解析平台 ID 时在后台增量补全缺失平台（同曲去重，不阻塞起播）。 */
    private suspend fun scheduleBackgroundEnrichment(
        identifier: String,
        track: MusicTrack,
        anchor: TrackIdentityAnchor,
        existing: Map<AggregatePlatform, String>,
    ) {
        val launched = platformIdsCacheMutex.withLock { inFlightEnrichmentKeys.add(identifier) }
        if (!launched) return
        backgroundScope.launch {
            try {
                enrichPlatformIds(track, anchor, existing, BACKGROUND_ENRICH_BUDGET_MS)
            } catch (cancelled: CancellationException) {
                // 后台补搜被取消时静默退出，不影响主解析链路
                throw cancelled
            } catch (_: Exception) {
                // 补搜失败不抛出，缓存保留已有平台映射
            } finally {
                platformIdsCacheMutex.withLock { inFlightEnrichmentKeys.remove(identifier) }
            }
        }
    }

    /** K6.26-B：起播前补搜预算 = min(2.5s, 总预算 30%)，至少 600ms。 */
    private fun enrichmentBudgetFor(totalBudgetMs: Long): Long {
        val baseBudget = totalBudgetMs.takeIf { it > 0L } ?: schedulerConfig.totalBudgetMs
        return minOf(MAX_PRE_RESOLVE_ENRICH_BUDGET_MS, (baseBudget * 0.3).toLong())
            .coerceAtLeast(MIN_ENRICH_QUERY_BUDGET_MS)
    }

    /** K6.26-B：写入脱敏的补搜诊断（环形缓冲上限 50 条），供测试与离线诊断读取。 */
    private suspend fun recordEnrichmentDiagnostic(diagnostic: PlatformEnrichmentDiagnostic) {
        platformIdsCacheMutex.withLock {
            if (enrichmentDiagnostics.size >= MAX_ENRICHMENT_DIAGNOSTICS) enrichmentDiagnostics.removeFirst()
            enrichmentDiagnostics.addLast(diagnostic)
        }
    }

    /**
     * K6.25-D / K6.26-D：主聚合歌词跨平台兜底。
     *
     * 自带歌词或缓存 ID 命中时直接返回，绝不触发补搜；仅在缺失网易/QQ ID 时做 ≤1_200ms 轻量补搜，
     * 且补搜预算独立于歌词请求本身的 3s 超时（不挤占歌词请求）。网易与 QQ 歌词接口并发，
     * 先拿到非空有效 LRC 即返回；解析失败返回 null 不抛异常。
     */
    override suspend fun lyrics(track: MusicTrack): String? {
        val attached = track.lyrics?.trim()
        if (!attached.isNullOrBlank()) return attached
        val identifier = (track.providerId ?: track.id).removePrefix("$ID:")
        val ownPlatform = AggregatePlatform.fromId(identifier.substringBefore(':'))
        val ownSongId = identifier.substringAfter(':', "").takeIf { it.isNotBlank() }
        // 自带网易/QQ 平台 ID 时直接用已知 ID 拉歌词，不触发 4 平台关键词搜索补全；
        // 其它平台（酷狗/酷我/咪咕等）才走跨平台搜索补全网易/QQ ID。
        val hasDirectLyricId = ownSongId != null &&
            (ownPlatform == AggregatePlatform.Netease || ownPlatform == AggregatePlatform.QQMusic)
        val cached = cachedPlatformIdsFor(identifier, track)
        val ids = cached.ifEmpty {
            if (hasDirectLyricId) {
                emptyMap()
            } else {
                runCatching { recoverPlatformIds(track, LYRICS_ENRICH_BUDGET_MS) }.getOrDefault(emptyMap())
            }
        }
        val neteaseId = ids[AggregatePlatform.Netease]
            ?: ownSongId?.takeIf { ownPlatform == AggregatePlatform.Netease }
        val qqMid = ids[AggregatePlatform.QQMusic]
            ?: ownSongId?.takeIf { ownPlatform == AggregatePlatform.QQMusic }
        if (neteaseId == null && qqMid == null) return null
        return withTimeoutOrNull(LYRICS_REQUEST_BUDGET_MS) {
            supervisorScope {
                val pending = mutableListOf<Deferred<String?>>()
                neteaseId?.let { id ->
                    pending += async { runCatching { fetchNeteaseLyric(id) }.getOrNull() }
                }
                qqMid?.let { mid ->
                    pending += async { runCatching { fetchQqLyric(mid) }.getOrNull() }
                }
                var result: String? = null
                val remaining = pending.toMutableList()
                while (remaining.isNotEmpty() && result == null) {
                    val done = select<Pair<Deferred<String?>, String?>> {
                        remaining.forEach { deferred ->
                            deferred.onAwait { value -> deferred to value }
                        }
                    }
                    remaining.remove(done.first)
                    val value = done.second?.trim()
                    if (!value.isNullOrBlank()) result = value
                }
                result
            }
        }?.takeIf { it.isNotBlank() }
    }

    private suspend fun fetchNeteaseLyric(songId: String): String? {
        val url = "https://music.163.com/api/song/lyric?id=${encodeQuery(songId)}&lv=-1&kv=-1&tv=-1"
        val body = http.getText(
            providerId = ID,
            url = url,
            headers = mapOf("Referer" to "https://music.163.com/"),
            cacheKey = "stellarwave:lyric:netease:$songId",
            cachePolicy = ProviderCachePolicies.lyric,
        ).value
        val root = json.parseToJsonElement(body) as? JsonObject ?: return null
        val lyric = root["lrc"]?.let { it as? JsonObject }?.get("lyric")?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        return lyric?.trim()?.takeIf { it.isNotBlank() && it != "null" }
    }

    private suspend fun fetchQqLyric(songMid: String): String? {
        val url = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg" +
            "?songmid=${encodeQuery(songMid)}&format=json&nobase64=1"
        val body = http.getText(
            providerId = ID,
            url = url,
            headers = mapOf("Referer" to "https://y.qq.com/"),
            cacheKey = "stellarwave:lyric:qq:$songMid",
            cachePolicy = ProviderCachePolicies.lyric,
        ).value
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val lyric = root["lyric"]?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
        return lyric?.trim()?.takeIf { it.isNotBlank() && it != "null" }
    }

    private fun encodeQuery(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xff
            if (code in 0x30..0x39 || code in 0x41..0x5a || code in 0x61..0x7a || code in setOf(45, 46, 95, 126)) {
                append(code.toChar())
            } else {
                append('%')
                append("0123456789ABCDEF"[code ushr 4])
                append("0123456789ABCDEF"[code and 15])
            }
        }
    }

    private fun platformOrder(platform: AggregatePlatform): Int = when (platform) {
        AggregatePlatform.Netease -> 0
        AggregatePlatform.QQMusic -> 1
        AggregatePlatform.Kugou -> 2
        AggregatePlatform.Kuwo -> 3
        AggregatePlatform.Migu, AggregatePlatform.Qishui -> 4
    }

    private fun failedResult(
        track: MusicTrack,
        qualityPolicy: String,
        kind: AggregateFailureKind,
        message: String,
    ): AggregateResolutionResult = AggregateResolutionResult.Failure(
        org.feeluown.mobile.provider.core.aggregate.AggregateResolutionFailure(
            sourceId = ID,
            platform = AggregatePlatform.Netease,
            songId = track.id,
            requestedQuality = qualityPolicy,
            failureKind = kind,
            message = message,
            attempts = emptyList(),
        ),
    )

    companion object {
        const val ID = StellarWaveBackends.SOURCE_ID
        // K6.24-B：普通用户可见名称，去除「星澜 / 合规聚合」等内部术语。
        const val NAME = "在线音乐"
        val INFO = ProviderInfo(
            providerId = ID,
            providerName = NAME,
            supportedLoginModes = emptySet(),
        )
        val CAPABILITIES = ProviderCapabilities(providerId = ID, providerName = NAME)
        /** K6.26-B：6 个解析后端覆盖的平台（酷我暂无可用完整曲目后端）。 */
        private val BACKEND_SUPPORTED_PLATFORMS = setOf(
            AggregatePlatform.Netease,
            AggregatePlatform.QQMusic,
            AggregatePlatform.Kugou,
        )
        /** K6.26-B：查询词自举歌手锚点所需的最小平台数与最小时长。 */
        private const val MIN_BOOTSTRAP_PLATFORMS = 2
        private const val MIN_BOOTSTRAP_DURATION_MS = 60_000L
        /** K6.26-B：跨平台 ID 缓存分组上限（超出裁到一半）。 */
        private const val MAX_PLATFORM_GROUPS = 2_000
        /** K6.26-D：渐进上屏——优先平台首回后的追赶窗口与最坏收集上限。 */
        private const val FIRST_SCREEN_CATCHUP_MS = 800L
        private const val SEARCH_COLLECT_MAX_MS = 4_000L
        /** K6.28-B1.3：首批主力后端优先级分界（>=50 为实测降权兜底源）。 */
        private const val FIRST_TIER_BACKEND_PRIORITY_CUTOFF = 50
        /** K6.27-B3：Top1 非原唱时的限时定向补搜预算。 */
        private const val ORIGINAL_RESCUE_BUDGET_MS = 1_200L
        /** K6.26-D：歌词补搜预算（独立于歌词请求 3s 超时）与歌词请求超时。 */
        private const val LYRICS_ENRICH_BUDGET_MS = 1_200L
        private const val LYRICS_REQUEST_BUDGET_MS = 3_000L
        /** K6.26-B：补搜预算与查询词上限。 */
        private const val MAX_PRE_RESOLVE_ENRICH_BUDGET_MS = 2_500L
        private const val BACKGROUND_ENRICH_BUDGET_MS = 2_400L
        private const val MIN_ENRICH_QUERY_BUDGET_MS = 600L
        private const val MIN_SECOND_QUERY_BUDGET_MS = 1_200L
        private const val MAX_ENRICHMENT_QUERIES = 3
        private const val MAX_ENRICHMENT_DIAGNOSTICS = 50
        private const val MAX_DIAGNOSTIC_QUERY_CHARS = 64
        private val TRAILING_ARTIST_BRACKET_REGEX =
            Regex("^(.+?)\\s*[（(]\\s*([^()（）]+?)\\s*[）)]\\s*$")
    }
}

object StellarWaveProviderFactory : KotlinProviderFactory {
    override val providerId: String = StellarWaveProvider.ID
    override val info: ProviderInfo = StellarWaveProvider.INFO

    override fun create(dependencies: ProviderRuntimeDependencies): KotlinMusicProvider =
        StellarWaveProvider(dependencies.credentials, dependencies)
}
