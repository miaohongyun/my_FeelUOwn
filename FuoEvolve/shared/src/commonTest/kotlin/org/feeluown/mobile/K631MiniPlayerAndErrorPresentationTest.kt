package org.feeluown.mobile

import org.feeluown.mobile.core.model.TrackRef
import org.feeluown.mobile.playback.api.PlaybackSessionState
import org.feeluown.mobile.playback.api.PlaybackSessionStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** K6.31 UX P0-2/P0-3/P1-2：MiniPlayer 状态文案分档与播放失败错误消息脱敏转译纯函数测试。 */
class K631MiniPlayerAndErrorPresentationTest {

    private val trackRef = TrackRef(
        id = "t1",
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = "netease",
    )

    @Test
    fun loadingSubtitleHasTwoStagesAndSlowComfortLine() {
        val initial = PlaybackSessionState(status = PlaybackSessionStatus.Loading, currentTrack = trackRef)
        assertEquals("正在匹配最佳音源…", miniPlayerSpecialStatusText(initial, loadingSlow = false))

        val buffered = initial.copy(bufferedMs = 512L)
        assertEquals("正在连接音源…", miniPlayerSpecialStatusText(buffered, loadingSlow = false))

        assertEquals("还在尝试其他音源，请稍候…", miniPlayerSpecialStatusText(initial, loadingSlow = true))
        assertEquals("还在尝试其他音源，请稍候…", miniPlayerSpecialStatusText(buffered, loadingSlow = true))
    }

    @Test
    fun errorSubtitleUsesMessageOrSafeFallbackAndOtherStatesReturnNull() {
        val withMsg = PlaybackSessionState(
            status = PlaybackSessionStatus.Error,
            currentTrack = trackRef,
            errorMessage = "没有找到可播放的音频资源",
        )
        assertEquals("没有找到可播放的音频资源", miniPlayerSpecialStatusText(withMsg, loadingSlow = false))

        val blankMsg = withMsg.copy(errorMessage = "  ")
        assertEquals("这首歌暂时无法播放，请重试或换一首", miniPlayerSpecialStatusText(blankMsg, loadingSlow = false))

        assertNull(miniPlayerSpecialStatusText(PlaybackSessionState(status = PlaybackSessionStatus.Playing), false))
        assertNull(miniPlayerSpecialStatusText(PlaybackSessionState(status = PlaybackSessionStatus.Idle), false))
        assertNull(miniPlayerSpecialStatusText(PlaybackSessionState(status = PlaybackSessionStatus.Paused), false))
    }

    @Test
    fun errorMessageTranslationMapsKnownErrorsAndPreservesCleanChinese() {
        val fallback = "这首歌暂时无法播放，请重试或切换音源"
        assertEquals("没有找到可播放的音频资源", userFacingPlaybackErrorMessage("HTTP 404", fallback))
        assertEquals("请求超时，请检查网络后重试", userFacingPlaybackErrorMessage("timeout after 3000ms", fallback))
        assertEquals("资源解析失败", userFacingPlaybackErrorMessage("资源解析失败", fallback))
        assertNull(userFacingPlaybackErrorMessage(null, fallback))
        assertNull(userFacingPlaybackErrorMessage("  ", fallback))
    }

    @Test
    fun errorMessageTranslationNeverLeaksUrlsStackOrClassNames() {
        val fallback = "这首歌暂时无法播放，请重试或切换音源"
        val leaked = userFacingPlaybackErrorMessage(
            "java.lang.IllegalStateException: failed at https://internal.example.com/song?token=abc",
            fallback,
        )
        assertEquals(fallback, leaked, "未识别语义的带 URL 技术串必须回落安全 fallback，不外泄")
        assertEquals(
            "网络连接失败，请检查网络后重试",
            userFacingPlaybackErrorMessage("failed to connect to https://internal.example.com", fallback),
        )
        assertEquals(
            fallback,
            userFacingPlaybackErrorMessage("java.lang.IllegalStateException: /storage/emulated/0/s.mp3", fallback),
        )
    }

    @Test
    fun errorMessageTranslationRedactsContentUriAndAuthParameters() {
        // K6.31 F-4：content:// / file:// 本地 URI 与 auth= / secret= / password= 等敏感参数同样不得泄露。
        val fallback = "这首歌暂时无法播放，请重试或切换音源"
        val withContentUri = userFacingPlaybackErrorMessage("读取失败 content://media/external/audio/123", fallback)
        assertEquals(fallback, withContentUri, "带 content:// 的技术串必须回落安全文案")
        assertFalse((withContentUri ?: "").contains("content://"))

        val withAuth = userFacingPlaybackErrorMessage("音源地址失效 auth=abc123", fallback)
        assertEquals(fallback, withAuth, "带 auth= 参数的串必须回落安全文案")
        assertFalse((withAuth ?: "").contains("auth=abc123"))

        val withFileUri = userFacingPlaybackErrorMessage("本地文件读取失败 file:///sdcard/a.mp3", fallback)
        assertEquals(fallback, withFileUri, "带 file:// 的串必须回落安全文案")
    }
}
