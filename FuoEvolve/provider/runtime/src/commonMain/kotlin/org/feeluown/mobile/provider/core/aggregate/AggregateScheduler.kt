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
 * 3. K6.25-B / K6.29-C1：**阶梯并发**取代「3 并发 + 纯串行尾巴」：
 *    - 第 1 批：候选已按 (degraded, healthPenalty, priority, backendId) 排序且按 upstreamKey 去重，
 *      直接截取前 maxConcurrent（默认 3）个并发竞速；不再为了凑满不同 platform 把同平台但不同
 *      upstream 的高优先级快源推到 2s 后的第二批；
 *    - 超过 staggerDelayMs（默认 2s）未出胜者，或第 1 批全部失败 → 立即启动第 2 批
 *      （补足到 maxTotalConcurrent，默认 5）；
 *    - 前两批全部失败且预算仍有剩余 → 启动剩余后端并发；任何时刻首个通过预检的胜者立即返回，
 *      其余只取消等待协程，不取消共享的 in-flight 上游请求。
 * 4. 同一歌曲、同一后端、同一音质的并发请求合并（in-flight 合并），只发一次上游请求；
 *    K6.25-B：leader 的上游工作运行在独立 supervisor 作用域，竞速取消等待者不会波及其它请求的 follower。
 * 5. K6.29-C2：连续失败达到阈值后短暂冷却；冷却恢复采用 half-open 互斥锁
 *    （halfOpenInFlight）+ 最小探测间隔（halfOpenMinIntervalMs），全池同一时刻最多 1 个半开在飞，
 *    所有成功/失败分支（含 PreviewOnly）都必须释放名额，失败后保留 lastHalfOpenAtMs 做节流。
 * 6. 高音质优先：按后端声明质量与优先级排序；无法满足请求档位时降级并明确标注
 *    [AggregateResolvedAudio.degradedFromRequest]，绝不伪造质量等级。
 * 7. 健康状态与每次尝试轨迹可观测，供 UI/报告定位故障，且异常信息不含完整凭据或敏感播放 URL。
 * 8. K6.20：限流（429）立即进入 [AggregateHealthStatus.RateLimited] 并尊重 Retry-After；
 *    同一 [AggregateBackendSpec.upstreamKey] 在一次解析中只尝试一次，避免同一底层 API 重复调用；
 *    用户显式关闭的后端进入 [AggregateHealthStatus.Disabled]，永不参与调度与健康探测。
 * 9. K6.25-B：后端声称无损（flac）但预检首字节不是 `fLaC` 魔数时，按 320k 有损流降级并记录，
 *    不让假 FLAC 拿 Highest 标签；响应无长度（chunked）标记 lengthUnverified，优先级低于已验证线路。
 * 10. K6.26-C：**单线总预算统一**——每个共享 in-flight leader 拥有绝对 deadline（min(启动时刻 + spec.timeout, 请求 deadline)），
 *     executor、流预检与 follower 等待上限全部共用该 deadline；executor 最多使用 deadline - 400ms，
 *     最后 400ms 严格留给预检，预检实际预算 = min(config.preflightTimeoutMs, 剩余)，总耗时绝不超过 deadline。
 *     预检“疑似试听”映射为 [AggregateFailureKind.PreviewOnly] 且不冷却整个后端。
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
    /** K6.29-D-3：各后端最近一次作为胜出者的时刻（ms），仅在开启 recentWinnerSpreadWindowMs 时使用。 */
    private val lastWinnerAt = LinkedHashMap<String, Long>()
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
        lastWinnerAt.clear()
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
                    halfOpenInFlight = false,
                )
                current.healthStatus == AggregateHealthStatus.Disabled -> current.copy(
                    healthStatus = AggregateHealthStatus.Unknown,
                    consecutiveFailures = 0,
                    cooldownUntil = null,
                    halfOpenInFlight = false,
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
            // K6.29-C3：竞速全败按所有失败集合确定性归类，不再取「最后完成」的随机失败类型。
            val kinds = snapshot.mapNotNull { it.failureKind }.toSet()
            val kind = when {
                budgetExhausted && snapshot.isEmpty() -> AggregateFailureKind.Timeout
                snapshot.isEmpty() -> AggregateFailureKind.Network
                kinds.isNotEmpty() && kinds.all { it in CONTENT_MISSING_KINDS } -> AggregateFailureKind.EmptyResult
                AggregateFailureKind.Timeout in kinds || budgetExhausted -> AggregateFailureKind.Timeout
                kinds.isNotEmpty() && kinds.all { it == AggregateFailureKind.RateLimited } -> AggregateFailureKind.RateLimited
                // K6.29-A 收口：全部尝试失败原因完全一致（如单线路被 URL 策略拒绝 RejectedByPolicy、
                // 单线路认证受限 AuthRequired、全 HttpError/ParseError）时保留该确定原因，
                // 不泛化成 Network 丢掉上层（如 PublicWebProviderTest 与 A1 分类映射）依赖的语义；
                // 真正混合的失败集合仍统一归 Network。
                kinds.size == 1 -> kinds.first()
                else -> AggregateFailureKind.Network
            }
            val message = when (kind) {
                AggregateFailureKind.EmptyResult ->
                    "各可用线路均无完整可用音源（共尝试 ${snapshot.size} 条线路，含试听片段拒绝已拦截）"
                AggregateFailureKind.RateLimited -> "全部可用线路处于限流冷却中，请稍后重试"
                AggregateFailureKind.Timeout ->
                    "可用线路均超时或退出竞速（尝试了 ${snapshot.size} 条，预算 ${budgetMs}ms）"
                else -> "可用线路均暂不可用（尝试了 ${snapshot.size} 条，已耗 ${nowMillis() - (deadline - budgetMs)}ms）"
            }
            return failure(request, requestedQuality, kind, message, snapshot)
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
        // K6.29-D-3：仅当返回地址通过安全校验并真正胜出时记录「最近胜出」，供下一首开启降权轮换。
        if (config.recentWinnerSpreadWindowMs > 0L) {
            val wonAt = nowMillis()
            healthMutex.withLock {
                lastWinnerAt[healthKey(entry.spec.sourceId, entry.spec.backendId)] = wonAt
            }
        }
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

        // K6.29-C1：批次按健康惩罚与 priority 排好的顺序直接截取（候选已按 upstreamKey 去重），
        // 不再为了凑满不同 platform 把同平台但不同 upstream 的高优先级快源推到 2s 后第二批。
        val firstWaveSize = config.maxConcurrent.coerceAtLeast(1)
        val firstWave = candidates.take(firstWaveSize)
        val waves: List<List<Candidate>> = if (candidates.none { it.suppressedByRecentWinner }) {
            val remainingAfterFirst = candidates.drop(firstWave.size)
            val secondWaveSize = (config.maxTotalConcurrent - firstWave.size)
                .coerceAtLeast(1)
                .coerceAtMost(remainingAfterFirst.size)
            val secondWave = remainingAfterFirst.take(secondWaveSize)
            val restWave = remainingAfterFirst.drop(secondWave.size)
            listOf(firstWave, secondWave, restWave).filter { it.isNotEmpty() }
        } else {
            // K6.29-D-3：存在「最近胜出降权」候选时按层级分波——首批之后先跑完所有新鲜同档候选，
            // 再用降级候选兜底，最后才轮到降权候选，避免降级源与新鲜同档源同波把后者淘汰。
            val laterLimit = (config.maxTotalConcurrent - firstWave.size).coerceAtLeast(1)
            val tail = candidates.drop(firstWave.size)
            val tierWaves = mutableListOf<List<Candidate>>()
            listOf(
                tail.filter { !it.degraded && !it.suppressedByRecentWinner },
                tail.filter { it.degraded },
                tail.filter { !it.degraded && it.suppressedByRecentWinner },
            ).forEach { tier ->
                var pos = 0
                while (pos < tier.size) {
                    val take = minOf(laterLimit, tier.size - pos)
                    tierWaves += tier.subList(pos, pos + take)
                    pos += take
                }
            }
            (listOf(firstWave) + tierWaves).filter { it.isNotEmpty() }
        }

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
                        // K6.27-A2：时长偏离 outlier 视同 lengthUnverified 归入 soft winner 层，
                        // 若同时存在非 outlier 的硬胜者，优先选非 outlier 者（不额外阻塞超过原 totalBudgetMs）。
                        if (outcome.lengthUnverified || outcome.durationOutlier) {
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

    /**
     * K6.20 A3 / K6.29-C2：冷却到期后的 half-open 低频健康探测。
     *
     * 与解析路径共用 [tryAcquireHalfOpen] 名额获取，结果统一由 [updateHealth] 释放名额。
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
        if (!tryAcquireHalfOpen(spec, requireGlobalSingle = true)) return null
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
        updateHealth(spec, outcome)
        return outcome
    }

    /**
     * K6.29-C2：后台探测入口的半开名额获取（需持有 healthMutex 的 [tryAcquireHalfOpenLocked] 包装）。
     *
     * K6.29-A 收口：探测与解析共享同一全池名额（requireGlobalSingle 默认 true），
     * 与文件头“全池同一时刻最多 1 个半开在飞”的约束保持一致，避免后台探测与解析并发各占一个半开。
     */
    private suspend fun tryAcquireHalfOpen(
        spec: AggregateBackendSpec,
        requireGlobalSingle: Boolean = true,
    ): Boolean = healthMutex.withLock {
        tryAcquireHalfOpenLocked(spec, nowMillis(), requireGlobalSingle)
    }

    /**
     * K6.29-C2：在 healthMutex 已持有前提下原子获取半开名额。
     *
     * - 同一后端同时最多 1 个半开在飞（halfOpenInFlight 互斥）；
     * - 冷却尚未到期时，两次半开放行必须间隔 >= halfOpenMinIntervalMs；
     * - 冷却已到期的后端不受最小间隔限制，但仍受互斥约束；
     * - [requireGlobalSingle] 为 true 时要求全池同时最多 1 个半开在飞（解析路径全冷却分支）。
     */
    private fun tryAcquireHalfOpenLocked(
        spec: AggregateBackendSpec,
        now: Long,
        requireGlobalSingle: Boolean = false,
    ): Boolean {
        if (requireGlobalSingle && health.values.any { it.halfOpenInFlight }) return false
        val key = healthKey(spec.sourceId, spec.backendId)
        val current = health[key] ?: return false
        if (current.halfOpenInFlight) return false
        val cooldownRemaining = current.cooldownUntil?.minus(now)?.coerceAtLeast(0L) ?: 0L
        // lastHalfOpenAtMs < 0L 表示从未做过半开（虚拟时钟首个请求时刻可能为 0，故用 -1L 哨兵），
        // 必须允许首次半开，否则首次冷却会永远 0ms 拒绝。
        if (cooldownRemaining > 0L && current.lastHalfOpenAtMs >= 0L &&
            now - current.lastHalfOpenAtMs < config.halfOpenMinIntervalMs
        ) return false
        health[key] = current.copy(halfOpenInFlight = true, lastHalfOpenAtMs = now)
        return true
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
        /** K6.29-D-3：该候选处于「最近胜出降权窗口」内，仅作同档候选耗尽后的兜底。 */
        val suppressedByRecentWinner: Boolean = false,
    )

    /** 候选及其冷却元信息，供解析路径半开兜底选择。 */
    private data class CandidateWithCooldown(
        val candidate: Candidate,
        val cooldownRemainingMs: Long,
        val halfOpenInFlight: Boolean,
        val lastHalfOpenAtMs: Long,
        /** 冷却/限流状态中且冷却已到期，需要走半开试探而非与普通健康候选一次性全放行。 */
        val needsHalfOpenTrial: Boolean,
    )

    /**
     * K6.28-B2 / K6.29-C2：构造候选并做解析路径半开兜底。
     *
     * 完全健康且未冷却的候选直接参与竞速；没有此类候选时，全池严格要求同时最多 1 个半开在飞，
     * 且冷却未到期者须满足 [AggregateSchedulerConfig.halfOpenMinIntervalMs] 节流，
     * 在 healthMutex 内原子置 `halfOpenInFlight = true` 与 `lastHalfOpenAtMs = now`，
     * 仅放行 1 个真实解析；结果由 [updateHealth] 在所有分支释放名额。
     */
    private suspend fun candidates(request: AggregateResolveRequest, requestedQuality: String): List<Candidate> =
        healthMutex.withLock {
            val now = nowMillis()
            val ids = request.effectivePlatformIds
            val all = specs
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
                    val selected = selectQuality(spec.qualitySupport, requestedQuality) ?: return@mapNotNull null
                    val cooldownUntil = state?.cooldownUntil
                    val remaining = if (cooldownUntil != null && now < cooldownUntil) cooldownUntil - now else 0L
                    CandidateWithCooldown(
                        candidate = Candidate(
                            spec = spec,
                            quality = selected,
                            degraded = qualityRank(selected) > qualityRank(requestedQuality),
                            resolvedPlatform = platformId.first,
                            sourceIdUsed = platformId.second,
                            healthPenalty = state?.consecutiveFailures ?: 0,
                        ),
                        cooldownRemainingMs = remaining,
                        halfOpenInFlight = state?.halfOpenInFlight ?: false,
                        lastHalfOpenAtMs = state?.lastHalfOpenAtMs ?: -1L,
                        needsHalfOpenTrial = state?.healthStatus in setOf(
                            AggregateHealthStatus.CoolingDown,
                            AggregateHealthStatus.RateLimited,
                        ),
                    )
                }
                .sortedWith(
                    compareBy<CandidateWithCooldown> { it.candidate.degraded }
                        .thenBy { it.candidate.healthPenalty }
                        .thenBy { it.candidate.spec.priority }
                        .thenBy { it.candidate.spec.backendId },
                )
                .toList()
            val active = all.filter { !it.needsHalfOpenTrial && it.cooldownRemainingMs == 0L }
                .map { it.candidate }
            val chosen = if (active.isNotEmpty()) {
                active
            } else {
                // 冷却到期或过了最小探测间隔者按排序取 1 个；requireGlobalSingle 保证全池严格 1 个半开在飞。
                val probe = all.firstOrNull {
                    !it.halfOpenInFlight &&
                        (it.cooldownRemainingMs == 0L || it.lastHalfOpenAtMs < 0L ||
                            now - it.lastHalfOpenAtMs >= config.halfOpenMinIntervalMs)
                }
                if (probe != null && tryAcquireHalfOpenLocked(
                        probe.candidate.spec,
                        now,
                        requireGlobalSingle = true,
                    )
                ) {
                    listOf(probe.candidate)
                } else emptyList()
            }
            // K6.20：同一底层上游（upstreamKey 相同）在一次解析中只尝试一次，避免重复调用同一 API。
            val deduped = chosen.distinctBy { it.spec.upstreamKey }
            // K6.29-D-3：开启最近胜出降权时，把窗口内刚胜出的非降级后端排到「新鲜同档候选 + 降级兜底」之后，
            // 让其它健康 320k 源先获得竞速机会；若无其它新鲜非降级候选则保持原序（单源可用时不空等）。
            if (config.recentWinnerSpreadWindowMs <= 0L || deduped.size <= 1) return@withLock deduped
            fun isFreshNonDegraded(candidate: Candidate): Boolean {
                if (candidate.degraded) return false
                val wonAt = lastWinnerAt[healthKey(candidate.spec.sourceId, candidate.spec.backendId)]
                    ?: return true
                return now - wonAt >= config.recentWinnerSpreadWindowMs
            }
            val freshNonDegraded = deduped.filter { isFreshNonDegraded(it) }
            if (freshNonDegraded.isEmpty()) return@withLock deduped
            val degradedFallback = deduped.filter { it.degraded }
            val recentNonDegraded = deduped.filter { !it.degraded && !isFreshNonDegraded(it) }
                .map { it.copy(suppressedByRecentWinner = true) }
            freshNonDegraded + degradedFallback + recentNonDegraded
        }

    /**
     * K6.29-B5：按真实冷却/健康状态统计当前可触达的独立 upstreamKey 集合。
     *
     * 替代旧版写死 `priority < 50` 的静态猜测：只要后端 Enabled、具备 ResolveUrl 能力、
     * 平台 ID 匹配、未被用户/本次请求排除、冷却已到期或允许半开试探，就算可触达；
     * 不再把降权但健康的 xinghai 排除在外，也不再把冷却中的 vkeys/bileizhen 误算可用。
     */
    suspend fun reachableUpstreamKeys(
        request: AggregateResolveRequest,
        requestedQuality: String = normalizePolicy(request.requestedQuality),
    ): Set<String> = healthMutex.withLock {
        val now = nowMillis()
        val ids = request.effectivePlatformIds
        val result = LinkedHashSet<String>()
        specs.forEach { spec ->
            if (spec.sourceId != request.sourceId) return@forEach
            if (AggregateCapability.ResolveUrl !in spec.capabilities) return@forEach
            if (spec.disposition != AggregateBackendDisposition.Enabled) return@forEach
            if (spec.backendId in request.disabledBackendIds || spec.backendId in userDisabledBackendIds) return@forEach
            if (request.allowedBackendIds.isNotEmpty() && spec.backendId !in request.allowedBackendIds) return@forEach
            if (matchingPlatformId(spec, ids) == null) return@forEach
            if (selectQuality(spec.qualitySupport, requestedQuality) == null) return@forEach
            val state = health[healthKey(spec.sourceId, spec.backendId)]
            if (state?.healthStatus == AggregateHealthStatus.Disabled) return@forEach
            val cooldownRemaining = state?.cooldownUntil?.minus(now)?.coerceAtLeast(0L) ?: 0L
            val cooling = state?.healthStatus in setOf(
                AggregateHealthStatus.CoolingDown,
                AggregateHealthStatus.RateLimited,
            )
            // 完全健康未冷却；或冷却中但仍可放行一次半开试探（间隔达标或冷却已到期）。
            val reachable = if (state == null || (!cooling && cooldownRemaining == 0L)) {
                true
            } else {
                !state.halfOpenInFlight &&
                    (cooldownRemaining == 0L || state.lastHalfOpenAtMs < 0L ||
                        now - state.lastHalfOpenAtMs >= config.halfOpenMinIntervalMs)
            }
            if (reachable) result += spec.upstreamKey
        }
        result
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
                // K6.28-B2 / K6.29-C3：禁止把「全冷却 0ms 拒绝」伪装成 Timeout 或限流；
                // 非限流全冷却归 Network（映射 SOURCE_UNAVAILABLE），不再弹假「请求过于频繁」文案。
                return@withLock if (rateLimited) {
                    AggregateFailureKind.RateLimited to "全部可用线路处于限流冷却中，请稍后重试"
                } else {
                    AggregateFailureKind.Network to "全部可用线路正在短暂冷却恢复（非限流），请稍后重试"
                }
            }
            AggregateFailureKind.UnsupportedPlatform to "无符合条件的已审计后端"
        }

    /**
     * K6.25-B / K6.26-C：执行一个候选后端并返回结果。
     *
     * - 同一 (source|backend|platform|songId|quality) 的并发请求合并为一次上游调用；
     * - leader 的上游工作运行在独立 SupervisorJob 作用域（继承当前调度器 Dispatcher），
     *   竞速取消只取消等待协程，不取消共享的 in-flight 请求，follower 不会收到 CancellationException；
     * - K6.26-C：leader 启动时确定绝对 deadline = min(启动时刻 + spec.timeout, 请求 deadline)，
     *   executor 与预检共用该 deadline；follower 等待上限 = entry.deadlineMs - now + 150ms，
     *   不会在 leader 正常执行中途提前离开，也不会超过请求总预算。
     */
    private data class InFlightEntry(
        val deferred: CompletableDeferred<AggregateBackendOutcome>,
        val job: Job,
        /** K6.27-C2：预检允许完成的最晚 deadline（= min(单线 deadline + 1.5s, 请求总 deadline)），follower 等待对齐它。 */
        val deadlineMs: Long,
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
        // K6.26-C：单线 executor 截止 = min(启动 + spec.timeout, 请求总 deadline)。
        val lineDeadlineMs = minOf(started + spec.timeout.inWholeMilliseconds.coerceAtLeast(1L), deadlineMs)
        // K6.27-C2：预检允许在单线 deadline 之后再借用至多 PREFLIGHT_OVERTIME_MAX_MS，
        // 但绝不超过请求总 deadline；follower 等待对齐该截止，杜绝慢但健康线路被 400ms 预留误杀。
        val preflightDeadlineMs = minOf(lineDeadlineMs + PREFLIGHT_OVERTIME_MAX_MS, deadlineMs)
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
                        runBackendOnce(
                            spec, effectiveRequest, entry.quality, lineDeadlineMs, preflightDeadlineMs,
                            request.durationMs,
                        )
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
                val created = InFlightEntry(
                    deferred = deferred,
                    job = job,
                    deadlineMs = preflightDeadlineMs,
                    waiters = 1,
                )
                inFlight[key] = created
                created to false
            }
        }

        val outcome: AggregateBackendOutcome = try {
            // K6.26-C：follower 等待截止与 leader deadline 对齐（仅留 150ms 调度收尾余量），
            // 不再用固定 limit + 250ms 提前放弃导致慢但可成功的线路被误杀。
            val waitBudgetMs = inFlightEntry.deadlineMs - nowMillis() + FOLLOWER_WAIT_GRACE_MS
            if (waitBudgetMs <= 0L) {
                AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端结果等待超时")
            } else {
                withTimeoutOrNull(waitBudgetMs) { inFlightEntry.deferred.await() }
                    ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端结果等待超时")
            }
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
                    durationCoverage = outcome.durationCoverage,
                    hardDurationCoverage = outcome.hardDurationCoverage,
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

    /**
     * K6.26-C / K6.27-C2：在单线 executor deadline 内执行一次上游请求 + 流预检。
     *
     * 预算切分（K6.27-C2 修正 400ms 固定窗口误杀健康慢线路）：
     * - 剩余 < [MIN_LINE_BUDGET_MS]（800ms）直接按 Timeout 返回“剩余预算不足”；
     * - executor 最多使用 `remaining - preflightReserve`（有预检时预留 [MIN_PREFLIGHT_RESERVE_MS] 600ms，
     *   无预检则可用全部剩余），保证 executor 用满预算后预检仍有真实可用时间；
     * - 预检实际预算 = min(config.preflightTimeoutMs, preflightDeadlineMs - now)，
     *   其中 [preflightDeadlineMs] 允许借用单线 deadline 之外、请求总预算之内的至多 1.5s，
     *   彻底消除“executor 稍慢就只剩 400ms 不够 DNS+TLS+Range 被误杀”；
     * - 预检失败按 failureCategory 映射：PreviewBitrate → PreviewOnly、Timeout → Timeout、
     *   DnsRejected → RejectedByPolicy，其余 → HttpError。
     */
    private suspend fun runBackendOnce(
        spec: AggregateBackendSpec,
        effectiveRequest: AggregateResolveRequest,
        quality: String,
        lineDeadlineMs: Long,
        preflightDeadlineMs: Long,
        durationMs: Long?,
    ): AggregateBackendOutcome {
        return try {
            val remainingForLine = lineDeadlineMs - nowMillis()
            if (remainingForLine < MIN_LINE_BUDGET_MS) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "剩余预算不足")
            }
            val probe = preflight
            val preflightReserveMs = if (probe != null) MIN_PREFLIGHT_RESERVE_MS else 0L
            val executorBudgetMs = (remainingForLine - preflightReserveMs).coerceAtLeast(MIN_EXECUTOR_BUDGET_MS)
            val raw = withTimeoutOrNull(executorBudgetMs) {
                executor(spec, effectiveRequest, quality)
            } ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端请求超时")
            if (probe != null && raw is AggregateBackendOutcome.Success) {
                val afterExecutorRemaining = preflightDeadlineMs - nowMillis()
                if (afterExecutorRemaining < MIN_PREFLIGHT_WINDOW_MS) {
                    return AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "预检剩余预算不足")
                }
                val preflightBudgetMs = minOf(config.preflightTimeoutMs, afterExecutorRemaining)
                val check = withTimeoutOrNull(preflightBudgetMs) {
                    probe.probe(
                        raw.url,
                        sanitizeCdnHeaders(raw.headers),
                        durationMs,
                        preflightBudgetMs,
                    )
                } ?: StreamPreflightResult(
                    ok = false,
                    reason = "流预检超时",
                    failureCategory = StreamPreflightFailureKind.Timeout,
                )
                if (!check.ok) {
                    return preflightFailure(check)
                }
                // K6.26-C：把服务器真实响应总长带入成功结果，供 assessQuality 纠偏后端 JSON 虚报 size。
                val totalBytes = check.contentRangeTotalBytes ?: check.contentLength
                // K6.27-A1：按质量档参考码率推算时长覆盖率，拦截 64kbps 摊薄下限挡不住的短残曲。
                // 声称无损但容器非 flac 时已按 320k 有损处理，故 isLossless 传「声明无损且容器确为 flac」。
                val effectiveLossless = raw.isLosslessClaim && check.container == "flac"
                val coverage = evaluateDurationCoverage(
                    totalBytes = totalBytes,
                    expectedDurationMs = durationMs,
                    quality = quality,
                    declaredBitrateKbps = raw.declaredBitrateKbps,
                    isLossless = effectiveLossless,
                    container = check.container,
                    lengthUnverified = check.lengthUnverified,
                )
                if (coverage.rejectAsPreview) {
                    return AggregateBackendOutcome.Failure(
                        AggregateFailureKind.PreviewOnly,
                        coverage.reason ?: "流预检推算时长不足，疑似残曲/试听片段",
                    )
                }
                if (raw.isLosslessClaim && check.container != "flac") {
                    // K6.25-B：声称无损但首字节不是 fLaC → 按有损 320k 降级，不让假 FLAC 拿 Highest 标签。
                    raw.copy(
                        declaredQuality = "320k",
                        declaredBitrateKbps = raw.declaredBitrateKbps?.takeIf { it in 1..320 } ?: 320,
                        isLosslessClaim = false,
                        lengthUnverified = check.lengthUnverified,
                        preflightTotalBytes = totalBytes,
                        impliedDurationMs = coverage.impliedDurationMs,
                        durationCoverage = coverage.coverage,
                        hardDurationCoverage = coverage.hardCoverage,
                        durationOutlier = coverage.durationOutlier,
                        note = listOf(
                            raw.note,
                            "声明无损但实际容器为 ${check.container ?: "未知"}，已按 320k 有损流降级",
                        ).filter { it.isNotBlank() }.joinToString("；"),
                    )
                } else {
                    raw.copy(
                        lengthUnverified = check.lengthUnverified,
                        preflightTotalBytes = totalBytes,
                        impliedDurationMs = coverage.impliedDurationMs,
                        durationCoverage = coverage.coverage,
                        hardDurationCoverage = coverage.hardCoverage,
                        durationOutlier = coverage.durationOutlier,
                    )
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

    /** K6.26-C：把流预检失败结果映射为调度器失败分类，疑似试听映射 PreviewOnly 且不冷却后端。 */
    private fun preflightFailure(check: StreamPreflightResult): AggregateBackendOutcome.Failure =
        when (check.failureCategory) {
            StreamPreflightFailureKind.PreviewBitrate -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.PreviewOnly,
                "流预检判定疑似试听：${check.reason}",
            )
            StreamPreflightFailureKind.Timeout -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.Timeout,
                check.reason ?: "流预检超时",
            )
            StreamPreflightFailureKind.DnsRejected -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.RejectedByPolicy,
                "流预检地址未通过安全校验：${check.reason}",
            )
            else -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.HttpError,
                "流预检失败：${check.reason}",
            )
        }

    private suspend fun updateHealth(spec: AggregateBackendSpec, outcome: AggregateBackendOutcome) {
        healthMutex.withLock {
            // 用户已关闭该来源：任何执行结果都不得把状态改回 Healthy/Degraded。
            if (spec.backendId in userDisabledBackendIds) {
                val key = healthKey(spec.sourceId, spec.backendId)
                health[key] = (health[key] ?: initialHealth(spec)).copy(
                    healthStatus = AggregateHealthStatus.Disabled,
                    cooldownUntil = null,
                    halfOpenInFlight = false,
                )
                return@withLock
            }
            val key = healthKey(spec.sourceId, spec.backendId)
            val current = health[key] ?: AggregateBackendHealth(spec.sourceId, spec.backendId)
            val now = nowMillis()
            // K6.29-C2：所有结果分支统一释放半开在飞名额；lastHalfOpenAtMs 绝不清零，
            // 否则失败后 now - lastHalfOpenAtMs 立刻变大，会在 8s 节流窗口内反复硬闯故障上游。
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
                    halfOpenInFlight = false,
                )
                is AggregateBackendOutcome.Failure -> {
                    if (outcome.kind == AggregateFailureKind.PreviewOnly) {
                        // K6.26-C：疑似试听只说明该曲目/该线路内容不可用，不冷却整个后端：
                        // 不增加 consecutiveFailures、不设置 cooldownUntil、不改健康状态；
                        // K6.29-C2：但必须释放半开名额，否则 PreviewOnly 会让名额永久卡死。
                        health[key] = current.copy(
                            lastFailureAt = now,
                            lastFailureKind = outcome.kind,
                            lastFailureReason = outcome.reason.take(160),
                            failureCount = current.failureCount + 1,
                            halfOpenInFlight = false,
                        )
                        return@withLock
                    }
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
                            halfOpenInFlight = false,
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
                            halfOpenInFlight = false,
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
        // K6.26-C：优先用流预检读到的服务器真实总长（preflightTotalBytes）纠偏后端 JSON 虚报的 size；
        // 仅当预检总长为 null 且响应长度已验证时才回退 declaredSizeBytes。
        val effectiveSizeBytes = outcome.preflightTotalBytes
            ?: outcome.declaredSizeBytes?.takeIf { !outcome.lengthUnverified }
        val inferredKbps = if (effectiveSizeBytes != null && request.durationMs != null && request.durationMs > 0) {
            (effectiveSizeBytes * 8.0) / (request.durationMs / 1000.0) / 1000.0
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
        // K6.29-D-R4：网易「极高(exhigh)」是 320k 档标准命名，必须显式归一化，
        // 否则会落入 else -> qualityRank=5，被 selectQuality 误选成 flac（矩阵曾因此把 br=320 测成 br=740）。
        "exhigh" -> "320k"
        else -> policy.trim().lowercase().ifEmpty { "320k" }
    }

    private fun healthKey(sourceId: String, backendId: String): String = "$sourceId|$backendId"

    /** 供诊断使用的超时映射辅助。 */
    companion object {
        /** K6.26-C：单线剩余预算低于该值直接判 Timeout，不再发起上游请求。 */
        private const val MIN_LINE_BUDGET_MS = 800L

        /** K6.27-C2：executor 预算切分时给预检预留的窗口（毫秒），保证慢 executor 后预检仍有真实可用时间。 */
        private const val MIN_PREFLIGHT_RESERVE_MS = 600L

        /** K6.27-C2：预检极端硬门槛（毫秒），低于此值才判「预检剩余预算不足」。 */
        private const val MIN_PREFLIGHT_WINDOW_MS = 300L

        /** K6.27-C2：预检允许借用单线 deadline 之外、请求总预算之内的最大时长（毫秒）。 */
        private const val PREFLIGHT_OVERTIME_MAX_MS = 1_500L

        /** K6.26-C：executor 最小执行预算（毫秒），避免剩余预算切分后出现 0 或负值。 */
        private const val MIN_EXECUTOR_BUDGET_MS = 500L

        /** K6.26-C：follower 等待 deadline 的调度收尾余量（毫秒）。 */
        private const val FOLLOWER_WAIT_GRACE_MS = 150L

        /** K6.29-C3：竞速全败时统一归 EmptyResult 的「内容缺失」类失败集合。 */
        private val CONTENT_MISSING_KINDS = setOf(
            AggregateFailureKind.EmptyResult,
            AggregateFailureKind.PreviewOnly,
            AggregateFailureKind.UnsupportedPlatform,
            AggregateFailureKind.UnsupportedQuality,
        )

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
