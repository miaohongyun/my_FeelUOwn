package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/** 播放候选来源；UI/报告必须区分原曲、用户已选替换和跨来源搜索。 */
enum class PlaybackCandidateOrigin {
    ORIGINAL,
    USER_SELECTED_REPLACEMENT,
    PROVIDER_SEARCH,
    ;

    val strategyLabel: String
        get() = when (this) {
            ORIGINAL -> "original"
            USER_SELECTED_REPLACEMENT -> "user_selected"
            PROVIDER_SEARCH -> "cross_provider_failover"
        }
}

/** 一个可尝试解析的播放候选；[score] 只在搜索候选上有意义。 */
data class PlaybackCandidate(
    val track: MusicTrack,
    val origin: PlaybackCandidateOrigin,
    val score: Double = 1.0,
) {
    val providerId: String
        get() = track.playbackProviderId()
}

enum class PlaybackFailoverAttemptOutcome {
    RESOLVED,
    NO_PAYLOAD,
    EXCEPTION,
    SKIPPED_HEALTH,
    SKIPPED_DUPLICATE,
    SEARCH_FAILED,
}

/** 不记原始异常文本，避免把带签名的 URL 或凭据带进日志/UI。 */
data class PlaybackFailoverAttempt(
    val candidateId: String,
    val providerId: String,
    val origin: PlaybackCandidateOrigin,
    val outcome: PlaybackFailoverAttemptOutcome,
)

data class PlaybackFailoverResult(
    val payload: PlaybackPayload,
    val candidate: PlaybackCandidate,
    val attempts: List<PlaybackFailoverAttempt>,
)

/** 所有候选都失败时抛出，保留真实尝试链而不伪造播放地址。 */
class CrossProviderPlaybackFailure(
    val attempts: List<PlaybackFailoverAttempt>,
    cause: Throwable? = null,
) : IllegalStateException(
    // K6.16-E：异常文案绝不拼接 cause.message，避免带签名的播放 URL、Cookie 或 token 外泄。
    buildString {
        append("播放候选全部失败：")
        append(attempts.joinToString { "${it.providerId}/${it.outcome.name}" })
    },
    cause,
)

/**
 * 跨 Provider 播放候选与有限故障切换。
 *
 * 约束：
 * - 原曲第一优先（用户已有替换可显式前置）；只有解析失败才触发跨来源搜索；
 * - 搜索候选沿用智能替换的标题/艺术家/时长与版本门禁，不能只凭标题同名切换；
 * - 健康状态为 COOLDOWN/UNAVAILABLE 的来源直接跳过；
 * - 用户主动停止/协程取消会原样抛出，不会被切换逻辑吞掉；
 * - 候选数有上限，不会无限切换。
 */
class CrossProviderPlaybackFailover(
    private val health: ProviderHealthTracker,
    private val resolve: suspend (MusicTrack) -> PlaybackPayload?,
    private val search: suspend (keyword: String, providerId: String) -> List<MusicTrack>,
    private val maxCandidates: Int = PLAYBACK_MAX_CANDIDATES,
    /** K6.25-C：单候选解析超时上限，避免无超时顺序 await 拖死起播。 */
    private val perCandidateTimeoutMs: Long = 6_000L,
) {

    /**
     * 按优先级尝试播放候选。
     *
     * [allowProviderSearch] 关闭时只尝试原曲与已保存的替换，尊重用户“跳过不可用歌曲”的设置。
     */
    suspend fun resolveWithCandidates(
        original: MusicTrack,
        preferredTracks: List<MusicTrack> = emptyList(),
        providerIds: Collection<String>,
        minScore: Double,
        allowProviderSearch: Boolean = true,
        preferPreferredTracks: Boolean = false,
        /** K6.14：统一路由已规划好的搜索候选；非空时不再重复搜索。 */
        preRankedCandidates: List<PlaybackCandidate> = emptyList(),
        /** K6.24-E：同曲换线已失败的后端键与候选 track.id，绝不重复选回。 */
        excludedBackendKeys: Set<String> = emptySet(),
        excludedCandidateTrackIds: Set<String> = emptySet(),
        resolveOverride: (suspend (MusicTrack, Set<String>) -> PlaybackPayload?)? = null,
    ): PlaybackFailoverResult {
        val attempts = mutableListOf<PlaybackFailoverAttempt>()
        val seen = HashSet<String>()
        var lastFailure: Throwable? = null

        suspend fun tryCandidates(candidates: List<PlaybackCandidate>): PlaybackFailoverResult? {
            for (candidate in candidates) {
                if (candidate.track.id in excludedCandidateTrackIds) {
                    attempts += PlaybackFailoverAttempt(
                        candidate.track.id, candidate.providerId, candidate.origin,
                        PlaybackFailoverAttemptOutcome.SKIPPED_DUPLICATE,
                    )
                    continue
                }
                if (!seen.add(candidate.track.id)) {
                    attempts += PlaybackFailoverAttempt(
                        candidate.track.id, candidate.providerId, candidate.origin,
                        PlaybackFailoverAttemptOutcome.SKIPPED_DUPLICATE,
                    )
                    continue
                }
                if (!health.isUsable(candidate.providerId)) {
                    attempts += PlaybackFailoverAttempt(
                        candidate.track.id, candidate.providerId, candidate.origin,
                        PlaybackFailoverAttemptOutcome.SKIPPED_HEALTH,
                    )
                    continue
                }
                var attemptFailure: Throwable? = null
                val payload = try {
                    val resolveOne: suspend () -> PlaybackPayload? = {
                        if (resolveOverride != null) {
                            resolveOverride.invoke(candidate.track, excludedBackendKeys)
                        } else {
                            resolve(candidate.track)
                        }
                    }
                    // K6.25-C：每候选有界超时；<=0 时保持旧行为（供确定性虚拟时钟测试）。
                    if (perCandidateTimeoutMs > 0L) {
                        withTimeoutOrNull(perCandidateTimeoutMs) { resolveOne() }
                            ?: throw IllegalStateException("candidate resolve timed out")
                    } else {
                        resolveOne()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    attemptFailure = error
                    lastFailure = error
                    null
                }
                if (payload != null) {
                    health.recordSuccess(candidate.providerId)
                    return PlaybackFailoverResult(
                        payload, candidate,
                        attempts + PlaybackFailoverAttempt(
                            candidate.track.id, candidate.providerId, candidate.origin,
                            PlaybackFailoverAttemptOutcome.RESOLVED,
                        ),
                    )
                }
                attempts += PlaybackFailoverAttempt(
                    candidate.track.id, candidate.providerId, candidate.origin,
                    if (attemptFailure == null) PlaybackFailoverAttemptOutcome.NO_PAYLOAD
                    else PlaybackFailoverAttemptOutcome.EXCEPTION,
                )
                // K6.25-C：超时/异常属于源故障，可触发冷却；无 payload 返回属于内容不可用，不冷却。
                health.recordFailure(
                    candidate.providerId,
                    if (attemptFailure == null) ProviderFailureKind.ContentUnavailable else ProviderFailureKind.Network,
                )
            }
            return null
        }

        val primary = buildPrimaryCandidates(original, preferredTracks, preferPreferredTracks)
        tryCandidates(primary)?.let { return it }
        // K6.16-E：本地文件与已下载文件不能被自动替换为在线曲目，即使调用方允许跨来源搜索。
        val isLocalOrDownloaded = original.sourceType != TrackSourceType.Provider
        if (!allowProviderSearch || isLocalOrDownloaded) throw CrossProviderPlaybackFailure(attempts, lastFailure)

        val remaining = maxCandidates.coerceAtLeast(1) - primary.size
        if (remaining <= 0) throw CrossProviderPlaybackFailure(attempts, lastFailure)
        val searched = if (preRankedCandidates.isNotEmpty()) {
            preRankedCandidates
                .filter { candidate ->
                    candidate.track.id != original.id &&
                        candidate.track.sourceType == TrackSourceType.Provider &&
                        !isPreviewLike(original, candidate.track) &&
                        isReplacementCompatible(original, candidate.track)
                }
                .take(remaining)
        } else {
            buildSearchCandidates(
                original = original,
                providerIds = health.usableProviderIds(providerIds),
                minScore = minScore,
                attempts = attempts,
            ).take(remaining)
        }
        tryCandidates(searched)?.let { return it }
        throw CrossProviderPlaybackFailure(attempts, lastFailure)
    }

    private fun buildPrimaryCandidates(
        original: MusicTrack,
        preferredTracks: List<MusicTrack>,
        preferPreferredTracks: Boolean,
    ): List<PlaybackCandidate> {
        val primary = if (preferPreferredTracks) {
            preferredTracks.map { PlaybackCandidate(it, PlaybackCandidateOrigin.USER_SELECTED_REPLACEMENT) } +
                PlaybackCandidate(original, PlaybackCandidateOrigin.ORIGINAL)
        } else {
            listOf(PlaybackCandidate(original, PlaybackCandidateOrigin.ORIGINAL)) +
                preferredTracks.map { PlaybackCandidate(it, PlaybackCandidateOrigin.USER_SELECTED_REPLACEMENT) }
        }
        val seen = HashSet<String>()
        return primary.filter { seen.add(it.track.id) }
            .filter { it.providerId.isNotBlank() }
            .take(maxCandidates.coerceAtLeast(1))
    }

    /**
     * K6.24-D：跨源候选发现改为有界并发（最多 [maxCandidates] 个来源同时搜），
     * 仅在对原曲解析失败后才调用（原曲播放零串行预搜）；单源异常只记 SEARCH_FAILED，
     * 不吞 CancellationException。并发完成后的列表保持输入来源顺序，打分排序稳定可复现。
     */
    private suspend fun buildSearchCandidates(
        original: MusicTrack,
        providerIds: List<String>,
        minScore: Double,
        attempts: MutableList<PlaybackFailoverAttempt>,
    ): List<PlaybackCandidate> = supervisorScope {
        val keyword = "${original.title} ${original.artists}".trim()
        val concurrencyLimit = maxCandidates.coerceAtLeast(1)
        val distinctProviders = providerIds
            .distinct()
            .filter { it != original.playbackProviderId() }
            .take(concurrencyLimit)
        data class SourceSearch(val hits: List<MusicTrack>, val failed: Boolean)
        val results = distinctProviders.map { providerId ->
            async {
                try {
                    SourceSearch(search(keyword, providerId), failed = false)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    SourceSearch(emptyList(), failed = true)
                }
            }
        }.map { it.await() }

        val searched = mutableListOf<MusicTrack>()
        results.forEachIndexed { index, result ->
            val providerId = distinctProviders[index]
            if (result.failed) {
                attempts += PlaybackFailoverAttempt(
                    providerId, providerId, PlaybackCandidateOrigin.PROVIDER_SEARCH,
                    PlaybackFailoverAttemptOutcome.SEARCH_FAILED,
                )
            }
            result.hits.filter { candidate ->
                candidate.id != original.id &&
                    candidate.sourceType == TrackSourceType.Provider &&
                    !isPreviewLike(original, candidate) &&
                    isReplacementCompatible(original, candidate)
            }.forEach { searched += it }
        }
        sortReplacementScoreTies(
            origin = original,
            ranked = rankReplacementCandidates(
                candidates = searched,
                minScore = minScore,
                scoreOf = { candidate -> replacementScore(original, candidate) },
            ),
        ).map { PlaybackCandidate(it.track, PlaybackCandidateOrigin.PROVIDER_SEARCH, it.score) }
            // K6.25-C：主聚合（带多平台后端池）排在原生纯匿名网易/QQ 之前，
            // 避免有界候选名额被匿名 VIP 必然失败的曲目占满。
            .sortedBy { candidateOrderBucket(it.track.source) }
    }

    private fun candidateOrderBucket(source: String): Int = when (source) {
        PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID -> 0
        "netease", "qqmusic" -> 2
        "bilibili" -> 3
        else -> 1
    }
}

private const val PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID = "stellarwave-aggregate"

/**
 * K6.16-E：把明显偏短的试听候选保守排除。
 *
 * 只在双方都有可靠时长时判定：候选时长不足原曲 60% 且至少短 20 秒，
 * 视为试听/片段而非完整曲目，不允许作为故障切换目标。
 */
private fun isPreviewLike(origin: MusicTrack, candidate: MusicTrack): Boolean {
    val originDuration = origin.durationMs ?: return false
    val candidateDuration = candidate.durationMs ?: return false
    if (originDuration <= 0 || candidateDuration <= 0) return false
    return candidateDuration < originDuration * 0.6 && originDuration - candidateDuration > 20_000L
}

/** 从统一 Track 的 source / providerId 中取稳定 Provider 身份，不依赖展示名。 */
internal fun MusicTrack.playbackProviderId(): String =
    source.takeIf { it.isNotBlank() }
        ?: providerId?.substringBefore(':')?.takeIf { it.isNotBlank() && it != providerId }
        ?: id.substringBefore(':').takeIf { it.isNotBlank() && it != id }
        ?: ""
