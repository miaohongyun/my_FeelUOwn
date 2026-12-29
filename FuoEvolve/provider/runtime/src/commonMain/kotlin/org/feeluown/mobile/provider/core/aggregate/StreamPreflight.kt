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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.feeluown.mobile.provider.core.network.currentTimeMillis

/**
 * K6.26-C：流预检失败分类（供调度器映射为准确的 AggregateFailureKind）。
 *
 * - [HttpStatus]：非 200/206 响应；
 * - [InvalidMagic]：首字节不是已知音频容器；
 * - [PreviewBitrate]：总长度相对期望时长估算码率过低，疑似试听片段；
 * - [Timeout]：预检整体或单跳预算耗尽；
 * - [DnsRejected]：URL 未通过 HTTPS/SSRF/DNS 安全校验；
 * - [RedirectInvalid]：重定向链非法或超过上限；
 * - [EmptyBody]：响应为空/分段过短；
 * - [Network]：预检过程抛出异常。
 */
enum class StreamPreflightFailureKind {
    HttpStatus,
    InvalidMagic,
    PreviewBitrate,
    Timeout,
    DnsRejected,
    RedirectInvalid,
    EmptyBody,
    Network,
}

/**
 * K6.24-C / K6.25-B / K6.26-C 流预检结果。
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
    /** K6.25-B：Content-Range 声明的整曲总字节数（无该头时为 null）。 */
    val contentRangeTotalBytes: Long? = null,
    /** K6.25-B：响应为 chunked/无长度信息，未验证完整曲目长度。 */
    val lengthUnverified: Boolean = false,
    /** K6.25-B：按总字节数与期望时长估算的平均码率（kbps）。 */
    val estimatedBitrateKbps: Int? = null,
    /** K6.26-C：失败分类；ok=true 时为 null。 */
    val failureCategory: StreamPreflightFailureKind? = null,
)

/** 可注入的流预检接口，便于单测用 fake 响应覆盖各类音频头与错误页。 */
interface StreamPreflightProbe {
    /** 对最终音频 URL 做轻量 Range 预检；[headers] 只会使用清洗后的 Referer/User-Agent。 */
    suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult

    /**
     * K6.25-B：带期望时长的预检；用于按 Content-Range/Content-Length 总长度对比
     * 期望时长 × 最低合理码率拦截 30 秒试听片段。默认实现回退到两参版本。
     */
    suspend fun probe(
        url: String,
        headers: Map<String, String>,
        expectedDurationMs: Long?,
    ): StreamPreflightResult = probe(url, headers)

    /**
     * K6.26-C：带调用方剩余预算的预检；[timeoutMs] 由调度器按单线 deadline 剩余量传入，
     * 预检实现必须把总耗时限制在 min(自身配置超时, timeoutMs) 内，绝不另起满额超时。
     * 默认实现回退到三参版本，兼容既有 fake。
     */
    suspend fun probe(
        url: String,
        headers: Map<String, String>,
        expectedDurationMs: Long?,
        timeoutMs: Long,
    ): StreamPreflightResult = probe(url, headers, expectedDurationMs)
}

/**
 * K6.28-C1：时长覆盖率判定结果（硬拒与软 outlier 双参考码率分离）。
 *
 * [impliedDurationMs] / [hardCoverage] 为按保守物理下限（128k 地板）推算的结果，用于硬拒；
 * [coverage] 为按质量档参考码率推算的软覆盖率（兼容旧测试字段），用于 [durationOutlier] 软降级；
 * [rejectAsPreview] 为 [hardCoverage] < 0.70 的残曲/试听片段硬拒标志（映射为 PreviewOnly，不冷却整个后端）；
 * [durationOutlier] 为 [coverage] 不在 [0.85, 1.20] 的偏离软降级标志（视同 lengthUnverified 归入 soft winner）。
 */
internal data class DurationCoverageAssessment(
    val impliedDurationMs: Long? = null,
    val coverage: Double? = null,
    val hardCoverage: Double? = null,
    val rejectAsPreview: Boolean = false,
    val durationOutlier: Boolean = false,
    val reason: String? = null,
)

/**
 * K6.28-C1 纯函数：把「确定无源残曲的硬拒」与「VBR 音质偏离的软降级」分开判定。
 *
 * 硬拒只看保守物理下限 [HARD_REJECT_FLOOR_KBPS]（128k，后端诚实声明更低码率时尊重声明）：
 * 只有按最保守码率推算都装不下期望时长 70% 时才判 PreviewOnly；软 outlier 仍按质量档参考码率
 * （320k→320、192k→192、其余→128）计算，保持 K6.27 的 soft winner 优先逻辑。
 *
 * 数学自检：
 * - 54.5s@320k 伪装残曲 2,180,000 B：按 128k 推算 2,180,000*8/128 = 136,250ms，
 *   对 215s 覆盖率 0.634 < 0.70 → 依然硬拒成功；
 * - 30s@320k 试听 1,200,000 B 对 240s：按 128k 推算 75,000ms，覆盖率 0.3125 → 硬拒；
 * - LAME V0 平均 180kbps 的完整 215s 曲目（4,837,500 B，标称 320k）：按 128k 推算 302.3s，
 *   硬覆盖率 1.41 ≥ 0.70 → 绝不硬拒（软覆盖率 0.563 只可能标 durationOutlier，不剥夺试播）。
 *
 * 单位校验：`totalBytes * 8.0 / bitrateKbps` 的结果为毫秒
 * （bits ÷ kbits/s = 秒 × 1000 = 毫秒）。
 *
 * 无损（flac 容器 + 无损声明）只记录推算时长、不做硬拒也不判 outlier，避免误杀压缩率差异。
 */
internal fun evaluateDurationCoverage(
    totalBytes: Long?,
    expectedDurationMs: Long?,
    quality: String,
    declaredBitrateKbps: Int?,
    isLossless: Boolean,
    container: String?,
    lengthUnverified: Boolean = false,
): DurationCoverageAssessment {
    if (totalBytes == null || totalBytes <= 0L || lengthUnverified ||
        expectedDurationMs == null || expectedDurationMs < DURATION_COVERAGE_MIN_EXPECTED_MS
    ) {
        return DurationCoverageAssessment()
    }
    val lossless = isLossless && container == "flac"
    val qualityRef = when (quality.trim().lowercase()) {
        "320k" -> 320.0
        "192k" -> 192.0
        else -> 128.0
    }
    // 无损压缩率差异大，仅用宽松参考码率记录推算时长，不硬拒不判 outlier。
    if (lossless) {
        val impliedDurationMs = (totalBytes.toDouble() * 8.0 / LOSSLESS_REFERENCE_KBPS).toLong()
        val coverage = impliedDurationMs.toDouble() / expectedDurationMs.toDouble()
        return DurationCoverageAssessment(impliedDurationMs = impliedDurationMs, coverage = coverage)
    }
    val honestLow = declaredBitrateKbps?.takeIf { it in 1..qualityRef.toInt() }?.toDouble()
    val hardFloorKbps = declaredBitrateKbps?.takeIf { it in 1..HARD_REJECT_FLOOR_KBPS.toInt() }?.toDouble()
        ?: HARD_REJECT_FLOOR_KBPS
    val softRefKbps = honestLow ?: qualityRef
    // 硬拒口径：按保守 128k 下限推算可播时长（下限口径，越宽松越不容易误杀）。
    val hardImpliedDurationMs = (totalBytes.toDouble() * 8.0 / hardFloorKbps).toLong()
    val hardCoverage = hardImpliedDurationMs.toDouble() / expectedDurationMs.toDouble()
    if (hardCoverage < DURATION_COVERAGE_HARD_REJECT) {
        return DurationCoverageAssessment(
            impliedDurationMs = hardImpliedDurationMs,
            coverage = hardCoverage,
            hardCoverage = hardCoverage,
            rejectAsPreview = true,
            reason = "按保守 ${hardFloorKbps.toInt()}k 下限推算可播 ${hardImpliedDurationMs / 1000}s，" +
                "低于期望 ${expectedDurationMs / 1000}s 的 ${(DURATION_COVERAGE_HARD_REJECT * 100).toInt()}%" +
                "（覆盖率 ${(hardCoverage * 100).toInt()}%），疑似残曲/试听片段",
        )
    }
    // 软降级口径：按质量档参考码率计算，只影响 soft winner 优先级，不硬拒。
    val softImpliedDurationMs = (totalBytes.toDouble() * 8.0 / softRefKbps).toLong()
    val softCoverage = softImpliedDurationMs.toDouble() / expectedDurationMs.toDouble()
    val outlier = softCoverage < DURATION_COVERAGE_OUTLIER_LOW || softCoverage > DURATION_COVERAGE_OUTLIER_HIGH
    return DurationCoverageAssessment(
        impliedDurationMs = hardImpliedDurationMs,
        coverage = softCoverage,
        hardCoverage = hardCoverage,
        durationOutlier = outlier,
    )
}

/** K6.28-C1：时长覆盖率门禁阈值（仅期望时长 >= 60s 时启用，避免误杀短歌）。 */
private const val DURATION_COVERAGE_MIN_EXPECTED_MS = 60_000L
private const val HARD_REJECT_FLOOR_KBPS = 128.0
private const val DURATION_COVERAGE_HARD_REJECT = 0.70
private const val DURATION_COVERAGE_OUTLIER_LOW = 0.85
private const val DURATION_COVERAGE_OUTLIER_HIGH = 1.20
private const val LOSSLESS_REFERENCE_KBPS = 1_200.0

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
 * - 整体超时取 min(自身 [timeoutMillis], 调用方传入的剩余预算)，逐跳重定向共享同一绝对 deadline，
 *   不会每跳重置满额超时而拖垮调度总预算；
 * - 最多读取 [maxBytes]（默认 8KB）即关闭响应流，绝不下载完整歌曲；
 * - 手动跟随最多 5 次重定向，每一跳都经过 AggregateUrlPolicy 校验（含 DNS 解析后 IP）且禁止 HTTPS 降级；
 * - 状态码须 200/206：200 校验 Content-Length >= 32768；206 优先用 Content-Range 的总大小校验
 *   （分段响应的 Content-Length 只是本段长度 4096，不能当作整曲大小误判），无 Content-Range 时要求段长 >= 4096；
 *   magic bytes 必须匹配真实音频容器；
 * - K6.26-C：传入 expectedDurationMs 且期望时长 >= 60s 时，按总字节数估算平均码率，
 *   低于 64kbps 判定为疑似试听片段（240s 歌曲的 30s@320k 试听仅约 40kbps；正常 128k 整曲约 100~135kbps 不误杀）；
 *   期望时长 < 60s 的短歌不按码率误杀；chunked/无长度响应标记 lengthUnverified 并降低调度优先级。
 */
class KtorStreamPreflightProbe(
    private val client: HttpClient,
    private val timeoutMillis: Long = 2_500L,
    private val maxBytes: Int = 8_192,
) : StreamPreflightProbe {

    override suspend fun probe(url: String, headers: Map<String, String>): StreamPreflightResult =
        probe(url, headers, null, timeoutMillis)

    override suspend fun probe(
        url: String,
        headers: Map<String, String>,
        expectedDurationMs: Long?,
    ): StreamPreflightResult = probe(url, headers, expectedDurationMs, timeoutMillis)

    override suspend fun probe(
        url: String,
        headers: Map<String, String>,
        expectedDurationMs: Long?,
        timeoutMs: Long,
    ): StreamPreflightResult {
        val effectiveTimeoutMs = minOf(timeoutMillis, timeoutMs).coerceAtLeast(1L)
        val deadlineMs = currentTimeMillis() + effectiveTimeoutMs
        val initialSafeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns(url)
            ?: return StreamPreflightResult(
                ok = false,
                reason = "音频地址未通过 HTTPS/SSRF 安全校验",
                failureCategory = StreamPreflightFailureKind.DnsRejected,
            )
        val safeHeaders = sanitizeCdnHeaders(headers)
        return withTimeoutOrNull(effectiveTimeoutMs) {
            runCatching {
                var currentUrl = initialSafeUrl
                val redirectLocations = mutableListOf<String>()
                var hops = 0
                var outcome: StreamPreflightResult? = null
                while (outcome == null) {
                    // K6.26-C：每跳只能使用总 deadline 的剩余预算，绝不重置满额超时。
                    val remainingMs = deadlineMs - currentTimeMillis()
                    if (remainingMs <= 0L) {
                        outcome = timeoutResult()
                        break
                    }
                    val step = withTimeoutOrNull(remainingMs) {
                        client.prepareRequest(currentUrl) {
                            method = HttpMethod.Get
                            safeHeaders.forEach { (name, value) -> header(name, value) }
                            header(HttpHeaders.Range, "bytes=0-4095")
                        }.execute { response: HttpResponse ->
                            val code = response.status.value
                            if (code in REDIRECT_STATUS_CODES) {
                                val location = response.headers[HttpHeaders.Location]
                                if (location == null) {
                                    ProbeStep(
                                        result = StreamPreflightResult(
                                            ok = false,
                                            httpStatus = code,
                                            reason = "重定向缺少 Location",
                                            failureCategory = StreamPreflightFailureKind.RedirectInvalid,
                                        ),
                                    )
                                } else {
                                    // K6.27-A3-7：Location 无法解析（非法 scheme/空串等）直接判 RedirectInvalid，
                                    // 不再回退为自身 URL 原地空转重试耗预检预算。
                                    val resolved = AggregateUrlPolicy.resolveRedirectLocation(currentUrl, location)
                                    if (resolved == null) {
                                        ProbeStep(
                                            result = StreamPreflightResult(
                                                ok = false,
                                                httpStatus = code,
                                                reason = "重定向 Location 无法解析或非法",
                                                failureCategory = StreamPreflightFailureKind.RedirectInvalid,
                                            ),
                                        )
                                    } else {
                                        ProbeStep(redirectTo = resolved)
                                    }
                                }
                            } else {
                                ProbeStep(result = evaluate(response, expectedDurationMs))
                            }
                        }
                    } ?: ProbeStep(result = timeoutResult())
                    val next = step.redirectTo
                    if (next == null) {
                        outcome = step.result ?: StreamPreflightResult(
                            ok = false,
                            reason = "流预检空结果",
                            failureCategory = StreamPreflightFailureKind.EmptyBody,
                        )
                    } else {
                        redirectLocations += next
                        val safeNext = AggregateUrlPolicy.validateRedirectChainWithDns(initialSafeUrl, redirectLocations)
                        if (safeNext == null || hops >= 5) {
                            outcome = StreamPreflightResult(
                                ok = false,
                                reason = "流预检重定向链未通过安全校验或超过上限",
                                failureCategory = StreamPreflightFailureKind.RedirectInvalid,
                            )
                        } else {
                            currentUrl = safeNext
                            hops++
                        }
                    }
                }
                outcome
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                StreamPreflightResult(
                    ok = false,
                    reason = "流预检异常：${error.message?.take(80)}",
                    failureCategory = StreamPreflightFailureKind.Network,
                )
            }
        } ?: timeoutResult()
    }

    private data class ProbeStep(
        val result: StreamPreflightResult? = null,
        val redirectTo: String? = null,
    )

    private fun timeoutResult(): StreamPreflightResult = StreamPreflightResult(
        ok = false,
        reason = "流预检超时",
        failureCategory = StreamPreflightFailureKind.Timeout,
    )

    private suspend fun evaluate(
        response: HttpResponse,
        expectedDurationMs: Long?,
    ): StreamPreflightResult {
        val status = response.status.value
        if (status != HttpStatusCode.OK.value && status != HttpStatusCode.PartialContent.value) {
            return StreamPreflightResult(
                ok = false,
                httpStatus = status,
                reason = "流预检 HTTP $status",
                failureCategory = StreamPreflightFailureKind.HttpStatus,
            )
        }
        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        val rangeTotal = parseContentRangeTotal(response.headers[HttpHeaders.ContentRange])
        val totalBytes = when {
            status == HttpStatusCode.PartialContent.value -> rangeTotal
            else -> contentLength
        }
        if (status == HttpStatusCode.PartialContent.value) {
            when {
                rangeTotal != null && rangeTotal < MIN_AUDIO_SIZE_BYTES -> {
                    return StreamPreflightResult(
                        ok = false,
                        httpStatus = status,
                        contentLength = rangeTotal,
                        contentRangeTotalBytes = rangeTotal,
                        reason = "206 总长度 $rangeTotal 过小，疑似试听片段",
                        failureCategory = StreamPreflightFailureKind.PreviewBitrate,
                    )
                }
                rangeTotal == null && contentLength != null && contentLength < 4_096L -> {
                    return StreamPreflightResult(
                        ok = false,
                        httpStatus = status,
                        contentLength = contentLength,
                        reason = "206 分段长度 $contentLength 小于请求区间，疑似短片段",
                        failureCategory = StreamPreflightFailureKind.EmptyBody,
                    )
                }
            }
        } else if (contentLength != null && contentLength < MIN_AUDIO_SIZE_BYTES) {
            return StreamPreflightResult(
                ok = false,
                httpStatus = status,
                contentLength = contentLength,
                reason = "内容长度 $contentLength 过小，疑似错误页或试听片段",
                failureCategory = StreamPreflightFailureKind.PreviewBitrate,
            )
        }
        // K6.26-C：总长度 vs 期望时长 → 估算平均码率；期望时长 >= 60s 且低于 64kbps 判疑似试听。
        var estimatedBitrateKbps: Int? = null
        if (totalBytes != null && totalBytes > 0 && expectedDurationMs != null && expectedDurationMs >= MIN_BITRATE_CHECK_DURATION_MS) {
            val estimatedBps = totalBytes * 8_000.0 / expectedDurationMs
            estimatedBitrateKbps = (estimatedBps / 1_000.0).toInt()
            if (estimatedBps < MIN_ESTIMATED_BPS) {
                return StreamPreflightResult(
                    ok = false,
                    httpStatus = status,
                    contentLength = totalBytes,
                    contentRangeTotalBytes = rangeTotal,
                    estimatedBitrateKbps = estimatedBitrateKbps,
                    reason = "总长度 $totalBytes 对应约 ${estimatedBitrateKbps}kbps，低于 ${(MIN_ESTIMATED_BPS / 1_000).toInt()}kbps，疑似试听片段",
                    failureCategory = StreamPreflightFailureKind.PreviewBitrate,
                )
            }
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
                failureCategory = StreamPreflightFailureKind.InvalidMagic,
            )
        }
        val lengthUnverified = status == HttpStatusCode.OK.value && contentLength == null
        return StreamPreflightResult(
            ok = true,
            container = container,
            httpStatus = status,
            contentLength = rangeTotal ?: contentLength,
            bytesRead = total,
            contentRangeTotalBytes = rangeTotal,
            lengthUnverified = lengthUnverified,
            estimatedBitrateKbps = estimatedBitrateKbps,
        )
    }

    private companion object {
        const val MIN_AUDIO_SIZE_BYTES = 32_768L
        /** K6.26-C：64kbps——低于该估算码率的“整曲”基本是试听片段或损坏流；正常 128k 整曲约 100~135kbps 不误杀。 */
        const val MIN_ESTIMATED_BPS = 64_000.0
        /** K6.26-C：期望时长小于 60s 的短歌不按码率判试听，避免误杀真实短曲。 */
        const val MIN_BITRATE_CHECK_DURATION_MS = 60_000L
        val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        /** 解析 `Content-Range: bytes 0-4095/5234567` 的总字节数；`*` 或非法格式返回 null。 */
        fun parseContentRangeTotal(headerValue: String?): Long? {
            if (headerValue.isNullOrBlank()) return null
            val match = Regex("""(?i)^bytes\s+\d+-\d+/(\d+|\*)$""").find(headerValue.trim()) ?: return null
            return match.groupValues[1].toLongOrNull()
        }
    }
}
