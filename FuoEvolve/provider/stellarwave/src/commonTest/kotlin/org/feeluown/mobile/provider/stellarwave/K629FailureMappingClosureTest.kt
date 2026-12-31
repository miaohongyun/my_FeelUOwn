package org.feeluown.mobile.provider.stellarwave

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.feeluown.mobile.PlaybackSourceFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionFailure

/**
 * K6.29-A1 失败映射闭环单测（上半段）：
 * 聚合失败结构化类别 → PlaybackSourceResolveException.reasonKind。
 *
 * 配合 feature:playback 的 `toPlaybackErrorKind()` 断言与 androidApp 的
 * `NextTrackRecoveryPolicy` 断言，构成
 * AggregateFailureKind.EmptyResult → NO_SOURCE → 自动推进下一首 的完整闭环。
 */
class K629FailureMappingClosureTest {

    private fun failure(
        kind: AggregateFailureKind,
        message: String = "全部后端返回空候选",
    ): AggregateResolutionFailure = AggregateResolutionFailure(
        sourceId = "stellarwave-aggregate",
        platform = AggregatePlatform.Netease,
        songId = "123456",
        requestedQuality = "standard",
        failureKind = kind,
        message = message,
        attempts = emptyList(),
    )

    @Test
    fun `EmptyResult全败映射为NO_SOURCE结构化异常`() {
        val error = failure(AggregateFailureKind.EmptyResult).toPlaybackSourceResolveException()
        assertEquals(PlaybackSourceFailureKind.NO_SOURCE, error.reasonKind)
        assertEquals("没有可播放的来源", error.message)
        assertNull(error.retryAfterMs)
    }

    @Test
    fun `Timeout与Network映射为SOURCE_TRANSIENT而非NO_SOURCE`() {
        val timeout = failure(AggregateFailureKind.Timeout).toPlaybackSourceResolveException()
        val network = failure(AggregateFailureKind.Network, "冷却中，约 8 秒后重试").toPlaybackSourceResolveException()
        assertEquals(PlaybackSourceFailureKind.SOURCE_TRANSIENT, timeout.reasonKind)
        assertEquals(PlaybackSourceFailureKind.SOURCE_TRANSIENT, network.reasonKind)
        assertEquals(8_000L, network.retryAfterMs)
    }

    @Test
    fun `RateLimited映射RATE_LIMITED且文案无指责口吻`() {
        val error = failure(AggregateFailureKind.RateLimited, "上游限流").toPlaybackSourceResolveException()
        assertEquals(PlaybackSourceFailureKind.RATE_LIMITED, error.reasonKind)
        assertEquals("当前线路请求较忙，稍后自动重试或切下一首", error.message)
    }

    @Test
    fun `用户关闭来源提示映射USER_DISABLED_SOURCE不误判NO_SOURCE`() {
        val error = failure(AggregateFailureKind.UnsupportedPlatform, "用户已关闭该聚合来源")
            .toPlaybackSourceResolveException()
        assertEquals(PlaybackSourceFailureKind.USER_DISABLED_SOURCE, error.reasonKind)
        assertEquals("已关闭该音乐来源，请先在设置中开启", error.message)
    }
}
