package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CastStatusModelsTest {
    @Test
    fun nineUserPerceivableSituationsHaveReadableTextAndCodes() {
        assertEquals("正在搜索设备", CastStage.SearchingDevices.label)
        assertEquals("已发现设备", CastStage.DeviceFound.label)
        assertEquals("正在连接", CastStage.Connecting.label)
        assertEquals("正在发送播放地址", CastStage.SendingPlayUrl.label)
        assertEquals("设备正在播放", CastStage.Playing.label)
        assertEquals("设备不支持该媒体", CastErrorCode.MEDIA_FORMAT_UNSUPPORTED.defaultMessage)
        assertEquals("地址不可访问", CastErrorCode.URI_UNREACHABLE.defaultMessage)
        assertEquals("网络连接失败", CastErrorCode.NETWORK_FAILED.defaultMessage)
        assertEquals("投屏设备已断开", CastErrorCode.DEVICE_DISCONNECTED.defaultMessage)
    }

    @Test
    fun httpStatusCodesMapToStructuredErrors() {
        assertEquals(CastErrorCode.URI_UNREACHABLE, CastErrorMapper.fromHttpStatus(404).code)
        assertEquals(CastErrorCode.URI_UNREACHABLE, CastErrorMapper.fromHttpStatus(403).code)
        assertEquals(CastErrorCode.MEDIA_FORMAT_UNSUPPORTED, CastErrorMapper.fromHttpStatus(415).code)
        assertEquals(CastErrorCode.NETWORK_FAILED, CastErrorMapper.fromHttpStatus(503).code)
    }

    @Test
    fun soapFaultAndTimeoutMapToExpectedCodes() {
        assertEquals(
            CastErrorCode.DISCOVERY_TIMEOUT,
            CastErrorMapper.fromException(RuntimeException("connect timeout"), CastErrorContext.Discovery).code,
        )
        assertEquals(
            CastErrorCode.URI_UNREACHABLE,
            CastErrorMapper.fromException(IllegalStateException("投屏设备返回 500 716 Resource not found"), CastErrorContext.PushUri).code,
        )
        assertEquals(
            CastErrorCode.MEDIA_FORMAT_UNSUPPORTED,
            CastErrorMapper.fromException(IllegalStateException("投屏设备返回 500 717 Illegal MIME type"), CastErrorContext.PushUri).code,
        )
        assertEquals(
            CastErrorCode.RENDERER_REJECTED,
            CastErrorMapper.fromException(IllegalStateException("投屏设备返回 500 701 Transition not allowed"), CastErrorContext.PushUri).code,
        )
        assertEquals(
            CastErrorCode.CONNECTION_FAILED,
            CastErrorMapper.fromException(RuntimeException("unclassified failure"), CastErrorContext.Connect).code,
        )
    }

    @Test
    fun sanitizeUrlKeepsOnlySchemeAndHostAndDropsQueryAndCredentials() {
        val sanitized = CastErrorMapper.sanitizeUrl(
            "https://user:password@cdn.example.com:8443/path/song.mp3?token=SECRET_TOKEN&vkey=SECRET_VKEY#frag",
        )
        assertEquals("https://cdn.example.com:8443", sanitized)
        assertFalse(sanitized.contains('?'))
        assertFalse(sanitized.contains("SECRET"))
        assertFalse(sanitized.contains("password"))
    }

    @Test
    fun errorAndStateSerializationNeverContainQueryTokenOrVkey() {
        val rawUrl = "https://upstream.example.com/a.mp3?token=TOP_SECRET_TOKEN&vkey=VKEY_SECRET_123"
        val error = CastErrorMapper.fromException(
            IllegalStateException("open failed for $rawUrl token=ALSO_SECRET"),
            CastErrorContext.PushUri,
        )
        val state = CastState(
            status = CastStatus.Error,
            stage = CastStage.Stopped,
            errorMessage = error.userMessage,
            error = error,
        )
        val combined = error.toJson() + "|" + error.toString() + "|" + state.toSafeJson()
        assertFalse(combined.contains("TOP_SECRET_TOKEN"))
        assertFalse(combined.contains("VKEY_SECRET_123"))
        assertFalse(combined.contains("ALSO_SECRET"))
        assertFalse(combined.contains("?"))
        assertNull(error.detail)
    }

    @Test
    fun redactSensitiveTextMasksBareCredentialsAndKeepsSafeText() {
        assertEquals("网络错误 token=[已隐藏]", CastErrorMapper.redactSensitiveText("网络错误 token=abc123"))
        assertEquals("网线没插", CastErrorMapper.redactSensitiveText("  网线没插  "))
        assertNull(CastErrorMapper.redactSensitiveText(""))
        assertEquals("设备不支持该媒体", CastState(status = CastStatus.Error, error = CastError(CastErrorCode.MEDIA_FORMAT_UNSUPPORTED)).userStatusText())
    }
}
