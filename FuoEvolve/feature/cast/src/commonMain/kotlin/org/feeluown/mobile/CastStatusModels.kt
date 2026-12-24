package org.feeluown.mobile

/**
 * 投屏过程的可追踪阶段，面向用户展示普通中文状态文案。
 */
enum class CastStage(val label: String) {
    /** 未在投屏。 */
    Idle("未投屏"),

    /** 正在局域网搜索 DLNA 设备。 */
    SearchingDevices("正在搜索设备"),

    /** 已发现可用设备。 */
    DeviceFound("已发现设备"),

    /** 正在建立与设备的控制连接。 */
    Connecting("正在连接"),

    /** 正在把播放地址发送给设备。 */
    SendingPlayUrl("正在发送播放地址"),

    /** 设备正在播放。 */
    Playing("设备正在播放"),

    /** 设备已暂停播放。 */
    Paused("已暂停播放"),

    /** 投屏已停止。 */
    Stopped("已停止投屏"),
}

/**
 * 投屏失败的结构化错误码。
 */
enum class CastErrorCode(val defaultMessage: String) {
    /** 目标设备本身不支持投屏。 */
    DEVICE_NOT_SUPPORTED("该设备不支持投屏"),

    /** 设备不支持该媒体。 */
    MEDIA_FORMAT_UNSUPPORTED("设备不支持该媒体"),

    /** 播放地址在电视上不可访问。 */
    URI_UNREACHABLE("地址不可访问"),

    /** 局域网或上游网络连接失败。 */
    NETWORK_FAILED("网络连接失败"),

    /** 投屏设备连接断开。 */
    DEVICE_DISCONNECTED("投屏设备已断开"),

    /** 设备搜索超时。 */
    DISCOVERY_TIMEOUT("搜索设备超时，请确认电视与手机在同一网络"),

    /** 连接设备失败。 */
    CONNECTION_FAILED("连接设备失败，请稍后重试"),

    /** 设备拒绝了播放命令或地址。 */
    RENDERER_REJECTED("设备拒绝了播放请求"),

    /** 未归类的其他投屏失败。 */
    UNKNOWN_ERROR("投屏失败，请稍后重试"),
}

/**
 * 结构化的投屏错误，所有字段在构造前均已脱敏，绝不包含 URL query、token、vkey 或凭据。
 */
data class CastError(
    val code: CastErrorCode,
    val userMessage: String = code.defaultMessage,
    val detail: String? = null,
) {
    /** 序列化为纯 JSON 文本，仅输出已脱敏字段。 */
    fun toJson(): String = buildString {
        append("{\"code\":").append(jsonQuote(code.name))
        append(",\"userMessage\":").append(jsonQuote(userMessage))
        append(",\"detail\":").append(detail?.let(::jsonQuote) ?: "null")
        append('}')
    }
}

/** 底层错误发生的投屏上下文，影响默认错误归类。 */
enum class CastErrorContext(val fallbackCode: CastErrorCode) {
    Discovery(CastErrorCode.DISCOVERY_TIMEOUT),
    Connect(CastErrorCode.CONNECTION_FAILED),
    PushUri(CastErrorCode.RENDERER_REJECTED),
    Playback(CastErrorCode.NETWORK_FAILED),
}

/**
 * 把底层异常、HTTP 状态码或传输错误映射为结构化 [CastError]，并提供文本脱敏工具。
 *
 * 所有文案与详情都不携带完整 URL query、upstreamKey、token、vkey 或 HTTP 原始响应体。
 */
object CastErrorMapper {
    private val URL_PATTERN = Regex("""(?:https?|file|content)://[^\s"'<>)\]]+""", RegexOption.IGNORE_CASE)
    private val CREDENTIAL_KV_PATTERN = Regex(
        """(token|vkey|sign|auth|authorization|cookie|upstreamkey|upstream_key)(\s*[=:]\s*|\s+)[^\s,;&]+""",
        RegexOption.IGNORE_CASE,
    )
    private val HTTP_STATUS_PATTERN = Regex("""(?:返回|HTTP/1\.[01]|status\s*)\s*([1-5]\d{2})\b""", RegexOption.IGNORE_CASE)

    /** 生成仅保留协议与非敏感主机的地址摘要，去掉 userinfo、路径、query 与 fragment。 */
    fun sanitizeUrl(url: String): String {
        val clean = url.trim().substringBefore('#').substringBefore('?')
        val schemeEnd = clean.indexOf("://")
        if (schemeEnd <= 0) return "[媒体地址]"
        val scheme = clean.substring(0, schemeEnd).lowercase()
        if (scheme != "http" && scheme != "https") return "$scheme://[已省略]"
        val after = clean.substring(schemeEnd + 3)
        val authority = after.substringBefore('/').substringAfterLast('@')
        if (authority.isBlank()) return "$scheme://"
        // 仅保留非敏感主机；带端口时一并保留端口（纯数字），其余用户信息丢弃。
        val hostPort = when {
            authority.startsWith('[') -> {
                val close = authority.indexOf(']')
                if (close < 0) authority else authority.substring(0, close + 1)
            }
            else -> {
                val host = authority.substringBefore(':')
                val port = authority.substringAfter(':', "").takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
                if (port != null) "$host:$port" else host
            }
        }
        return "$scheme://$hostPort"
    }

    /** 脱敏一段错误详情：URL 只留来源、凭据参数值全部抹除、HTML/SOAP 原文不直接外发。 */
    fun redactSensitiveText(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val withoutUrls = URL_PATTERN.replace(text) { match -> sanitizeUrl(match.value) }
        val redacted = CREDENTIAL_KV_PATTERN.replace(withoutUrls) { match ->
            "${match.groupValues[1]}=[已隐藏]"
        }
        return redacted.take(MAX_DETAIL_LENGTH)
    }

    /** 把异常映射为结构化错误；优先识别明确的超时、断开、格式、URI 与 HTTP/SOAP 错误特征。 */
    fun fromException(
        error: Throwable,
        context: CastErrorContext = CastErrorContext.Connect,
        fallbackCode: CastErrorCode = context.fallbackCode,
    ): CastError {
        val rawMessage = error.message.orEmpty()
        val safeText = redactSensitiveText(rawMessage).orEmpty()
        val upper = safeText.uppercase()
        val lower = safeText.lowercase()
        val statusCode = HTTP_STATUS_PATTERN.find(safeText)?.groupValues?.get(1)?.toIntOrNull()

        val specificCode = when {
            "TIMEOUT" in upper || "TIMED OUT" in upper || error::class.simpleName.orEmpty().contains("Timeout") -> {
                if (context == CastErrorContext.Discovery) CastErrorCode.DISCOVERY_TIMEOUT else CastErrorCode.NETWORK_FAILED
            }
            DISCONNECT_MARKERS.any { lower.contains(it) } -> CastErrorCode.DEVICE_DISCONNECTED
            FORMAT_MARKERS.any { lower.contains(it) } || statusCode == 415 || Regex("\\b717\\b").containsMatchIn(safeText) -> {
                CastErrorCode.MEDIA_FORMAT_UNSUPPORTED
            }
            URI_MARKERS.any { lower.contains(it) } ||
                statusCode in setOf(401, 403, 404, 410) ||
                Regex("\\b71[56]\\b").containsMatchIn(safeText) -> {
                CastErrorCode.URI_UNREACHABLE
            }
            NETWORK_MARKERS.any { lower.contains(it) } -> CastErrorCode.NETWORK_FAILED
            Regex("\\b701\\b").containsMatchIn(safeText) -> CastErrorCode.RENDERER_REJECTED
            statusCode == 408 || statusCode in 500..599 -> CastErrorCode.NETWORK_FAILED
            else -> null
        }

        val code = specificCode ?: fallbackCode
        // 已知分类统一使用标准用户文案；仅在未匹配到具体特征时保留安全的人工可读消息（如「网线没插」）。
        val message = when {
            specificCode != null -> code.defaultMessage
            !rawMessage.contains('<') && rawMessage.isNotBlank() && rawMessage.length <= MAX_MESSAGE_LENGTH -> safeText
            else -> code.defaultMessage
        }
        return CastError(code = code, userMessage = message, detail = null)
    }

    /** 把 HTTP 状态码映射为结构化错误，忽略可能包含敏感信息的响应体。 */
    fun fromHttpStatus(httpStatus: Int): CastError = when (httpStatus) {
        401, 403, 404, 410 -> CastError(CastErrorCode.URI_UNREACHABLE)
        408 -> CastError(CastErrorCode.NETWORK_FAILED)
        415 -> CastError(CastErrorCode.MEDIA_FORMAT_UNSUPPORTED)
        in 500..599 -> CastError(CastErrorCode.NETWORK_FAILED)
        in 400..499 -> CastError(CastErrorCode.RENDERER_REJECTED)
        else -> CastError(CastErrorCode.UNKNOWN_ERROR)
    }

    /** 把非用户主动停止的失败原因映射为对外可读错误（用于重推次数耗尽后）。 */
    fun forStopReason(reason: CastStopReason): CastError = when (reason) {
        CastStopReason.FormatUnsupported,
        CastStopReason.DecodeFailed,
        CastStopReason.UnknownStopped -> CastError(CastErrorCode.MEDIA_FORMAT_UNSUPPORTED)
        CastStopReason.UriFailed -> CastError(CastErrorCode.URI_UNREACHABLE)
        CastStopReason.NetworkInterrupted -> CastError(CastErrorCode.NETWORK_FAILED)
        else -> CastError(CastErrorCode.UNKNOWN_ERROR)
    }

    private const val MAX_DETAIL_LENGTH = 120
    private const val MAX_MESSAGE_LENGTH = 60

    private val DISCONNECT_MARKERS = listOf(
        "connection reset", "connection closed", "socket closed", "broken pipe",
        "connection refused", "disconnect", "连接已断开", "连接断开", "连接被拒绝",
    )
    private val FORMAT_MARKERS = listOf(
        "cannot_play_format", "unsupported format", "unsupported mime", "mime type",
        "codec", "格式不支持", "不支持该格式", "解码",
    )
    private val URI_MARKERS = listOf(
        "uri failed", "invalid uri", "bad uri", "resource not found", "not_found",
        "404", "403", "地址不可访问", "资源不存在",
    )
    private val NETWORK_MARKERS = listOf(
        "network", "unreachable", "no route to host", "failed to connect",
        "unknownhost", "网络连接失败", "网络异常", "网络不可用",
    )
}

/** 面向用户的当前投屏状态文案：有错误时优先展示错误文案。 */
fun CastState.userStatusText(): String = error?.userMessage ?: stage.label

/** 输出脱敏后的状态 JSON 摘要（不含设备控制地址或媒体 URL）。 */
fun CastState.toSafeJson(): String = buildString {
    append("{\"status\":").append(jsonQuote(status.name))
    append(",\"stage\":").append(jsonQuote(stage.name))
    append(",\"statusText\":").append(jsonQuote(userStatusText()))
    append(",\"errorMessage\":").append(errorMessage?.let(::jsonQuote) ?: "null")
    append(",\"error\":").append(error?.toJson() ?: "null")
    append('}')
}

private fun jsonQuote(value: String): String = buildString {
    append('"')
    value.forEach { ch ->
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) append("\\u").append(ch.code.toString(16).padStart(4, '0')) else append(ch)
        }
    }
    append('"')
}
