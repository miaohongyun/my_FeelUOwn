package org.feeluown.mobile.provider.stellarwave

import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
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
import org.feeluown.mobile.AnchorMatchResult
import org.feeluown.mobile.AudioQualityEvidence
import org.feeluown.mobile.BackendExcludingPlaybackProvider
import org.feeluown.mobile.ChineseBackendFallbackResolver
import org.feeluown.mobile.AudioQualityProfile
import org.feeluown.mobile.AudioQualityTier
import org.feeluown.mobile.CatalogTextNormalizer
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.PlaybackPayload
import org.feeluown.mobile.PlaybackSourceFailureKind
import org.feeluown.mobile.PlaybackSourceResolveException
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
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionFailure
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
    /** K6.29-D-2：本查询词真实耗时（ms），用于区分「QQ 搜索超时」与「命中但被身份门禁拒绝」。 */
    val elapsedMs: Long = 0L,
    /** K6.29-D-2：本查询词是否因预算/超时被截断（true=没等到上游返回）。 */
    val timedOut: Boolean = false,
)

/**
 * K6.29-A1：把聚合解析失败逐分支映射为播放层可见的结构化来源异常。
 *
 * message 只使用固定脱敏中文文案，绝不拼接失败原因里的域名、URL 或签名参数。
 * - EmptyResult / PreviewOnly / UnsupportedQuality → 明确全池无完整音源，可快速推进队列；
 * - UnsupportedPlatform / RejectedByPolicy 且提示用户关闭 → 用户主动关源，禁止自动跨源重开；
 * - RateLimited → 上游限流，不伪装成「无源」连跳烧光歌单；
 * - Timeout / Network / HttpError / AuthRequired / ParseError / 其它 → 源侧暂时故障，允许有限换线。
 */
fun AggregateResolutionFailure.toPlaybackSourceResolveException(): PlaybackSourceResolveException {
    val userDisabled = message.contains("用户已关闭") || message.contains("未允许启用")
    val reasonKind = when (failureKind) {
        AggregateFailureKind.EmptyResult,
        AggregateFailureKind.PreviewOnly,
        AggregateFailureKind.UnsupportedQuality,
        -> PlaybackSourceFailureKind.NO_SOURCE
        AggregateFailureKind.UnsupportedPlatform ->
            if (userDisabled) PlaybackSourceFailureKind.USER_DISABLED_SOURCE else PlaybackSourceFailureKind.NO_SOURCE
        AggregateFailureKind.RateLimited -> PlaybackSourceFailureKind.RATE_LIMITED
        AggregateFailureKind.Timeout,
        AggregateFailureKind.Network,
        AggregateFailureKind.HttpError,
        AggregateFailureKind.AuthRequired,
        AggregateFailureKind.ParseError,
        AggregateFailureKind.RejectedByPolicy,
        AggregateFailureKind.Cancelled,
        AggregateFailureKind.Unknown,
        -> if (userDisabled) PlaybackSourceFailureKind.USER_DISABLED_SOURCE
        else PlaybackSourceFailureKind.SOURCE_TRANSIENT
    }
    val retryAfterMs = if (failureKind == AggregateFailureKind.Network ||
        failureKind == AggregateFailureKind.RateLimited
    ) {
        Regex("(\\d+)\\s*秒").find(message)?.groupValues?.getOrNull(1)?.toLongOrNull()?.times(1_000L)
    } else {
        null
    }
    val safeMessage = when (reasonKind) {
        PlaybackSourceFailureKind.NO_SOURCE -> "没有可播放的来源"
        PlaybackSourceFailureKind.SOURCE_TRANSIENT -> "当前线路暂时不可用"
        PlaybackSourceFailureKind.RATE_LIMITED -> "当前线路请求较忙，稍后自动重试或切下一首"
        PlaybackSourceFailureKind.USER_DISABLED_SOURCE -> "已关闭该音乐来源，请先在设置中开启"
    }
    return PlaybackSourceResolveException(reasonKind, retryAfterMs, safeMessage)
}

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
    // K6.29-D-3：开启同质量档最近胜出降权（5.5s 窗口，覆盖相邻歌曲间隔），让健康 320k 多源轮换承接，
    // 避免同一最快源长期独占（G9③ 单源占比）与单点限流；默认配置保持关闭，其它调用方行为不变。
    private val schedulerConfig: AggregateSchedulerConfig = AggregateSchedulerConfig(
        recentWinnerSpreadWindowMs = 5_500L,
    ),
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
    // K6.29-A1：按曲目身份键记录最近一次聚合解析失败，供上游播放层结构化识别失败原因（成功即清除）。
    // K6.29 收口：commonMain 禁用 JVM-only synchronized，改用 StateFlow 发布不可变快照（跨平台线程安全）。
    private val lastResolveFailureByKey = MutableStateFlow<Map<String, AggregateResolutionFailure>>(emptyMap())

    /** K6.29-A1：读取指定曲目最近一次聚合解析失败；成功解析后返回 null。 */
    fun lastResolveFailureFor(track: MusicTrack): AggregateResolutionFailure? =
        lastResolveFailureByKey.value[resolveFailureKey(track)]

    private fun resolveFailureKey(track: MusicTrack): String =
        (track.providerId ?: track.id).removePrefix("$ID:")

    /**
     * K6.29-B4：同一次后台补缓存收集的状态，供并发相同查询共享迟到结果。
     *
     * 用不可变累积快照流替代旧 Channel：Channel 的消息会被多个并发 search() 消费者瓜分，
     * 加锁也不能解决（只保证串行抢走）；StateFlow 由后台唯一生产者写入，每个订阅者各自读完整快照。
     */
    private data class InFlightSearchCache(
        val outcomesFlow: MutableStateFlow<List<AggregatePlatformSearch.PlatformSearchOutcome>>,
        val priorityFirstReturnedAt: CompletableDeferred<Long>,
        val completed: CompletableDeferred<Unit>,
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
        val outcomesFlow = MutableStateFlow<List<AggregatePlatformSearch.PlatformSearchOutcome>>(emptyList())
        val priorityFirstReturnedAt = CompletableDeferred<Long>()
        val completed = CompletableDeferred<Unit>()
        // 未注入后台作用域时继承调用方 dispatcher（仅取 dispatcher、用独立 SupervisorJob），
        // 这样虚拟时钟单测不会因后台 job 落在别的调度器而错过首屏窗口；生产不受首屏 scope 取消影响。
        val effectiveScope = backgroundScopeOverride ?: CoroutineScope(SupervisorJob() + dispatcher)
        val job = effectiveScope.launch {
            val accumulated = ArrayList<AggregatePlatformSearch.PlatformSearchOutcome>()
            try {
                withTimeoutOrNull(SEARCH_COLLECT_MAX_MS) {
                    progressiveSearch(keyword).collect { outcome ->
                        accumulated += outcome
                        outcomesFlow.value = accumulated.toList()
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
                completed.complete(Unit)
                backgroundSearchMutex.withLock {
                    if (inFlightSearchCacheJobs[queryKey]?.job === coroutineContext[Job]) {
                        inFlightSearchCacheJobs.remove(queryKey)
                    }
                }
            }
        }
        val state = InFlightSearchCache(outcomesFlow, priorityFirstReturnedAt, completed, job)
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
        // 只等待上屏，不取消后台补缓存 job。每个并发 search() 各自按 seenCount 读完整累积快照，
        // 互不抢消息；25ms 轮询在首屏窗口内开销极小且虚拟时钟下确定性更好。
        var seenCount = 0
        while (true) {
            val snapshot = cache.outcomesFlow.value
            while (seenCount < snapshot.size) {
                outcomes += snapshot[seenCount]
                seenCount++
            }
            val now = clock()
            val stopAt = if (cache.priorityFirstReturnedAt.isCompleted) {
                cache.priorityFirstReturnedAt.getCompleted() + FIRST_SCREEN_CATCHUP_MS
            } else {
                startedAt + SEARCH_COLLECT_MAX_MS
            }
            val remaining = stopAt - now
            if (remaining <= 0L || cache.completed.isCompleted) break
            delay(minOf(remaining, 25L).coerceAtLeast(1L))
        }
        val finalSnapshot = cache.outcomesFlow.value
        while (seenCount < finalSnapshot.size) {
            outcomes += finalSnapshot[seenCount]
            seenCount++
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
        val topMatch = top?.let { effectiveAnchor.match(it.title, it.artist, it.album, it.durationMs) }
        val topTitleKinds = top?.let { SongVersionMatcher.kindsOf(it.title) }.orEmpty()
        val topVersionClean = isVersionCleanForQuery(topTitleKinds, effectiveAnchor.versionKinds)
        // K6.29-B3：Top1 必须同时满足标题匹配、标题级版本干净、非翻唱/合辑，杜绝《月半小夜曲》/《腻味》/DJ 版进 Top1。
        val topClean = top != null && topMatch != null &&
            topMatch.titleMatched && topVersionClean &&
            !topMatch.isCoverMismatch &&
            !TrackIdentityAnchor.isCompilationOrMultiArtistEntry(top.title, top.artist, effectiveAnchor.artistKeys)
        val rescueAnchor = if (hasExplicitArtistAnchor || !topClean) effectiveAnchor else queryAnchor
        val rescue = rescueOriginalCandidates(keyword, rankedHits, rescueAnchor)
        if (rescue.isNotEmpty()) {
            // K6.29-B3：即使救援候选已存在于原 hits 中，也重新合并去重并重排（纯内存操作），
            // 防止 merged.size == hits.size 时跳过重排而让非原唱继续占 Top1。
            hits = (hits + rescue).distinctBy { it.identity }
            cachePlatformIds(rescue)
            effectiveAnchor = bootstrapEffectiveAnchor(queryAnchor, hits)
            rankedHits = rankSearchHits(hits, effectiveAnchor, hasExplicitArtistAnchor)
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
    ): PlaybackPayload? = resolveUsingAggregatePoolDetailed(
        track = track,
        excludedBackendKeys = excludedBackendKeys,
        qualityPolicy = qualityPolicy,
        budgetMs = budgetMs,
    )?.let { result ->
        toPlaybackPayload(track, result)?.copy(
            startPositionMs = startPositionMs.takeIf { it > 0L },
        )
    }

    /**
     * K6.29-A1：播放链路专用聚合兜底入口 —— 失败直接抛结构化 [PlaybackSourceResolveException]，
     * 不再只写 per-track 旁路失败 Map 后返 null。旁路 Map 以曲目身份为键，同一曲目并发用不同
     * excludedBackendKeys 解析时，成功方的 remove 会抹掉失败方记录，导致失败被上游误报成 NO_SOURCE。
     */
    suspend fun resolveUsingAggregatePoolForPlayback(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
        qualityPolicy: String,
        startPositionMs: Long,
        budgetMs: Long,
    ): PlaybackPayload? {
        val result = resolveUsingAggregatePoolDetailed(
            track = track,
            excludedBackendKeys = excludedBackendKeys,
            qualityPolicy = qualityPolicy,
            budgetMs = budgetMs,
        ) ?: throw PlaybackSourceResolveException(
            PlaybackSourceFailureKind.NO_SOURCE,
            message = "没有可播放的来源",
        )
        return when (result) {
            is AggregateResolutionResult.Success -> toPlaybackPayload(track, result)?.copy(
                startPositionMs = startPositionMs.takeIf { it > 0L },
            )
            is AggregateResolutionResult.Failure -> throw result.failure.toPlaybackSourceResolveException()
        }
    }

    /**
     * K6.29-A1：播放链路专用解析入口 —— 聚合全败直接抛结构化 [PlaybackSourceResolveException] 走直通路径，
     * 不再依赖旁路失败 Map；非播放调用方（投屏/下载/诊断 Runner）仍走可空返回的 [resolve] 契约。
     */
    suspend fun resolveForPlayback(
        track: MusicTrack,
        qualityPolicy: String,
        excludedBackendKeys: Set<String>,
    ): PlaybackPayload? =
        when (val result = resolveDetailed(track, qualityPolicy, excludedBackendIds = excludedBackendKeys)) {
            is AggregateResolutionResult.Success -> toPlaybackPayload(track, result)
            is AggregateResolutionResult.Failure -> throw result.failure.toPlaybackSourceResolveException()
        }

    /** K6.29-A1：聚合兜底解析主体（抽出返回原始结果，供可空契约与播放直通两条入口复用）。 */
    private suspend fun resolveUsingAggregatePoolDetailed(
        track: MusicTrack,
        excludedBackendKeys: Set<String>,
        qualityPolicy: String,
        budgetMs: Long,
    ): AggregateResolutionResult? {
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
            val earlyReturn: suspend (Map<AggregatePlatform, String>) -> Boolean = { collected ->
                // K6.29-B5.2：真实可达上游数 ≥3 还须至少覆盖 2 个后端支持平台，
                // 防止单平台（如仅网易）3 条线路被误判成跨平台冗余而跳过 QQ/酷狗 ID 补全。
                (countReachableBackendsAndUpstreams(collected, excludedBackendKeys).second >= 3 &&
                    BACKEND_SUPPORTED_PLATFORMS.count { it in collected } >= 2) ||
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
        return result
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
    ): PlaybackPayload? {
        // K6.29-A1：结构化失败留痕；成功立即清理，避免同曲后续失败读到陈旧原因。
        val failureKey = resolveFailureKey(track)
        lastResolveFailureByKey.update { prev ->
            when (result) {
                is AggregateResolutionResult.Success -> prev - failureKey
                is AggregateResolutionResult.Failure -> {
                    val base = if (prev.size >= 256) emptyMap() else prev
                    base + (failureKey to result.failure)
                }
            }
        }
        return (result as? AggregateResolutionResult.Success)?.let { success ->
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
    }

    @Volatile
    private var lineAttemptSequence: Long = 0L

    /** K6.29-B3：用户未指定版本时阻断非录音室版本；显式指定版本时要求标题版本族一致（只看标题，不看专辑）。 */
    private fun isVersionCleanForQuery(
        titleKinds: Set<SongVersionKind>,
        anchorVersions: Set<SongVersionKind>,
    ): Boolean {
        val cleanAnchor = anchorVersions - SongVersionKind.COVER
        val cleanCandidate = titleKinds - SongVersionKind.COVER
        if (SongVersionKind.COVER in titleKinds) return false
        if (cleanAnchor.isEmpty()) return titleKinds.none { it in NON_STUDIO_BLOCKING_KINDS }
        return cleanAnchor == cleanCandidate
    }

    /**
     * K6.26-B / K6.29-B3：搜索结果跨平台交错/打分排序。
     *
     * 标题严格匹配与标题级版本干净是进入前两梯队的硬门槛：错标题（《月半小夜曲》⊂《夜曲》）、
     * 同歌手错歌（《腻味》≠《岁月神偷》）、DJ/女声/Live 等变体一律降到 tier 2/3，
     * 不再仅靠平台数与原始排名压过真原唱录音室版。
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
            // K6.26-B：分组键先剥离「(原唱 XXX)」注记再规范化；翻唱组因歌手不同自成一组。
            // K6.29-B3：分组键加入标题版本标签，DJ/女声版与原版不再混入同组污染代表条目与平台 ID。
            val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(hit.title)
            val key = CatalogTextNormalizer.normalizeTitle(cleanTitle) + "|" +
                CatalogTextNormalizer.normalizeArtist(hit.artist) + "|" +
                versionTagOf(hit.title, hit.artist, hit.album).orEmpty()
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
        val artistConfirmed = effectiveAnchor.artistKeys.isNotEmpty()
        val titleKeys = effectiveAnchor.titleCandidates.ifEmpty { setOf(effectiveAnchor.normalizedTitle) }
        // K6.29-B3：全局参考时长只由「标题命中 + 版本干净 + 非翻唱合辑」的条目计算，
        // 不再拿本组自己的中位数自比（否则错标题组也能自称时长合理）。
        val referenceDurations = hits.asSequence()
            .filter { !SongVersionMatcher.isCoverAnnotation(it.title, it.artist) }
            .filter { !TrackIdentityAnchor.isCompilationOrMultiArtistEntry(it.title, it.artist, effectiveAnchor.artistKeys) }
            .filter { isVersionCleanForQuery(SongVersionMatcher.kindsOf(it.title), effectiveAnchor.versionKinds) }
            .mapNotNull { hit ->
                if (CatalogTextNormalizer.normalizeTitle(hit.title) in titleKeys) {
                    hit.durationMs?.takeIf { it > 0L }
                } else null
            }
            .sorted()
            .toList()
        val referenceDurationMs = referenceDurations.getOrNull(referenceDurations.size / 2)
        // 纯歌名查询下不使用翻唱堆量当第一信号，也不因自举歌手把真原唱打成 tier 2。
        val ranked = groups.values.map { group ->
            val scored = group.map { hit ->
                hit to effectiveAnchor.match(hit.title, hit.artist, hit.album, hit.durationMs)
            }
            val best = scored.maxByOrNull { it.second.score } ?: (group.first() to scored.first().second)
            val representative = best.first
            val match = best.second
            val repTitleKinds = SongVersionMatcher.kindsOf(representative.title)
            val explicitCover = SongVersionMatcher.isCoverAnnotation(representative.title, representative.artist) ||
                SongVersionKind.COVER in repTitleKinds
            val compilation = TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                representative.title, representative.artist, effectiveAnchor.artistKeys,
            )
            val hasBackendPlatform = group.any { it.platform in BACKEND_SUPPORTED_PLATFORMS }
            val versionClean = isVersionCleanForQuery(repTitleKinds, effectiveAnchor.versionKinds)
            val durationMs = best.first.durationMs
            val durationReasonable = referenceDurationMs == null || durationMs == null ||
                kotlin.math.abs(durationMs - referenceDurationMs) <=
                maxOf(8_000L, referenceDurationMs * 15 / 100)
            val platforms = group.map { it.platform }.toSet()
            val topRankScore = platforms.maxOfOrNull { platform ->
                val bestRank = group.filter { it.platform == platform }
                    .minOfOrNull { platformRankByIdentity[it.identity] ?: 20 } ?: 20
                (20 - bestRank.coerceAtMost(19)) / 20.0
            } ?: 0.0
            if (!hasExplicitArtistAnchor) {
                // K6.29-B3：纯歌名严格以标题匹配为第一信号；自举共识歌手不得反手给真原唱贴翻唱标签。
                val coverForRank = explicitCover || compilation ||
                    (artistConfirmed && match.isCoverMismatch)
                val score = match.titleScore * 8.0 +
                    (if (match.titleExact) 2.0 else 0.0) +
                    (if (artistConfirmed && match.artistMatched) 1.5 else 0.0) +
                    (if (versionClean) 1.0 else 0.0) +
                    topRankScore * 1.0 +
                    minOf(platforms.size, 3) * 0.4 +
                    (if (SongVersionMatcher.originalArtistAnnotation(representative.title) != null) 0.5 else 0.0) +
                    (if (durationReasonable) 0.5 else -1.0) -
                    (if (SongVersionKind.REMASTER in repTitleKinds) 0.3 else 0.0)
                val tier = when {
                    !coverForRank && match.titleExact && versionClean && hasBackendPlatform && durationReasonable -> 0
                    !coverForRank && match.titleMatched && versionClean && hasBackendPlatform -> 1
                    !coverForRank && match.titleMatched -> 2
                    else -> 3
                }
                RankedGroup(tier, score, representative, group)
            } else {
                // K6.29-B3：显式歌手锚点必须同时满足歌手匹配、标题匹配与版本干净。
                val coverForRank = match.isCoverMismatch || compilation || explicitCover
                val artistMatched = artistConfirmed && effectiveAnchor.effectiveArtistIntersection(
                    representative.title, representative.artist,
                ).isNotEmpty()
                val tier = when {
                    !coverForRank && artistMatched && match.titleExact && versionClean && hasBackendPlatform -> 0
                    !coverForRank && artistMatched && match.titleMatched && versionClean && hasBackendPlatform -> 1
                    !coverForRank && artistMatched && match.titleMatched -> 2
                    else -> 3
                }
                RankedGroup(
                    tier,
                    match.score + (if (match.titleExact) 0.2 else 0.0) -
                        (if (SongVersionKind.REMASTER in repTitleKinds) 0.3 else 0.0),
                    representative,
                    group,
                )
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
        val topTitleKinds = SongVersionMatcher.kindsOf(top.title)
        val topVersionClean = isVersionCleanForQuery(topTitleKinds, anchor.versionKinds)
        val isCompilation = TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
            top.title, top.artist, anchor.artistKeys,
        )
        // K6.29-B3：标题不匹配、版本变体、翻唱/合辑、显式歌手不匹配均触发救援。
        val topIsNonOriginal = !topMatch.titleMatched || !topVersionClean ||
            topMatch.isCoverMismatch || isCompilation ||
            (anchor.artistKeys.isNotEmpty() && !topMatch.artistMatched)
        if (!topIsNonOriginal) return emptyList()
        val cleanTitle = SongVersionMatcher.stripOriginalArtistAnnotation(top.title).trim()
            .ifBlank { anchor.normalizedTitle }
        val artist = anchor.artistKeys.firstOrNull().orEmpty()
        val rescueQuery = listOf(cleanTitle, artist)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { keyword }
        // K6.29-B3：查询词与救援词相同时不直接放弃——若锚点歌手不在原关键词中，补上歌手词；
        // 仍相同也用原关键词再收集一次，按严格门禁从已有 hits 中把干净原唱顶到最前。
        val effectiveRescueQuery = when {
            rescueQuery != keyword.trim() -> rescueQuery
            artist.isNotBlank() && !keyword.contains(artist) -> "$keyword $artist"
            else -> keyword.trim()
        }
        val budget = ORIGINAL_RESCUE_BUDGET_MS.coerceAtLeast(0L)
        if (budget <= 0L) return emptyList()
        val collected = mutableListOf<AggregateSongHit>()
        withTimeoutOrNull(budget) {
            progressiveSearch(effectiveRescueQuery).collect { outcome ->
                outcome.hits.forEach { hit ->
                    val bindable = if (anchor.artistKeys.isNotEmpty()) {
                        anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)
                    } else {
                        val match = anchor.match(hit.title, hit.artist, hit.album, hit.durationMs)
                        match.titleMatched &&
                            isVersionCleanForQuery(SongVersionMatcher.kindsOf(hit.title), anchor.versionKinds) &&
                            !SongVersionMatcher.isCoverAnnotation(hit.title, hit.artist) &&
                            !TrackIdentityAnchor.isCompilationOrMultiArtistEntry(
                                hit.title, hit.artist, anchor.artistKeys,
                            )
                    }
                    if (bindable) collected += hit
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
            // K6.29-B3：共识歌手只从干净录音室版自举，DJ/女声/Live 变体不得反向塑造歌手锚点。
            if (!isVersionCleanForQuery(SongVersionMatcher.kindsOf(hit.title), anchor.versionKinds)) return@forEach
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

    /**
     * K6.29-B1/B3：版本标签只看标题（专辑名含「演唱会」不代表每首都是 Live），变体统一输出「变体」。
     * 仅「翻唱集」类明确翻唱专辑保留 UI 翻唱标签（沿用 K6.28-B4，不参与标题级版本族判定）。
     */
    private fun versionTagOf(title: String, artist: String, album: String): String? {
        if (SongVersionMatcher.isCoverAnnotation(title, artist)) return "翻唱"
        val kinds = SongVersionMatcher.kindsOf(title)
        val coverAlbum = SongVersionKind.COVER in SongVersionMatcher.kindsOf(album)
        return when {
            SongVersionKind.COVER in kinds || coverAlbum -> "翻唱"
            SongVersionKind.LIVE in kinds -> "Live"
            SongVersionKind.INSTRUMENTAL in kinds -> "伴奏"
            SongVersionKind.REMIX in kinds -> "Remix"
            SongVersionKind.VERSION_VARIANT in kinds -> "变体"
            SongVersionKind.DEMO in kinds -> "变体"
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
        // K6.29-D-M1：总预算对齐 schedulerConfig.totalBudgetMs（默认 8s），不再截成 7s；
        // K6.29-D-2：同步补全上限放宽到 3s（主查询词可拿足预算等 QQ 搜索返回），
        // 同时硬性为竞速预留 MIN_SYNC_ENRICH_RACE_RESERVE_MS=2.5s，绝不挤占起播。
        val totalBudgetEffective = totalBudgetMs.takeIf { it > 0L } ?: schedulerConfig.totalBudgetMs
        // K6.29-B5：内外层共用同一绝对 deadline；同步补全只扣真实已耗预算，绝不 coerceAtLeast 抬高。
        val hardDeadlineMs = currentTimeMillis() + totalBudgetEffective
        // K6.29-B5.2：按调度器真实健康/冷却状态统计可触达独立 upstreamKey 数（不再写死 priority<50）。
        val initialUpstreamCount = countReachableBackendsAndUpstreams(
            platformIds, excludedBackendIds, allowedBackendIds,
        ).second
        // K6.29-D-M1：缺失 QQ(tx) 会同时失去 xunhuisi-qq 与 vkeys-v3-tx 两个后端，即使 {wy,kg}
        // 已让独立上游数 ≥2 也必须触发同步限时补全 tx，不能只走后台慢补。
        val missingTx = AggregatePlatform.QQMusic !in platformIds
        if (initialUpstreamCount < 2 || missingTx) {
            // 同步补全预算：≤3s、不超过总预算 45%，且必须为竞速保留预留窗口
            // （默认 totalBudget=8s 时预留 2.5s；显式传入较小 totalBudget 时预留最多一半，避免把补全饿死）。
            val raceReserveMs = minOf(MIN_SYNC_ENRICH_RACE_RESERVE_MS, totalBudgetEffective / 2)
            val syncEnrichBudgetMs = minOf(
                MAX_SYNC_ENRICH_BUDGET_MS,
                (totalBudgetEffective * 45 / 100).coerceAtLeast(600L),
            ).coerceAtMost((hardDeadlineMs - currentTimeMillis() - raceReserveMs).coerceAtLeast(0L))
            val startedAt = currentTimeMillis()
            val initialPlatforms = platformIds.keys.toSet()
            // K6.29-D-2：早退谓词按触发原因区分——因「缺 tx」进入时，已有 wy+kg 不能秒退，
            // 必须真正拿到 tx（或三平台齐）才早退；但若 tx 已在缓存、仅因可触达上游 <2 进入
            // （如只允许 vkeys-v3-tx 的窄池），不得把已在手的 QQ 当作早退条件，否则补全会整段被跳过。
            val earlyReturn: suspend (Map<AggregatePlatform, String>) -> Boolean = { collected ->
                when {
                    missingTx ->
                        AggregatePlatform.QQMusic in collected ||
                            BACKEND_SUPPORTED_PLATFORMS.all { it in collected } ||
                            (initialUpstreamCount < 2 && collected.keys.any { it !in initialPlatforms })
                    else ->
                        BACKEND_SUPPORTED_PLATFORMS.all { it in collected } ||
                            (initialUpstreamCount < 2 && collected.keys.any { it !in initialPlatforms })
                }
            }
            val deadline = minOf(startedAt + syncEnrichBudgetMs, hardDeadlineMs - raceReserveMs)
            // 1) 若搜索阶段的后台 job 仍在跑，只做「小上限」轮询（K6.29-D-2：≤400ms，且不越过 deadline），
            // 超时立即走自己的同步补全，绝不傻等后台任务把整段补全预算耗光。
            val primaryQueryKey = buildEnrichmentQueries(track).firstOrNull()
                ?.let { CatalogTextNormalizer.normalizeTitle(it.trim()) }
            val inFlightJob = primaryQueryKey?.let { key ->
                backgroundSearchMutex.withLock { inFlightSearchCacheJobs[key]?.job }
            }
            if (inFlightJob != null && inFlightJob.isActive && !earlyReturn(platformIds)) {
                // K6.29-D-2：挂起等待而非忙等轮询——job 完成立即返回，最多等 400ms 且不越过补全
                // deadline；超时立即走自己的同步补全，绝不傻等后台任务把整段预算耗光。
                val remainingToDeadlineMs = (deadline - currentTimeMillis()).coerceAtLeast(0L)
                val waitMs = minOf(SYNC_INFLIGHT_WAIT_CAP_MS, remainingToDeadlineMs)
                if (waitMs > 0L) {
                    withTimeoutOrNull(waitMs) { inFlightJob.join() }
                }
                // 无论是否等到 job 结束，都把此刻已落缓存的迟到结果合并一次，避免白等。
                cachedPlatformIdsFor(identifier, track).forEach { (p, id) ->
                    if (p !in platformIds) platformIds[p] = id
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
        } else {
            // 已有 >=2 个独立上游参与竞速：毫秒级起播，缺失平台走后台增量补全写缓存。
            val missingPlatforms = BACKEND_SUPPORTED_PLATFORMS.filter { it !in platformIds }
            if (missingPlatforms.isNotEmpty()) {
                scheduleBackgroundEnrichment(identifier, track, anchor, platformIds.toMap())
            }
        }
        // 单一 deadline 扣减真实已耗时间，保证 resolveDetailed 整体不超过外层预算。
        // K6.29-D-2：删除 maxOf(500L, ...) 静默抬高预算；调度器内部 withTimeoutOrNull(budget+300ms)
        // 自带 300ms 余量，这里先扣除，剩余 ≤0 时记 raceReserveViolated=true 并直接按 Timeout 退出竞速。
        val remainingRawMs = hardDeadlineMs - currentTimeMillis()
        val remainingBudgetMs = remainingRawMs - SCHEDULER_BUDGET_GRACE_MS
        if (remainingBudgetMs <= 0L) {
            return failedResult(
                track,
                qualityPolicy,
                AggregateFailureKind.Timeout,
                "同步补全耗尽点击解析预算（raceReserveViolated=true，剩余${remainingRawMs}ms），已退出竞速",
            )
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
     * K6.29-B5.2：按调度器真实健康/冷却/用户禁用状态统计可触达的后端数与独立 upstreamKey 数。
     *
     * 不再写死 `priority < 50` 静态假设（K6.29-C5 重测后优先级由实测矩阵驱动）；
     * 复用 [AggregateBackendScheduler.reachableUpstreamKeys] 与调度器 candidates 完全同口径。
     */
    private suspend fun countReachableBackendsAndUpstreams(
        platformIds: Map<AggregatePlatform, String>,
        excludedBackendKeys: Set<String>,
        allowedBackendIds: Set<String> = emptySet(),
    ): Pair<Int, Int> {
        val request = AggregateResolveRequest(
            sourceId = ID,
            platform = platformIds.keys.firstOrNull() ?: AggregatePlatform.QQMusic,
            songId = platformIds.values.firstOrNull().orEmpty(),
            requestedQuality = "320k",
            platformIds = platformIds,
            allowedBackendIds = allowedBackendIds,
            disabledBackendIds = excludedBackendKeys,
            totalBudgetMs = 0L,
        )
        val upstreams = scheduler.reachableUpstreamKeys(request)
        val backends = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS
            .filter { spec ->
                spec.upstreamKey in upstreams &&
                    spec.effectivePlatforms.any { !platformIds[it].isNullOrBlank() }
            }
            .map { it.backendId }
            .toSet()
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
        earlyReturn: suspend (Map<AggregatePlatform, String>) -> Boolean = { false },
    ): Map<AggregatePlatform, String> {
        val collected = LinkedHashMap<AggregatePlatform, String>()
        existing.forEach { (platform, id) -> collected[platform] = id }
        if (earlyReturn(collected)) return collected
        // K6.29-B5.1：同平台多个可绑定候选按身份分选最佳，而不是取最先到达的一条。
        val bestByPlatform = LinkedHashMap<AggregatePlatform, Pair<AggregateSongHit, AnchorMatchResult>>()
        fun isBetter(candidate: Pair<AggregateSongHit, AnchorMatchResult>,
                     incumbent: Pair<AggregateSongHit, AnchorMatchResult>): Boolean {
            val cmp = compareByDescending<Pair<AggregateSongHit, AnchorMatchResult>> { it.second.score }
                .thenBy { entry ->
                    anchor.expectedDurationMs?.let { expected ->
                        kotlin.math.abs((entry.first.durationMs ?: 0L) - expected)
                    } ?: Long.MAX_VALUE
                }
            return cmp.compare(candidate, incumbent) < 0
        }
        val queries = buildEnrichmentQueries(track)
        if (queries.isEmpty() || budgetMs <= 0L) return collected
        val deadline = currentTimeMillis() + budgetMs
        // K6.29-D-2：主查询词（歌名+歌手）优先拿足全部剩余预算，不再给尚未执行的第二词硬预留 1.2s
        // 把主词压到 600–800ms（QQ 搜索内部允许 3.2s，主词被提前掐死就拿不到 tx）。
        // 次要兜底词只在主词已有可绑定命中且仍剩 ≥1.2s 时才继续；主词完全没结果（多半超时/限流）不空耗。
        var primaryProducedBindable = false
        for ((index, query) in queries.withIndex()) {
            val remaining = deadline - currentTimeMillis()
            if (remaining < MIN_ENRICH_QUERY_BUDGET_MS) break
            if (index > 0) {
                if (!primaryProducedBindable) break
                if (remaining < MIN_SECOND_QUERY_BUDGET_MS) break
            }
            val queryBudget = remaining
            val queryStartedAt = currentTimeMillis()
            var hitCount = 0
            val bindableCounts = LinkedHashMap<AggregatePlatform, Int>()
            var topRejection: String? = null
            var queryCompleted = true
            try {
                val finished = withTimeoutOrNull(queryBudget) {
                    progressiveSearch(query, limit = 10).transformWhile { outcome ->
                        emit(outcome)
                        if (outcome.hits.isNotEmpty()) {
                            // K6.29-D-M4：补全目标只保留有后端消费的平台（网易/QQ/酷狗）；
                            // 酷我(kw)在后端池零消费，直接跳过，既不写补全缓存也不占查询配额。
                            val targetHits = outcome.hits.filter { it.platform in BACKEND_SUPPORTED_PLATFORMS }
                            hitCount += targetHits.size
                            // 边收边存：单个平台结果一到就写入缓存，即使后续超时也不丢已收到的平台 ID。
                            cachePlatformIds(targetHits)
                            targetHits.forEach { hit ->
                                val match = anchor.match(hit.title, hit.artist, hit.album, hit.durationMs)
                                if (anchor.isBindable(hit.title, hit.artist, hit.album, hit.durationMs)) {
                                    bindableCounts[hit.platform] = (bindableCounts[hit.platform] ?: 0) + 1
                                    val incumbent = bestByPlatform[hit.platform]
                                    if (incumbent == null || isBetter(hit to match, incumbent)) {
                                        bestByPlatform[hit.platform] = hit to match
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
                    true
                } != null
                if (!finished) queryCompleted = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // 单个查询词补搜异常不阻断后续兜底查询
                queryCompleted = false
            }
            recordEnrichmentDiagnostic(
                PlatformEnrichmentDiagnostic(
                    query = query.take(MAX_DIAGNOSTIC_QUERY_CHARS),
                    hitCount = hitCount,
                    bindableByPlatform = bindableCounts.toMap(),
                    topRejectionReason = topRejection,
                    elapsedMs = currentTimeMillis() - queryStartedAt,
                    timedOut = !queryCompleted,
                ),
            )
            if (index == 0) primaryProducedBindable = bindableCounts.isNotEmpty()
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
        /**
         * K6.29-B3：用户未指定版本时，标题含这些版本词一律不算干净录音室版。
         * REMASTER 不单列硬阻断（重制版常是官方同录音），仅作排序次级减分。
         */
        private val NON_STUDIO_BLOCKING_KINDS = setOf(
            SongVersionKind.LIVE,
            SongVersionKind.COVER,
            SongVersionKind.REMIX,
            SongVersionKind.INSTRUMENTAL,
            SongVersionKind.KARAOKE,
            SongVersionKind.VERSION_VARIANT,
            SongVersionKind.DEMO,
            SongVersionKind.ACOUSTIC,
            SongVersionKind.SPEED_CHANGED,
        )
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
        /** K6.29-D-M1/D-2：resolveDetailed 同步补全预算上限（主查询词可用足 ≥2.5s）与竞速最小预留窗口。 */
        private const val MAX_SYNC_ENRICH_BUDGET_MS = 3_000L
        private const val MIN_SYNC_ENRICH_RACE_RESERVE_MS = 2_500L
        /** K6.29-D-2：等待 inFlight 后台搜索 job 的小上限（超时立即走自己的同步补全）。 */
        private const val SYNC_INFLIGHT_WAIT_CAP_MS = 400L
        /** K6.29-D-2：调度器内部 withTimeoutOrNull(budget + 300ms) 的余量补偿，避免越过外层 hardDeadline。 */
        private const val SCHEDULER_BUDGET_GRACE_MS = 300L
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
