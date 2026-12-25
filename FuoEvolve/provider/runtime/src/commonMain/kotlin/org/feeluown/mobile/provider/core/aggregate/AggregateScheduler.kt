package org.feeluown.mobile.provider.core.aggregate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import org.feeluown.mobile.provider.core.network.currentTimeMillis

/**
 * K6.19/K6.20 统一聚合后端调度器（任务 D2 / A3 / E1 / E2）。
 *
 * 规则：
 * 1. 只调度 [AggregateBackendDisposition.Enabled] 且通过 [AggregateResolveRequest.allowedBackendIds]
 *    过滤的后端；绝不修改用户 Provider 启用/关闭设置，绝不自动启用用户关闭的来源。
 * 2. 有界并发：前 [AggregateSchedulerConfig.maxConcurrent] 个候选并发竞速，第一个成功者胜出，
 *    其余取消；若全部失败，再对剩余后端顺序回退。
 * 3. 单后端 [AggregateBackendSpec.timeout] 超时不会拖垮整体；超时分类为 [AggregateFailureKind.Timeout]。
 * 4. 同一歌曲、同一后端、同一音质的并发请求合并（in-flight 合并），只发一次上游请求。
 * 5. 连续失败达到阈值后短暂冷却，冷却期内跳过，到期后允许重新探测（half-open）。
 * 6. 高音质优先：按后端声明质量与优先级排序；无法满足请求档位时降级并明确标注
 *    [AggregateResolvedAudio.degradedFromRequest]，绝不伪造质量等级。
 * 7. 健康状态与每次尝试轨迹可观测，供 UI/报告定位故障，且异常信息不含完整凭据或敏感播放 URL。
 * 8. K6.20：限流（429）立即进入 [AggregateHealthStatus.RateLimited] 并尊重 Retry-After；
 *    同一 [AggregateBackendSpec.upstreamKey] 在一次解析中只尝试一次，避免同一底层 API 重复调用；
 *    用户显式关闭的后端进入 [AggregateHealthStatus.Disabled]，永不参与调度与健康探测。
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
    private val inFlight = LinkedHashMap<String, CompletableDeferred<AggregateBackendOutcome>>()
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
     *
     * 用户关闭的后端立即标记为 [AggregateHealthStatus.Disabled] 并清空冷却；后续调度与
     * [probeBackend] 都不会再触碰它。用户重新开启时恢复为 [AggregateHealthStatus.Unknown]，
     * 需重新经过正常调度验证，不因历史成功记录直接视为健康。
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
            return AggregateResolutionResult.Failure(
                AggregateResolutionFailure(
                    sourceId = request.sourceId,
                    platform = request.platform,
                    songId = request.songId,
                    requestedQuality = requestedQuality,
                    failureKind = kind,
                    message = message,
                    attempts = emptyList(),
                ),
            )
        }

        val attempts = mutableListOf<AggregateBackendAttempt>()
        val headCount = config.maxConcurrent.coerceAtLeast(1).coerceAtMost(candidates.size)
        val head = candidates.take(headCount)
        val tail = candidates.drop(headCount)

        // 前 N 个并发竞速：第一个成功即返回，其余取消；全部失败则收集原因后顺序回退。
        val race = raceFirstSuccess(head, request, requestedQuality, attempts)
        if (race != null) {
            val (entry, success, coalesced) = race
            val safeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrl(success.url)
                ?: return AggregateResolutionResult.Failure(
                    AggregateResolutionFailure(
                        sourceId = request.sourceId,
                        platform = request.platform,
                        songId = request.songId,
                        requestedQuality = requestedQuality,
                        failureKind = AggregateFailureKind.RejectedByPolicy,
                        message = "后端返回的地址未通过 HTTPS/SSRF 安全校验",
                        attempts = attempts,
                    ),
                )
            val quality = assessQuality(
                request = request,
                requestedQuality = requestedQuality,
                selectedQuality = entry.quality,
                outcome = success,
            )
            val degraded = qualityRank(entry.quality) > qualityRank(requestedQuality)
            val finalAttempts = attempts.map { attempt ->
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

        // 顺序回退剩余后端。
        for (entry in tail) {
            val (outcome, coalesced) = invoke(entry, request, attempts)
            if (outcome is AggregateBackendOutcome.Success) {
                val safeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrl(outcome.url)
                    ?: return AggregateResolutionResult.Failure(
                        AggregateResolutionFailure(
                            sourceId = request.sourceId,
                            platform = request.platform,
                            songId = request.songId,
                            requestedQuality = requestedQuality,
                            failureKind = AggregateFailureKind.RejectedByPolicy,
                            message = "后端返回的地址未通过 HTTPS/SSRF 安全校验",
                            attempts = attempts,
                        ),
                    )
                val quality = assessQuality(request, requestedQuality, entry.quality, outcome)
                val degraded = qualityRank(entry.quality) > qualityRank(requestedQuality)
                val finalAttempts = attempts.map { attempt ->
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
                        headers = outcome.headers,
                        quality = quality,
                        attempts = finalAttempts,
                        degradedFromRequest = degraded,
                        coalesced = coalesced,
                        resolvedPlatform = entry.resolvedPlatform,
                        sourceIdUsed = entry.sourceIdUsed,
                        cdnHeaders = sanitizeCdnHeaders(outcome.headers),
                    ),
                )
            }
        }

        val lastKind = attempts.lastOrNull { it.failureKind != null }?.failureKind
            ?: AggregateFailureKind.EmptyResult
        return AggregateResolutionResult.Failure(
            AggregateResolutionFailure(
                sourceId = request.sourceId,
                platform = request.platform,
                songId = request.songId,
                requestedQuality = requestedQuality,
                failureKind = lastKind,
                message = "全部 ${candidates.size} 个已审计后端均失败",
                attempts = attempts,
            ),
        )
    }

    /**
     * K6.20 A3：冷却到期后的 half-open 低频健康探测。
     *
     * 仅当后端：
     * - 属于该 source 且处于 Enabled；
     * - 未被用户关闭（[AggregateHealthStatus.Disabled] / [AggregateResolveRequest.disabledBackendIds]）；
     * - 当前非 Healthy，且冷却期已结束；
     * 时执行一次探测。冷却期内直接返回 null（不触发上游请求），避免探测本身变成压力。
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
    )

    private fun candidates(request: AggregateResolveRequest, requestedQuality: String): List<Candidate> {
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
                )
            }
            .sortedWith(
                compareBy<Candidate> { it.degraded }
                    .thenBy { it.spec.priority }
                    .thenBy { it.spec.backendId },
            )
            .toList()
        // K6.20：同一底层上游（upstreamKey 相同）在一次解析中只尝试一次，避免重复调用同一 API。
        return ordered.distinctBy { it.spec.upstreamKey }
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
    private fun emptyCandidateReason(request: AggregateResolveRequest): Pair<AggregateFailureKind, String> {
        val ids = request.effectivePlatformIds
        val matching = specs.filter {
            it.sourceId == request.sourceId &&
                matchingPlatformId(it, ids) != null &&
                AggregateCapability.ResolveUrl in it.capabilities &&
                it.disposition == AggregateBackendDisposition.Enabled
        }
        if (matching.isEmpty()) {
            return AggregateFailureKind.UnsupportedPlatform to "该平台暂无已审计的可用后端"
        }
        val allowed = matching.filter {
            request.allowedBackendIds.isEmpty() || it.backendId in request.allowedBackendIds
        }
        if (allowed.isEmpty()) {
            return AggregateFailureKind.RejectedByPolicy to "用户未允许启用该平台的后端"
        }
        val disabled = allowed.filter {
            it.backendId in request.disabledBackendIds || it.backendId in userDisabledBackendIds
        }
        if (disabled.size == allowed.size) {
            return AggregateFailureKind.RejectedByPolicy to "用户已关闭该来源"
        }
        val states = allowed.mapNotNull { health[healthKey(it.sourceId, it.backendId)] }
        val allCooling = states.isNotEmpty() && states.all { it.cooldownUntil != null && nowMillis() < it.cooldownUntil }
        if (allCooling) {
            val rateLimited = states.any {
                it.lastFailureKind == AggregateFailureKind.RateLimited ||
                    it.healthStatus == AggregateHealthStatus.RateLimited
            }
            return if (rateLimited) {
                AggregateFailureKind.RateLimited to "全部可用后端处于限流冷却中"
            } else {
                AggregateFailureKind.Timeout to "全部可用后端处于失败冷却中"
            }
        }
        return AggregateFailureKind.UnsupportedPlatform to "无符合条件的已审计后端"
    }

    private suspend fun raceFirstSuccess(
        head: List<Candidate>,
        request: AggregateResolveRequest,
        requestedQuality: String,
        attempts: MutableList<AggregateBackendAttempt>,
    ): Triple<Candidate, AggregateBackendOutcome.Success, Boolean>? = coroutineScope {
        val raceWinner = CompletableDeferred<Triple<Candidate, AggregateBackendOutcome.Success, Boolean>?>()
        val counterMutex = Mutex()
        var remaining = head.size
        val jobs = head.map { entry ->
            async {
                val (outcome, coalesced) = invoke(entry, request, attempts)
                counterMutex.withLock {
                    if (raceWinner.isCompleted) return@withLock
                    if (outcome is AggregateBackendOutcome.Success) {
                        raceWinner.complete(Triple(entry, outcome, coalesced))
                    } else {
                        --remaining
                        if (remaining == 0) raceWinner.complete(null)
                    }
                }
            }
        }
        val winner = raceWinner.await()
        if (winner == null) {
            // 等待所有并发任务把 attempts 写完整，再顺序回退。
            jobs.awaitAll()
        } else {
            jobs.forEach { if (!it.isCompleted) it.cancel() }
        }
        winner
    }

    /** 返回结果与是否为并发合并命中。 */
    private suspend fun invoke(
        entry: Candidate,
        request: AggregateResolveRequest,
        attempts: MutableList<AggregateBackendAttempt>,
    ): Pair<AggregateBackendOutcome, Boolean> {
        val spec = entry.spec
        val started = nowMillis()
        // K6.24-A：把该后端实际命中的平台与 ID 交给执行器，实现跨平台 ID 直解。
        val effectiveRequest = request.copy(
            platform = entry.resolvedPlatform,
            songId = entry.sourceIdUsed,
            platformIds = request.effectivePlatformIds,
        )
        val key = listOf(
            spec.sourceId, spec.backendId, entry.resolvedPlatform.id, entry.sourceIdUsed, entry.quality,
        ).joinToString("|")
        val (deferred, isFollower) = inFlightMutex.withLock {
            val existing = inFlight[key]
            if (existing != null) {
                existing to true
            } else {
                CompletableDeferred<AggregateBackendOutcome>().also { inFlight[key] = it } to false
            }
        }
        val coalesced = isFollower
        if (isFollower) {
            val followerOutcome = withTimeoutOrNull(spec.timeout) { deferred.await() }
                ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "等待合并请求超时")
            attemptsMutex.withLock {
                attempts += AggregateBackendAttempt(
                    backendId = spec.backendId,
                    upstreamKey = spec.upstreamKey,
                    outcome = "coalesced",
                    elapsedMs = nowMillis() - started,
                )
            }
            return followerOutcome to true
        }
        val outcome: AggregateBackendOutcome = try {
            val raw = withTimeoutOrNull(spec.timeout) {
                executor(spec, effectiveRequest, entry.quality)
            } ?: AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "后端请求超时")
            // K6.24-C：流预检作为胜出条件；403/HTML 错误页/过短/超时视为该后端本次失败，
            // 竞速与顺序回退会自动尝试候选池中的下一个后端。
            val result = preflight?.let { probe ->
                if (raw is AggregateBackendOutcome.Success) {
                    val check = probe.probe(raw.url, sanitizeCdnHeaders(raw.headers))
                    if (check.ok) {
                        raw
                    } else {
                        AggregateBackendOutcome.Failure(
                            AggregateFailureKind.HttpError,
                            "流预检失败：${check.reason}",
                        )
                    }
                } else raw
            } ?: raw
            deferred.complete(result)
            result
        } catch (cancelled: CancellationException) {
            deferred.completeExceptionally(cancelled)
            // 主调用方被取消时记录为 Cancelled，但不再触发冷却。
            attemptsMutex.withLock {
                attempts += AggregateBackendAttempt(
                    backendId = spec.backendId,
                    upstreamKey = spec.upstreamKey,
                    outcome = "cancelled",
                    failureKind = AggregateFailureKind.Cancelled,
                    elapsedMs = nowMillis() - started,
                )
            }
            throw cancelled
        } catch (error: Exception) {
            val failure = AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network,
                AggregateUrlPolicy.redact(error.message.orEmpty()).take(160),
            )
            deferred.complete(failure)
            failure
        } finally {
            inFlightMutex.withLock {
                if (inFlight[key] === deferred) inFlight.remove(key)
            }
        }

        val elapsed = nowMillis() - started
        attemptsMutex.withLock {
            attempts += when (outcome) {
                is AggregateBackendOutcome.Success -> AggregateBackendAttempt(
                    backendId = spec.backendId,
                    upstreamKey = spec.upstreamKey,
                    outcome = "success",
                    elapsedMs = elapsed,
                )
                is AggregateBackendOutcome.Failure -> AggregateBackendAttempt(
                    backendId = spec.backendId,
                    upstreamKey = spec.upstreamKey,
                    outcome = "failure",
                    failureKind = outcome.kind,
                    reason = outcome.reason.take(160),
                    elapsedMs = elapsed,
                )
            }
        }
        updateHealth(spec, outcome)
        return outcome to coalesced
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
        val selfConsistent = outcome.declaredBitrateKbps != null &&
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
