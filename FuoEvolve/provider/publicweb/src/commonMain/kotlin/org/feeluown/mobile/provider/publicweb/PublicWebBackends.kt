package org.feeluown.mobile.provider.publicweb

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendSpec
import org.feeluown.mobile.provider.core.aggregate.AggregateCapability
import org.feeluown.mobile.provider.core.aggregate.AggregateCredentialRequirement
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregateLicenseStatus
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded
import kotlin.time.Duration.Companion.seconds

/**
 * K6.20 公开网络音源逐后端审计台账与执行器。
 *
 * 来源：`pdone/lx-music-source` 18 个脚本的静态审计（K6.20 报告 k6-20-lx-source-audit）
 * 以及逐个候选的低频真实网络探测（k6-20-independent-upstream-inventory）。
 *
 * 只接入同时满足以下条件的后端：
 * - 无内嵌凭据、无需用户卡密/会员、HTTPS API；
 * - 返回的是完整曲目音频地址（非试听/非 HTML/非中转页），且桌面 Range 实测返回真实音频字节；
 * - 底层运营方/API 主机与 K6.19 已接入的 gdstudio、vkeys 不同（按 upstreamKey 去重）。
 *
 * 合规启用（默认仍不启用，需用户显式开启，且公开使用条款均未核实 → B 类）：
 * - `xunhuisi-qq`（api.xunhuisi.store，QQ 音乐 320k AAC m4a 直链，Range 206）；
 * - `bileizhen-wy`（api.bileizhen.top，网易云 mp3 / FLAC，302 跳转网易云 CDN）；
 * - `xinghai-wy` / `xinghai-kg`（yy.kxwa.top 星海统一接口，网易云 128k/320k/flac 与酷狗 320k）。
 *
 * 其余候选一律隔离（需凭据、内嵌密钥、返回 HTML/空 URL/中转页、不可达、重复上游）。
 * 本文件不包含任何第三方脚本内嵌的秘密字面值。
 */
object PublicWebBackends {

    const val SOURCE_ID = "publicweb-aggregate"
    const val XUNHUISI_HOST = "api.xunhuisi.store"
    const val BILEIZHEN_HOST = "api.bileizhen.top"
    const val XINGHAI_HOST = "yy.kxwa.top"

    val AUDITED_BACKENDS: List<AggregateBackendSpec> = listOf(
        // === 合规启用（B 类：无凭据、HTTPS、完整曲目已实测；公开条款未核实，不默认启用）===
        spec(
            backendId = "xunhuisi-qq",
            platform = AggregatePlatform.QQMusic,
            priority = 20,
            qualitySupport = setOf("192k"),
            upstreamKey = "xunhuisi-store",
            operatorName = "巡回寺 API（api.xunhuisi.store，第三方公开接口，条款未核实）",
            endpointHost = XUNHUISI_HOST,
            notes = "QQ 音乐 Song.php 返回 m4a 直链（isure6.stream.qqmusic.qq.com），多曲 Range 206 实测；上游标签写 320kbps AAC，但 ffprobe 实测为 AAC-LC 44.1kHz 约 192kbps，按 192k 保守声明；仅支持 QQ 音乐。",
        ),
        spec(
            backendId = "bileizhen-wy",
            platform = AggregatePlatform.Netease,
            priority = 30,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "bileizhen-top",
            operatorName = "北雷镇 API（api.bileizhen.top，第三方公开接口，条款未核实）",
            endpointHost = BILEIZHEN_HOST,
            notes = "网易云接口 302 跳转至网易云 CDN（m701/m801.music.126.net）；standard mp3 与 lossless FLAC（44.1kHz/16bit）完整解码实测；level 仅为接口声明。",
        ),
        spec(
            backendId = "xinghai-wy",
            platform = AggregatePlatform.Netease,
            priority = 40,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "xinghai-kxwa",
            operatorName = "星海音乐源（yy.kxwa.top，第三方统一接口，条款未核实）",
            endpointHost = XINGHAI_HOST,
            notes = "types=url source=netease，返回 128k/320k mp3 与 flac（br 883864）；响应 notice 声明第三方调用受总体 QPS 限制、需标注来源；service=unified 聚合实现，是否二次代理未公开。",
        ),
        spec(
            backendId = "xinghai-kg",
            platform = AggregatePlatform.Kugou,
            priority = 40,
            qualitySupport = setOf("320k"),
            upstreamKey = "xinghai-kxwa",
            operatorName = "星海音乐源（yy.kxwa.top，第三方统一接口，条款未核实）",
            endpointHost = XINGHAI_HOST,
            notes = "types=url source=kugou 返回 320k mp3（fsandroid.tx.kugou.com），升级 HTTPS 后 Range 206 实测。",
        ),

        // === 隔离：需要用户凭据 / 卡密 / 仅认证用户 ===
        rejected("chksz-api", "茶课山庄 API", "api.chksz.com 返回 401 缺少 apikey；api.chksz.top 全 404；需用户自有 apikey，禁止内嵌", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.Netease),
        rejected("lzmhhh-qq", "林志明 API", "music.lzmhhh.com 返回 401 NEED_PASS，需密码", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.QQMusic),
        rejected("yaohud-api", "妖狐 API", "api.yaohud.cn 返回 400 参数错误，需 key", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.Netease),
        rejected("ikunshare-api", "ikunshare", "需 X-Request-Key 卡密，空默认关闭", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.QQMusic),
        rejected("xinghai-tx", "星海 QQ", "tencent 返回 403「该音源仅对认证用户开放」，不绕过认证", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.QQMusic),
        rejected("yuafeng-api", "yuafeng API", "脚本内嵌 apikey（值已脱敏不复制进 App）", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.QQMusic),
        rejected("huibq-onrender", "huibq", "硬编码 API_KEY（值已脱敏）且 onrender 休眠超时", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.Netease),
        rejected("hyw-music", "HYWmusic", "脚本内嵌 secret key 与卡密（值已脱敏），禁止复制", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.QQMusic),

        // === 隔离：返回 HTML / 空 URL / 中转页 / 契约不匹配 / 不可达 ===
        rejected("bugpk-wy", "bugpk API", "返回 music.163.com 外链跳转页 HTML，不是音频字节", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("qjqq-wy", "qjqq", "metings.qjqq.cn 返回 success=true 但 data.url 连续 3 次为空", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("lerd-api", "lerd 聚合", "api.music.lerd.dpdns.org 需 LX 内部 info 契约且 303 二次请求，POST 探测 source not match", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("xinghai-kw", "星海酷我", "返回 https://yy.kxwa.top/*.php 中转地址（无音频扩展名），未核实真实音频，不接入", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Kuwo),
        rejected("yutang-wy", "雨棠小屋", "api.yutangxiaowu.cn 返回 HTTP 500", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Netease),
        rejected("kangqiovo-wy", "康桥 API", "ncm.kangqiovo.com 请求超时", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Netease),
        rejected("xinghai-mg", "星海咪咕", "migu 上游 404（code 502）", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Migu),
        rejected("fish-obfuscated", "Fish 脚本", "613KB 混淆脚本，m-api.ceseet.me 未验证", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("flower-obfuscated", "flower 脚本", "混淆脚本，未解析出可审计 HTTPS 后端", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("grass-obfuscated", "grass 脚本", "混淆脚本，未解析出可审计 HTTPS 后端", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("yuningxi-script", "yuningxi 脚本", "144KB 未解析出后端域名；脚本声明 2 秒内最多 4 次请求", AggregateBackendDisposition.DisabledUnverified, AggregatePlatform.Netease),
        rejected("feichangdao-aggregate", "非常道聚合", "聚合脚本，逐后端拆分后均为已审计重复/需凭据/不可达项", AggregateBackendDisposition.RejectedDuplicateUpstream, AggregatePlatform.Netease),
        rejected("jiexiang-aggregate", "解析聚合脚本", "聚合脚本，逐后端拆分后均为已审计重复/需凭据/不可达项", AggregateBackendDisposition.RejectedDuplicateUpstream, AggregatePlatform.Netease),
        rejected("doubao-aggregate", "豆包聚合", "聚合脚本，后端与 gdstudio/oiapi/星海等已审计项重复", AggregateBackendDisposition.RejectedDuplicateUpstream, AggregatePlatform.Netease),
    )

    val ENABLED_BACKENDS: List<AggregateBackendSpec> =
        AUDITED_BACKENDS.filter { it.disposition == AggregateBackendDisposition.Enabled }

    private fun spec(
        backendId: String,
        platform: AggregatePlatform,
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
        capabilities = setOf(AggregateCapability.ResolveUrl),
        priority = priority,
        timeout = 8.seconds,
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

    private fun rejected(
        backendId: String,
        operatorName: String,
        notes: String,
        disposition: AggregateBackendDisposition,
        platform: AggregatePlatform,
    ) = AggregateBackendSpec(
        sourceId = SOURCE_ID,
        backendId = backendId,
        platform = platform,
        capabilities = setOf(AggregateCapability.ResolveUrl),
        credentialRequirement = if (disposition == AggregateBackendDisposition.RejectedEmbeddedSecret ||
            disposition == AggregateBackendDisposition.DisabledNeedsCredential
        ) AggregateCredentialRequirement.EmbeddedSecretRejected else AggregateCredentialRequirement.None,
        licenseStatus = if (disposition == AggregateBackendDisposition.DisabledNeedsCredential) {
            AggregateLicenseStatus.MembershipRestricted
        } else {
            AggregateLicenseStatus.Unknown
        },
        disposition = disposition,
        upstreamKey = backendId,
        operatorName = operatorName,
        notes = notes,
    )

    /**
     * 合规后端执行器：所有出站 HTTPS + host 白名单 + 有界读取 + 关闭自动重定向；
     * 只返回经 [AggregateUrlPolicy] 校验（明文 CDN 升级 HTTPS）后的音频地址，不复制任何脚本凭据。
     */
    class Executor(
        client: HttpClient,
        private val maxResponseBytes: Int = 512 * 1024,
        private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    ) {
        // 关闭自动重定向：所有跳转（如 bileizhen 302）都必须经 AggregateUrlPolicy 手工校验与升级。
        private val client: HttpClient = client.config { followRedirects = false }
        suspend fun execute(
            spec: AggregateBackendSpec,
            request: AggregateResolveRequest,
            quality: String,
        ): AggregateBackendOutcome = when (spec.backendId) {
            "xunhuisi-qq" -> resolveXunhuisi(request.songId, request)
            "bileizhen-wy" -> resolveBileizhen(request.songId, quality)
            "xinghai-wy" -> resolveXinghai(request.songId, "netease", quality)
            "xinghai-kg" -> resolveXinghai(request.songId, "kugou", quality)
            else -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.RejectedByPolicy,
                "后端 ${spec.backendId} 未进入合规接入集",
            )
        }

        private suspend fun resolveXunhuisi(
            songMid: String,
            request: AggregateResolveRequest,
        ): AggregateBackendOutcome {
            val url = "https://$XUNHUISI_HOST/API/QQMusic/Song.php?mid=$songMid&type=json"
            AggregateUrlPolicy.apiRejectionReason(url, setOf(XUNHUISI_HOST))?.let {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, it)
            }
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network, "xunhuisi 请求失败、超时或响应超限",
            )
            val root = parseObject(body) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.ParseError, "xunhuisi 响应非 JSON",
            )
            val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != 200) {
                return AggregateBackendOutcome.Failure(
                    AggregateFailureKind.EmptyResult,
                    root["msg"]?.jsonPrimitive?.contentOrNull ?: "xunhuisi 返回 code=$code",
                )
            }
            val audioUrl = root["music_url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "xunhuisi 未返回 music_url")
            if (isTrialUrl(audioUrl)) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xunhuisi 返回试听片段")
            }
            // K6.24-A：试听判定以「后端明确标记 + 实际时长特征」为准，码率只影响音质档位。
            // 192kbps AAC-LC 是完整曲目真实码率，不得再因 kbps < 256 判成试听。
            val declaredTrial = root["trial"]?.jsonPrimitive?.contentOrNull?.equals("true", ignoreCase = true) == true ||
                root["is_trial"]?.jsonPrimitive?.contentOrNull?.equals("1", ignoreCase = true) == true
            if (declaredTrial) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xunhuisi 明确标记为试听")
            }
            val declaredDurationSec = root["duration"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val shortClip = declaredDurationSec != null && declaredDurationSec in 1..45 &&
                (request.durationMs == null || declaredDurationSec * 1_000L < (request.durationMs ?: 0L) * 0.6)
            if (shortClip) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xunhuisi 返回短于 45s 的试听片段")
            }
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                // K6.20：上游 quality 标签写「320kbps AAC」，ffprobe 实测为 AAC-LC 44.1kHz 约 192kbps
                // （平凡之路 301.07s/7,275,990 字节 193,336bps；七里香 299.28s/7,214,942 字节 192,860bps），
                // 不重复上游夸大的 320k 标签，按实测保守声明 192k。
                declaredQuality = "192k",
                declaredBitrateKbps = 192,
                isLosslessClaim = false,
                note = "QQ 音乐 AAC(m4a) 直链；上游标签 320kbps AAC，ffprobe 实测约 192kbps AAC-LC 44.1kHz，按 192k 保守声明；未做逐曲解码验证",
            )
        }

        private suspend fun resolveBileizhen(songId: String, quality: String): AggregateBackendOutcome {
            val level = when (quality) {
                "flac" -> "lossless"
                "128k" -> "standard"
                else -> "exhigh"
            }
            val url = "https://$BILEIZHEN_HOST/api/netease?id=$songId&level=$level"
            AggregateUrlPolicy.apiRejectionReason(url, setOf(BILEIZHEN_HOST))?.let {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, it)
            }
            // 该后端对有效歌曲返回 302 跳转到网易云 CDN（http）；禁止自动跟随，手工校验并升级为 HTTPS。
            val response: HttpResponse = try {
                withTimeoutOrNull(8_000L) {
                    client.get(url) {
                        header(HttpHeaders.UserAgent, BROWSER_UA)
                    }
                } ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.Timeout, "bileizhen 请求超时")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.Network, "bileizhen 请求失败")
            }
            val status = response.status.value
            val location = response.headers[HttpHeaders.Location]?.trim().orEmpty()
            return when {
                status in 300..399 && location.isNotEmpty() -> {
                    val safeUrl = AggregateUrlPolicy.validateOrUpgradeAudioUrl(location)
                    if (safeUrl == null) {
                        AggregateBackendOutcome.Failure(
                            AggregateFailureKind.RejectedByPolicy,
                            "bileizhen 跳转目标未通过 HTTPS/SSRF 安全校验",
                        )
                    } else {
                        val lossless = level == "lossless"
                        AggregateBackendOutcome.Success(
                            url = safeUrl,
                            declaredQuality = if (lossless) "flac" else if (level == "standard") "128k" else "320k",
                            declaredBitrateKbps = when (level) {
                                "standard" -> 128
                                "exhigh" -> 320
                                else -> null
                            },
                            declaredSizeBytes = null,
                            isLosslessClaim = lossless,
                            note = "bileizhen level=$level 声明；302 跳转网易云 CDN 已升级 HTTPS；未做流与解码验证",
                        )
                    }
                }
                status == 404 || status == 400 -> AggregateBackendOutcome.Failure(
                    AggregateFailureKind.EmptyResult, "bileizhen 未找到该歌曲（HTTP $status）",
                )
                status == 429 -> AggregateBackendOutcome.Failure(
                    AggregateFailureKind.RateLimited,
                    "bileizhen 限流（HTTP 429）",
                    retryAfterMillis = response.headers[HttpHeaders.RetryAfter]?.toLongOrNull()?.times(1_000),
                )
                status == 401 || status == 403 -> AggregateBackendOutcome.Failure(
                    AggregateFailureKind.AuthRequired, "bileizhen 拒绝访问（HTTP $status）",
                )
                else -> AggregateBackendOutcome.Failure(
                    AggregateFailureKind.HttpError, "bileizhen 返回非预期状态（HTTP $status）",
                )
            }
        }

        private suspend fun resolveXinghai(songId: String, source: String, quality: String): AggregateBackendOutcome {
            val br = when {
                source == "kugou" -> 320
                quality == "flac" -> 740
                quality == "128k" -> 128
                else -> 320
            }
            val url = "https://$XINGHAI_HOST/lx/api/?types=url&source=$source&id=$songId&br=$br"
            AggregateUrlPolicy.apiRejectionReason(url, setOf(XINGHAI_HOST))?.let {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, it)
            }
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network, "xinghai 请求失败、超时或响应超限",
            )
            val root = parseObject(body) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.ParseError, "xinghai 响应非 JSON",
            )
            val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != 200) {
                val kind = when (code) {
                    403 -> AggregateFailureKind.AuthRequired
                    429 -> AggregateFailureKind.RateLimited
                    else -> AggregateFailureKind.EmptyResult
                }
                return AggregateBackendOutcome.Failure(
                    kind,
                    root["msg"]?.jsonPrimitive?.contentOrNull ?: "xinghai 返回 code=$code",
                )
            }
            val audioUrl = root["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "xinghai 未返回 url")
            if (isTrialUrl(audioUrl)) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "xinghai 返回试听片段")
            }
            val format = root["format"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val reportedQuality = root["quality"]?.jsonPrimitive?.contentOrNull?.lowercase().orEmpty()
            val lossless = format == "flac" || reportedQuality.contains("flac")
            val brRaw = root["br"]?.jsonPrimitive?.contentOrNull
            val bitrateKbps = brRaw?.toLongOrNull()?.takeIf { it > 10_000L }?.let { (it / 1000).toInt() }
                ?: brRaw?.toIntOrNull()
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
                note = "星海统一接口声明（service=unified，条款未核实）；仅声明质量，未做流与解码验证",
            )
        }

        private suspend fun safeGet(url: String): String? = try {
            withTimeoutOrNull(8_000L) {
                val response = client.get(url) {
                    header(HttpHeaders.UserAgent, BROWSER_UA)
                }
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

        private fun parseObject(body: String) = runCatching {
            json.parseToJsonElement(body).jsonObject
        }.getOrNull()

        /** 明确拒绝试听片段 URL 形态（RS0* / freeTrial / trial）。 */
        private fun isTrialUrl(url: String): Boolean {
            val lower = url.lowercase()
            return Regex("""/rs0[0-9a-z]*[0-9a-z]+\.mp3""").containsMatchIn(lower) ||
                lower.contains("trial") || lower.contains("freetrial")
        }

        companion object {
            private const val BROWSER_UA =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
        }
    }
}
