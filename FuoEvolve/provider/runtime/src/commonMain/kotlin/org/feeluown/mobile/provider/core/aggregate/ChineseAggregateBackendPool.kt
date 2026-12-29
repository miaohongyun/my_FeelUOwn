package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded
import kotlin.time.Duration.Companion.seconds

/**
 * K6.24-A：统一中文聚合后端池（宿主主链 `stellarwave-aggregate` 使用）。
 *
 * 设计：
 * - 把此前分散在 `stellarwave` / `publicweb` / `quandouya` 三个聚合壳里的已审计后端统一到
 *   `:provider:runtime`，由单一宿主承载，避免同一公开搜索接口被重复打三次；
 * - 每个后端声明 [AggregateBackendSpec.supportedPlatforms] 与 [AggregateBackendSpec.upstreamKey]，
 *   调度器按 [AggregateResolveRequest.platformIds] 交集匹配后端并取对应平台 ID 直解；
 * - 同一底层接口（如 gdstudio）只保留一个 [upstreamKey]，避免同轮重复请求；
 * - 出站仍严格 HTTPS + host 白名单 + 有界读取 + 试听片段拒绝；音频 CDN 请求头在调度器层
 *   剥离 Cookie/Authorization，仅保留 Referer/User-Agent；
 * - 本文件不包含任何第三方脚本内嵌的秘密字面值。
 */
object ChineseAggregateBackendPool {

    const val SOURCE_ID = "stellarwave-aggregate"
    const val GDSTUDIO_HOST = "music-api.gdstudio.xyz"
    const val VKEYS_HOST = "api.vkeys.cn"
    const val XUNHUISI_HOST = "api.xunhuisi.store"
    const val BILEIZHEN_HOST = "api.bileizhen.top"
    const val XINGHAI_HOST = "yy.kxwa.top"

    /** 统一后端池：网易 / QQ / 酷狗三方向，按 upstreamKey 去重。 */
    val UNIFIED_BACKEND_SPECS: List<AggregateBackendSpec> = listOf(
        spec(
            backendId = "gdstudio-wy",
            platform = AggregatePlatform.Netease,
            supportedPlatforms = setOf(AggregatePlatform.Netease),
            // K6.26-B：直连实测长期超时/极低成功率，优先级从 10 降到 90（最后兜底），
            // 首批并发槽让给 vkeys / bileizhen / xinghai-kg 等高成功率来源；仍保留 Enabled 以便
            // 显式 allowedBackendIds 或前面全失败时兜底。
            priority = 90,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "gdstudio-api-php",
            operatorName = "gdstudio 音乐 API（第三方公开接口，条款未核实）",
            endpointHost = GDSTUDIO_HOST,
            notes = "网易云 320k mp3 / FLAC 完整曲目；K6.26 直连实测长期超时，降权为最后兜底，不再占首批并发槽。",
        ),
        spec(
            backendId = "vkeys-v3-tx",
            platform = AggregatePlatform.QQMusic,
            supportedPlatforms = setOf(AggregatePlatform.QQMusic),
            priority = 10,
            qualitySupport = setOf("320k"),
            upstreamKey = "vkeys-api",
            operatorName = "落月 API（api.vkeys.cn，第三方公开接口，条款未核实）",
            endpointHost = VKEYS_HOST,
            notes = "QQ 音乐 v3 song/link quality=8 → 320k mp3 完整曲目；qualitySupport 如实只声明到 320k，请求 flac 时按降级档处理。",
        ),
        spec(
            backendId = "xunhuisi-qq",
            platform = AggregatePlatform.QQMusic,
            supportedPlatforms = setOf(AggregatePlatform.QQMusic),
            // K6.28-B3：低频 5 样本矩阵有效 ID 3/3 成功（P50 73ms），升至仅次于 vkeys 的首批快源。
            priority = 15,
            qualitySupport = setOf("192k"),
            upstreamKey = "xunhuisi-store",
            operatorName = "巡回寺 API（api.xunhuisi.store，第三方公开接口，条款未核实）",
            endpointHost = XUNHUISI_HOST,
            notes = "QQ 音乐 Song.php 返回 AAC-LC m4a 直链，ffprobe 实测约 192kbps；K6.28 矩阵有效 ID 3/3 成功（P50 73ms）。",
        ),
        spec(
            backendId = "bileizhen-wy",
            platform = AggregatePlatform.Netease,
            supportedPlatforms = setOf(AggregatePlatform.Netease),
            priority = 30,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "bileizhen-top",
            operatorName = "北雷镇 API（api.bileizhen.top，第三方公开接口，条款未核实）",
            endpointHost = BILEIZHEN_HOST,
            notes = "网易云接口 302 跳转网易云 CDN（兼容 200 JSON {url}），手工逐跳校验并升级 HTTPS。",
        ),
        spec(
            backendId = "xinghai-wy",
            platform = AggregatePlatform.Netease,
            supportedPlatforms = setOf(AggregatePlatform.Netease),
            // K6.28-B3：直连 5 样本 0/5（4 次超时 + 1 次网络错误），降权为第二梯队补位。
            priority = 60,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "xinghai-kxwa-wy",
            operatorName = "星海音乐源（yy.kxwa.top，第三方统一接口，条款未核实）",
            endpointHost = XINGHAI_HOST,
            notes = "types=url source=netease；K6.28 直连实测成功率 0/5，降权补位避免占首批槽位与触发跨曲冷却；单独 upstreamKey 避免与 xinghai-kg 去重锁死。",
        ),
        spec(
            backendId = "xinghai-kg",
            platform = AggregatePlatform.Kugou,
            supportedPlatforms = setOf(AggregatePlatform.Kugou),
            // K6.28-B3：直连 5 样本 0/5 全超时，移出首批前 3 优先级序列，降权补位。
            priority = 60,
            qualitySupport = setOf("320k"),
            upstreamKey = "xinghai-kxwa-kg",
            operatorName = "星海音乐源（yy.kxwa.top，第三方统一接口，条款未核实）",
            endpointHost = XINGHAI_HOST,
            notes = "types=url source=kugou 返回 320k mp3（fsandroid.tx.kugou.com）；K6.28 直连实测成功率 0/5（5 次全超时），降权补位避免占首批槽位与触发跨曲冷却。",
        ),
    )

    private fun spec(
        backendId: String,
        platform: AggregatePlatform,
        supportedPlatforms: Set<AggregatePlatform>,
        priority: Int,
        qualitySupport: Set<String>,
        upstreamKey: String,
        operatorName: String,
        endpointHost: String,
        notes: String,
    ) = AggregateBackendSpec(
        sourceId = SOURCE_ID,
        backendId = backendId,
        platform = platform,
        supportedPlatforms = supportedPlatforms,
        capabilities = setOf(AggregateCapability.ResolveUrl),
        priority = priority,
        timeout = 5.seconds,
        qualitySupport = qualitySupport,
        credentialRequirement = AggregateCredentialRequirement.None,
        licenseStatus = AggregateLicenseStatus.ThirdPartyPublicUnverified,
        disposition = AggregateBackendDisposition.Enabled,
        upstreamKey = upstreamKey,
        operatorName = operatorName,
        endpointHost = endpointHost,
        transport = "https",
        supportsFullTrack = true,
        notes = notes,
    )

    /** 统一后端池执行器：按 backendId 分发到对应已审计解析逻辑。 */
    class Executor(
        client: HttpClient,
        private val maxResponseBytes: Int = 512 * 1024,
        private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    ) {
        // 关闭自动重定向：所有跳转必须经 AggregateUrlPolicy 逐跳手工校验与升级。
        private val client: HttpClient = client.config { followRedirects = false }

        suspend fun execute(
            spec: AggregateBackendSpec,
            request: AggregateResolveRequest,
            quality: String,
        ): AggregateBackendOutcome = when (spec.backendId) {
            "gdstudio-wy" -> resolveGdStudio(request.songId, quality)
            "vkeys-v3-tx" -> resolveVKeys(request.songId)
            "xunhuisi-qq" -> resolveXunhuisi(request.songId, request)
            "bileizhen-wy" -> resolveBileizhen(request.songId, quality)
            "xinghai-wy" -> resolveXinghai(request.songId, "netease", quality)
            "xinghai-kg" -> resolveXinghai(request.songId, "kugou", quality)
            else -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.RejectedByPolicy,
                "后端 ${spec.backendId} 未进入统一后端池",
            )
        }

        private suspend fun resolveGdStudio(songId: String, quality: String): AggregateBackendOutcome {
            val br = when (quality) {
                "flac" -> 740
                "128k" -> 128
                else -> 320
            }
            val url = "https://$GDSTUDIO_HOST/api.php?types=url&source=netease&id=$songId&br=$br"
            val rejection = AggregateUrlPolicy.apiRejectionReasonWithDns(url, setOf(GDSTUDIO_HOST))
            if (rejection != null) return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, rejection)
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network, "gdstudio 请求失败、超时或响应超限",
            )
            val root = parseObject(body) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "gdstudio 响应非 JSON")
            val audioUrl = root["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(
                    AggregateFailureKind.EmptyResult,
                    root["detail"]?.jsonPrimitive?.contentOrNull ?: "gdstudio 未返回 url",
                )
            if (isTrialUrl(audioUrl)) return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "gdstudio 返回试听片段")
            val lossless = quality == "flac"
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                headers = mapOf("Referer" to "https://music.163.com/"),
                declaredQuality = quality,
                declaredBitrateKbps = root["br"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                declaredSizeBytes = root["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
                isLosslessClaim = lossless,
                resolvedPlatform = AggregatePlatform.Netease,
                sourceIdUsed = songId,
                note = "仅声明质量，未做流与解码验证",
            )
        }

        private suspend fun resolveVKeys(songMid: String): AggregateBackendOutcome {
            val url = "https://$VKEYS_HOST/music/tencent/song/link?mid=$songMid&quality=8"
            val rejection = AggregateUrlPolicy.apiRejectionReasonWithDns(url, setOf(VKEYS_HOST))
            if (rejection != null) return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, rejection)
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "vkeys 请求失败、超时或响应超限")
            val root = parseObject(body) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "vkeys 响应非 JSON")
            val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != 0) {
                val kind = if (code == 110001) AggregateFailureKind.AuthRequired else AggregateFailureKind.EmptyResult
                return AggregateBackendOutcome.Failure(kind, root["message"]?.jsonPrimitive?.contentOrNull ?: "vkeys 返回 code=$code")
            }
            val data = root["data"]?.jsonObject
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "vkeys 缺少 data")
            val audioUrl = data["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "vkeys 未返回 url")
            if (isTrialUrl(audioUrl)) return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "vkeys 返回试听片段")
            val kbps = data["kbps"]?.jsonPrimitive?.contentOrNull?.let { Regex("""(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                headers = mapOf("Referer" to "https://y.qq.com/"),
                declaredQuality = "320k",
                declaredBitrateKbps = kbps,
                isLosslessClaim = false,
                resolvedPlatform = AggregatePlatform.QQMusic,
                sourceIdUsed = songMid,
                note = "仅声明质量，未做流与解码验证",
            )
        }

        private suspend fun resolveXunhuisi(songMid: String, request: AggregateResolveRequest): AggregateBackendOutcome {
            val url = "https://$XUNHUISI_HOST/API/QQMusic/Song.php?mid=$songMid&type=json"
            AggregateUrlPolicy.apiRejectionReasonWithDns(url, setOf(XUNHUISI_HOST))?.let {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, it)
            }
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "xunhuisi 请求失败、超时或响应超限")
            val root = parseObject(body) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "xunhuisi 响应非 JSON")
            val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != 200) return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, root["msg"]?.jsonPrimitive?.contentOrNull ?: "xunhuisi 返回 code=$code")
            val audioUrl = root["music_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "xunhuisi 未返回 music_url")
            if (isTrialUrl(audioUrl)) return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xunhuisi 返回试听片段")
            val declaredTrial = root["trial"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true ||
                root["is_trial"]?.jsonPrimitive?.contentOrNull?.equals("1", ignoreCase = true) == true
            if (declaredTrial) return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xunhuisi 明确标记为试听")
            val declaredDurationSec = root["duration"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val referenceDurationMs = request.durationMs
            val shortClip = declaredDurationSec != null && declaredDurationSec in 1..45 &&
                (referenceDurationMs == null || declaredDurationSec * 1_000L < referenceDurationMs * 0.6)
            if (shortClip) return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xunhuisi 返回短于 45s 的试听片段")
            // K6.25-B：不再盲信硬编码 192k——若响应给出 size 且曲目时长已知，用实测总长估算码率；
            // 偏差过大按 128k 降档声明，估算不出才保守用 192k。
            val declaredSize = root["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val estimatedKbps = if (declaredSize != null && declaredSize > 0 && referenceDurationMs != null && referenceDurationMs > 0) {
                ((declaredSize * 8.0) / (referenceDurationMs / 1000.0) / 1000.0).toInt()
            } else null
            val bitrateKbps = estimatedKbps?.takeIf { it in 32..320 } ?: 192
            val declaredQuality = if (bitrateKbps >= 160) "192k" else "128k"
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                headers = mapOf("Referer" to "https://y.qq.com/"),
                declaredQuality = declaredQuality,
                declaredBitrateKbps = bitrateKbps,
                declaredSizeBytes = declaredSize,
                isLosslessClaim = false,
                resolvedPlatform = AggregatePlatform.QQMusic,
                sourceIdUsed = songMid,
                note = "QQ 音乐 AAC(m4a) 直链；码率按响应 size/时长估算（无 size 时按实测约 192k 保守声明）",
            )
        }

        private suspend fun resolveBileizhen(songId: String, quality: String): AggregateBackendOutcome {
            val level = when (quality) {
                "flac" -> "lossless"
                "128k" -> "standard"
                else -> "exhigh"
            }
            val url = "https://$BILEIZHEN_HOST/api/netease?id=$songId&level=$level"
            AggregateUrlPolicy.apiRejectionReasonWithDns(url, setOf(BILEIZHEN_HOST))?.let {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, it)
            }
            // K6.25-B：302 改为最多 5 跳的受控循环，每一跳都过 URL 安全校验（含 DNS）与 HTTPS 升级；
            // 一旦跳到非 API 主机（音频 CDN）即作为最终音频地址返回，不再继续请求避免下载整曲。
            var currentUrl = url
            var hops = 0
            var response: HttpResponse = try {
                withTimeoutOrNull(8_000L) { client.get(currentUrl) { header(HttpHeaders.UserAgent, BROWSER_UA) } }
                    ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "bileizhen 请求超时")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "bileizhen 请求失败")
            }
            while (true) {
                val status = response.status.value
                val location = response.headers[HttpHeaders.Location]?.trim().orEmpty()
                if (status !in 300..399 || location.isEmpty()) break
                val resolved = AggregateUrlPolicy.resolveRedirectLocation(currentUrl, location)
                    ?: return AggregateBackendOutcome.Failure(
                        AggregateFailureKind.RejectedByPolicy,
                        "bileizhen 跳转地址无法解析",
                    )
                val safeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns(resolved)
                    ?: return AggregateBackendOutcome.Failure(
                        AggregateFailureKind.RejectedByPolicy,
                        "bileizhen 跳转目标未通过 HTTPS/SSRF 安全校验",
                    )
                val host = safeUrl.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
                if (host != BILEIZHEN_HOST) {
                    return bileizhenSuccess(safeUrl, level, songId, hops, "受控重定向已升级 HTTPS")
                }
                hops++
                if (hops > MAX_REDIRECT_HOPS) {
                    return AggregateBackendOutcome.Failure(AggregateFailureKind.HttpError, "bileizhen 重定向超过 $MAX_REDIRECT_HOPS 跳")
                }
                currentUrl = safeUrl
                response = try {
                    withTimeoutOrNull(8_000L) { client.get(currentUrl) { header(HttpHeaders.UserAgent, BROWSER_UA) } }
                        ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "bileizhen 请求超时")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    return AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "bileizhen 请求失败")
                }
            }
            val status = response.status.value
            if (status == 200) {
                // K6.26-B：兼容部分歌曲直接返回 200 JSON {url}（不 302）；响应体有界读取并过 URL 安全校验。
                val body = try {
                    withTimeoutOrNull(8_000L) {
                        when (val read = readProviderBodyBounded(response, maxResponseBytes)) {
                            is BoundedBodyRead.Ok -> read.text
                            is BoundedBodyRead.TooLarge -> null
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val trimmed = body?.trim().orEmpty()
                if (trimmed.startsWith("{")) {
                    val root = parseObject(trimmed)
                    val jsonUrl = root?.get("url")?.jsonPrimitive?.contentOrNull
                        ?.takeIf { it.startsWith("http") }
                        ?: return AggregateBackendOutcome.Failure(
                            AggregateFailureKind.EmptyResult,
                            "bileizhen 返回 200 JSON 但缺少有效 url",
                        )
                    val safeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrlWithDns(jsonUrl)
                        ?: return AggregateBackendOutcome.Failure(
                            AggregateFailureKind.RejectedByPolicy,
                            "bileizhen JSON 返回地址未通过 HTTPS/SSRF 安全校验",
                        )
                    return bileizhenSuccess(safeUrl, level, songId, hops, "200 JSON url 已过 URL 安全校验")
                }
                return AggregateBackendOutcome.Failure(
                    AggregateFailureKind.HttpError,
                    "bileizhen 返回 200 但响应体不是 JSON url",
                )
            }
            return when {
                status == 404 || status == 400 -> AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "bileizhen 未找到该歌曲（HTTP $status）")
                status == 429 -> AggregateBackendOutcome.Failure(
                    AggregateFailureKind.RateLimited,
                    "bileizhen 限流（HTTP 429）",
                    retryAfterMillis = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.times(1_000),
                )
                status == 401 || status == 403 -> AggregateBackendOutcome.Failure(AggregateFailureKind.AuthRequired, "bileizhen 拒绝访问（HTTP $status）")
                else -> AggregateBackendOutcome.Failure(AggregateFailureKind.HttpError, "bileizhen 返回非预期状态（HTTP $status）")
            }
        }

        /** K6.26-B：bileizhen 成功结果构造（302 跳转与 200 JSON 共用同一质量声明与平台归属）。 */
        private fun bileizhenSuccess(
            safeUrl: String,
            level: String,
            songId: String,
            hops: Int,
            detail: String,
        ): AggregateBackendOutcome.Success {
            val lossless = level == "lossless"
            return AggregateBackendOutcome.Success(
                url = safeUrl,
                declaredQuality = if (lossless) "flac" else if (level == "standard") "128k" else "320k",
                declaredBitrateKbps = when (level) {
                    "standard" -> 128
                    "exhigh" -> 320
                    else -> null
                },
                isLosslessClaim = lossless,
                resolvedPlatform = AggregatePlatform.Netease,
                sourceIdUsed = songId,
                note = "bileizhen level=$level 声明；$detail（共 $hops 跳）",
            )
        }

        private suspend fun resolveXinghai(songId: String, source: String, quality: String): AggregateBackendOutcome {
            val br = when {
                source == "kugou" -> 320
                quality == "flac" -> 740
                quality == "128k" -> 128
                else -> 320
            }
            val url = "https://$XINGHAI_HOST/lx/api/?types=url&source=$source&id=$songId&br=$br"
            AggregateUrlPolicy.apiRejectionReasonWithDns(url, setOf(XINGHAI_HOST))?.let {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, it)
            }
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "xinghai 请求失败、超时或响应超限")
            val root = parseObject(body) ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "xinghai 响应非 JSON")
            val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != 200) {
                val kind = when (code) {
                    403 -> AggregateFailureKind.AuthRequired
                    429 -> AggregateFailureKind.RateLimited
                    else -> AggregateFailureKind.EmptyResult
                }
                return AggregateBackendOutcome.Failure(kind, root["msg"]?.jsonPrimitive?.contentOrNull ?: "xinghai 返回 code=$code")
            }
            val audioUrl = root["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "xinghai 未返回 url")
            if (isTrialUrl(audioUrl)) return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xinghai 返回试听片段")
            val format = root["format"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val reportedQuality = root["quality"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val lossless = format == "flac" || reportedQuality.contains("flac")
            val brRaw = root["br"]?.jsonPrimitive?.contentOrNull
            val bitrateKbps = brRaw?.toLongOrNull()?.takeIf { it > 10_000L }?.let { (it / 1000).toInt() } ?: brRaw?.toIntOrNull()
            val declaredQuality = when {
                lossless -> "flac"
                reportedQuality.contains("320") -> "320k"
                reportedQuality.contains("128") -> "128k"
                source == "kugou" -> "320k"
                else -> quality
            }
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                declaredQuality = declaredQuality,
                declaredBitrateKbps = bitrateKbps,
                isLosslessClaim = lossless,
                resolvedPlatform = if (source == "kugou") AggregatePlatform.Kugou else AggregatePlatform.Netease,
                sourceIdUsed = songId,
                note = "星海统一接口声明；仅声明质量，未做流与解码验证",
            )
        }

        private suspend fun safeGet(url: String): String? = try {
            withTimeoutOrNull(8_000L) {
                when (val read = readProviderBodyBounded(client.get(url) { header(HttpHeaders.UserAgent, BROWSER_UA) }, maxResponseBytes)) {
                    is BoundedBodyRead.Ok -> read.text
                    is BoundedBodyRead.TooLarge -> null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

        private fun parseObject(body: String): JsonObject? = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()

        private fun isTrialUrl(url: String): Boolean {
            val lower = url.lowercase()
            val path = lower.substringBefore('?')
            val query = lower.substringAfter('?', "")
            if (Regex("""/rs0[0-9a-z]*[0-9a-z]+\.mp3""").containsMatchIn(lower)) return true
            if (path.contains("trial") || path.contains("freetrial") || path.contains("preview") ||
                path.contains("trylisten") || path.contains("/try/")
            ) return true
            // K6.25-B：试听标记也可能只在 query 参数名里（如 ?try=1 / &trial=1 / preview=1）。
            return Regex("""(?:^|&)(?:try|trial|freetrial|preview|audition)=1""").containsMatchIn(query)
        }

        companion object {
            private const val BROWSER_UA =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
            private const val MAX_REDIRECT_HOPS = 5
        }
    }
}
