package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.withTimeoutOrNull

/**
 * K6.24-C 流预检结果。
 *
 * 只证明“URL 返回了像真实音频的字节”（流头核验，属于 STREAM_VERIFIED 前半段），
 * 绝不代表解码验证、播放器播放验证或真机出声。
 */
data class StreamPreflightResult(
    val ok: Boolean,
    val container: String? = null,
    val httpStatus: Int? = null,
    val contentLength: Long? = null,
    val bytesRead: Int = 0,
    val reason: String? = null,
)

/** 可注入的流预检接口，便于单测用 fake 响应覆盖各类音频头与错误页。 */
interface StreamPreflightProbe {
    /** 对最终音频 URL 做轻量 Range 预检；[headers] 只会使用清洗后的 Referer/User-Agent。 */
    suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult
}

/**
 * 纯函数：依据响应首字节识别真实音频容器 magic。
 *
 * 覆盖 MP3（ID3 / MPEG 帧同步）、FLAC、M4A/MP4（ftyp）、Ogg、WAV、HLS（#EXTM3U）。
 * 不依据 Content-Type 猜测，避免把 HTML/JSON 错误页当成音频。
 */
fun detectAudioContainer(head: ByteArray): String? {
    if (head.size >= 3 &&
        head[0] == ID3[0] && head[1] == ID3[1] && head[2] == ID3[2]
    ) return "mp3"
    if (head.size >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0) return "mp3"
    if (head.size >= 4) {
        if (head.contentEquals(0..3, FLAC)) return "flac"
        if (head.contentEquals(0..3, OGG)) return "ogg"
        if (head.contentEquals(0..3, RIFF) && head.size >= 12 && head.contentEquals(8..11, WAVE)) return "wav"
        if (head.contentEquals(4..7, FTYP)) return "m4a"
    }
    if (head.size >= 7 && head.contentEquals(0..6, EXT_M3U)) return "hls"
    return null
}

private fun ByteArray.contentEquals(range: IntRange, magic: ByteArray): Boolean {
    if (range.last >= size || range.count() != magic.size) return false
    var i = 0
    for (index in range) {
        if (this[index] != magic[i++]) return false
    }
    return true
}

private val ID3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte())
private val FLAC = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte())
private val OGG = byteArrayOf('O'.code.toByte(), 'g'.code.toByte(), 'g'.code.toByte(), 'S'.code.toByte())
private val RIFF = byteArrayOf('R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte())
private val WAVE = byteArrayOf('W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte())
private val FTYP = byteArrayOf('f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())
private val EXT_M3U = byteArrayOf(
    '#'.code.toByte(), 'E'.code.toByte(), 'X'.code.toByte(), 'T'.code.toByte(),
    'M'.code.toByte(), '3'.code.toByte(), 'U'.code.toByte(),
)

/**
 * Ktor 实现的受控流预检。
 *
 * 安全约束：
 * - 只带清洗后的 Referer/User-Agent 与 `Range: bytes=0-4095`，绝不带 Cookie/Authorization；
 * - 整体超时 [timeoutMillis]（默认 3500ms）；
 * - 最多读取 [maxBytes]（默认 8KB）即关闭响应流，绝不下载完整歌曲；
 * - 手动跟随最多 5 次重定向，每一跳都经过 AggregateUrlPolicy 校验且禁止 HTTPS 降级；
 * - 状态码须 200/206：200 校验 Content-Length >= 32768；206 优先用 Content-Range 的总大小校验
 *   （分段响应的 Content-Length 只是本段长度 4096，不能当作整曲大小误判），无 Content-Range 时要求段长 >= 4096；
 *   magic bytes 必须匹配真实音频容器。
 */
class KtorStreamPreflightProbe(
    private val client: HttpClient,
    private val timeoutMillis: Long = 3_500L,
    private val maxBytes: Int = 8_192,
) : StreamPreflightProbe {

    override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult {
        val initialSafeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrl(url)
            ?: return StreamPreflightResult(ok = false, reason = "音频地址未通过 HTTPS/SSRF 安全校验")
        val safeHeaders = sanitizeCdnHeaders(headers)
        return withTimeoutOrNull(timeoutMillis) {
            runCatching {
                var currentUrl = initialSafeUrl
                val redirectLocations = mutableListOf<String>()
                var hops = 0
                var outcome: StreamPreflightResult? = null
                while (outcome == null) {
                    val step = client.prepareRequest(currentUrl) {
                        method = HttpMethod.Get
                        safeHeaders.forEach { (name, value) -> header(name, value) }
                        header(HttpHeaders.Range, "bytes=0-4095")
                    }.execute { response: HttpResponse ->
                        val code = response.status.value
                        if (code in REDIRECT_STATUS_CODES) {
                            val location = response.headers[HttpHeaders.Location]
                            if (location == null) {
                                ProbeStep(result = StreamPreflightResult(ok = false, httpStatus = code, reason = "重定向缺少 Location"))
                            } else {
                                ProbeStep(redirectTo = resolveRedirectUrl(currentUrl, location))
                            }
                        } else {
                            ProbeStep(result = evaluate(response))
                        }
                    }
                    val next = step.redirectTo
                    if (next == null) {
                        outcome = step.result ?: StreamPreflightResult(ok = false, reason = "流预检空结果")
                    } else {
                        redirectLocations += next
                        val safeNext = AggregateUrlPolicy.validateRedirectChain(initialSafeUrl, redirectLocations)
                        if (safeNext == null || hops >= 5) {
                            outcome = StreamPreflightResult(ok = false, reason = "流预检重定向链未通过安全校验或超过上限")
                        } else {
                            currentUrl = safeNext
                            hops++
                        }
                    }
                }
                outcome
            }.getOrElse { error ->
                StreamPreflightResult(ok = false, reason = "流预检异常：${error.message?.take(80)}")
            }
        } ?: StreamPreflightResult(ok = false, reason = "流预检超时")
    }

    private data class ProbeStep(
        val result: StreamPreflightResult? = null,
        val redirectTo: String? = null,
    )

    private fun resolveRedirectUrl(baseUrl: String, location: String): String {
        val trimmed = location.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            return trimmed
        }
        val schemeEnd = baseUrl.indexOf("://")
        if (schemeEnd <= 0) return trimmed
        val scheme = baseUrl.substring(0, schemeEnd)
        val afterScheme = baseUrl.substring(schemeEnd + 3)
        val slashIndex = afterScheme.indexOf('/')
        val authority = if (slashIndex >= 0) afterScheme.substring(0, slashIndex) else afterScheme
        if (trimmed.startsWith("/")) return "$scheme://$authority$trimmed"
        val path = if (slashIndex >= 0) afterScheme.substring(slashIndex).substringBefore('?') else "/"
        val dir = path.substringBeforeLast('/', "/")
        return "$scheme://$authority$dir/$trimmed"
    }

    private suspend fun evaluate(response: HttpResponse): StreamPreflightResult {
        val status = response.status.value
        if (status != HttpStatusCode.OK.value && status != HttpStatusCode.PartialContent.value) {
            return StreamPreflightResult(ok = false, httpStatus = status, reason = "流预检 HTTP $status")
        }
        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        val rangeTotal = parseContentRangeTotal(response.headers[HttpHeaders.ContentRange])
        if (status == HttpStatusCode.PartialContent.value) {
            when {
                rangeTotal != null && rangeTotal < MIN_AUDIO_SIZE_BYTES -> {
                    return StreamPreflightResult(
                        ok = false,
                        httpStatus = status,
                        contentLength = rangeTotal,
                        reason = "206 总长度 $rangeTotal 过小，疑似试听片段",
                    )
                }
                rangeTotal == null && contentLength != null && contentLength < 4_096L -> {
                    return StreamPreflightResult(
                        ok = false,
                        httpStatus = status,
                        contentLength = contentLength,
                        reason = "206 分段长度 $contentLength 小于请求区间，疑似短片段",
                    )
                }
            }
        } else if (contentLength != null && contentLength < MIN_AUDIO_SIZE_BYTES) {
            return StreamPreflightResult(
                ok = false,
                httpStatus = status,
                contentLength = contentLength,
                reason = "内容长度 $contentLength 过小，疑似错误页或试听片段",
            )
        }
        val buffer = ByteArray(maxBytes)
        var total = 0
        val channel = response.bodyAsChannel()
        while (total < maxBytes) {
            val read = channel.readAvailable(buffer, total, maxBytes - total)
            if (read <= 0) break
            total += read
        }
        val head = buffer.copyOfRange(0, total)
        val container = detectAudioContainer(head)
        if (container == null) {
            val contentType = response.headers[HttpHeaders.ContentType].orEmpty()
            return StreamPreflightResult(
                ok = false,
                httpStatus = status,
                contentLength = contentLength,
                bytesRead = total,
                reason = "响应首字节不是已知音频容器（content-type=$contentType）",
            )
        }
        return StreamPreflightResult(
            ok = true,
            container = container,
            httpStatus = status,
            contentLength = rangeTotal ?: contentLength,
            bytesRead = total,
        )
    }

    private companion object {
        const val MIN_AUDIO_SIZE_BYTES = 32_768L
        val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        /** 解析 `Content-Range: bytes 0-4095/5234567` 的总字节数；`*` 或非法格式返回 null。 */
        fun parseContentRangeTotal(headerValue: String?): Long? {
            if (headerValue.isNullOrBlank()) return null
            val match = Regex("""(?i)^bytes\s+\d+-\d+/(\d+|\*)$""").find(headerValue.trim()) ?: return null
            return match.groupValues[1].toLongOrNull()
        }
    }
}
