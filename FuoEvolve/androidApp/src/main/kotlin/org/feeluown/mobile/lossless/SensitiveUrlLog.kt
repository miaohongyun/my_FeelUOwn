package org.feeluown.mobile.lossless

import java.net.URI

/**
 * K6.17-D2：日志 URL 脱敏。
 *
 * Subsonic/Navidrome 把用户名、token、salt 放在 URL query，InternetArchive 的下载链接
 * 也可能带签名参数。普通日志只允许出现 scheme + host + path，禁止输出 query、fragment
 * 与 userinfo，避免把凭据或签名 URL 写入日志。
 */
internal object SensitiveUrlLog {
    fun redact(raw: String): String {
        val uri = runCatching { URI.create(raw) }.getOrNull() ?: return "<invalid-url>"
        if (uri.host.isNullOrBlank() && uri.path.isNullOrBlank()) return "<invalid-url>"
        val scheme = uri.scheme?.takeIf { it.isNotBlank() }?.let { "$it://" }.orEmpty()
        val host = uri.host?.takeIf { it.isNotBlank() } ?: "<unknown-host>"
        val port = uri.takeIf { it.port > 0 }?.port?.let { ":$it" }.orEmpty()
        val path = uri.path?.takeIf { it.isNotBlank() }?.let {
            if (it.length <= MAX_PATH_CHARS) it else it.take(MAX_PATH_CHARS) + "…"
        }.orEmpty()
        return "$scheme$host$port$path"
    }

    private const val MAX_PATH_CHARS = 120
}
