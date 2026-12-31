package org.feeluown.mobile.provider.core.aggregate

import kotlin.concurrent.Volatile
import kotlinx.coroutines.withTimeoutOrNull

/**
 * K6.26-C：不可变 DNS 策略快照。
 *
 * - [resolver]：suspend DNS 解析器，返回域名解析出的全部 IP 字面量；
 * - [timeoutMs]：解析超时（毫秒）；
 * - [installed]：是否由组合根/联网 runner 显式安装了真实解析器；默认 false 表示离线单测环境，
 *   此时跳过 DNS 校验（不发真实请求），所有生产网络入口必须安装并置为 true。
 */
data class AggregateDnsPolicy(
    val resolver: suspend (String) -> List<String>,
    val timeoutMs: Long,
    val installed: Boolean,
)

/**
 * K6.19 / K6.25 聚合源统一 URL 安全策略（任务 D3 + K6.25-C8 + K6.26-C）。
 *
 * 严格不放松现有保护：
 * - 出站 API 一律 HTTPS，强制 host 白名单；
 * - 拒绝 localhost、IPv6 字面量、私网/回环/链路本地/保留 IPv4（含 127.1 / 0x7f000001 /
 *   2130706433 / 0177.0.0.1 等归一化变体）、非标准端口、userinfo；
 * - K6.25-C8：可注入 suspend DNS 解析器，解析后的全部 A/AAAA 记录逐一校验，
 *   拦截 IPv4 私网与 IPv6 回环/ULA/链路本地/组播/IPv4-mapped；任一条为私网即拒绝（fail-closed）；
 * - K6.26-C：DNS 策略改为不可变 [AggregateDnsPolicy] 原子替换，仅能通过 [installDnsResolver] 安装；
 *   已安装解析器返回空列表按 fail-closed 拒绝（防止“以为开了 DNS 检查其实永远放行”）；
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
     * K6.29-C4：受控的 CDN 后缀白名单（必须以 `.` 开头）。
     *
     * 安全性：`endsWith(".music.126.net")` 要求域名以 `.music.126.net` 结尾，
     * `notmusic.126.net`（前面无点）与 `music.126.net.evil.com`（后缀不对）都不可能匹配；
     * 后缀只负责「允许把 http 换成 https」，不豁免任何 SSRF、端口、userinfo 与 DNS 检查。
     */
    private val AUDIO_HTTPS_UPGRADE_HOST_SUFFIXES = listOf(".music.126.net")

    /** 是否属于已审核的音频 HTTPS 升级白名单（精确 host 或受控后缀）。 */
    private fun isApprovedAudioUpgradeHost(host: String): Boolean =
        host in AUDIO_HTTPS_UPGRADE_HOSTS ||
            AUDIO_HTTPS_UPGRADE_HOST_SUFFIXES.any { suffix -> host.endsWith(suffix) }

    /** K6.29-C4：URL 音频安全校验结果；safeUrl 为 null 时由 failureKind 区分策略拒绝与 DNS 网络故障。 */
    data class AudioUrlPolicyCheck(
        val safeUrl: String?,
        val failureKind: AggregateFailureKind? = null,
        val reason: String = "",
    )

    /** K6.29-C4：DNS 判定类型，用于区分 DNS 暂时故障与解析到私网地址。 */
    private enum class DnsVerdictType {
        NOT_NEEDED,
        OK,
        DNS_TIMEOUT_OR_EMPTY,
        UNSAFE_IP,
    }

    private data class DnsVerdict(
        val type: DnsVerdictType,
        val message: String? = null,
    )

    /**
     * K6.26-C：当前 DNS 策略（不可变对象，@Volatile 原子替换）。
     * 默认未安装：离线单测不发真实 DNS 请求；生产组合根与联网 runner 必须调用 [installDnsResolver]。
     */
    @Volatile
    private var dnsPolicy: AggregateDnsPolicy = AggregateDnsPolicy(
        resolver = { emptyList() },
        timeoutMs = 1_500L,
        installed = false,
    )

    /** K6.26-C：只读 DNS 解析器（测试可调用验证解析结果）。 */
    val dnsResolver: suspend (String) -> List<String>
        get() = dnsPolicy.resolver

    /** K6.26-C：只读 DNS 解析超时（毫秒）。 */
    val dnsTimeoutMs: Long
        get() = dnsPolicy.timeoutMs

    /** K6.26-C：是否已安装真实 DNS 解析器（生产入口必须为 true）。 */
    val dnsResolverInstalled: Boolean
        get() = dnsPolicy.installed

    /**
     * K6.26-C：安装真实 DNS 解析器（组合根与所有联网 runner 必须调用）。
     * 原子替换整个不可变策略，禁止零散修改单个字段。
     */
    fun installDnsResolver(
        resolver: suspend (String) -> List<String>,
        timeoutMs: Long = 1_500L,
    ) {
        dnsPolicy = AggregateDnsPolicy(
            resolver = resolver,
            timeoutMs = timeoutMs.coerceAtLeast(1L),
            installed = true,
        )
    }

    /** K6.26-C：读取当前 DNS 策略快照（测试注入前保存，finally 中精确还原）。 */
    fun currentDnsPolicy(): AggregateDnsPolicy = dnsPolicy

    /** K6.26-C：还原 DNS 策略快照（连同 installed 标记一起还原）。 */
    fun restoreDnsPolicy(policy: AggregateDnsPolicy) {
        dnsPolicy = policy
    }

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
     * 明文 http 只允许在 [AUDIO_HTTPS_UPGRADE_HOSTS] 与 [AUDIO_HTTPS_UPGRADE_HOST_SUFFIXES] 内升级为 https。
     */
    fun validateOrUpgradeAudioUrl(rawUrl: String): String? = validateOrUpgradeAudioUrlSync(rawUrl).first

    /** 同步校验的内部实现：返回 (安全地址或 null, 拒绝原因或 null)，供详细分类入口复用。 */
    private fun validateOrUpgradeAudioUrlSync(rawUrl: String): Pair<String?, String?> {
        val parsed = parse(rawUrl) ?: return null to "音频 URL 无法解析"
        val host = parsed.host.lowercase()
        val upgraded = when {
            parsed.scheme.equals("https", ignoreCase = true) -> rawUrl
            parsed.scheme.equals("http", ignoreCase = true) && isApprovedAudioUpgradeHost(host) ->
                "https://" + rawUrl.removePrefix("http://")
            parsed.scheme.equals("http", ignoreCase = true) ->
                return null to "音频地址为明文 HTTP 且不在已审核 CDN 升级白名单内"
            else -> return null to "仅允许 HTTPS 协议"
        }
        val finalParsed = parse(upgraded) ?: return null to "音频 URL 无法解析"
        commonRejectionReason(finalParsed, allowedHosts = emptySet())?.let { return null to it }
        dangerousTargetReason(upgraded, httpsOnly = true)?.let { return null to it }
        return upgraded to null
    }

    /** K6.25-C8：带 DNS 解析后 IP 校验的音频地址校验（旧入口，保留签名与 fail-closed 行为）。 */
    suspend fun validateOrUpgradeAudioUrlWithDns(rawUrl: String): String? =
        validateOrUpgradeAudioUrlDetailedWithDns(rawUrl).safeUrl

    /**
     * K6.29-C4：带详细失败分类的音频 URL 校验（HTTPS 升级 + 字面量 SSRF + DNS 全记录非私网 fail-closed）。
     *
     * 安全语义与旧入口完全一致：任何解析超时/空结果/私网记录仍然拒绝连接（safeUrl=null）；
     * 只是把「DNS 暂时解析失败」归类为 [AggregateFailureKind.Network]（线路故障）而不是
     * 冒充版权受限的策略拒绝。
     */
    suspend fun validateOrUpgradeAudioUrlDetailedWithDns(rawUrl: String): AudioUrlPolicyCheck {
        val (upgraded, rejection) = validateOrUpgradeAudioUrlSync(rawUrl)
        if (upgraded == null) {
            return AudioUrlPolicyCheck(
                safeUrl = null,
                failureKind = AggregateFailureKind.RejectedByPolicy,
                reason = rejection ?: "音频地址未通过安全校验",
            )
        }
        val verdict = dnsVerdict(upgraded)
        return when (verdict.type) {
            DnsVerdictType.NOT_NEEDED, DnsVerdictType.OK -> AudioUrlPolicyCheck(upgraded, null, "ok")
            DnsVerdictType.DNS_TIMEOUT_OR_EMPTY -> AudioUrlPolicyCheck(
                safeUrl = null,
                failureKind = AggregateFailureKind.Network,
                reason = verdict.message ?: "DNS 解析超时或失败，拒绝访问",
            )
            DnsVerdictType.UNSAFE_IP -> AudioUrlPolicyCheck(
                safeUrl = null,
                failureKind = AggregateFailureKind.RejectedByPolicy,
                reason = verdict.message ?: "域名解析到私网/回环/保留地址",
            )
        }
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
     * K6.25-C8 / K6.26-C：解析域名并校验所有 A/AAAA 记录。
     *
     * - 未安装解析器（离线单测默认）：跳过 DNS 校验，仅保留字面量检查；
     * - 任一记录为私网/回环/链路本地/ULA/组播/IPv4-mapped 私网即拒绝；
     * - DNS 超时、异常或返回空列表均按 fail-closed 拒绝；
     * - 总耗时不超过当前策略的 [AggregateDnsPolicy.timeoutMs]。
     */
    private suspend fun dnsRejectionReason(rawUrl: String): String? =
        dnsVerdict(rawUrl).let { verdict ->
            if (verdict.type == DnsVerdictType.OK || verdict.type == DnsVerdictType.NOT_NEEDED) {
                null
            } else {
                verdict.message
            }
        }

    /** K6.29-C4：DNS 判定细分，逐字保留原拒绝文案以兼容旧安全测试断言。 */
    private suspend fun dnsVerdict(rawUrl: String): DnsVerdict {
        val host = extractHost(rawUrl.trim().lowercase()) ?: return DnsVerdict(DnsVerdictType.NOT_NEEDED)
        if (host.isEmpty() || host.startsWith("[") || normalizeIpv4(host) != null) {
            return DnsVerdict(DnsVerdictType.NOT_NEEDED)
        }
        val policy = dnsPolicy
        // K6.26-C：未安装真实解析器时不做 DNS 校验（离线单测不发真实请求）；生产入口必须安装。
        if (!policy.installed) return DnsVerdict(DnsVerdictType.NOT_NEEDED)
        val resolvedOrNull = try {
            withTimeoutOrNull(policy.timeoutMs) { policy.resolver(host) }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        // K6.25-C8 / K6.26-C：DNS 超时、异常或明确返回空列表都按 fail-closed 拒绝，不放过未核实归属的主机。
        if (resolvedOrNull == null) {
            return DnsVerdict(DnsVerdictType.DNS_TIMEOUT_OR_EMPTY, "DNS 解析超时或失败，拒绝访问")
        }
        if (resolvedOrNull.isEmpty()) {
            return DnsVerdict(DnsVerdictType.DNS_TIMEOUT_OR_EMPTY, "DNS 无解析结果，拒绝访问")
        }
        for (address in resolvedOrNull) {
            if (unsafeResolvedAddress(address) == true) {
                return DnsVerdict(DnsVerdictType.UNSAFE_IP, "域名解析到私网/回环/保留地址")
            }
        }
        return DnsVerdict(DnsVerdictType.OK)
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

    /**
     * K6.26-C：IPv6 私网/回环/链路本地/ULA/组播/IPv4-mapped/IPv4-compatible/6to4 内嵌私网判定。
     *
     * 先把压缩写法（`::ffff:7f00:1`）、完整展开写法（`0:0:0:0:0:ffff:7f00:1`）与点分尾部
     * （`::ffff:127.0.0.1`）统一解析为 8 组 16-bit 整数，再做映射判定，杜绝字符串前缀匹配绕过。
     * 返回 null 表示不是 IPv6 字面量；非法 IPv6 一律按不安全（true）fail-closed。
     */
    internal fun isUnsafeIpv6(raw: String): Boolean? {
        val value = raw.trim().trim('[', ']').lowercase().substringBefore('%')
        if (!value.contains(':')) return null
        val nums = parseIpv6Groups(value) ?: return true
        // IPv4-mapped ::ffff:0:0/96 → 拼回 32 位 IPv4 交 isUnsafeIpv4 判定。
        if (nums[0] == 0 && nums[1] == 0 && nums[2] == 0 && nums[3] == 0 && nums[4] == 0 && nums[5] == 0xffff) {
            val ipv4 = listOf(
                (nums[6] ushr 8) and 0xff,
                nums[6] and 0xff,
                (nums[7] ushr 8) and 0xff,
                nums[7] and 0xff,
            ).joinToString(".")
            return isUnsafeIpv4(ipv4)
        }
        // IPv4-compatible ::/96（除 :: 与 ::1 外，如 ::127.0.0.1、::a00:1）现代公网几乎不存在，
        // 直接 fail-closed 拒绝（:: 与 ::1 本身也属于禁止地址）。
        if (nums[0] == 0 && nums[1] == 0 && nums[2] == 0 && nums[3] == 0 && nums[4] == 0 && nums[5] == 0) {
            return true
        }
        // 6to4 2002::/16：内嵌 IPv4 若为私网/回环/保留地址则拒绝。
        if (nums[0] == 0x2002) {
            val embeddedIpv4 = listOf(
                (nums[1] ushr 8) and 0xff,
                nums[1] and 0xff,
                (nums[2] ushr 8) and 0xff,
                nums[2] and 0xff,
            ).joinToString(".")
            if (isUnsafeIpv4(embeddedIpv4)) return true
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

    /**
     * K6.26-C：把 IPv6 字符串解析为 8 组 16-bit 整数；非法输入返回 null。
     *
     * 支持 `::` 压缩、完整 8 组写法、点分十进制尾部（转两个 16-bit 组）；拒绝多重 `::`、
     * 非尾部点分、超过 4 位十六进制组与越界值。
     */
    private fun parseIpv6Groups(value: String): IntArray? {
        val doubleColon = value.indexOf("::")
        if (doubleColon >= 0 && value.indexOf("::", doubleColon + 2) >= 0) return null
        val hasCompression = doubleColon >= 0
        val headPart = if (hasCompression) value.substring(0, doubleColon) else value
        val tailPart = if (hasCompression) value.substring(doubleColon + 2) else ""
        val headTokens = if (headPart.isEmpty()) emptyList() else headPart.split(':')
        val tailTokens = if (tailPart.isEmpty()) emptyList() else tailPart.split(':')

        fun parseTokens(tokens: List<String>): List<Int>? {
            val result = ArrayList<Int>(tokens.size + 2)
            tokens.forEachIndexed { index, token ->
                if (token.isEmpty()) return null
                if (token.contains('.')) {
                    if (index != tokens.lastIndex) return null
                    val ipv4 = normalizeIpv4(token) ?: return null
                    val octets = ipv4.split('.').map { it.toIntOrNull() ?: return null }
                    if (octets.size != 4) return null
                    result += (octets[0] shl 8) or octets[1]
                    result += (octets[2] shl 8) or octets[3]
                } else {
                    if (token.length > 4) return null
                    val num = token.toIntOrNull(16) ?: return null
                    if (num !in 0..0xffff) return null
                    result += num
                }
            }
            return result
        }

        val head = parseTokens(headTokens) ?: return null
        val tail = parseTokens(tailTokens) ?: return null
        if (!hasCompression) {
            if (head.size != 8) return null
            return head.toIntArray()
        }
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        val groups = head + List(missing) { 0 } + tail
        return groups.toIntArray()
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
