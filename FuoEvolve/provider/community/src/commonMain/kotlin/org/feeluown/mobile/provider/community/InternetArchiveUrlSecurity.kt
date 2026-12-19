package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.request.head
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException

/**
 * K6.9：Internet Archive 音频地址安全策略。
 *
 * 使用官方永久下载地址 `https://archive.org/download/{identifier}/{filename}`，
 * 不依赖元数据里的 d1/d2/server 拼接。播放前逐跳校验重定向，最终主机必须仍属于
 * Internet Archive 的 HTTPS 主机范围；任何域名、端口、路径、控制字符异常都直接拒绝。
 */

/** Internet Archive 官方允许的静态文件主机；采用完整主机名边界，不做包含匹配。 */
private val ALLOWED_IA_HOST = Regex(
    """^(?:archive\.org|www\.archive\.org|ia\d{2,6}\.(?:us|ca)\.archive\.org|dn\d{2,6}\.(?:us|ca)\.archive\.org)$""",
    RegexOption.IGNORE_CASE,
)

/** identifier 只接受 Internet Archive 常见安全字符，避免路径注入。 */
internal val IA_IDENTIFIER = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$""")

private val FORBIDDEN_ENCODING = Regex("""%2e%2e|%2f|%5c""", RegexOption.IGNORE_CASE)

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
 * [requireDownloadPath] 为 true 时要求官方 `/download/{identifier}/{file}` 路径，
 * 用于播放前的初始 URL；重定向后的存储节点使用各自真实路径，因此只校验主机和通用安全条件。
 */
internal fun validateInternetArchiveUrl(rawUrl: String, requireDownloadPath: Boolean): Boolean {
    if (rawUrl.isBlank() || hasControlChar(rawUrl) || rawUrl.contains('\\')) return false
    if (FORBIDDEN_ENCODING.containsMatchIn(rawUrl)) return false
    val url = runCatching { Url(rawUrl) }.getOrNull() ?: return false
    if (!url.protocol.name.equals("https", ignoreCase = true)) return false
    if (!ALLOWED_IA_HOST.matches(url.host)) return false
    if (url.port != 443 && url.port != -1) return false
    if (!url.user.isNullOrBlank() || !url.password.isNullOrBlank()) return false
    if (!requireDownloadPath) return true

    val segments = url.encodedPath.trim('/').split('/')
    if (segments.size < 3) return false
    if (!segments[0].equals("download", ignoreCase = true)) return false
    val identifier = runCatching { decodePercent(segments[1]) }.getOrDefault("")
    return IA_IDENTIFIER.matches(identifier) && segments.drop(2).all { it.isNotBlank() }
}

/**
 * 播放前逐跳校验音频重定向。
 *
 * 客户端必须配置 `followRedirects = false`，这样 3xx 会暴露给本函数逐跳验证；
 * 最多 [maxRedirects] 跳。请求超时由注入 HttpClient 的 HttpTimeout 插件统一负责，
 * 重试/超时异常和网络异常一样返回 false，不静默回退地址。
 */
internal suspend fun validateInternetArchiveAudioUrl(
    client: HttpClient,
    rawUrl: String,
    headers: Map<String, String> = emptyMap(),
    maxRedirects: Int = 3,
): Boolean {
    var current = rawUrl
    repeat(maxRedirects + 1) { hop ->
        if (!validateInternetArchiveUrl(current, requireDownloadPath = hop == 0)) return false
        val response = try {
            client.head(current) {
                headers.forEach { (name, value) -> this.headers.append(name, value) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        }
        val status = response.status.value
        if (status in setOf(200, 206)) return true
        if (status in 300..399) {
            val location = response.headers[HttpHeaders.Location]?.trim().orEmpty()
            if (!location.startsWith("https://", ignoreCase = true)) return false
            current = location
            return@repeat
        }
        return false
    }
    return false
}

private fun hasControlChar(value: String): Boolean = value.any { it.code in 0..31 || it.code == 127 }
