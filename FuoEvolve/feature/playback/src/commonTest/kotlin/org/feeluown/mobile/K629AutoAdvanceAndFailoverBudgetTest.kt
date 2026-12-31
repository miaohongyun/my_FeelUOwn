package org.feeluown.mobile

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.29-A5：结构化来源失败分类、自动推进策略与单一总预算 + 前 2 并发竞速 + 严格身份门禁。
 *
 * 全部驱动真实生产类（toPlaybackErrorKind / decideSameTrackSwitch / CrossProviderPlaybackFailover），
 * 使用 runTest 虚拟时钟，不访问真实网络。
 */
class K629AutoAdvanceAndFailoverBudgetTest {

    @Test
    fun `聚合Timeout与Network结构化失败不塌缩为NO_SOURCE且允许同曲换线`() {
        val timeout = PlaybackSourceResolveException(
            PlaybackSourceFailureKind.SOURCE_TRANSIENT,
            retryAfterMs = 8_000L,
            message = "当前线路暂时不可用",
        )
        val network = PlaybackSourceResolveException(
            PlaybackSourceFailureKind.SOURCE_TRANSIENT,
            message = "当前线路暂时不可用",
        )
        val wrapped = CrossProviderPlaybackFailure(
            attempts = listOf(
                PlaybackFailoverAttempt("t1", "p1", PlaybackCandidateOrigin.ORIGINAL, PlaybackFailoverAttemptOutcome.EXCEPTION),
            ),
            cause = timeout,
        )
        assertEquals(PlaybackErrorKind.TIMEOUT, timeout.toPlaybackErrorKind())
        assertEquals(PlaybackErrorKind.TIMEOUT, network.toPlaybackErrorKind())
        assertEquals(PlaybackErrorKind.TIMEOUT, wrapped.toPlaybackErrorKind())
        assertTrue(wrapped.toPlaybackErrorKind().prefersSameTrackSwitch())
        assertEquals(
            SameTrackSwitchAction.RETRY_SAME_TRACK,
            decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.SmartReplace,
                    errorKind = wrapped.toPlaybackErrorKind(),
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = false,
                    activeTrackId = "t1",
                    failedTrackId = "t1",
                ),
            ),
        )
    }

    @Test
    fun `全池明确无源映射NO_SOURCE且不进入同曲空转`() {
        val noSource = PlaybackSourceResolveException(
            PlaybackSourceFailureKind.NO_SOURCE,
            message = "没有可播放的来源",
        )
        assertEquals(PlaybackErrorKind.NO_SOURCE, noSource.toPlaybackErrorKind())
        assertFalse(noSource.toPlaybackErrorKind().prefersSameTrackSwitch())
        assertEquals(
            SameTrackSwitchAction.ADVANCE_QUEUE,
            decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.SmartReplace,
                    errorKind = PlaybackErrorKind.NO_SOURCE,
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = false,
                    activeTrackId = "t1",
                    failedTrackId = "t1",
                ),
            ),
        )
    }

    @Test
    fun `全局限流不映射NO_SOURCE且SmartReplace下直接推进队列`() {
        val rateLimited = PlaybackSourceResolveException(
            PlaybackSourceFailureKind.RATE_LIMITED,
            retryAfterMs = 12_000L,
            message = "当前线路请求较忙，稍后自动重试或切下一首",
        )
        assertEquals(PlaybackErrorKind.RATE_LIMITED, rateLimited.toPlaybackErrorKind())
        assertFalse(rateLimited.toPlaybackErrorKind().prefersSameTrackSwitch())
        assertEquals(
            SameTrackSwitchAction.ADVANCE_QUEUE,
            decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.SmartReplace,
                    errorKind = PlaybackErrorKind.RATE_LIMITED,
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = false,
                    activeTrackId = "t1",
                    failedTrackId = "t1",
                ),
            ),
        )
        assertEquals(
            SameTrackSwitchAction.HOLD_ERROR,
            decideSameTrackSwitch(
                SameTrackSwitchDecisionInput(
                    policy = UnavailablePlaybackPolicy.SmartReplace,
                    errorKind = PlaybackErrorKind.RATE_LIMITED,
                    alreadyRetriedCount = 0,
                    isLocalOrDownloaded = false,
                    activeTrackId = "t1",
                    failedTrackId = "t1",
                    isRepeatSingle = true,
                ),
            ),
        )
    }

    @Test
    fun `用户关闭聚合源失败直接抛出结构化异常不偷偷跨源重开`() = runTest {
        val userDisabled = PlaybackSourceResolveException(
            PlaybackSourceFailureKind.USER_DISABLED_SOURCE,
            message = "已关闭该音乐来源，请先在设置中开启",
        )
        var searched = false
        val failover = CrossProviderPlaybackFailover(
            health = ProviderHealthTracker(),
            resolve = { throw userDisabled },
            search = { _, _ ->
                searched = true
                listOf(track("other", "晴天", "周杰伦", 269_000L))
            },
        )
        val error = assertFailsWith<PlaybackSourceResolveException> {
            failover.resolveWithCandidates(
                original = track("stellarwave-aggregate", "晴天", "周杰伦", 269_000L),
                providerIds = listOf("stellarwave-aggregate", "other"),
                minScore = 0.5,
            )
        }
        assertEquals(PlaybackSourceFailureKind.USER_DISABLED_SOURCE, error.reasonKind)
        assertFalse(searched, "用户主动关源后不得触发跨源搜索偷偷重开")
    }

    @Test
    fun `总预算封顶且搜索候选并发最多2个不串行累加`() = runTest {
        val original = track("p0", "晴天", "周杰伦", 269_000L)
        val fakeSearchResults = (1..6).map { idx ->
            track("p$idx", "晴天", "周杰伦", 269_000L, id = "p$idx:cand")
        }
        val inFlightLock = Mutex()
        var inFlight = 0
        var maxInFlight = 0
        val failover = CrossProviderPlaybackFailover(
            health = ProviderHealthTracker(),
            resolve = { candidate ->
                inFlightLock.withLock {
                    inFlight += 1
                    maxInFlight = maxOf(maxInFlight, inFlight)
                }
                // 每个候选都是慢失败（6s），旧串行实现 4 个候选会累加到 >=24s。
                delay(6_000L)
                inFlightLock.withLock { inFlight -= 1 }
                throw PlaybackSourceResolveException(
                    PlaybackSourceFailureKind.SOURCE_TRANSIENT,
                    message = "当前线路暂时不可用",
                )
            },
            search = { _, _ -> fakeSearchResults },
            perCandidateTimeoutMs = 8_500L,
            overallBudgetMs = 9_000L,
        )
        val start = testScheduler.currentTime
        val failure = assertFailsWith<CrossProviderPlaybackFailure> {
            failover.resolveWithCandidates(
                original = original,
                providerIds = (1..6).map { "p$it" },
                minScore = 0.5,
            )
        }
        val elapsed = testScheduler.currentTime - start
        assertTrue(elapsed <= 9_000L, "单首解析总耗时 $elapsed ms 必须 <= 9000ms 预算")
        assertTrue(maxInFlight <= 2, "跨源搜索候选同时在飞峰值 $maxInFlight 必须 <= 2")
        assertTrue(failure.overallBudgetExceeded, "预算耗尽必须保留结构化标记")
        assertEquals(PlaybackErrorKind.TIMEOUT, failure.toPlaybackErrorKind())
    }

    @Test
    fun `跨源替换绝不选翻唱DJ版或错标题的更快候选`() = runTest {
        val original = track("p0", "晴天", "周杰伦", 269_000L)
        val studio = track("p1", "晴天", "周杰伦", 269_000L, id = "p1:studio")
        val cover = track("p2", "晴天 (翻唱)", "其他歌手", 269_000L, id = "p2:cover")
        val dj = track("p3", "晴天 (DJ 阿若版)", "周杰伦", 269_000L, id = "p3:dj")
        val wrongTitle = track("p4", "腻味", "周杰伦", 269_000L, id = "p4:wrong")
        val hits = listOf(cover, dj, wrongTitle, studio)
        val failover = CrossProviderPlaybackFailover(
            health = ProviderHealthTracker(),
            resolve = { candidate ->
                if (candidate.id == original.id) {
                    null
                } else {
                    // 变体/错歌故意更快（50ms）返回 URL，只有原唱录音室版稍慢（120ms）。
                    delay(if (candidate.id == studio.id) 120L else 50L)
                    candidate.payload()
                }
            },
            search = { _, _ -> hits },
        )
        val result = failover.resolveWithCandidates(
            original = original,
            providerIds = (1..4).map { "p$it" },
            minScore = 0.5,
        )
        assertEquals(studio.id, result.candidate.track.id, "必须选中原唱录音室版而非更快的变体/错歌")
    }

    @Test
    fun `AUTO_NEXT超时在SmartReplace下直接推进而单曲循环保持不动`() {
        val base = SameTrackSwitchDecisionInput(
            policy = UnavailablePlaybackPolicy.SmartReplace,
            errorKind = PlaybackErrorKind.TIMEOUT,
            alreadyRetriedCount = 0,
            isLocalOrDownloaded = false,
            activeTrackId = "t1",
            failedTrackId = "t1",
        )
        assertEquals(
            SameTrackSwitchAction.ADVANCE_QUEUE,
            decideSameTrackSwitch(base.copy(isAutoAdvance = true)),
        )
        assertEquals(
            SameTrackSwitchAction.RETRY_SAME_TRACK,
            decideSameTrackSwitch(base.copy(isAutoAdvance = false)),
        )
        assertEquals(
            SameTrackSwitchAction.HOLD_ERROR,
            decideSameTrackSwitch(base.copy(isAutoAdvance = true, isRepeatSingle = true)),
        )
    }

    @Test
    fun `总预算超时且无异常记录归NO_SOURCE而非TIMEOUT`() {
        val noPayloadTimeout = CrossProviderPlaybackFailure(
            attempts = listOf(
                PlaybackFailoverAttempt("t1", "p1", PlaybackCandidateOrigin.ORIGINAL, PlaybackFailoverAttemptOutcome.NO_PAYLOAD),
            ),
            overallBudgetExceeded = true,
        )
        assertEquals(PlaybackErrorKind.NO_SOURCE, noPayloadTimeout.toPlaybackErrorKind())
        assertNotNull(noPayloadTimeout.attempts.firstOrNull())
    }

    private fun track(
        provider: String,
        title: String,
        artists: String,
        durationMs: Long?,
        id: String = "$provider:$title",
    ): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = "Album",
        source = provider,
        sourceType = TrackSourceType.Provider,
        durationMs = durationMs,
        providerId = id,
    )

    private fun MusicTrack.payload(): PlaybackPayload = PlaybackPayload(
        url = "https://media.test/${id}",
        title = title,
        artists = artists,
        album = album,
        source = source,
    )
}
