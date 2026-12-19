package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import org.feeluown.mobile.PlaybackPayload

/**
 * K6.10：Internet Archive 音频地址安全策略。
 *
 * 使用官方永久下载地址 `https://archive.org/download/{identifier}/{filename}`，
 * 不依赖元数据里的 d1/d2/server 拼接。实际播放链路不能只做 HEAD 预检后让播放器自动跟随
 * 重定向：本文件通过受控 GET 逐跳解析重定向（`followRedirects=false`），每一跳都走同一套
 * 主机/端口/路径/编码校验，并在最终响应为 200/206 且路径为音频文件时返回固定最终地址。
 */

/** Internet Archive 官方允许的静态文件主机；采用完整主机名边界，不做包含匹配。 */
private val ALLOWED_IA_HOST = Regex(
    """^(?:archive\.org|www\.archive\.org|ia\d{2,6}\.(?:us|ca)\.archive\.org|dn\d{2,6}\.(?:us|ca)\.archive\.org)$""",
    RegexOption.IGNORE_CASE,
)

/** identifier 只接受 Internet Archive 常见安全字符，避免路径注入。 */
internal val IA_IDENTIFIER = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$""")

private val FORBIDDEN_ENCODING = Regex("""%2e%2e|%2f|%5c""", RegexOption.IGNORE_CASE)
private val AUDIO_FILE_EXTENSION = Regex("""\.(mp3|ogg|oga|m4a|wav|flac|aac|opus)$""", RegexOption.IGNORE_CASE)
private val AUDIO_CONTENT_TYPE = Regex("""^(?:audio/|application/ogg|video/ogg|application/octet-stream|binary/octet-stream)""", RegexOption.IGNORE_CASE)

/** 受控 GET 解析结果：只有 [Allowed] 可以作为播放器固定最终地址。 */
sealed interface IaAudioResolution {
    data class Allowed(
        val finalUrl: String,
        val statusCode: Int,
        val contentType: String?,
    ) : IaAudioResolution

    data class Rejected(val reason: String) : IaAudioResolution
}

/** 只校验元数据中的存储主机字段；不接受 scheme、端口、用户信息或 IP 字面量。 */
internal fun validateInternetArchiveStorageHost(rawHost: String): Boolean {
    val host = rawHost.trim()
    if (host.isBlank() || hasControlChar(host) || host.contains('/') || host.contains('\\')) return false
    return ALLOWED_IA_HOST.matches(host)
}

/** 校验元数据 dir 是否为 `/数字/items/identifier` 形式的真实条目目录。 */
internal fun validateInternetArchiveDir(dir: String, identifier: String): Boolean {
    if (dir.isBlank() || hasControlChar(dir) || dir.contains('\\')) return false
    if (FORBIDDEN_ENCODING.containsMatchIn(dir)) return false
    val decoded = runCatching { decodePercent(dir) }.getOrDefault("")
    if (decoded.contains("..") || decoded.contains('\\') || hasControlChar(decoded)) return false
    val normalized = decoded.trimEnd('/')
    if (!Regex("""^/\d{1,6}/items/[A-Za-z0-9._-]+$""").matches(normalized)) return false
    return normalized.substringAfterLast('/') == identifier
}

/** 合法 identifier / fileName 才构造永久下载地址；任何异常输入返回 null。 */
internal fun buildInternetArchiveDownloadUrl(identifier: String, fileName: String): String? {
    if (!IA_IDENTIFIER.matches(identifier)) return null
    if (fileName.isBlank() || fileName.length > 512) return null
    if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) return null
    if (hasControlChar(fileName) || FORBIDDEN_ENCODING.containsMatchIn(fileName)) return null
    return "https://archive.org/download/${percentEncode(identifier)}/${percentEncode(fileName)}"
}

/**
 * 校验 URL 是否为允许的 Internet Archive HTTPS 地址。
 *
 * [requireDownloadPath] 为 true 时要求官方 `/download/{identifier}/{file}` 路径；
 * [requireAudioFile] 为 true 时要求最终路径是音频文件（拒绝允许主机上的非音频路径）。
 */
internal fun validateInternetArchiveUrl(
    rawUrl: String,
    requireDownloadPath: Boolean,
    requireAudioFile: Boolean = requireDownloadPath,
): Boolean {
    if (rawUrl.isBlank() || hasControlChar(rawUrl) || rawUrl.contains('\\')) return false
    if (FORBIDDEN_ENCODING.containsMatchIn(rawUrl)) return false
    val url = runCatching { Url(rawUrl) }.getOrNull() ?: return false
    if (!url.protocol.name.equals("https", ignoreCase = true)) return false
    if (!ALLOWED_IA_HOST.matches(url.host)) return false
    if (url.port != 443 && url.port != -1) return false
    if (!url.user.isNullOrBlank() || !url.password.isNullOrBlank()) return false

    val decodedSegments = url.encodedPath.trim('/').split('/').map { segment ->
        runCatching { decodePercent(segment) }.getOrDefault("")
    }
    if (decodedSegments.any { it.isBlank() || it == "." || it == ".." || hasControlChar(it) || it.contains('\\') }) {
        return false
    }
    if (requireDownloadPath) {
        if (decodedSegments.size < 3) return false
        if (!decodedSegments[0].equals("download", ignoreCase = true)) return false
        val identifier = decodedSegments[1]
        if (!IA_IDENTIFIER.matches(identifier)) return false
    }
    if (requireAudioFile) {
        val last = decodedSegments.lastOrNull() ?: return false
        if (!AUDIO_FILE_EXTENSION.containsMatchIn(last)) return false
        // 最终音频地址必须仍位于条目目录下（/数字/items/标识符/文件 或 /download/标识符/文件）。
        val inItemPath = decodedSegments.size >= 4 && decodedSegments[1].equals("items", ignoreCase = true)
        val inDownloadPath = decodedSegments.size >= 3 && decodedSegments[0].equals("download", ignoreCase = true)
        if (!inItemPath && !inDownloadPath) return false
    }
    return true
}

/**
 * 受控 GET 逐跳解析并固定 Internet Archive 音频最终地址。
 *
 * - 客户端必须配置 `followRedirects = false`，否则 3xx 会被底层自动跟随而绕过校验；
 * - 每一跳都校验主机白名单、HTTPS、端口、用户信息、路径编码与音频扩展名；
 * - 支持绝对/相对/协议相对 Location；缺失、控制字符、非 HTTPS、跨主机一律拒绝；
 * - 检测循环并限制最多 [maxRedirects] 跳；
 * - 最终响应必须为 200/206，Content-Type（若存在）必须为音频/二进制流；
 * - 响应体在检查头部后立即取消，不下载整首音频；超时由注入 HttpClient 的 HttpTimeout 负责。
 */
internal suspend fun resolveInternetArchiveAudioUrl(
    client: HttpClient,
    rawUrl: String,
    headers: Map<String, String> = emptyMap(),
    maxRedirects: Int = 3,
    allowPinnedInitialPath: Boolean = false,
): IaAudioResolution {
    if (!validateInternetArchiveUrl(
            rawUrl = rawUrl,
            requireDownloadPath = !allowPinnedInitialPath,
            requireAudioFile = true,
        )
    ) {
        return IaAudioResolution.Rejected("初始音频地址不是允许的 Internet Archive 官方 HTTPS 音频地址")
    }
    var current = rawUrl
    val visited = mutableSetOf<String>()
    var hop = 0
    while (hop <= maxRedirects) {
        if (!visited.add(current)) return IaAudioResolution.Rejected("重定向循环：$current")
        val valid = validateInternetArchiveUrl(
            rawUrl = current,
            requireDownloadPath = hop == 0 && !allowPinnedInitialPath,
            requireAudioFile = true,
        )
        if (!valid) return IaAudioResolution.Rejected("第 $hop 跳地址未通过 Internet Archive 安全校验：$current")
        val outcome = try {
            client.prepareGet(current) {
                headers.forEach { (name, value) -> this.headers.append(name, value) }
            }.execute { response ->
                val status = response.status.value
                if (status in 300..399) {
                    val location = response.headers[HttpHeaders.Location]?.trim().orEmpty()
                    // 及时释放响应体，避免预检请求下载整首音频。
                    runCatching { response.bodyAsChannel().cancel(null) }
                    if (location.isBlank()) {
                        return@execute RedirectOutcome.Reject("HTTP $status 重定向缺少 Location")
                    }
                    if (hasControlChar(location) || location.contains('\\')) {
                        return@execute RedirectOutcome.Reject("重定向 Location 含控制字符或反斜杠")
                    }
                    val next = resolveRedirectLocation(current, location)
                        ?: return@execute RedirectOutcome.Reject("重定向 Location 非法或不是 HTTPS：$location")
                    RedirectOutcome.Redirect(next)
                } else if (status == 200 || status == 206) {
                    val contentType = response.headers[HttpHeaders.ContentType]?.trim()?.takeIf { it.isNotBlank() }
                    runCatching { response.bodyAsChannel().cancel(null) }
                    if (contentType != null && !AUDIO_CONTENT_TYPE.containsMatchIn(contentType)) {
                        return@execute RedirectOutcome.Reject("最终响应 Content-Type 不是音频：$contentType")
                    }
                    RedirectOutcome.Accept(
                        IaAudioResolution.Allowed(
                            finalUrl = current,
                            statusCode = status,
                            contentType = contentType,
                        ),
                    )
                } else {
                    runCatching { response.bodyAsChannel().cancel(null) }
                    RedirectOutcome.Reject("最终响应 HTTP $status")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return IaAudioResolution.Rejected("音频地址解析网络异常：${e.message ?: e::class.simpleName}")
        }
        when (outcome) {
            is RedirectOutcome.Accept -> return outcome.result
            is RedirectOutcome.Reject -> return IaAudioResolution.Rejected(outcome.reason)
            is RedirectOutcome.Redirect -> {
                current = outcome.nextUrl
                hop += 1
            }
        }
    }
    return IaAudioResolution.Rejected("重定向超过 $maxRedirects 跳上限")
}

private sealed interface RedirectOutcome {
    data class Accept(val result: IaAudioResolution.Allowed) : RedirectOutcome
    data class Reject(val reason: String) : RedirectOutcome
    data class Redirect(val nextUrl: String) : RedirectOutcome
}

/**
 * 解析绝对/相对/协议相对 Location，并把路径中的 `.`/`..` 规范化后重新拼成 HTTPS URL。
 * 非 HTTPS scheme、用户信息、非法端口等留给下一跳统一校验拒绝。
 */
private fun resolveRedirectLocation(currentUrl: String, rawLocation: String): String? {
    val base = runCatching { Url(currentUrl) }.getOrNull() ?: return null
    val location = rawLocation.trim()
    if (location.isBlank()) return null
    val candidate = when {
        location.startsWith("https://", ignoreCase = true) -> location
        location.startsWith("http://", ignoreCase = true) -> return null
        location.startsWith("//") -> "https:$location"
        location.startsWith("/") -> "https://${base.host}$location"
        else -> {
            val baseDir = base.encodedPath.substringBeforeLast('/', missingDelimiterValue = "")
            "https://${base.host}$baseDir/$location"
        }
    }
    val parsed = runCatching { Url(candidate) }.getOrNull() ?: return null
    if (!parsed.protocol.name.equals("https", ignoreCase = true)) return null
    if (!parsed.user.isNullOrBlank() || !parsed.password.isNullOrBlank()) return null
    if (parsed.port != 443 && parsed.port != -1) return null
    val rawPath = parsed.encodedPath
    if (rawPath.contains('\\') || hasControlChar(rawPath)) return null
    val segments = rawPath.split('/').toMutableList()
    val normalized = mutableListOf<String>()
    for (segment in segments) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                if (normalized.isEmpty()) return null
                normalized.removeAt(normalized.lastIndex)
            }
            else -> normalized.add(segment)
        }
    }
    if (normalized.isEmpty()) return null
    val path = "/" + normalized.joinToString("/")
    val query = parsed.encodedQuery.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
    return "https://${parsed.host}$path$query"
}

/** 兼容旧调用：仅返回是否存在可固定的合法音频最终地址。 */
internal suspend fun validateInternetArchiveAudioUrl(
    client: HttpClient,
    rawUrl: String,
    headers: Map<String, String> = emptyMap(),
    maxRedirects: Int = 3,
): Boolean = resolveInternetArchiveAudioUrl(client, rawUrl, headers, maxRedirects) is IaAudioResolution.Allowed

/** K6.10：所有使用 Internet Archive 音频来源的 Provider ID。 */
val INTERNET_ARCHIVE_PROVIDER_IDS: Set<String> = setOf(
    "changqing-internetarchive",
    "yiyin-chinesepop",
    "xinghai-historical",
    "suyin-audiomusic",
    "music-downloader-v6-legal",
)

/** 判断播放来源是否必须经过 Internet Archive 受控重定向校验。 */
fun isInternetArchivePlaybackSource(source: String): Boolean = source in INTERNET_ARCHIVE_PROVIDER_IDS

/**
 * K6.10：应用层实际播放前的受控网络层入口。
 *
 * 对 Internet Archive 来源重新执行逐跳 GET 校验并固定最终地址，避免只依赖 Provider 解析时的
 * 预检结果；非 Internet Archive 来源原样返回。校验失败返回 null，调用方不得把未校验地址交给播放器。
 */
suspend fun resolveInternetArchivePlaybackUrl(
    client: HttpClient,
    payload: PlaybackPayload,
): PlaybackPayload? {
    if (!isInternetArchivePlaybackSource(payload.source)) return payload
    val resolution = resolveInternetArchiveAudioUrl(
        client = client,
        rawUrl = payload.url,
        headers = payload.headers,
        allowPinnedInitialPath = payload.urlResolvedByControlledNetwork,
    )
    val allowed = resolution as? IaAudioResolution.Allowed ?: return null
    return payload.copy(
        url = allowed.finalUrl,
        urlResolvedByControlledNetwork = true,
    )
}

private fun hasControlChar(value: String): Boolean = value.any { it.code in 0..31 || it.code == 127 }
