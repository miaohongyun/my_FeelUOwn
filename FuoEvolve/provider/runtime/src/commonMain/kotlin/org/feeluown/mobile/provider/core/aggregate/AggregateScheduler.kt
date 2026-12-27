package org.feeluown.mobile.provider.core.aggregate

import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.feeluown.mobile.provider.core.network.currentTimeMillis

/**
 * K6.19 / K6.20 / K6.24 / K6.25 统一聚合后端调度器（任务 D2 / A3 / E1 / E2 / K6.25-B）。
 *
 * 规则：
 * 1. 只调度 [AggregateBackendDisposition.Enabled] 且通过 [AggregateResolveRequest.allowedBackendIds]
 *    过滤的后端；绝不修改用户 Provider 启用/关闭设置，绝不自动启用用户关闭的来源。
 * 2. K6.25-B：**总预算优先**——每次解析有明确 deadline（默认 8s），所有阶梯、单后端超时与
 *    流预检都共享同一个 deadline，单后端子超时 = min(spec.timeout, 剩余预算)。
 * 3. K6.25-B：**阶梯并发**取代「3 并发 + 纯串行尾巴」：
 *    - 第 1 批：按平台多样性挑最多 maxConcurrent（默认 3）个不同平台/上游的后端并发竞速；
 *    - 超过 staggerDelayMs（默认 2s）未出胜者，或第 1 批全部失败 → 立即启动第 2 批
 *      （补足到 maxTotalConcurrent，默认 5）；
 *    - 前两批全部失败且预算仍有剩余 → 启动剩余后端并发；任何时刻首个通过预检的胜者立即返回，
 *      其余只取消等待协程，不取消共享的 in-flight 上游请求。
 * 4. 同一歌曲、同一后端、同一音质的并发请求合并（in-flight 合并），只发一次上游请求；
 *    K6.25-B：leader 的上游工作运行在独立 supervisor 作用域，竞速取消等待者不会波及其它请求的 follower。
 * 5. 连续失败达到阈值后短暂冷却，冷却期内跳过，到期后允许重新探测（half-open）。
 * 6. 高音质优先：按后端声明质量与优先级排序；无法满足请求档位时降级并明确标注
 *    [AggregateResolvedAudio.degradedFromRequest]，绝不伪造质量等级。
 * 7. 健康状态与每次尝试轨迹可观测，供 UI/报告定位故障，且异常信息不含完整凭据或敏感播放 URL。
 * 8. K6.20：限流（429）立即进入 [AggregateHealthStatus.RateLimited] 并尊重 Retry-After；
 *    同一 [AggregateBackendSpec.upstreamKey] 在一次解析中只尝试一次，避免同一底层 API 重复调用；
 *    用户显式关闭的后端进入 [AggregateHealthStatus.Disabled]，永不参与调度与健康探测。
 * 9. K6.25-B：后端声称无损（flac）但预检首字节不是 `fLaC` 魔数时，按 320k 有损流降级并记录，
 *    不让假 FLAC 拿 Highest 标签；响应无长度（chunked）标记 lengthUnverified，优先级低于已验证线路。
 */
class AggregateBackendScheduler(
    private val specs: List<AggregateBackendSpec>,
    private val config: AggregateSchedulerConfig = AggregateSchedulerConfig(),
    private val nowMillis: () -> Long = { currentTimeMillis() },
    /** K6.24-C：可选流预检；注入后「通过预检」成为竞速胜出条件，失败自动切下一后端。 */
    private val preflight: StreamPreflightProbe? = null,
    private val executor: suspend (AggregateBackendSpec, AggregateResolveRequest, String) -> AggregateBackendOutcome,
) {
    private val healthMutex = Mutex()
    private val inFlightMutex = Mutex()
    private val attemptsMutex = Mutex()
    private val health = LinkedHashMap<String, AggregateBackendHealth>()
    private val inFlight = LinkedHashMap<String, InFlightEntry>()
    private val userDisabledBackendIds = mutableSetOf<String>()

    init {
        specs.forEach { spec ->
            health[healthKey(spec.sourceId, spec.backendId)] = initialHealth(spec)
        }
    }

    private fun initialHealth(spec: AggregateBackendSpec) = AggregateBackendHealth(
        sourceId = spec.sourceId,
        backendId = spec.backendId,
        healthStatus = if (spec.disposition == AggregateBackendDisposition.Enabled) {
            AggregateHealthStatus.Unknown
        } else {
            AggregateHealthStatus.Unavailable
        },
    )

    /** 可观测的后端健康快照（D1/D2）。 */
    suspend fun healthSnapshot(): List<AggregateBackendHealth> = healthMutex.withLock {
        health.values.map { it.copy() }
    }

    /** 重置健康状态（测试用）。 */
    suspend fun resetHealth() = healthMutex.withLock {
        userDisabledBackendIds.clear()
        specs.forEach { spec ->
            health[healthKey(spec.sourceId, spec.backendId)] = initialHealth(spec)
        }
    }

    /**
     * 同步用户的来源开关到调度器（K6.20 A3）。
     */
    suspend fun setUserDisabledBackends(backendIds: Set<String>) = healthMutex.withLock {
        userDisabledBackendIds.clear()
        userDisabledBackendIds += backendIds
        specs.forEach { spec ->
            val key = healthKey(spec.sourceId, spec.backendId)
            val current = health[key] ?: initialHealth(spec)
            val shouldDisable = spec.backendId in backendIds && spec.disposition == AggregateBackendDisposition.Enabled
            health[key] = when {
                shouldDisable -> current.copy(
                    healthStatus = AggregateHealthStatus.Disabled,
                    cooldownUntil = null,
                    halfOpenProbed = false,
                )
                current.healthStatus == AggregateHealthStatus.Disabled -> current.copy(
                    healthStatus = AggregateHealthStatus.Unknown,
                    consecutiveFailures = 0,
                    cooldownUntil = null,
                    halfOpenProbed = false,
                )
                else -> current
            }
        }
    }

    /** 当前后端声明清单。 */
    fun specs(): List<AggregateBackendSpec> = specs.toList()

    suspend fun resolve(request: AggregateResolveRequest): AggregateResolutionResult {
        val requestedQuality = normalizePolicy(request.requestedQuality)
        val candidates = candidates(request, requestedQuality)
        if (candidates.isEmpty()) {
            val (kind, message) = emptyCandidateReason(request)
            return failure(request, requestedQuality, kind, message, emptyList())
        }
        val budgetMs = request.totalBudgetMs.takeIf { it > 0L } ?: config.totalBudgetMs
        val deadline = nowMillis() + budgetMs
        val attempts = mutableListOf<AggregateBackendAttempt>()

        val race = withTimeoutOrNull(budgetMs + 300L) {
            runStagedRace(candidates, request, requestedQuality, attempts, deadline)
        }
        if (race == null) {
            val snapshot = attemptsMutex.withLock { attempts.toList() }
            val budgetExhausted = nowMillis() >= deadline
            val lastFailureKind = snapshot.lastOrNull { it.failureKind != null }?.failureKind
            val kind = if (budgetExhausted || lastFailureKind == null) {
                AggregateFailureKind.Timeout
            } else {
                lastFailureKind
            }
            return failure(
                request,
                requestedQuality,
                kind,
                if (kind == AggregateFailureKind.Timeout) "总预算 ${budgetMs}ms 内无可用线路" else "可用线路均暂不可用",
                snapshot,
            )
        }
        val (entry, success, coalesced) = race
        val safeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns(success.url)
            ?: return failure(
                request,
                requestedQuality,
                AggregateFailureKind.RejectedByPolicy,
                "后端返回的地址未通过 HTTPS/SSRF 安全校验",
                attemptsMutex.withLock { attempts.toList() },
            )
        val quality = assessQuality(
            request = request,
            requestedQuality = requestedQuality,
            selectedQuality = entry.quality,
            outcome = success,
        )
        val degraded = qualityRank(entry.quality) > qualityRank(requestedQuality)
        val finalAttempts = attemptsMutex.withLock { attempts.toList() }.map { attempt ->
            if (attempt.backendId == entry.spec.backendId && attempt.outcome == "success") {
                attempt.copy(quality = quality)
            } else attempt
        }
        return AggregateResolutionResult.Success(
            AggregateResolvedAudio(
                sourceId = request.sourceId,
                backendId = entry.spec.backendId,
                upstreamKey = entry.spec.upstreamKey,
                platform = request.platform,
                songId = request.songId,
                url = safeUrl,
                headers = success.headers,
                quality = quality,
                attempts = finalAttempts,
                degradedFromRequest = degraded,
                coalesced = coalesced,
                resolvedPlatform = entry.resolvedPlatform,
                sourceIdUsed = entry.sourceIdUsed,
                cdnHeaders = sanitizeCdnHeaders(success.headers),
            ),
        )
    }

    private fun failure(
        request: AggregateResolveRequest,
        requestedQuality: String,
        kind: AggregateFailureKind,
        message: String,
        attempts: List<AggregateBackendAttempt>,
    ): AggregateResolutionResult.Failure = AggregateResolutionResult.Failure(
        AggregateResolutionFailure(
            sourceId = request.sourceId,
            platform = request.platform,
            songId = request.songId,
            requestedQuality = requestedQuality,
            failureKind = kind,
            message = message,
            attempts = attempts,
        ),
    )

    /**
     * K6.25-B：阶梯并发竞速。
     *
     * 返回首个通过预检且长度已验证的胜者；若只有 chunked 无长度的软胜者，则在所有阶梯结束/超时后返回它；
     * 无任何成功时返回 null（由调用方按总预算超时或失败原因归类）。
     */
    private suspend fun runStagedRace(
        candidates: List<Candidate>,
        request: AggregateResolveRequest,
        requestedQuality: String,
        attempts: MutableList<AggregateBackendAttempt>,
        deadlineMs: Long,
    ): Triple<Candidate, AggregateBackendOutcome.Success, Boolean>? = kotlinx.coroutines.coroutineScope {
        val winner = CompletableDeferred<Triple<Candidate, AggregateBackendOutcome.Success, Boolean>?>()
        val softMutex = Mutex()
        var softWinner: Triple<Candidate, AggregateBackendOutcome.Success, Boolean>? = null
        // K6.25-B：保存每一批的「等待协程」句柄。胜者出现或预算耗尽后只取消这些等待协程，
        // 让 coroutineScope 立刻返回而不必等挂起的串行尾巴；共享 in-flight leader 运行在独立
        // SupervisorJob 作用域，由 invoke 的订阅者计数独立决定是否取消，因此 follower 不受波及。
        val waiterJobs = mutableListOf<Job>()

        val firstWaveSize = config.maxConcurrent.coerceAtLeast(1)
        val firstWave = pickDiverse(candidates, firstWaveSize)
        val firstIds = firstWave.mapTo(HashSet()) { it.spec.backendId }
        val remainingAfterFirst = candidates.filter { it.spec.backendId !in firstIds }
        val secondWaveSize = (config.maxTotalConcurrent - firstWave.size)
            .coerceAtLeast(1)
            .coerceAtMost(remainingAfterFirst.size.coerceAtLeast(1))
        val secondWave = pickDiverse(remainingAfterFirst, secondWaveSize)
        val secondIds = secondWave.mapTo(HashSet()) { it.spec.backendId }
        val restWave = remainingAfterFirst.filter { it.spec.backendId !in secondIds }
        val waves = listOf(firstWave, secondWave, restWave).filter { it.isNotEmpty() }

        var waveIndex = 0
        while (waveIndex < waves.size) {
            val wave = waves[waveIndex]
            val waveFailed = CompletableDeferred<Boolean>()
            var remaining = wave.size
            val waveMutex = Mutex()
            wave.forEach { entry ->
                waiterJobs += launch {
                    val (outcome, coalesced) = try {
                        invoke(entry, request, attempts, deadlineMs)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        val failed = AggregateBackendOutcome.Failure(
                            AggregateFailureKind.Network,
                            AggregateUrlPolicy.redact(error.message.orEmpty()).take(160),
                        )
                        attemptsMutex.withLock {
                            attempts += AggregateBackendAttempt(
                                backendId = entry.spec.backendId,
                                upstreamKey = entry.spec.upstreamKey,
                                outcome = "failure",
                                failureKind = AggregateFailureKind.Network,
                                reason = failed.reason,
                            )
                        }
                        failed to false
                    }
                    if (outcome is AggregateBackendOutcome.Success) {
                        val triple = Triple(entry, outcome, coalesced)
                        if (outcome.lengthUnverified) {
                            softMutex.withLock { if (softWinner == null) softWinner = triple }
                        } else {
                            softMutex.withLock { if (!winner.isCompleted) winner.complete(triple) }
                        }
                    }
                    val allDone = waveMutex.withLock { --remaining == 0 }
                    if (allDone) waveFailed.complete(true)
                }
            }
            if (!winner.isCompleted) {
                val isLast = waveIndex == waves.lastIndex
                val waitMs = if (isLast) {
                    (deadlineMs - nowMillis()).coerceAtLeast(1L)
                } else {
                    config.staggerDelayMs.coerceAtLeast(1L)
                }
                withTimeoutOrNull(waitMs) {
                    select<Unit> {
                        winner.onAwait { }
                        waveFailed.onAwait { }
                    }
                }
            }
            if (winner.isCompleted) break
            if (nowMillis() >= deadlineMs) break
            waveIndex++
        }
        if (!winner.isCompleted) {
            val soft = softMutex.withLock { softWinner }
            winner.complete(soft)
        }
        // 胜者已定或预算耗尽：取消所有仍在等待的竞速 waiter 协程，使 coroutineScope
        // 立即返回而不等挂起的串行尾巴。invoke 的订阅者计数在 NonCancellable 中递减，
        // 共享 in-flight leader 又运行在独立 SupervisorJob 作用域，因此不会波及其它 resolve 的 follower。
        waiterJobs.forEach { job -> if (job.isActive) job.cancel() }
        winner.await()
    }

    /** 按平台多样性优先挑选：先保证每个平台各取一个，再按排序补足。 */
    private fun pickDiverse(candidates: List<Candidate>, count: Int): List<Candidate> {
        if (count <= 0) return emptyList()
        val picked = ArrayList<Candidate>(count)
        val seenPlatforms = HashSet<AggregatePlatform>()
        for (candidate in candidates) {
            if (picked.size >= count) break
            if (seenPlatforms.add(candidate.resolvedPlatform)) picked += candidate
        }
        if (picked.size < count) {
            for (candidate in candidates) {
                if (picked.size >= count) break
                if (candidate !in picked) picked += candidate
            }
        }
        return picked
    }

    /**
     * K6.20 A3：冷却到期后的 half-open 低频健康探测。
     */
    suspend fun probeBackend(
        backendId: String,
        request: AggregateResolveRequest,
    ): AggregateBackendOutcome? {
        val spec = specs.firstOrNull { it.sourceId == request.sourceId && it.backendId == backendId }
            ?: return null
        if (spec.disposition != AggregateBackendDisposition.Enabled) return null
        if (backendId in request.disabledBackendIds) return null
        val state = healthMutex.withLock {
            if (backendId in userDisabledBackendIds) return null
            health[healthKey(spec.sourceId, spec.backendId)]
        } ?: return null
        if (state.healthStatus == AggregateHealthStatus.Disabled) return null
        if (state.healthStatus == AggregateHealthStatus.Healthy) return null
        val now = nowMillis()
        val cooldownUntil = state.cooldownUntil
        if (cooldownUntil != null && now < cooldownUntil) return null
        val quality = selectQuality(spec.qualitySupport, normalizePolicy(request.requestedQuality)) ?: return null
        val platformId = matchingPlatformId(spec, request.effectivePlatformIds) ?: return null
        val effectiveRequest = request.copy(
            platform = platformId.first,
            songId = platformId.second,
            platformIds = request.effectivePlatformIds,
        )
        val outcome = try {
            withTimeoutOrNull(spec.timeout) {
                executor(spec, effectiveRequest, quality)
            } ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "健康探测超时")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network,
                AggregateUrlPolicy.redact(error.message.orEmpty()).take(160),
            )
        }
        healthMutex.withLock {
            val key = healthKey(spec.sourceId, spec.backendId)
            health[key]?.let { health[key] = it.copy(halfOpenProbed = true) }
        }
        updateHealth(spec, outcome)
        return outcome
    }

    private data class Candidate(
        val spec: AggregateBackendSpec,
        val quality: String,
        val degraded: Boolean,
        /** K6.24-A：本次调度实际使用的平台与 ID（从 platformIds 交集中取得）。 */
        val resolvedPlatform: AggregatePlatform,
        val sourceIdUsed: String,
        /** K6.25-B：近期连续失败次数，用于同优先级内动态降权。 */
        val healthPenalty: Int = 0,
    )

    private suspend fun candidates(request: AggregateResolveRequest, requestedQuality: String): List<Candidate> =
        healthMutex.withLock {
            val now = nowMillis()
            val ids = request.effectivePlatformIds
            val ordered = specs
                .asSequence()
                .filter { it.sourceId == request.sourceId }
                // K6.24-A：后端只要支持 platformIds 中任意一个平台即可参与调度，
                // 不再要求 it.platform == request.platform 锁死跨平台解析路由。
                .mapNotNull { spec ->
                    val platformId = matchingPlatformId(spec, ids) ?: return@mapNotNull null
                    spec to platformId
                }
                .filter { (spec, _) -> AggregateCapability.ResolveUrl in spec.capabilities }
                .filter { (spec, _) -> spec.disposition == AggregateBackendDisposition.Enabled }
                .filter { (spec, _) -> spec.backendId !in request.disabledBackendIds }
                .filter { (spec, _) -> spec.backendId !in userDisabledBackendIds }
                .filter { (spec, _) -> request.allowedBackendIds.isEmpty() || spec.backendId in request.allowedBackendIds }
                .filter { (spec, _) -> spec.qualitySupport.isNotEmpty() }
                .mapNotNull { (spec, platformId) ->
                    val state = health[healthKey(spec.sourceId, spec.backendId)]
                    if (state?.healthStatus == AggregateHealthStatus.Disabled) return@mapNotNull null
                    val cooldownUntil = state?.cooldownUntil
                    if (cooldownUntil != null && now < cooldownUntil) return@mapNotNull null
                    val selected = selectQuality(spec.qualitySupport, requestedQuality)
                        ?: return@mapNotNull null
                    Candidate(
                        spec = spec,
                        quality = selected,
                        degraded = qualityRank(selected) > qualityRank(requestedQuality),
                        resolvedPlatform = platformId.first,
                        sourceIdUsed = platformId.second,
                        healthPenalty = state?.consecutiveFailures ?: 0,
                    )
                }
                .sortedWith(
                    compareBy<Candidate> { it.degraded }
                        .thenBy { it.healthPenalty }
                        .thenBy { it.spec.priority }
                        .thenBy { it.spec.backendId },
                )
                .toList()
            // K6.20：同一底层上游（upstreamKey 相同）在一次解析中只尝试一次，避免重复调用同一 API。
            ordered.distinctBy { it.spec.upstreamKey }
        }

    /** 取后端支持的平台与 platformIds 交集的第一个有效 ID（按后端声明顺序优先）。 */
    private fun matchingPlatformId(
        spec: AggregateBackendSpec,
        platformIds: Map<AggregatePlatform, String>,
    ): Pair<AggregatePlatform, String>? {
        for (platform in spec.effectivePlatforms) {
            val id = platformIds[platform]?.trim().orEmpty()
            if (id.isNotEmpty()) return platform to id
        }
        return null
    }

    /** 无候选时给出准确的失败原因：用户关闭 / 冷却中 / 本就不支持。 */
    private suspend fun emptyCandidateReason(request: AggregateResolveRequest): Pair<AggregateFailureKind, String> =
        healthMutex.withLock {
            val ids = request.effectivePlatformIds
            val matching = specs.filter {
                it.sourceId == request.sourceId &&
                    matchingPlatformId(it, ids) != null &&
                    AggregateCapability.ResolveUrl in it.capabilities &&
                    it.disposition == AggregateBackendDisposition.Enabled
            }
            if (matching.isEmpty()) {
                return@withLock AggregateFailureKind.UnsupportedPlatform to "该平台暂无已审计的可用后端"
            }
            val allowed = matching.filter {
                request.allowedBackendIds.isEmpty() || it.backendId in request.allowedBackendIds
            }
            if (allowed.isEmpty()) {
                return@withLock AggregateFailureKind.RejectedByPolicy to "用户未允许启用该平台的后端"
            }
            val disabled = allowed.filter {
                it.backendId in request.disabledBackendIds || it.backendId in userDisabledBackendIds
            }
            if (disabled.size == allowed.size) {
                return@withLock AggregateFailureKind.RejectedByPolicy to "用户已关闭该来源"
            }
            val states = allowed.mapNotNull { health[healthKey(it.sourceId, it.backendId)] }
            val allCooling = states.isNotEmpty() && states.all { it.cooldownUntil != null && nowMillis() < it.cooldownUntil }
            if (allCooling) {
                val rateLimited = states.any {
                    it.lastFailureKind == AggregateFailureKind.RateLimited ||
                        it.healthStatus == AggregateHealthStatus.RateLimited
                }
                return@withLock if (rateLimited) {
                    AggregateFailureKind.RateLimited to "全部可用后端处于限流冷却中"
                } else {
                    AggregateFailureKind.Timeout to "全部可用后端处于失败冷却中"
                }
            }
            AggregateFailureKind.UnsupportedPlatform to "无符合条件的已审计后端"
        }

    /**
     * K6.25-B：执行一个候选后端并返回结果。
     *
     * - 同一 (source|backend|platform|songId|quality) 的并发请求合并为一次上游调用；
     * - leader 的上游工作运行在独立 SupervisorJob 作用域（继承当前调度器 Dispatcher），
     *   竞速取消只取消等待协程，不取消共享的 in-flight 请求，follower 不会收到 CancellationException；
     * - 单后端实际超时 = min(spec.timeout, deadline - now)，预检超时 = min(config.preflightTimeoutMs, 剩余预算)。
     */
    private data class InFlightEntry(
        val deferred: CompletableDeferred<AggregateBackendOutcome>,
        val job: Job,
        var waiters: Int,
    )

    private suspend fun invoke(
        entry: Candidate,
        request: AggregateResolveRequest,
        attempts: MutableList<AggregateBackendAttempt>,
        deadlineMs: Long,
    ): Pair<AggregateBackendOutcome, Boolean> {
        val spec = entry.spec
        val started = nowMillis()
        val remaining = (deadlineMs - started).coerceAtLeast(1L)
        val limit = minOf(spec.timeout.inWholeMilliseconds.coerceAtLeast(1L), remaining)
        val effectiveRequest = request.copy(
            platform = entry.resolvedPlatform,
            songId = entry.sourceIdUsed,
            platformIds = request.effectivePlatformIds,
        )
        val key = listOf(
            spec.sourceId, spec.backendId, entry.resolvedPlatform.id, entry.sourceIdUsed, entry.quality,
        ).joinToString("|")

        val (inFlightEntry, coalesced) = inFlightMutex.withLock {
            val existing = inFlight[key]
            if (existing != null && existing.job.isActive) {
                existing.waiters += 1
                existing to true
            } else {
                // 上游执行独立于单个订阅者协程（SupervisorJob），但只要没有任何订阅者就立刻取消。
                val dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: Dispatchers.Default
                val scope = CoroutineScope(SupervisorJob() + dispatcher)
                val deferred = CompletableDeferred<AggregateBackendOutcome>()
                val job = scope.launch {
                    val outcome: AggregateBackendOutcome = try {
                        runBackendOnce(spec, effectiveRequest, entry.quality, limit, request.durationMs)
                    } catch (cancelled: CancellationException) {
                        AggregateBackendOutcome.Failure(AggregateFailureKind.Cancelled, "后端请求被取消")
                    }
                    if (outcome !is AggregateBackendOutcome.Failure || outcome.kind != AggregateFailureKind.Cancelled) {
                        updateHealth(spec, outcome)
                    }
                    deferred.complete(outcome)
                    inFlightMutex.withLock {
                        if (inFlight[key]?.deferred === deferred) inFlight.remove(key)
                    }
                }
                val created = InFlightEntry(deferred = deferred, job = job, waiters = 1)
                inFlight[key] = created
                created to false
            }
        }

        val outcome: AggregateBackendOutcome = try {
            withTimeoutOrNull(limit + 250L) { inFlightEntry.deferred.await() }
                ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端结果等待超时")
        } finally {
            withContext(NonCancellable) {
                inFlightMutex.withLock {
                    inFlightEntry.waiters -= 1
                    if (inFlightEntry.waiters <= 0) {
                        // 竞速取消 / 超时后若无其它订阅者（如 follower），立即停止上游工作。
                        if (inFlightEntry.job.isActive) inFlightEntry.job.cancel()
                        if (inFlight[key] === inFlightEntry) inFlight.remove(key)
                    }
                }
            }
        }
        attemptsMutex.withLock {
            attempts += when (outcome) {
                is AggregateBackendOutcome.Success -> AggregateBackendAttempt(
                    backendId = spec.backendId,
                    upstreamKey = spec.upstreamKey,
                    outcome = "success",
                    elapsedMs = nowMillis() - started,
                )
                is AggregateBackendOutcome.Failure -> AggregateBackendAttempt(
                    backendId = spec.backendId,
                    upstreamKey = spec.upstreamKey,
                    outcome = if (outcome.kind == AggregateFailureKind.Cancelled) "cancelled" else "failure",
                    failureKind = outcome.kind,
                    reason = outcome.reason.take(160),
                    elapsedMs = nowMillis() - started,
                )
            }
        }
        return outcome to coalesced
    }

    private suspend fun runBackendOnce(
        spec: AggregateBackendSpec,
        effectiveRequest: AggregateResolveRequest,
        quality: String,
        limit: Long,
        durationMs: Long?,
    ): AggregateBackendOutcome {
        return try {
            val raw = withTimeoutOrNull(limit) {
                executor(spec, effectiveRequest, quality)
            } ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端请求超时")
            val probe = preflight
            if (probe != null && raw is AggregateBackendOutcome.Success) {
                val check = withTimeoutOrNull(config.preflightTimeoutMs) {
                    probe.probe(raw.url, sanitizeCdnHeaders(raw.headers), durationMs)
                } ?: StreamPreflightResult(ok = false, reason = "流预检超时")
                if (!check.ok) {
                    AggregateBackendOutcome.Failure(
                        AggregateFailureKind.HttpError,
                        "流预检失败：${check.reason}",
                    )
                } else if (raw.isLosslessClaim && check.container != "flac") {
                    // K6.25-B：声称无损但首字节不是 fLaC → 按有损 320k 降级，不让假 FLAC 拿 Highest 标签。
                    raw.copy(
                        declaredQuality = "320k",
                        declaredBitrateKbps = raw.declaredBitrateKbps?.takeIf { it in 1..320 } ?: 320,
                        isLosslessClaim = false,
                        lengthUnverified = check.lengthUnverified,
                        note = listOf(
                            raw.note,
                            "声明无损但实际容器为 ${check.container ?: "未知"}，已按 320k 有损流降级",
                        ).filter { it.isNotBlank() }.joinToString("；"),
                    )
                } else {
                    raw.copy(lengthUnverified = check.lengthUnverified)
                }
            } else {
                raw
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network,
                AggregateUrlPolicy.redact(error.message.orEmpty()).take(160),
            )
        }
    }

    private suspend fun updateHealth(spec: AggregateBackendSpec, outcome: AggregateBackendOutcome) {
        healthMutex.withLock {
            // 用户已关闭该来源：任何执行结果都不得把状态改回 Healthy/Degraded。
            if (spec.backendId in userDisabledBackendIds) {
                val key = healthKey(spec.sourceId, spec.backendId)
                health[key] = (health[key] ?: initialHealth(spec)).copy(
                    healthStatus = AggregateHealthStatus.Disabled,
                    cooldownUntil = null,
                )
                return@withLock
            }
            val key = healthKey(spec.sourceId, spec.backendId)
            val current = health[key] ?: AggregateBackendHealth(spec.sourceId, spec.backendId)
            val now = nowMillis()
            health[key] = when (outcome) {
                is AggregateBackendOutcome.Success -> current.copy(
                    healthStatus = AggregateHealthStatus.Healthy,
                    lastSuccessAt = now,
                    consecutiveFailures = 0,
                    lastFailureKind = null,
                    lastFailureReason = null,
                    cooldownUntil = null,
                    successCount = current.successCount + 1,
                    lastRetryAfterMillis = null,
                    halfOpenProbed = false,
                )
                is AggregateBackendOutcome.Failure -> {
                    val failures = current.consecutiveFailures + 1
                    val cooling = failures >= config.failureCooldownThreshold.coerceAtLeast(1)
                    val backoff = if (cooling) {
                        val exponent = (failures - config.failureCooldownThreshold).coerceAtLeast(0)
                        val factor = kotlin.math.min(1L shl exponent.coerceAtMost(6), 64L)
                        (config.cooldownBaseMillis * factor).coerceAtMost(config.cooldownMaxMillis)
                    } else 0L
                    val retryAfter = outcome.retryAfterMillis?.coerceAtLeast(0L)
                    if (outcome.kind == AggregateFailureKind.RateLimited) {
                        // K6.20：限流立即进入 RateLimited，冷却至少覆盖 Retry-After。
                        val limitCooldown = maxOf(
                            backoff.takeIf { it > 0 } ?: config.cooldownBaseMillis,
                            retryAfter ?: 0L,
                        ).coerceAtMost(config.cooldownMaxMillis.coerceAtLeast(retryAfter ?: 0L))
                        current.copy(
                            healthStatus = AggregateHealthStatus.RateLimited,
                            lastFailureAt = now,
                            consecutiveFailures = failures,
                            lastFailureKind = outcome.kind,
                            lastFailureReason = outcome.reason.take(160),
                            cooldownUntil = now + limitCooldown,
                            failureCount = current.failureCount + 1,
                            lastRetryAfterMillis = retryAfter,
                            halfOpenProbed = false,
                        )
                    } else {
                        current.copy(
                            healthStatus = if (cooling) AggregateHealthStatus.CoolingDown else AggregateHealthStatus.Degraded,
                            lastFailureAt = now,
                            consecutiveFailures = failures,
                            lastFailureKind = outcome.kind,
                            lastFailureReason = outcome.reason.take(160),
                            cooldownUntil = if (cooling) now + backoff else null,
                            failureCount = current.failureCount + 1,
                            halfOpenProbed = false,
                        )
                    }
                }
            }
        }
    }

    private fun assessQuality(
        request: AggregateResolveRequest,
        requestedQuality: String,
        selectedQuality: String,
        outcome: AggregateBackendOutcome.Success,
    ): AggregateQualityDeclaration {
        // 元数据自洽校验：size * 8 / duration 推算码率与声明码率误差 <= 10% 时升级为 METADATA_VERIFIED；
        // 任何情况下都不在运行时产出 STREAM/DECODE/LOSSLESS 证据。
        val inferredKbps = if (outcome.declaredSizeBytes != null && request.durationMs != null && request.durationMs > 0) {
            (outcome.declaredSizeBytes * 8.0) / (request.durationMs / 1000.0) / 1000.0
        } else null
        val selfConsistent = !outcome.lengthUnverified &&
            outcome.declaredBitrateKbps != null &&
            outcome.declaredBitrateKbps > 0 &&
            inferredKbps != null &&
            kotlin.math.abs(inferredKbps - outcome.declaredBitrateKbps) <= outcome.declaredBitrateKbps * 0.10
        val level = if (selfConsistent) {
            AggregateQualityEvidenceLevel.MetadataVerified
        } else {
            AggregateQualityEvidenceLevel.Declared
        }
        val note = buildString {
            if (qualityRank(selectedQuality) > qualityRank(requestedQuality)) {
                append("请求 $requestedQuality，后端仅声明 $selectedQuality；按实际声明记录，未伪造高音质。")
            }
            if (outcome.isLosslessClaim && level != AggregateQualityEvidenceLevel.LosslessVerified) {
                if (isNotEmpty()) append(' ')
                append("flac/hires 等仅为接口声明，未做流与解码验证，不作为真实无损证据。")
            }
            if (outcome.lengthUnverified) {
                if (isNotEmpty()) append(' ')
                append("响应未提供长度信息，未验证完整曲目长度，已降低线路优先级。")
            }
            if (outcome.note.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(outcome.note)
            }
        }.trim()
        return AggregateQualityDeclaration(
            requestedQuality = requestedQuality,
            declaredQuality = outcome.declaredQuality.ifBlank { selectedQuality },
            declaredBitrateKbps = outcome.declaredBitrateKbps,
            declaredSizeBytes = outcome.declaredSizeBytes,
            evidenceLevel = level,
            isLosslessClaim = outcome.isLosslessClaim,
            note = note,
        )
    }

    private fun selectQuality(supported: Set<String>, requested: String): String? {
        if (supported.isEmpty()) return null
        val targetRank = qualityRank(requested)
        val notHigher = supported.filter { qualityRank(it) >= targetRank }
        return notHigher.minByOrNull { qualityRank(it) }
            ?: supported.minByOrNull { qualityRank(it) }
    }

    private fun qualityRank(quality: String): Int = when (quality.trim().lowercase()) {
        "master", "hires", "flac24bit", "24bit" -> 0
        "flac" -> 1
        "320k" -> 2
        "192k" -> 3
        "128k" -> 4
        else -> 5
    }

    private fun normalizePolicy(policy: String): String = when (policy.trim()) {
        ">>>" -> "flac"
        "hq<>" -> "320k"
        "sq<>" -> "192k"
        "lq<>" -> "128k"
        else -> policy.trim().lowercase().ifEmpty { "320k" }
    }

    private fun healthKey(sourceId: String, backendId: String): String = "$sourceId|$backendId"

    /** 供诊断使用的超时映射辅助。 */
    companion object {
        fun timeoutOf(duration: Duration): Long = duration.inWholeMilliseconds

        /** K6.25-B：质量档位映射表（与 AudioQualityPolicy.policy 一一对应）。 */
        fun normalizedQualityFor(policy: String): String = when (policy.trim()) {
            ">>>" -> "flac"
            "hq<>" -> "320k"
            "sq<>" -> "192k"
            "lq<>" -> "128k"
            else -> policy.trim().lowercase().ifEmpty { "320k" }
        }
    }
}

/**
 * K6.24-A/C：CDN 请求头安全清洗。
 * 仅保留音频 CDN 必需的 Referer / User-Agent，剔除 Cookie / Authorization 等凭据头，
 * 防止上游 API 凭据被透传到音频 CDN 或第三方域（流预检与调度器共用）。
 */
internal fun sanitizeCdnHeaders(headers: Map<String, String>): Map<String, String> =
    headers.filter { (key, _) ->
        val lower = key.lowercase()
        lower == "referer" || lower == "user-agent"
    }
