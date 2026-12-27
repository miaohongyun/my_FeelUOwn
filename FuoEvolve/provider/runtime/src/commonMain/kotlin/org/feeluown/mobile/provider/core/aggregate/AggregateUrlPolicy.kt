package org.feeluown.mobile.provider.core.aggregate

import kotlin.concurrent.Volatile
import kotlinx.coroutines.withTimeoutOrNull

/**
 * K6.19 / K6.25 聚合源统一 URL 安全策略（任务 D3 + K6.25-C8）。
 *
 * 严格不放松现有保护：
 * - 出站 API 一律 HTTPS，强制 host 白名单；
 * - 拒绝 localhost、IPv6 字面量、私网/回环/链路本地/保留 IPv4（含 127.1 / 0x7f000001 /
 *   2130706433 / 0177.0.0.1 等归一化变体）、非标准端口、userinfo；
 * - K6.25-C8：可注入 suspend DNS 解析器，解析后的全部 A/AAAA 记录逐一校验，
 *   拦截 IPv4 私网与 IPv6 回环/ULA/链路本地/组播/IPv4-mapped；任一条为私网即拒绝（fail-closed）；
 * - 对后端返回的明文 http 音频地址，只允许在已审核 CDN 主机白名单内升级为 https，
 *   升级后仍按 HTTPS-only 规则校验；不在白名单内一律拒绝，不改全局 cleartext 策略；
 * - 日志/诊断只输出脱敏后的 URL，绝不输出 query 中的 vkey/签名/令牌。
 *
 * 同步入口（[apiRejectionReason] / [validateOrUpgradeAudioUrl]）只做字面量与白名单校验，
 * 供非挂起测试与轻量场景使用；所有生产网络路径使用带 DNS 校验的 suspend 入口。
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
     * K6.25-C8：可注入的 suspend DNS 解析器，返回域名解析出的全部 IP 字面量。
     * Android/Desktop 组合根注入真实系统 DNS（Dispatchers.IO + 超时）；默认空列表。
     */
    @Volatile
    var dnsResolver: suspend (String) -> List<String> = { emptyList() }

    /** DNS 解析超时（毫秒）；超时按无结果处理（字面量检查仍然生效）。 */
    @Volatile
    var dnsTimeoutMs: Long = 1_500L

    /** 校验出站 API 请求地址（同步：仅字面量/白名单/HTTPS，不含 DNS 解析）。 */
    fun apiRejectionReason(rawUrl: String, allowedHosts: Set<String>): String? {
        if (allowedHosts.isEmpty()) return "聚合源未声明 allowedHosts，拒绝全部网络请求"
        val parsed = parse(rawUrl) ?: return "URL 无法解析"
        if (!parsed.scheme.equals("https", ignoreCase = true)) return "仅允许 HTTPS 协议"
        return commonRejectionReason(parsed, allowedHosts)
            ?: dangerousTargetReason(rawUrl, httpsOnly = true)
    }

    /** K6.25-C8：带 DNS 解析后 IP 校验的 API 出站校验（生产路径使用）。 */
    suspend fun apiRejectionReasonWithDns(rawUrl: String, allowedHosts: Set<String>): String? {
        val base = apiRejectionReason(rawUrl, allowedHosts)
        if (base != null) return base
        return dnsRejectionReason(rawUrl)
    }

    /**
     * 校验后端返回的最终播放地址（同步：仅字面量/白名单/HTTPS）。
     * 明文 http 只允许在 [AUDIO_HTTPS_UPGRADE_HOSTS] 内升级为 https。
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

    /** K6.25-C8：带 DNS 解析后 IP 校验的音频地址校验（生产路径使用）。 */
    suspend fun validateOrUpgradeAudioUrlWithDns(rawUrl: String): String? {
        val safe = validateOrUpgradeAudioUrl(rawUrl) ?: return null
        return if (dnsRejectionReason(safe) == null) safe else null
    }

    /** 纯 SSRF 危险目标检测（同步：字面量检查，不含 DNS）。 */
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
        return null
    }

    /** K6.25-C8：字面量检查 + DNS 解析后全部 IP 逐一校验（IPv4 与 IPv6）。 */
    suspend fun dangerousTargetReasonWithDns(rawUrl: String, httpsOnly: Boolean): String? {
        val base = dangerousTargetReason(rawUrl, httpsOnly)
        if (base != null) return base
        return dnsRejectionReason(rawUrl)
    }

    /**
     * K6.25-C8：解析域名并校验所有 A/AAAA 记录。
     * 任一记录为私网/回环/链路本地/ULA/组播/IPv4-mapped 私网即拒绝；
     * DNS 超时或异常按空结果处理，不阻塞调用协程超过 [dnsTimeoutMs]。
     */
    private suspend fun dnsRejectionReason(rawUrl: String): String? {
        val host = extractHost(rawUrl.trim().lowercase()) ?: return null
        if (host.isEmpty() || host.startsWith("[") || normalizeIpv4(host) != null) return null
        val resolvedOrNull = try {
            withTimeoutOrNull(dnsTimeoutMs) { dnsResolver(host) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        // K6.25-C8：DNS 超时/异常按 fail-closed 拒绝，不阻塞线程，也不放过未核实归属的主机。
        if (resolvedOrNull == null) return "DNS 解析超时或失败，拒绝访问"
        for (address in resolvedOrNull) {
            val verdict = unsafeResolvedAddress(address)
            if (verdict == true) return "域名解析到私网/回环/保留地址"
        }
        return null
    }

    /**
     * K6.25-C8：受控重定向链逐跳校验（同步：字面量/白名单/禁止 HTTPS 降级）。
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
            val resolved = resolveRedirectLocation(current, location) ?: return null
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

    /** K6.25-C8：带 DNS 校验的重定向链（生产路径使用）。 */
    suspend fun validateRedirectChainWithDns(
        initialUrl: String,
        locations: List<String>,
        maxRedirects: Int = 5,
    ): String? {
        var current = validateOrUpgradeAudioUrlWithDns(initialUrl) ?: return null
        if (locations.size > maxRedirects) return null
        var wasHttps = current.startsWith("https://", ignoreCase = true)
        for (location in locations) {
            val resolved = resolveRedirectLocation(current, location) ?: return null
            if (wasHttps && resolved.startsWith("http://", ignoreCase = true)) return null
            val safe = validateOrUpgradeAudioUrlWithDns(resolved) ?: return null
            val isHttps = safe.startsWith("https://", ignoreCase = true)
            if (wasHttps && !isHttps) return null
            current = safe
            wasHttps = isHttps
        }
        return current
    }

    /**
     * K6.25-C8：按 RFC 3986 解析相对 Location。
     *
     * 支持绝对 URL、协议相对 `//host/path`、根相对 `/a/b`、目录相对 `other.mp3` / `../c.mp3`、
     * 查询相对 `?x=1`；保留基础 URL 的非默认端口；正确消除 `.` 与 `..` 段。
     * 返回 null 表示无法解析（含非法 scheme 或控制字符）。
     */
    fun resolveRedirectLocation(baseUrl: String, location: String): String? {
        val trimmed = location.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.code < 0x20 || it == '\\' }) return null
        val lower = trimmed.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return trimmed
        // 非 http/https 绝对 scheme（如 ftp:、javascript:）一律拒绝，不当作目录相对路径拼接。
        if (Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(trimmed)) return null
        if (lower.startsWith("//")) {
            val baseScheme = baseUrl.substringBefore("://", "")
            if (baseScheme.isEmpty()) return null
            return "$baseScheme:$trimmed"
        }
        val schemeEnd = baseUrl.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = baseUrl.substring(0, schemeEnd)
        val afterScheme = baseUrl.substring(schemeEnd + 3)
        val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd >= 0) afterScheme.substring(0, authorityEnd) else afterScheme
        if (authority.isEmpty()) return null
        val rest = if (authorityEnd >= 0) afterScheme.substring(authorityEnd) else ""
        val basePath = rest.substringBefore('?').substringBefore('#').ifEmpty { "/" }
        val baseQuery = rest.substringAfter('?', "").substringBefore('#')
        return when {
            trimmed.startsWith("#") -> "$scheme://$authority$basePath" + (if (baseQuery.isNotEmpty()) "?$baseQuery" else "") + trimmed
            trimmed.startsWith("?") -> "$scheme://$authority$basePath$trimmed"
            trimmed.startsWith("/") -> "$scheme://$authority${removeDotSegments(trimmed)}"
            else -> {
                val directory = basePath.substringBeforeLast('/', "") + "/"
                "$scheme://$authority${removeDotSegments(directory + trimmed)}"
            }
        }
    }

    /** RFC 3986 §5.2.4 remove_dot_segments（保留 query/fragment）。 */
    private fun removeDotSegments(path: String): String {
        val queryIndex = path.indexOfFirst { it == '?' || it == '#' }
        val rawPath = if (queryIndex >= 0) path.substring(0, queryIndex) else path
        val suffix = if (queryIndex >= 0) path.substring(queryIndex) else ""
        val leadingSlash = rawPath.startsWith("/")
        val output = ArrayDeque<String>()
        rawPath.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> if (output.isNotEmpty()) output.removeLast()
                else -> output.addLast(segment)
            }
        }
        val joined = output.joinToString("/")
        val prefix = if (leadingSlash) "/" else ""
        val trailing = if (rawPath.endsWith("/") && joined.isNotEmpty()) "/" else ""
        return prefix + joined + trailing + suffix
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

    /** K6.25-C8：单个 DNS 解析结果是否属于禁止访问的地址；null 表示无法解析。 */
    internal fun unsafeResolvedAddress(raw: String): Boolean? {
        val value = raw.trim().trim('[', ']').lowercase()
        if (value.isEmpty()) return null
        if (value.contains(':')) return isUnsafeIpv6(value)
        val ipv4 = normalizeIpv4(value) ?: return null
        return isUnsafeIpv4(ipv4)
    }

    /** IPv6 私网/回环/链路本地/ULA/组播/IPv4-mapped 判定；null 表示非法地址。 */
    internal fun isUnsafeIpv6(raw: String): Boolean? {
        val value = raw.trim().trim('[', ']').lowercase().substringBefore('%')
        if (!value.contains(':')) return null
        if (value.startsWith("::ffff:")) {
            val mapped = value.removePrefix("::ffff:")
            if (mapped.contains('.')) {
                val ipv4 = normalizeIpv4(mapped) ?: return true
                return isUnsafeIpv4(ipv4)
            }
        }
        val halves = value.split("::")
        if (halves.size > 2) return true
        val head = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val tail = if (halves.size == 2 && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
        if (halves.size == 1 && head.size != 8) return true
        val missing = 8 - head.size - tail.size
        if (missing < 0) return true
        val groups = head + List(missing) { "0" } + tail
        val nums = IntArray(8)
        for (index in 0 until 8) {
            nums[index] = groups.getOrNull(index)?.toIntOrNull(16) ?: return true
            if (nums[index] !in 0..0xffff) return true
        }
        return when {
            nums.all { it == 0 } -> true // ::
            nums.take(7).all { it == 0 } && nums[7] == 1 -> true // ::1
            (nums[0] and 0xFFC0) == 0xFE80 -> true // fe80::/10 链路本地
            (nums[0] and 0xFE00) == 0xFC00 -> true // fc00::/7 ULA
            (nums[0] and 0xFF00) == 0xFF00 -> true // ff00::/8 组播
            else -> false
        }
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
