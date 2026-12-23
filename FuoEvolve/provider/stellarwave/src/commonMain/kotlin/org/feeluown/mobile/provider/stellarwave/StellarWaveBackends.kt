package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendOutcome
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendSpec
import org.feeluown.mobile.provider.core.aggregate.AggregateCapability
import org.feeluown.mobile.provider.core.aggregate.AggregateCredentialRequirement
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregateLicenseStatus
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded
import kotlin.time.Duration.Companion.seconds

/**
 * K6.19 星澜（StellarWave）逐后端审计台账与合规后端执行器。
 *
 * 上游：`pdone/lx-music-source` `xinglan/latest.js`（=4.0.2.js，sha256 d186346c…），
 * 以及 `lick563/Xinglan-aggregate-sound-sources`（仓库根无脚本文件，README 与 LICENSE 冲突）。
 *
 * 台账保留星澜脚本中出现的全部后端与处置结论；只有标注 [AggregateBackendDisposition.Enabled]
 * 的后端进入 FuoEvolve 调度，其余一律隔离：
 * - 内嵌第三方凭据（HYW 卡密、白姬 KG 103.79.184.97 key、317ak ckey、canxiang token、
 *   yunmge key/token、baimusic AES/HMAC 魔数、FishAPI 动态签名）→ [RejectedEmbeddedSecret]；
 * - 明文 HTTP / 裸 IP（175.27.166.236、106.55.0.102、music.nxinxz.com/wy.php）→ [RejectedPlaintextHttp]；
 * - 实测不可达 / 需客户端签名 / 返回 HTML / 试听片段 / 底层与已接入后端重复 → 各自隔离。
 *
 * 只接入无凭据、HTTPS、可核实完整曲目且经桌面真实网络验证的两个后端：
 * - `gdstudio-wy`（music-api.gdstudio.xyz，网易云 320k mp3 / 740→FLAC 完整曲目）；
 * - `vkeys-v3-tx`（api.vkeys.cn/v3 song/link，QQ 音乐质量 8 → 320k mp3 完整曲目）。
 * 二者底层服务不同，失败互不影响；其余平台当前无合规可用后端，明确返回失败而不伪造。
 */
object StellarWaveBackends {

    const val SOURCE_ID = "stellarwave-aggregate"
    const val GDSTUDIO_HOST = "music-api.gdstudio.xyz"
    const val VKEYS_HOST = "api.vkeys.cn"

    /** 星澜脚本逐后端审计台账（含隔离项，便于报告与故障定位）。 */
    val AUDITED_BACKENDS: List<AggregateBackendSpec> = listOf(
        // === 合规接入：无凭据、HTTPS、完整曲目已验证 ===
        spec(
            backendId = "gdstudio-wy",
            platform = AggregatePlatform.Netease,
            priority = 10,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "gdstudio-api-php",
            operatorName = "music.gdstudio.xyz（第三方公开接口，条款未核实）",
            endpointHost = GDSTUDIO_HOST,
            notes = "对应星澜 FishAPI 与全豆要星海主 API 的合规无签名部分；320k mp3 与 FLAC 完整曲目已解码验证；需限流防 Cloudflare 1015。",
        ),
        spec(
            backendId = "vkeys-v3-tx",
            platform = AggregatePlatform.QQMusic,
            priority = 10,
            qualitySupport = setOf("320k"),
            upstreamKey = "vkeys-api",
            operatorName = "落月 API（api.vkeys.cn，第三方公开接口，条款未核实）",
            endpointHost = VKEYS_HOST,
            notes = "仅 v3 song/link quality=8 实测返回 301s/320k mp3 完整曲目；v2 geturl 返回 25kbps 试听且 404，已排除；高音质档位曾触发上游账号风控。",
        ),

        // === 隔离：内嵌凭据 / 混淆加密协议 ===
        rejected("hyw-music", "HYWmusic 系列", "内嵌硬编码 secret key 与卡密（值已脱敏不复制进 App），禁止复制", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.QQMusic),
        rejected("baiji-kg", "白姬 KG", "硬编码 key（值已脱敏，103.79.184.97），禁止复制", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.Kugou),
        rejected("317ak", "317ak", "URL 内嵌 ckey（值已脱敏），实测不可达", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.QQMusic),
        rejected("canxiang-wy", "残像 WY", "硬编码 token（值已脱敏），实测超时", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.Netease),
        rejected("yunmge-kw", "yunmge 酷我", "硬编码 key/token 占位凭据，实测返回 HTML", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.Kuwo),
        rejected("baimusic-qq", "baimusic QQ", "AES/HMAC 魔数与 http://106.55.0.102 明文裸 IP 加密协议", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.QQMusic),
        rejected("fishapi-signed", "FishAPI 签名版", "动态 md5 签名依赖上行 secret，与 gdstudio-wy 底层同源，去重后只保留无签名合规部分", AggregateBackendDisposition.RejectedDuplicateUpstream, AggregatePlatform.Netease),

        // === 隔离：明文 HTTP / 裸 IP ===
        rejected("kuwo-stream", "酷我流媒体", "http://175.27.166.236:8928 明文裸 IP，虽可返回 fLaC 字节但不得放宽全局策略", AggregateBackendDisposition.RejectedPlaintextHttp, AggregatePlatform.Kuwo),
        rejected("nianxin-wy-http", "念心直链 WY", "http://music.nxinxz.com/wy.php 明文 HTTP，实测 404", AggregateBackendDisposition.RejectedPlaintextHttp, AggregatePlatform.Netease),
        rejected("changqing-tx-http", "长青海棠 TX", "http://175.27.166.236/kgqq/qq.php 明文裸 IP 且涉 SVIP", AggregateBackendDisposition.RejectedPlaintextHttp, AggregatePlatform.QQMusic),

        // === 隔离：实测不可达 / 需授权 / 非 JSON / 试听 ===
        rejected("xinghai-main", "星海主后端", "yy.zddyr.top 实测连接失败；api.xinghai.com 超时", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.QQMusic),
        rejected("xinghai-kg", "星海 KG", "https://yy.zddyr.top/lx/api/ 实测不可达", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Kugou),
        rejected("haitang-resolve", "云记（海堂）", "musicserver.haitangw.cc 需客户端签名（APP_UPGRADE_REQUIRED/AUTH_CREDENTIALS_REJECTED）", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.QQMusic),
        rejected("wwwweb-kw", "HelloWorld KW 备用", "https://c.wwwweb.top/music/url 实测 403", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Kuwo),
        rejected("cenguigui-wy", "笒鬼鬼", "api.cenguigui.cn 实测 404", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Netease),
        rejected("ygking-qq", "ygking QQ", "api.ygking.cn 实测不可达", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.QQMusic),
        rejected("ffapi", "FFAPI", "ffapi.cn 实测不可达", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.QQMusic),
        rejected("nianxin-vip", "念心系列", "music.nxinxz.com 与 mcp.nianxinxz.com 实测 404；涉 SVIP 路径", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.QQMusic),
        rejected("a-aa-cab", "HelloWorld QQ", "a.aa.cab/qq.music 返回「已不对外开放」HTML", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.QQMusic),
        rejected("vkeys-v2-trial", "落月 QQ v2 geturl", "返回 25kbps/0.92MB 音乐试听且链接 404，禁止当完整曲目", AggregateBackendDisposition.RejectedPreviewOnly, AggregatePlatform.QQMusic),
        rejected("oiapi-preview", "溯音 163 / oiapi", "30.000s/128kbps 试听片段，禁止当完整曲目", AggregateBackendDisposition.RejectedPreviewOnly, AggregatePlatform.Netease),
        rejected("official-duplicate", "各平台官方接口", "QQ/网易/酷我/酷狗/咪咕官方接口与 FuoEvolve 既有原生 Provider 重复，按底层运营方去重", AggregateBackendDisposition.RejectedDuplicateUpstream, AggregatePlatform.Netease),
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
        licenseStatus = if (disposition == AggregateBackendDisposition.RejectedMembershipBypass) {
            AggregateLicenseStatus.MembershipRestricted
        } else AggregateLicenseStatus.Unknown,
        disposition = disposition,
        upstreamKey = backendId,
        operatorName = operatorName,
        notes = notes,
    )

    /**
     * 合规后端执行器：所有出站走 HTTPS + host 白名单 + 有界读取 + 试听特征拒绝。
     * 不复制任何脚本内嵌凭据，也不绕过会员/付费/试听限制。
     */
    class Executor(
        private val client: HttpClient,
        private val maxResponseBytes: Int = 512 * 1024,
        private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    ) {
        suspend fun execute(
            spec: AggregateBackendSpec,
            request: AggregateResolveRequest,
            quality: String,
        ): AggregateBackendOutcome = when (spec.backendId) {
            "gdstudio-wy" -> resolveGdStudio(request.songId, quality)
            "vkeys-v3-tx" -> resolveVKeys(request.songId)
            else -> AggregateBackendOutcome.Failure(
                AggregateFailureKind.RejectedByPolicy,
                "后端 ${spec.backendId} 未进入合规接入集",
            )
        }

        private suspend fun resolveGdStudio(songId: String, quality: String): AggregateBackendOutcome {
            val br = when (quality) {
                "flac" -> 740
                "128k" -> 128
                else -> 320
            }
            val url = "https://$GDSTUDIO_HOST/api.php?types=url&source=netease&id=$songId&br=$br"
            val rejection = AggregateUrlPolicy.apiRejectionReason(url, setOf(GDSTUDIO_HOST))
            if (rejection != null) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, rejection)
            }
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network, "gdstudio 请求失败、超时或响应超限",
            )
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "gdstudio 响应非 JSON")
            val audioUrl = root["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(
                    AggregateFailureKind.EmptyResult,
                    root["detail"]?.jsonPrimitive?.contentOrNull ?: "gdstudio 未返回 url",
                )
            if (isTrialUrl(audioUrl)) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "gdstudio 返回试听片段")
            }
            val reportedBr = root["br"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val size = root["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val lossless = quality == "flac"
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                declaredQuality = quality,
                declaredBitrateKbps = reportedBr,
                declaredSizeBytes = size,
                isLosslessClaim = lossless,
                note = "仅声明质量，未做流与解码验证",
            )
        }

        private suspend fun resolveVKeys(songMid: String): AggregateBackendOutcome {
            val url = "https://$VKEYS_HOST/music/tencent/song/link?mid=$songMid&quality=8"
            val rejection = AggregateUrlPolicy.apiRejectionReason(url, setOf(VKEYS_HOST))
            if (rejection != null) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, rejection)
            }
            val body = safeGet(url) ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network, "vkeys 请求失败、超时或响应超限",
            )
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "vkeys 响应非 JSON")
            val code = root["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            if (code != 0) {
                val kind = if (code == 110001) AggregateFailureKind.AuthRequired else AggregateFailureKind.EmptyResult
                return AggregateBackendOutcome.Failure(
                    kind,
                    root["message"]?.jsonPrimitive?.contentOrNull ?: "vkeys 返回 code=$code",
                )
            }
            val data = root["data"]?.jsonObject
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "vkeys 缺少 data")
            val audioUrl = data["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.EmptyResult, "vkeys 未返回 url")
            if (isTrialUrl(audioUrl)) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "vkeys 返回试听片段")
            }
            val kbps = data["kbps"]?.jsonPrimitive?.contentOrNull?.let { Regex("""(\d+)""").find(it)?.groupValues?.getOrNull(1)?.toIntOrNull() }
            if (kbps != null && kbps < 256) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "vkeys 声明码率过低（疑似试听）")
            }
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                declaredQuality = "320k",
                declaredBitrateKbps = kbps,
                isLosslessClaim = false,
                note = "仅声明质量，未做流与解码验证",
            )
        }

        private suspend fun safeGet(url: String): String? = try {
            withTimeoutOrNull(8_000L) {
                when (val read = readProviderBodyBounded(client.get(url), maxResponseBytes)) {
                    is BoundedBodyRead.Ok -> read.text
                    is BoundedBodyRead.TooLarge -> null
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }

        /** 明确拒绝 QQ/网易试听片段 URL 形态（RS0* / freeTrial / trial）。 */
        private fun isTrialUrl(url: String): Boolean {
            val lower = url.lowercase()
            return Regex("""/rs0[0-9a-z]*[0-9a-z]+\.mp3""").containsMatchIn(lower) ||
                lower.contains("trial") || lower.contains("freetrial")
        }
    }
}
