package org.feeluown.mobile

/** 投屏前媒体地址检查拒绝原因码。 */
enum class CastAddressRejectCode {
    /** URL 语法不合法。 */
    INVALID_URL,

    /** URL 携带 userinfo（账号密码或 `@` 凭据段）。 */
    USERINFO_NOT_ALLOWED,

    /** 本机 file:// 文件地址不能直接交给电视读取。 */
    FILE_SCHEME_NOT_ALLOWED,

    /** Android content:// 直传地址电视无法访问。 */
    CONTENT_SCHEME_NOT_ALLOWED,

    /** 仅支持 http/https 协议。 */
    UNSUPPORTED_SCHEME,

    /** 明文 HTTP 未获局域网 HTTP 或本地代理流授权。 */
    CLEARTEXT_HTTP_NOT_ALLOWED,

    /** 地址指向手机本机回环，电视无法访问。 */
    LOOPBACK_NOT_REACHABLE_BY_TV,

    /** MIME 类型不是音频媒体。 */
    MIME_NOT_AUDIO_MEDIA,

    /** 设备声明的格式列表与媒体格式不匹配，设备可能不支持该格式。 */
    DEVICE_FORMAT_MAY_NOT_SUPPORT,
}

/** 投屏前媒体地址检查的结果。 */
data class CastMediaAddressCheckResult(
    val allowed: Boolean,
    val code: CastAddressRejectCode? = null,
    val message: String,
    val requiresTemporaryCredential: Boolean = false,
    val formatVerified: Boolean = false,
)

/**
 * 投屏前媒体地址与能力纯逻辑检查器。
 *
 * 只做纯字符串解析，不依赖 Android API，也不访问网络；所有对外文案绝不包含 query 参数值。
 */
object CastMediaAddressChecker {
    private val SCHEME_PATTERN = Regex("""^[a-z][a-z0-9+.-]*$""", RegexOption.IGNORE_CASE)
    private val TEMP_CREDENTIAL_KEYS = setOf(
        "token", "sign", "vkey", "auth", "access_token", "auth_token",
        "signature", "sig", "wssecret", "wsTime", "expires",
    ).map { it.lowercase() }.toSet()

    /**
     * 校验投屏媒体地址。
     *
     * 规则约定：
     * - 拒绝 `file://`、带 userinfo 的 URL，以及 `content://` 直传；
     * - 回环地址一律拒绝并提示改用局域网 HTTP 代理流（提示语本身不含原 URL）；
     * - HTTPS 直接允许；HTTP 仅在 [allowLanHttp] 为 true 或 [isLocalProxyStream] 为 true 时允许；
     * - 非 audio 类型的 MIME 一律拒绝（见 CastAddressRejectCode.MIME_NOT_AUDIO_MEDIA）；
     * - 设备 `SinkProtocolInfo` 未知时放行但 `formatVerified=false`；明确只声明了不含目标 MIME 的
     *   具体音频格式时硬拦截并返回 [DEVICE_FORMAT_MAY_NOT_SUPPORT][CastAddressRejectCode.DEVICE_FORMAT_MAY_NOT_SUPPORT]。
     */
    fun check(
        url: String,
        mimeType: String = "audio/mpeg",
        allowLanHttp: Boolean = false,
        isLocalProxyStream: Boolean = false,
        sinkProtocolInfo: String? = null,
    ): CastMediaAddressCheckResult {
        val trimmed = url.trim()
        val tempCredential = requiresTemporaryCredential(trimmed)
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0 || schemeEnd + 3 >= trimmed.length) {
            return reject(CastAddressRejectCode.INVALID_URL, "媒体地址格式不正确", tempCredential)
        }
        val scheme = trimmed.substring(0, schemeEnd).lowercase()
        if (!SCHEME_PATTERN.matches(scheme)) {
            return reject(CastAddressRejectCode.INVALID_URL, "媒体地址格式不正确", tempCredential)
        }
        when (scheme) {
            "file" -> return reject(
                CastAddressRejectCode.FILE_SCHEME_NOT_ALLOWED,
                "本机文件地址电视无法读取，请通过局域网代理流投屏",
                tempCredential,
            )
            "content" -> return reject(
                CastAddressRejectCode.CONTENT_SCHEME_NOT_ALLOWED,
                "content:// 地址电视无法直接读取，请先转为局域网 HTTP 代理流地址",
                tempCredential,
            )
        }

        val rest = trimmed.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) {
            return reject(CastAddressRejectCode.INVALID_URL, "媒体地址缺少有效主机", tempCredential)
        }
        if ('@' in authority) {
            return reject(
                CastAddressRejectCode.USERINFO_NOT_ALLOWED,
                "媒体地址不能携带账号或密码等凭据信息",
                tempCredential,
            )
        }
        val host = extractHost(authority)
            ?: return reject(CastAddressRejectCode.INVALID_URL, "媒体地址主机格式不正确", tempCredential)
        val portText = extractPortText(authority)
        if (portText != null && (portText.toIntOrNull() !in 1..65535)) {
            return reject(CastAddressRejectCode.INVALID_URL, "媒体地址端口号不正确", tempCredential)
        }

        if (isLoopbackHost(host)) {
            return reject(
                CastAddressRejectCode.LOOPBACK_NOT_REACHABLE_BY_TV,
                "本机回环地址电视无法访问，请通过局域网 HTTP 代理流地址投屏",
                tempCredential,
            )
        }

        when (scheme) {
            "https" -> Unit
            "http" -> if (!allowLanHttp && !isLocalProxyStream) {
                return reject(
                    CastAddressRejectCode.CLEARTEXT_HTTP_NOT_ALLOWED,
                    "明文 HTTP 地址仅在允许局域网 HTTP 或使用本地代理流时投屏",
                    tempCredential,
                )
            }
            else -> return reject(CastAddressRejectCode.UNSUPPORTED_SCHEME, "仅支持 HTTPS 或局域网 HTTP 媒体地址", tempCredential)
        }

        val cleanMime = mimeType.substringBefore(';').trim().lowercase()
        if (!cleanMime.startsWith("audio/") || cleanMime.removePrefix("audio/").isBlank() || cleanMime.any { it.isWhitespace() }) {
            return reject(
                CastAddressRejectCode.MIME_NOT_AUDIO_MEDIA,
                "媒体类型不是音频，不能作为音频投屏",
                tempCredential,
            )
        }

        val formatCheck = checkSinkFormats(cleanMime, sinkProtocolInfo)
        if (formatCheck != null) {
            return reject(CastAddressRejectCode.DEVICE_FORMAT_MAY_NOT_SUPPORT, formatCheck, tempCredential)
        }

        val formatVerified = hasConcreteAudioDeclaration(sinkProtocolInfo)
        val message = when {
            tempCredential && formatVerified -> "地址可用于投屏（链接含临时授权参数，请确认在有效期内）；媒体格式与设备声明匹配"
            tempCredential -> "地址可用于投屏（链接含临时授权参数，请确认在有效期内）"
            else -> "地址可用于投屏"
        }
        return CastMediaAddressCheckResult(
            allowed = true,
            message = message,
            requiresTemporaryCredential = tempCredential,
            formatVerified = formatVerified,
        )
    }

    /** 纯字符串判断是否为局域网/私网主机（10/8、172.16/12、192.168/16、链路本地 169.254/16、ULA/链路本地 IPv6）。 */
    fun isLanOrPrivateHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").lowercase()
        if (h.contains(':')) {
            return h.startsWith("fe80:") || h.startsWith("fc") || h.startsWith("fd")
        }
        val parts = h.split('.')
        if (parts.size != 4 || parts.any { p -> p.isEmpty() || p.toIntOrNull() !in 0..255 || (p.length > 1 && p.startsWith('0')) }) {
            return false
        }
        val a = parts[0].toInt()
        val b = parts[1].toInt()
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }

    /** 纯字符串判断回环/仅本机可达主机。 */
    fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]").lowercase()
        return h == "localhost" || h == "localhost.localdomain" || h == "ip6-localhost" ||
            h == "::1" || h == "0:0:0:0:0:0:0:1" || h == "0.0.0.0" ||
            h.startsWith("127.") || h.startsWith("::ffff:127.")
    }

    private fun extractHost(authority: String): String? {
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close <= 1) return null
            return authority.substring(1, close)
        }
        if (authority.count { it == ':' } > 1) return authority
        val host = authority.substringBefore(':')
        return host.takeIf { it.isNotBlank() }
    }

    private fun extractPortText(authority: String): String? {
        if (authority.startsWith('[') || authority.count { it == ':' } > 1) {
            val close = authority.indexOf(']')
            if (close < 0 || close == authority.lastIndex) return null
            return authority.substring(close + 1).takeIf { it.startsWith(':') }?.drop(1)
        }
        return authority.substringAfter(':', "").takeIf { authority.contains(':') }
    }

    private fun requiresTemporaryCredential(url: String): Boolean {
        val query = url.substringAfter('?', "").substringBefore('#')
        if (query.isEmpty()) return false
        return query.split('&', ';').any { pair ->
            val key = pair.substringBefore('=').trim().lowercase()
            key in TEMP_CREDENTIAL_KEYS || key.endsWith("_token") || key.startsWith("auth_")
        }
    }

    /** 返回不匹配时的用户可读原因；匹配或设备能力未知时返回 null。 */
    private fun checkSinkFormats(mimeType: String, sinkProtocolInfo: String?): String? {
        val declaredMimes = parseHttpGetAudioMimes(sinkProtocolInfo) ?: return null
        if (declaredMimes.isEmpty()) return null
        val matches = declaredMimes.any { declared ->
            when {
                declared == "*" || declared == "*/*" || declared == "audio/*" -> true
                declared.endsWith("/*") -> mimeType.startsWith(declared.removeSuffix("*"))
                else -> declared == mimeType
            }
        }
        return if (matches) null else "设备可能不支持该格式，建议换用 MP3 等通用格式"
    }

    private fun hasConcreteAudioDeclaration(sinkProtocolInfo: String?): Boolean =
        !parseHttpGetAudioMimes(sinkProtocolInfo).isNullOrEmpty()

    /** 解析 `http-get:<protocol>:<mime>:<profile>` 条目中的音频 MIME；无音频声明时返回 null（未知）。 */
    private fun parseHttpGetAudioMimes(sinkProtocolInfo: String?): Set<String>? {
        if (sinkProtocolInfo.isNullOrBlank()) return null
        val mimes = sinkProtocolInfo.split(',')
            .mapNotNull { entry ->
                val parts = entry.trim().split(':')
                if (parts.size < 3) return@mapNotNull null
                if (!parts[0].trim().equals("http-get", ignoreCase = true)) return@mapNotNull null
                val mime = parts[2].substringBefore(';').trim().lowercase()
                mime.takeIf { it.startsWith("audio/") || it == "*/*" || it == "*" }
            }
            .toSet()
        return mimes.ifEmpty { null }
    }

    private fun reject(
        code: CastAddressRejectCode,
        message: String,
        requiresTemporaryCredential: Boolean,
    ) = CastMediaAddressCheckResult(
        allowed = false,
        code = code,
        message = message,
        requiresTemporaryCredential = requiresTemporaryCredential,
    )
}
