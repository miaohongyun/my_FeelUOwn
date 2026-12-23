package org.feeluown.mobile.provider.quandouya

import io.ktor.client.HttpClient
import io.ktor.client.request.get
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
 * K6.19 全豆要（Quandouya）来源链审计与合规后端执行器。
 *
 * 上游：`pdone/lx-music-source` `qdy/latest.js`（=9.7.js，sha256 ee8470a3…）。
 * 原脚本 `buildSourceChain()` 顺序：
 * `xinghai → huibq → suyin163 → suyinQQ → suyinSearch → suyinMigu → lingchuan →
 *  changqingVip → nianxinVip → xinghaiBackup`；前 3 路 `Promise.any` 并发，其余顺序；
 * `qsvip`（汽水 VIP）单独走 `musicSearch/musicUrl/lyric` + ekey 代理解密。
 *
 * 高风险隔离（C3）：
 * - `qsvip` 汽水 VIP、`changqingVip` 长青 SVIP、`nianxinVip` 念心 SVIP → 会员权益路径，全部隔离；
 * - `SUYIN_QQ_KEY = oiapi-ef6133b7-…` 硬编码凭据 → 溯源但不复制；
 * - `CHANGQING_URL_TEMPLATES` 中 `http://175.27.166.236/...` 明文裸 IP、
 *   `NIANXIN_URL_TEMPLATES` 中 `http://music.nxinxz.com/...`、
 *   `QISHUI_API_HTTP = http://api.vsaa.cn/...` → 明文 HTTP 逐一评估，不放宽全局策略；
 * - `suyin163`（oiapi Music_163）实测 30.000s/128kbps 试听片段 → 禁止当完整曲目；
 * - `xinghaiBackup`（music-dl.sayqz.com）、`suyinMigu`（api.xcvts.cn 502）、
 *   `suyinSearch`（oiapi Kuwo code -2）、`huibq`/`lingchuan`（空配置）→ 隔离。
 *
 * 合规可用部分：`xinghaiMain` 的无签名干净子集（music-api.gdstudio.xyz，仅 netease 可用），
 * 底层 API 与星澜 gdstudio-wy 同源（upstreamKey=`gdstudio-api-php`），在 E3 统计中去重，
 * 不重复计入"有效独立来源数"。
 */
object QuandouyaSourceChain {

    const val SOURCE_ID = "quandouya-aggregate"
    const val GDSTUDIO_HOST = "music-api.gdstudio.xyz"

    /** 原脚本 buildSourceChain 的声明顺序，供报告与故障定位对照。 */
    val UPSTREAM_CHAIN_ORDER = listOf(
        "xinghai", "huibq", "suyin163", "suyinQQ", "suyinSearch",
        "suyinMigu", "lingchuan", "changqingVip", "nianxinVip", "xinghaiBackup",
    )

    /** 全豆要逐 handler 审计台账。 */
    val AUDITED_BACKENDS: List<AggregateBackendSpec> = listOf(
        spec(
            backendId = "qdy-gdstudio-wy",
            platform = AggregatePlatform.Netease,
            priority = 10,
            qualitySupport = setOf("128k", "320k", "flac"),
            upstreamKey = "gdstudio-api-php",
            operatorName = "music.gdstudio.xyz（星海主 API 合规无签名部分，条款未核实）",
            notes = "对应 SOURCE_HANDLERS.xinghai；仅 source=netease 可用，tencent/kuwo/kugou 返回 400；与星澜 gdstudio-wy 同源去重。",
        ),
        rejected("qsvip-qishui", "汽水 VIP（qsvip）", "会员权益 + api.vsaa.cn 明文 HTTP fallback + ekey 代理解密，隔离不接入", AggregateBackendDisposition.RejectedMembershipBypass, AggregatePlatform.Qishui),
        rejected("changqingVip", "长青 SVIP", "涉 SVIP 权益 + http://175.27.166.236 明文裸 IP，隔离", AggregateBackendDisposition.RejectedMembershipBypass, AggregatePlatform.QQMusic),
        rejected("nianxinVip", "念心 SVIP", "涉 SVIP 权益 + http://music.nxinxz.com 明文 HTTP，实测 404，隔离", AggregateBackendDisposition.RejectedMembershipBypass, AggregatePlatform.QQMusic),
        rejected("suyinQQ", "溯音 QQ", "硬编码 SUYIN_QQ_KEY（值已脱敏），禁止复制", AggregateBackendDisposition.RejectedEmbeddedSecret, AggregatePlatform.QQMusic),
        rejected("suyin163", "溯音 163", "oiapi Music_163 实测 30.000s/128kbps 试听片段，禁止当完整曲目", AggregateBackendDisposition.RejectedPreviewOnly, AggregatePlatform.Netease),
        rejected("suyinSearch", "溯音搜索（酷我）", "oiapi Kuwo 实测 code=-2 歌曲搜索失败", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Kuwo),
        rejected("suyinMigu", "溯音咪咕", "api.xcvts.cn 实测 code=502 咪咕接口不可用", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.Migu),
        rejected("xinghaiBackup", "星海备 API", "music-dl.sayqz.com 实测无法连接", AggregateBackendDisposition.DisabledUnreachable, AggregatePlatform.QQMusic),
        rejected("huibq", "Huibq", "HUIBQ_API / HUIBQ_REQUEST_KEY 均为空配置，脚本自动跳过", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.QQMusic),
        rejected("lingchuan", "聆川 API", "LINGCHUAN_API 为空配置，脚本自动跳过", AggregateBackendDisposition.DisabledNeedsCredential, AggregatePlatform.QQMusic),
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
        endpointHost = GDSTUDIO_HOST,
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

    /** 合规后端执行器：独立实现，可单独定位全豆要来源链故障，不依赖星澜模块。 */
    class Executor(
        private val client: HttpClient,
        private val maxResponseBytes: Int = 512 * 1024,
        private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
    ) {
        suspend fun execute(
            spec: AggregateBackendSpec,
            request: AggregateResolveRequest,
            quality: String,
        ): AggregateBackendOutcome {
            if (spec.backendId != "qdy-gdstudio-wy") {
                return AggregateBackendOutcome.Failure(
                    AggregateFailureKind.RejectedByPolicy,
                    "后端 ${spec.backendId} 未进入合规接入集",
                )
            }
            val br = when (quality) {
                "flac" -> 740
                "128k" -> 128
                else -> 320
            }
            val url = "https://$GDSTUDIO_HOST/api.php?types=url&source=netease&id=${request.songId}&br=$br"
            val rejection = AggregateUrlPolicy.apiRejectionReason(url, setOf(GDSTUDIO_HOST))
            if (rejection != null) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.RejectedByPolicy, rejection)
            }
            val body = try {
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
            } ?: return AggregateBackendOutcome.Failure(
                AggregateFailureKind.Network, "星海主 API 请求失败、超时或响应超限",
            )
            val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
                ?: return AggregateBackendOutcome.Failure(AggregateFailureKind.ParseError, "星海主 API 响应非 JSON")
            val audioUrl = root["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                ?: return AggregateBackendOutcome.Failure(
                    AggregateFailureKind.EmptyResult,
                    root["detail"]?.jsonPrimitive?.contentOrNull ?: "星海主 API 未返回 url",
                )
            val lower = audioUrl.lowercase()
            if (lower.contains("trial") || Regex("""/rs0[0-9a-z]*[0-9a-z]+\.mp3""").containsMatchIn(lower)) {
                return AggregateBackendOutcome.Failure(AggregateFailureKind.PreviewOnly, "返回试听片段")
            }
            return AggregateBackendOutcome.Success(
                url = audioUrl,
                declaredQuality = quality,
                declaredBitrateKbps = root["br"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(),
                declaredSizeBytes = root["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull(),
                isLosslessClaim = quality == "flac",
                note = "仅声明质量，未做流与解码验证",
            )
        }
    }
}
