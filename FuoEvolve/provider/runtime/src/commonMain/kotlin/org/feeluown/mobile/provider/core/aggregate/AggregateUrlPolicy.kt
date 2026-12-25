package org.feeluown.mobile.provider.core.aggregate

import kotlin.concurrent.Volatile

/**
 * K6.19 聚合源统一 URL 安全策略（任务 D3）。
 *
 * 严格不放松现有保护：
 * - 出站 API 一律 HTTPS，强制 host 白名单；
 * - 拒绝 localhost、IPv6 字面量、私网/回环/链路本地/保留 IPv4（含 127.1 / 0x7f000001 /
 *   2130706433 / 0177.0.0.1 等归一化变体）、非标准端口、userinfo；
 * - 对后端返回的明文 http 音频地址，只允许在已审核 CDN 主机白名单内升级为 https，
 *   升级后仍按 HTTPS-only 规则校验；不在白名单内一律拒绝，不改全局 cleartext 策略；
 * - 日志/诊断只输出脱敏后的 URL，绝不输出 query 中的 vkey/签名/令牌。
 */
object AggregateUrlPolicy {

    /** 已审核的音频 CDN 主机（仅允许把这些后端的 http 音频链接升级为 https）。 */
    private val AUDIO_HTTPS_UPGRADE_HOSTS = setOf(
        "m701.music.126.net",
        "m801.music.126.net",
        "m802.music.126.net",
        "p1.music.126.net",
        "p2.music.126.net",
        "ws.stream.qqmusic.qq.com",
        "isure.stream.qqmusic.qq.com",
        "isure6.stream.qqmusic.qq.com",
        // K6.20：星海酷狗后端返回 http://fsandroid.tx.kugou.com/*.mp3，实测升级 https 后 Range 206 audio/mpeg。
        "fsandroid.tx.kugou.com",
    )

    /**
     * K6.24-A：可注入的 DNS 解析器，返回域名解析出的全部 IP 字面量。
     * 生产由平台层注入系统 DNS；测试注入 fake 以确定性验证解析后私网 IP 拦截。
     * 默认返回空列表（无法解析时不做额外判定，仍由字面量检查守住）。
     */
    @Volatile
    var dnsResolver: (String) -> List<String> = { emptyList() }

    /** 校验出站 API 请求地址；返回 null 表示允许，否则返回拒绝原因。 */
    fun apiRejectionReason(rawUrl: String, allowedHosts: Set<String>): String? {
        if (allowedHosts.isEmpty()) return "聚合源未声明 allowedHosts，拒绝全部网络请求"
        val parsed = parse(rawUrl) ?: return "URL 无法解析"
        if (!parsed.scheme.equals("https", ignoreCase = true)) return "仅允许 HTTPS 协议"
        return commonRejectionReason(parsed, allowedHosts)
            ?: dangerousTargetReason(rawUrl, httpsOnly = true)
    }

    /**
     * 校验后端返回的最终播放地址；明文 http 只允许在 [AUDIO_HTTPS_UPGRADE_HOSTS] 内升级为 https。
     * 返回升级/校验后的安全地址，或 null（拒绝）。
     */
    fun validateOrUpgradeAudioUrl(rawUrl: String): String? {
        val parsed = parse(rawUrl) ?: return null
        val host = parsed.host.lowercase()
        val upgraded = when {
            parsed.scheme.equals("https", ignoreCase = true) -> rawUrl
            parsed.scheme.equals("http", ignoreCase = true) && host in AUDIO_HTTPS_UPGRADE_HOSTS ->
                "https://" + rawUrl.removePrefix("http://")
            else -> return null
        }
        val finalParsed = parse(upgraded) ?: return null
        if (commonRejectionReason(finalParsed, allowedHosts = emptySet()) != null) return null
        if (dangerousTargetReason(upgraded, httpsOnly = true) != null) return null
        return upgraded
    }

    /** 纯 SSRF 危险目标检测（与 LxNetworkPolicy.dangerousTargetReason 等价）。 */
    fun dangerousTargetReason(rawUrl: String, httpsOnly: Boolean): String? {
        val lower = rawUrl.trim().lowercase()
        if (httpsOnly) {
            if (!lower.startsWith("https://")) return "仅允许 HTTPS 协议"
        } else if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "仅允许 http/https 协议"
        }
        val host = extractHost(lower) ?: return "URL 缺少主机名"
        if (host.isEmpty()) return "URL 缺少主机名"
        if (host == "localhost" || host.endsWith(".localhost")) return "禁止访问 localhost"
        if (host.startsWith("[")) return "禁止访问 IPv6 字面量地址"
        val normalized = normalizeIpv4(host)
        if (normalized != null && isUnsafeIpv4(normalized)) return "禁止访问私网/回环/保留地址"
        // K6.24-A：对域名解析后的全部 IP 逐一校验，防 DNS 重绑定 / 内网域名解析。
        if (normalized == null) {
            for (resolved in dnsResolver(host)) {
                val ip = normalizeIpv4(resolved.trim().lowercase())
                if (ip != null && isUnsafeIpv4(ip)) return "域名解析到私网/回环/保留地址"
            }
        }
        return null
    }

    /**
     * K6.24-A：受控重定向链逐跳校验。
     * 最多 [maxRedirects] 跳；每一跳都必须通过 HTTPS/SSRF 与解析后 IP 校验；
     * 禁止 HTTPS → HTTP 降级；返回最终固定后的安全 URL，或 null（拒绝）。
     */
    fun validateRedirectChain(
        initialUrl: String,
        locations: List<String>,
        maxRedirects: Int = 5,
    ): String? {
        var current = validateOrUpgradeAudioUrl(initialUrl) ?: return null
        if (locations.size > maxRedirects) return null
        var wasHttps = current.startsWith("https://", ignoreCase = true)
        for (location in locations) {
            val resolved = if (location.startsWith("http://", ignoreCase = true) ||
                location.startsWith("https://", ignoreCase = true)
            ) {
                location
            } else {
                val base = parse(current) ?: return null
                val prefix = "${base.scheme}://${base.host}"
                prefix + (if (location.startsWith("/")) "" else "/") + location
            }
            // 显式 http Location 视为降级企图，禁止先升级再放行（白名单升级只用于初始音频地址）。
            if (wasHttps && resolved.startsWith("http://", ignoreCase = true)) return null
            val safe = validateOrUpgradeAudioUrl(resolved) ?: return null
            val isHttps = safe.startsWith("https://", ignoreCase = true)
            if (wasHttps && !isHttps) return null
            current = safe
            wasHttps = isHttps
        }
        return current
    }

    /** 脱敏：保留 scheme://host[:port]/path，移除 query/fragment/userinfo，路径截断 120 字符。 */
    fun redact(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "<empty>"
        val parsed = parse(trimmed) ?: return "<invalid-url>"
        val portPart = if (parsed.port in 1..65535) ":${parsed.port}" else ""
        val path = parsed.path.take(120)
        return "${parsed.scheme.lowercase()}://${parsed.host.lowercase()}$portPart$path"
    }

    private data class ParsedUrl(
        val scheme: String,
        val host: String,
        val port: Int,
        val userinfo: String?,
        val path: String,
    )

    private fun parse(raw: String): ParsedUrl? {
        val trimmed = raw.trim()
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = trimmed.substring(0, schemeEnd)
        if (trimmed.any { it.code < 0x20 || it == '\\' }) return null
        val afterScheme = trimmed.substring(schemeEnd + 3)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) return null
        val userinfo = authority.substringBefore('@').takeIf { authority.contains('@') }
        val hostPort = authority.substringAfterLast('@')
        val host: String
        val port: Int
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end <= 0) return null
            host = hostPort.substring(0, end + 1)
            val rest = hostPort.substring(end + 1)
            port = if (rest.startsWith(":")) rest.removePrefix(":").toIntOrNull() ?: -1 else -1
        } else {
            host = hostPort.substringBefore(':')
            port = if (hostPort.contains(':')) hostPort.substringAfter(':').toIntOrNull() ?: -1 else -1
        }
        val pathStart = afterScheme.indexOf('/')
        val path = if (pathStart >= 0) {
            afterScheme.substring(pathStart).substringBefore('?').substringBefore('#')
        } else ""
        return ParsedUrl(scheme, host, port, userinfo, path)
    }

    private fun commonRejectionReason(parsed: ParsedUrl, allowedHosts: Set<String>): String? {
        if (!parsed.userinfo.isNullOrBlank()) return "禁止 URL 携带 userinfo"
        if (parsed.port != -1 && parsed.port != 443) return "禁止非标准端口 ${parsed.port}"
        val host = parsed.host.lowercase()
        if (host.isEmpty()) return "URL 缺少主机名"
        if (host == "localhost" || host.endsWith(".localhost")) return "禁止访问 localhost"
        if (host.startsWith("[")) return "禁止访问 IPv6 字面量地址"
        val normalized = normalizeIpv4(host)
        if (normalized != null) return "禁止直接访问 IP 字面量地址"
        if (allowedHosts.isNotEmpty() && !hostAllowed(host, allowedHosts)) return "域名未在白名单：$host"
        return null
    }

    private fun extractHost(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val authority = url.substring(schemeEnd + 3).substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        return if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end > 0) hostPort.substring(0, end + 1) else hostPort
        } else hostPort.substringBefore(':')
    }

    private fun hostAllowed(host: String, allowedHosts: Set<String>): Boolean =
        allowedHosts.any { raw ->
            val pattern = raw.trim().lowercase()
            when {
                pattern.isEmpty() -> false
                pattern.startsWith("*.") -> {
                    val suffix = pattern.removePrefix("*.")
                    host == suffix || host.endsWith(".$suffix")
                }
                else -> host == pattern
            }
        }

    private fun isIpLiteral(host: String): Boolean =
        host.isNotBlank() && host.all { it.isDigit() || it == '.' || it == 'x' || it in 'a'..'f' }

    private fun normalizeIpv4(host: String): String? {
        val value = host.trim().lowercase()
        if (!isIpLiteral(value)) return null
        return try {
            if (!value.contains('.')) {
                val number = parseRadix(value) ?: return null
                if (number < 0 || number > 0xffff_ffffL) return null
                return longToIpv4(number)
            }
            val parts = value.split('.')
            if (parts.size > 4 || parts.isEmpty()) return null
            val numbers = parts.map { parseRadix(it) ?: return null }
            if (numbers.any { it < 0 || it > 255 }) return null
            val filled = when (numbers.size) {
                4 -> numbers
                3 -> listOf(numbers[0], numbers[1], numbers[2] shr 8, numbers[2] and 0xff)
                2 -> listOf(numbers[0], numbers[1] shr 16, (numbers[1] shr 8) and 0xff, numbers[1] and 0xff)
                1 -> longToIpv4(numbers[0]).split('.').map { it.toLong() }
                else -> return null
            }
            if (filled.any { it < 0 || it > 255 }) return null
            filled.joinToString(".") { it.toString() }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRadix(part: String): Long? = when {
        part.isEmpty() -> null
        part.startsWith("0x") -> part.removePrefix("0x").toLongOrNull(16)
        part.length > 1 && part.startsWith('0') && part.all { it in '0'..'7' } ->
            part.removePrefix("0").ifEmpty { "0" }.toLongOrNull(8)
        part.all { it.isDigit() } -> part.toLongOrNull()
        else -> null
    }

    private fun longToIpv4(value: Long): String = listOf(
        (value shr 24) and 0xff,
        (value shr 16) and 0xff,
        (value shr 8) and 0xff,
        value and 0xff,
    ).joinToString(".")

    private fun isUnsafeIpv4(host: String): Boolean {
        val segments = host.split('.')
        if (segments.size != 4) return true
        val o = IntArray(4)
        for (index in 0..3) {
            o[index] = segments[index].toIntOrNull() ?: return true
            if (o[index] !in 0..255) return true
        }
        return when {
            o[0] == 0 -> true
            o[0] == 10 -> true
            o[0] == 127 -> true
            o[0] == 169 && o[1] == 254 -> true
            o[0] == 172 && o[1] in 16..31 -> true
            o[0] == 192 && o[1] == 168 -> true
            o[0] == 100 && o[1] in 64..127 -> true
            o[0] == 192 && o[1] == 0 && o[2] == 0 -> true
            o[0] == 192 && o[1] == 0 && o[2] == 2 -> true
            o[0] == 198 && (o[1] == 18 || o[1] == 19) -> true
            o[0] == 198 && o[1] == 51 && o[2] == 100 -> true
            o[0] == 203 && o[1] == 0 && o[2] == 113 -> true
            o[0] in 224..239 -> true
            o[0] in 240..255 -> true
            else -> false
        }
    }
}
