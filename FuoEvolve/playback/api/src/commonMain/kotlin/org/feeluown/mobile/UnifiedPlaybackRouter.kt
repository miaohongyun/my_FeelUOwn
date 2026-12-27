package org.feeluown.mobile

import kotlinx.coroutines.CancellationException

enum class PlaybackRouteFailureKind {
    ADDRESS_EXPIRED,
    NETWORK_FAILURE,
    TIMEOUT,
    DECODE_FAILURE,
    UNAVAILABLE,
    SOURCE_UNHEALTHY,
    RIGHTS_REJECTED,
    LOGIN_REQUIRED,
    MEMBERSHIP_REQUIRED,
    REGION_UNSUPPORTED,
    PREVIEW_NOT_FULL_TRACK,
    VERSION_MISMATCH,
    SOURCE_DISABLED,
    CAPABILITY_MISSING,
    SKIPPED_DUPLICATE,
    NO_RESOLVER,
}

data class PlaybackRouteAttempt(
    val providerId: String,
    val trackId: String,
    val outcome: PlaybackRouteFailureKind? = null,
    val attemptNumber: Int = 1,
    val succeeded: Boolean = false,
    val message: String? = null,
)

data class PlaybackRouteExclusion(
    val providerId: String,
    val trackId: String,
    val reason: PlaybackRouteFailureKind,
)

data class PlaybackRouteResolution(
    val payload: PlaybackPayload? = null,
    val failureKind: PlaybackRouteFailureKind? = null,
    val message: String? = null,
) {
    val isSuccess: Boolean get() = payload != null

    companion object {
        fun success(payload: PlaybackPayload): PlaybackRouteResolution = PlaybackRouteResolution(payload = payload)
        fun failure(kind: PlaybackRouteFailureKind, message: String? = null): PlaybackRouteResolution =
            PlaybackRouteResolution(failureKind = kind, message = message)
    }
}

data class PlaybackRouteCandidate(
    val candidate: CatalogTrackCandidate,
    val isUserSelectedLocal: Boolean = false,
    val isUserSelectedReplacement: Boolean = false,
    val isOfficialPartner: Boolean = false,
    val loginSatisfied: Boolean = true,
    val membershipSatisfied: Boolean = true,
    val regionAllowed: Boolean = true,
    val addressValid: Boolean = true,
    val isAddressExpired: Boolean = false,
)

data class PlaybackRouteRequest(
    val target: RecordingIdentity,
    val candidates: List<PlaybackRouteCandidate>,
    val enabledProviderIds: Set<String>? = null,
    val userPreferredCandidateKey: String? = null,
)

data class PlaybackRoutePlan(
    val eligible: List<PlaybackRouteCandidate>,
    val exclusions: List<PlaybackRouteExclusion>,
)

data class PlaybackRouteResult(
    val payload: PlaybackPayload? = null,
    val selected: CatalogTrackCandidate? = null,
    val attempts: List<PlaybackRouteAttempt> = emptyList(),
    val exclusions: List<PlaybackRouteExclusion> = emptyList(),
    val failureMessage: String? = null,
)

/**
 * 生产接入策略。
 *
 * K6.13 原型默认启用全部门禁，适合离线样本验证；生产播放链路由现有 Provider resolver 与
 * TrackLicense 负责最终授权/解码判定，统一路由器只负责身份、完整曲目、来源启用、健康与音质
 * 排序。把这些门禁显式关闭，避免用搜索展示层的保守 rights 推断误伤已在生产解析链中的来源。
 */
data class PlaybackRoutePolicy(
    val enforceRights: Boolean = true,
    val enforceCapabilities: Boolean = true,
    val enforceHealth: Boolean = true,
    val enforceRegion: Boolean = true,
)

interface PlaybackRouteHealth {
    fun isHealthy(providerId: String): Boolean
    fun recordSuccess(providerId: String)
    fun recordFailure(providerId: String, kind: PlaybackRouteFailureKind)
}

class InMemoryPlaybackRouteHealth(
    initialUnhealthyProviderIds: Set<String> = emptySet(),
    private val failureThreshold: Int = 1,
) : PlaybackRouteHealth {
    private val failures = mutableMapOf<String, Int>()
    private val unhealthy = initialUnhealthyProviderIds.toMutableSet()

    override fun isHealthy(providerId: String): Boolean = providerId !in unhealthy

    override fun recordSuccess(providerId: String) {
        failures.remove(providerId)
        unhealthy.remove(providerId)
    }

    override fun recordFailure(providerId: String, kind: PlaybackRouteFailureKind) {
        val count = (failures[providerId] ?: 0) + 1
        failures[providerId] = count
        if (count >= failureThreshold.coerceAtLeast(1)) unhealthy += providerId
    }
}

/**
 * 统一播放路由器原型。
 *
 * 约束：
 * - 只尝试与目标录音身份一致的候选，绝不因失败切换到同名不同录音；
 * - 先按授权、能力、登录/会员/地域、健康状态和地址有效性过滤，再按来源优先级和音质排序；
 * - 地址过期允许有限次重新解析，其余失败直接切换到下一候选；
 * - 官方外链不是 App 内播放候选，不混入本路由。
 */
/**
 * 统一播放链路的候选上限（K6.15 统一口径）。
 *
 * 统一路由器与跨来源回退必须使用同一个实际值，避免文档、测试和生产行为不一致。
 */
/** K6.25-C：收紧跨源候选上限，避免大量匿名必然失败候选挤占有界预算。 */
const val PLAYBACK_MAX_CANDIDATES: Int = 5

class UnifiedPlaybackRouter(
    private val health: PlaybackRouteHealth = InMemoryPlaybackRouteHealth(),
    private val maxAttemptsPerCandidate: Int = 2,
    private val maxCandidates: Int = PLAYBACK_MAX_CANDIDATES,
    private val policy: PlaybackRoutePolicy = PlaybackRoutePolicy(),
) {
    fun plan(request: PlaybackRouteRequest): PlaybackRoutePlan {
        val exclusions = mutableListOf<PlaybackRouteExclusion>()
        val eligible = mutableListOf<PlaybackRouteCandidate>()
        val seen = mutableSetOf<String>()
        request.candidates.forEach { routeCandidate ->
            val candidate = routeCandidate.candidate
            val key = "${candidate.providerId}:${candidate.source.trackId}"
            if (!seen.add(key)) {
                exclusions += PlaybackRouteExclusion(candidate.providerId, candidate.source.trackId, PlaybackRouteFailureKind.SKIPPED_DUPLICATE)
                return@forEach
            }
            val reason = exclusionReason(routeCandidate, request)
            if (reason != null) {
                exclusions += PlaybackRouteExclusion(candidate.providerId, candidate.source.trackId, reason)
            } else {
                eligible += routeCandidate
            }
        }
        val sorted = eligible.sortedWith(
            compareBy<PlaybackRouteCandidate> { priorityRank(it, request.userPreferredCandidateKey) }
                .thenByDescending { qualitySortScore(it.candidate.quality.classified()) }
                .thenBy { it.candidate.providerOrder }
                .thenBy { it.candidate.source.trackId },
        )
        return PlaybackRoutePlan(sorted, exclusions)
    }

    suspend fun execute(
        request: PlaybackRouteRequest,
        resolve: suspend (CatalogTrackCandidate) -> PlaybackRouteResolution,
    ): PlaybackRouteResult {
        val plan = plan(request)
        val attempts = mutableListOf<PlaybackRouteAttempt>()
        var lastFailure = PlaybackRouteFailureKind.NO_RESOLVER
        plan.eligible.take(maxCandidates.coerceAtLeast(1)).forEach { routeCandidate ->
            val candidate = routeCandidate.candidate
            var attemptNumber = 1
            while (attemptNumber <= maxAttemptsPerCandidate.coerceAtLeast(1)) {
                val resolution = try {
                    resolve(candidate)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    PlaybackRouteResolution.failure(
                        PlaybackRouteFailureKind.NETWORK_FAILURE,
                        error.message?.take(160),
                    )
                }
                val payload = resolution.payload
                if (payload != null) {
                    health.recordSuccess(candidate.providerId)
                    attempts += PlaybackRouteAttempt(
                        providerId = candidate.providerId,
                        trackId = candidate.source.trackId,
                        attemptNumber = attemptNumber,
                        succeeded = true,
                    )
                    return PlaybackRouteResult(
                        payload = payload,
                        selected = candidate,
                        attempts = attempts,
                        exclusions = plan.exclusions,
                    )
                }
                val failure = resolution.failureKind ?: PlaybackRouteFailureKind.UNAVAILABLE
                lastFailure = failure
                attempts += PlaybackRouteAttempt(
                    providerId = candidate.providerId,
                    trackId = candidate.source.trackId,
                    outcome = failure,
                    attemptNumber = attemptNumber,
                    message = resolution.message?.take(160),
                )
                if (failure == PlaybackRouteFailureKind.ADDRESS_EXPIRED && attemptNumber < maxAttemptsPerCandidate) {
                    attemptNumber += 1
                    continue
                }
                health.recordFailure(candidate.providerId, failure)
                break
            }
        }
        return PlaybackRouteResult(
            attempts = attempts,
            exclusions = plan.exclusions,
            failureMessage = when (lastFailure) {
                PlaybackRouteFailureKind.NO_RESOLVER -> "没有可播放的歌曲版本"
                PlaybackRouteFailureKind.RIGHTS_REJECTED -> "该版本暂未获得播放授权"
                else -> "当前版本暂时无法播放，请稍后重试"
            },
        )
    }

    private fun exclusionReason(
        routeCandidate: PlaybackRouteCandidate,
        request: PlaybackRouteRequest,
    ): PlaybackRouteFailureKind? {
        val candidate = routeCandidate.candidate
        if (candidate.trustTier == SourceTrustTier.EXTERNAL_LINK_ONLY) return PlaybackRouteFailureKind.CAPABILITY_MISSING
        if (request.enabledProviderIds != null && candidate.providerId !in request.enabledProviderIds &&
            candidate.trustTier != SourceTrustTier.LOCAL_USER_SELECTED &&
            !routeCandidate.isUserSelectedLocal
        ) {
            return PlaybackRouteFailureKind.SOURCE_DISABLED
        }
        val match = RecordingIdentityMatcher.compare(request.target, RecordingIdentityMatcher.identityOf(candidate))
        // K6.24-D：完整曲目/试听拦截优先于版本与时长相似度判定，
        // 确保 20s 短试听片段明确归类为 PREVIEW_NOT_FULL_TRACK，而非笼统的 VERSION_MISMATCH。
        if (!candidate.isFullTrack) return PlaybackRouteFailureKind.PREVIEW_NOT_FULL_TRACK
        if (match.status != RecordingMatchStatus.SAME_RECORDING &&
            match.status != RecordingMatchStatus.LIKELY_SAME_RECORDING
        ) {
            return PlaybackRouteFailureKind.VERSION_MISMATCH
        }
        val isLocal = routeCandidate.isUserSelectedLocal || candidate.trustTier == SourceTrustTier.LOCAL_USER_SELECTED
        if (!isLocal) {
            if (policy.enforceRights && !candidate.rights.isPlayAllowed) {
                return PlaybackRouteFailureKind.RIGHTS_REJECTED
            }
            if (policy.enforceCapabilities &&
                (!candidate.capability.canResolvePlayback || !candidate.capability.canProvideFullTrack)
            ) {
                return PlaybackRouteFailureKind.CAPABILITY_MISSING
            }
            if (candidate.capability.requiresLogin && !routeCandidate.loginSatisfied) {
                return PlaybackRouteFailureKind.LOGIN_REQUIRED
            }
            if (candidate.capability.requiresMembership && !routeCandidate.membershipSatisfied) {
                return PlaybackRouteFailureKind.MEMBERSHIP_REQUIRED
            }
            if (policy.enforceRegion &&
                (!routeCandidate.regionAllowed || !regionSupported(candidate.capability.regionAvailability))
            ) {
                return PlaybackRouteFailureKind.REGION_UNSUPPORTED
            }
        }
        if (!routeCandidate.addressValid || routeCandidate.isAddressExpired) return PlaybackRouteFailureKind.ADDRESS_EXPIRED
        if (policy.enforceHealth &&
            (candidate.capability.healthStatus == SourceHealthStatus.UNAVAILABLE || !health.isHealthy(candidate.providerId))
        ) {
            return PlaybackRouteFailureKind.SOURCE_UNHEALTHY
        }
        return null
    }

    private fun regionSupported(regions: Set<String>): Boolean =
        regions.isEmpty() || "GLOBAL" in regions || "CN" in regions

    private fun priorityRank(
        routeCandidate: PlaybackRouteCandidate,
        userPreferredKey: String?,
    ): Int {
        val candidate = routeCandidate.candidate
        if (userPreferredKey != null && "${candidate.providerId}:${candidate.source.trackId}" == userPreferredKey) return 0
        if (routeCandidate.isUserSelectedLocal || candidate.trustTier == SourceTrustTier.LOCAL_USER_SELECTED) return 1
        if (candidate.trustTier == SourceTrustTier.AUTHORIZED_ONLINE) return 2
        if (routeCandidate.isUserSelectedReplacement || candidate.trustTier == SourceTrustTier.USER_SELECTED_REPLACEMENT) return 3
        if (routeCandidate.isOfficialPartner || candidate.trustTier == SourceTrustTier.OFFICIAL_PARTNER) return 4
        return 5
    }
}
