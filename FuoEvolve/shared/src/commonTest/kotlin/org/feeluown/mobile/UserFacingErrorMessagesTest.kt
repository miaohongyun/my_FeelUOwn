package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** K6.15-G：用户提示必须脱敏、可行动，不泄露异常类名、URL 或内部路径。 */
class UserFacingErrorMessagesTest {

    @Test
    fun mapsTimeoutAndNetworkFailuresToActionableChineseText() {
        assertEquals("请求超时，请检查网络后重试", IllegalStateException("timeout").toUserFacingMessage("搜索失败"))
        assertEquals(
            "网络连接失败，请检查网络后重试",
            IllegalStateException("failed to connect to http://internal.example.com/secret").toUserFacingMessage("搜索失败"),
        )
    }

    @Test
    fun mapsHttpStatusWithoutExposingUrlOrToken() {
        assertEquals("登录状态已失效，请重新登录后再试", IllegalStateException("HTTP 401 token=abc").toUserFacingMessage("操作失败"))
        assertEquals("当前内容暂时无法访问", IllegalStateException("HTTP 403").toUserFacingMessage("操作失败"))
        assertEquals("没有找到可播放的音频资源", IllegalStateException("HTTP 404").toUserFacingMessage("操作失败"))
        assertEquals("请求过于频繁，请稍后重试", IllegalStateException("HTTP 429").toUserFacingMessage("操作失败"))
    }

    @Test
    fun followsCauseChainAndKeepsFallbackForUnknownFailures() {
        val wrapped = IllegalStateException("wrapper").initCause(IllegalStateException("timeout"))
        assertEquals("请求超时，请检查网络后重试", wrapped.toUserFacingMessage("操作失败"))

        val text = IllegalArgumentException(
            "java.lang.IllegalStateException: /storage/emulated/0/secret.mp3",
        ).toUserFacingMessage("操作失败，请稍后重试")
        assertEquals("操作失败，请稍后重试", text)
        assertFalse(text.contains("secret.mp3"))
        assertFalse(text.contains("IllegalStateException"))
    }

    @Test
    fun businessChineseMessageIsNotMistakenForTechnicalLeak() {
        val text = IllegalStateException("登录已失效").toUserFacingMessage("操作失败")
        assertEquals("登录状态已失效，请重新登录后再试", text)
        assertTrue(text.isNotBlank())
    }
}
