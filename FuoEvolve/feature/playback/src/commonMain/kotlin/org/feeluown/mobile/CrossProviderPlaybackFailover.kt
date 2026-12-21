package org.feeluown.mobile

import kotlinx.coroutines.CancellationException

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
    buildString {
        append("播放候选全部失败：")
        append(attempts.joinToString { "${it.providerId}/${it.outcome.name}" })
        cause?.message?.takeIf { it.isNotBlank() }?.let { append("；").append(it.take(160)) }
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
    ): PlaybackFailoverResult {
        val attempts = mutableListOf<PlaybackFailoverAttempt>()
        val seen = HashSet<String>()
        var lastFailure: Throwable? = null

        suspend fun tryCandidates(candidates: List<PlaybackCandidate>): PlaybackFailoverResult? {
            for (candidate in candidates) {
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
                    resolve(candidate.track)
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
                health.recordFailure(candidate.providerId, ProviderFailureKind.ContentUnavailable)
            }
            return null
        }

        val primary = buildPrimaryCandidates(original, preferredTracks, preferPreferredTracks)
        tryCandidates(primary)?.let { return it }
        if (!allowProviderSearch) throw CrossProviderPlaybackFailure(attempts, lastFailure)

        val remaining = maxCandidates.coerceAtLeast(1) - primary.size
        if (remaining <= 0) throw CrossProviderPlaybackFailure(attempts, lastFailure)
        val searched = if (preRankedCandidates.isNotEmpty()) {
            preRankedCandidates
                .filter { candidate ->
                    candidate.track.id != original.id && isReplacementCompatible(original, candidate.track)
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

    private suspend fun buildSearchCandidates(
        original: MusicTrack,
        providerIds: List<String>,
        minScore: Double,
        attempts: MutableList<PlaybackFailoverAttempt>,
    ): List<PlaybackCandidate> {
        val keyword = "${original.title} ${original.artists}".trim()
        val searched = mutableListOf<MusicTrack>()
        providerIds.forEach { providerId ->
            if (providerId == original.playbackProviderId()) return@forEach
            val found = try {
                search(keyword, providerId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                attempts += PlaybackFailoverAttempt(
                    providerId, providerId, PlaybackCandidateOrigin.PROVIDER_SEARCH,
                    PlaybackFailoverAttemptOutcome.SEARCH_FAILED,
                )
                return@forEach
            }
            searched += found.filter { candidate ->
                candidate.id != original.id && isReplacementCompatible(original, candidate)
            }
        }
        return sortReplacementScoreTies(
            origin = original,
            ranked = rankReplacementCandidates(
                candidates = searched,
                minScore = minScore,
                scoreOf = { candidate -> replacementScore(original, candidate) },
            ),
        ).map { PlaybackCandidate(it.track, PlaybackCandidateOrigin.PROVIDER_SEARCH, it.score) }
    }
}

/** 从统一 Track 的 source / providerId 中取稳定 Provider 身份，不依赖展示名。 */
internal fun MusicTrack.playbackProviderId(): String =
    source.takeIf { it.isNotBlank() }
        ?: providerId?.substringBefore(':')?.takeIf { it.isNotBlank() && it != providerId }
        ?: id.substringBefore(':').takeIf { it.isNotBlank() && it != id }
        ?: ""
