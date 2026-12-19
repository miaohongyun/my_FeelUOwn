package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.ProviderBodyLimits
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded

/**
 * K6.5 社区目标独立替代 Provider 的共享网络与许可解析工具。
 *
 * 这里只复用 HTTP 有界读取、参数编码与 CC 许可识别，不共享任何曲库或接口：
 * ccMixter、open.audio、Apple 试听各自拥有独立端点、独立解析器与独立验证证据。
 */

/** 社区来源请求结果分类：公开给 Provider 模型，便于调用方区分网络与上游失败。 */
enum class CommunityFailure {
    None,
    Network,
    Upstream,
    /** K6.10：上游返回 429，调用方应提示稍后重试而不是当成无结果或契约变化。 */
    RateLimited,
}

internal sealed interface CommunityFetchResult {
    data class Success(val body: String) : CommunityFetchResult
    data class Failure(val kind: CommunityFailure) : CommunityFetchResult
}

/** 有界读取 JSON 文本；取消原样上抛，网络与上游错误分开分类。 */
internal suspend fun fetchCommunityText(
    client: HttpClient,
    url: String,
    timeoutMillis: Long = 8_000L,
    headers: Map<String, String> = emptyMap(),
    maxBytes: Int = ProviderBodyLimits.JSON_BYTES,
): CommunityFetchResult = withContext(Dispatchers.Default) {
    val result = withTimeoutOrNull(timeoutMillis) {
        try {
            val response = client.get(url) {
                headers.forEach { (name, value) -> header(name, value) }
            }
            readCommunityResponse(response, maxBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CommunityFetchResult.Failure(CommunityFailure.Network)
        }
    }
    result ?: CommunityFetchResult.Failure(CommunityFailure.Network)
}

/**
 * 以 `application/x-www-form-urlencoded` POST 读取公开页面（K6.7：Open Music Archive 搜索）。
 *
 * 表单值全部用 [percentEncode] 编码，调用方不能注入额外字段；响应仍走统一有界读取与失败分类。
 */
internal suspend fun fetchCommunityFormText(
    client: HttpClient,
    url: String,
    form: Map<String, String>,
    timeoutMillis: Long = 8_000L,
    headers: Map<String, String> = emptyMap(),
    maxBytes: Int = ProviderBodyLimits.JSON_BYTES,
): CommunityFetchResult = withContext(Dispatchers.Default) {
    val encodedForm = form.entries.joinToString("&") { (key, value) ->
        "${percentEncode(key)}=${percentEncode(value)}"
    }
    val result = withTimeoutOrNull(timeoutMillis) {
        try {
            val response = client.post(url) {
                headers.forEach { (name, value) -> header(name, value) }
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(encodedForm)
            }
            readCommunityResponse(response, maxBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            CommunityFetchResult.Failure(CommunityFailure.Network)
        }
    }
    result ?: CommunityFetchResult.Failure(CommunityFailure.Network)
}

private suspend fun readCommunityResponse(
    response: io.ktor.client.statement.HttpResponse,
    maxBytes: Int,
): CommunityFetchResult {
    if (response.status.value == 429) {
        return CommunityFetchResult.Failure(CommunityFailure.RateLimited)
    }
    if (response.status.value !in 200..299) {
        return CommunityFetchResult.Failure(CommunityFailure.Upstream)
    }
    return when (val bounded = readProviderBodyBounded(response, maxBytes)) {
        is BoundedBodyRead.Ok -> CommunityFetchResult.Success(bounded.text)
        is BoundedBodyRead.TooLarge -> CommunityFetchResult.Failure(CommunityFailure.Upstream)
    }
}

/** 只编码查询参数值；不允许调用方注入额外查询参数。 */
internal fun percentEncode(value: String): String = buildString {
    for (byte in value.encodeToByteArray()) {
        val code = byte.toInt() and 0xff
        if (code in 0x30..0x39 || code in 0x41..0x5a || code in 0x61..0x7a ||
            code == 0x2d || code == 0x2e || code == 0x5f || code == 0x7e
        ) {
            append(code.toChar())
        } else {
            append('%')
            append("0123456789ABCDEF"[code ushr 4])
            append("0123456789ABCDEF"[code and 15])
        }
    }
}

/** 逐段编码相对路径，保留 `/` 分隔符（K6.7：Open Music Archive 音频文件名含空格）。 */
internal fun percentEncodePath(path: String): String =
    path.trimStart('/').split('/').joinToString("/") { percentEncode(it) }

/** 解码 [percentEncode] 生成的值；格式非法时原样返回，不抛异常。 */
internal fun decodePercent(value: String): String {
    if ('%' !in value) return value
    val bytes = ArrayList<Byte>(value.length)
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        if (ch == '%' && index + 2 < value.length) {
            val code = value.substring(index + 1, index + 3).toIntOrNull(16)
            if (code != null) {
                bytes += code.toByte()
                index += 3
                continue
            }
        }
        bytes.addAll(ch.toString().encodeToByteArray().toList())
        index += 1
    }
    return bytes.toByteArray().decodeToString()
}

/** 解析后的标准 CC 许可代码与条款链接。 */
data class StandardCcLicense(
    val code: String,
    val url: String?,
)

/**
 * 从 CC 条款 URL 或许可代码解析标准 CC 组合。
 *
 * 只识别明确的标准组合（BY / BY-SA / BY-NC / BY-NC-SA / BY-ND / BY-NC-ND / CC0），
 * 其它自定义许可（如 Sampling+）返回 null，由调用方保留原始许可文本并保守处理。
 */
internal fun parseStandardCcLicense(url: String?, codeHint: String? = null): StandardCcLicense? {
    val rawUrl = url?.trim().orEmpty()
    val hint = codeHint?.trim()?.lowercase().orEmpty()

    val urlToken = Regex("""creativecommons\.org/licenses/([a-z-]+)""", RegexOption.IGNORE_CASE)
        .find(rawUrl)?.groupValues?.get(1)?.lowercase()
    val zeroFromUrl = rawUrl.contains("creativecommons.org/publicdomain/zero", ignoreCase = true)
    val zeroFromHint = hint.startsWith("cc0") || hint.contains("cc-zero") || hint.contains("zero")
    val hintToken = hint.removePrefix("cc-")
        .removePrefix("cc0-")
        .replace(Regex("""-\d+(\.\d+)?$"""), "")
        .replace('_', '-')
        .trim('-')
    val token = when {
        zeroFromUrl || zeroFromHint -> "zero"
        !urlToken.isNullOrBlank() -> urlToken
        hintToken.isNotBlank() -> hintToken
        else -> return null
    }
    val code = when (token) {
        "by" -> "BY"
        "by-sa" -> "BY-SA"
        "by-nc" -> "BY-NC"
        "by-nc-sa" -> "BY-NC-SA"
        "by-nd" -> "BY-ND"
        "by-nc-nd" -> "BY-NC-ND"
        "zero", "cc0" -> "CC0"
        else -> return null
    }
    val licenseUrl = when {
        rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
        code == "CC0" -> "https://creativecommons.org/publicdomain/zero/1.0/"
        else -> "https://creativecommons.org/licenses/${code.lowercase()}/4.0/"
    }
    return StandardCcLicense(code = code, url = licenseUrl)
}

/** 把标准 CC 代码转成展示名：CC0 保持 `CC0`，其它为 `CC BY` 形式，避免出现 `CC CC0`。 */
internal fun ccLicenseDisplayName(code: String): String = if (code == "CC0") "CC0" else "CC $code"

/** 把 `3:01` / `1:02:03` 形式的时长解析为秒。 */
internal fun parseClockDuration(raw: String): Int? {
    val parts = raw.trim().split(':').mapNotNull { it.toIntOrNull() }
    return when (parts.size) {
        2 -> parts[0] * 60 + parts[1]
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        else -> null
    }
}

/**
 * 解码 HTML 实体（K6.6：FMA / Scott Buckley / OpenGameArt 的页面内嵌 JSON 与标题都需要）。
 *
 * 只处理常见命名实体和十进制数字实体，未知实体原样保留，避免误伤正文。
 */
internal fun decodeHtmlEntities(raw: String): String {
    var text = raw
        .replace("&amp;", "&")
        .replace("&#038;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#039;", "'")
        .replace("&#39;", "'")
        .replace("&#8217;", "’")
        .replace("&#8216;", "‘")
        .replace("&#8220;", "“")
        .replace("&#8221;", "”")
        .replace("&#8211;", "–")
        .replace("&#8212;", "—")
        .replace("&nbsp;", " ")
    text = Regex("""&#(\d+);""").replace(text) { match ->
        val code = match.groupValues[1].toIntOrNull()
        if (code != null && code in 32..0x10FFFF) code.toChar().toString() else match.value
    }
    return text
}

/** 去掉 HTML 标签并压缩空白，用于把搜索结果描述转成纯文本。 */
internal fun stripHtmlTags(raw: String): String =
    decodeHtmlEntities(raw.replace(Regex("""<[^>]+>"""), " "))
        .replace(Regex("""\s+"""), " ")
        .trim()
