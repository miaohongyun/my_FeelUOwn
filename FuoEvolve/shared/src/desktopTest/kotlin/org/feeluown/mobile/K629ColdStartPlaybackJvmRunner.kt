package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendDisposition
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.createSharedProviderHttpClient
import org.feeluown.mobile.provider.stellarwave.StellarWaveProvider

/**
 * K6.29-D1：冷启动全链路真实网络 JVM runner v5（保留 K6.27/K6.28 Runner 原样以便历史对照）。
 *
 * 与 K6.28 的关键差异（严格原唱后验口径 + 指标去伪）：
 * - 生产输入与后验打分彻底分离：生产侧只喂 query（`"歌名 歌手"` 或纯歌名），
 *   `search(query).tracks.firstOrNull()` 取自然 Top1，`resolveDetailed(top1)` 不预灌 platformIds；
 *   ground-truth fixture 元数据（title/artist/expectedDurationMs）仅在解析完成后做离线后验，绝不进入任何生产输入。
 * - `strictOriginalTop1` = 标题规范化后严格相等 && 歌手 key 交集非空 && 标题版本 kinds 为空集 &&
 *   无坏 tag（翻唱/合辑/Remix/变体/伴奏/Live） && 时长差 ≤ max(5s,4%) && 时长非缺失。
 * - 三个失配分项重新定义：`wrongArtistAtTop1Count` / `wrongTitleAtTop1Count` / `versionVariantAtTop1Count`。
 * - `productionIdentityMatch` 与 `top1TierLabel` 分列（后验标签：strict_studio_original /
 *   original_artist_variant_version / other_artist_cover_or_variant / wrong_title / no_result）。
 * - 冷解析延迟统计覆盖全部点击尝试（含失败曲目耗时），`latencySampleCount` 明确落盘。
 * - 失败指标去伪：`emptyCandidateFailureCount`（真 0 候选快速失败）与
 *   `cooldownOrRateLimitFailureCount`（基于结构化 failureKind 的限流/冷却失败）。
 * - 出口指纹：直连/代理分别请求只读出口接口，落盘 sha256 前 12 位 `egress_hash` 与脱敏地理摘要
 *   （country/region/isp），不含完整 IP 明文。
 *
 * 运行方式（见 scripts/k6-29-coldstart-runner.init.gradle.kts）：
 * `./gradlew.bat :shared:k629ColdStartPlaybackRunner -I scripts/k6-29-coldstart-runner.init.gradle.kts`
 *   `-PrunnerInput=... -PrunnerOutput=... [-PrunnerProxy=http://127.0.0.1:7897] [-PrunnerMode=A|B]`
 *
 * 证据边界：仅到 STREAM_VERIFIED（Range 64KB 魔数），不代表 DECODE_VERIFIED_FULL /
 * PLAYER_PLAYBACK_VERIFIED / DEVICE_OUTPUT_VERIFIED。
 */
fun main(args: Array<String>) {
    val inputPath = args.getOrElse(0) { "docs/evidence/k6-29/inputs/cold-start-direct-320k.json" }
    val outputPath = args.getOrElse(1) { "docs/evidence/k6-29/cold-start-direct-320k.json" }
    val proxyUrl = args.getOrElse(2) { "" }.trim()
    val mode = args.getOrElse(3) { "A" }.trim().uppercase()
    val freshProviderPerSong = args.getOrElse(4) { "false" }.trim().equals("true", ignoreCase = true)
    val defaultQueryStyle = args.getOrElse(5) { "title_artist" }.trim()
    val dumpUrlsPath = args.getOrElse(6) { "" }.trim()
    // 可选：定向抽验时强制只使用该后端（供补足某后端 ≥5 首全曲解码样本）。
    val forceBackend = args.getOrElse(7) { "" }.trim()
    val allowedBackendIds = if (forceBackend.isNotEmpty()) setOf(forceBackend) else emptySet()
    val dumpFile = if (dumpUrlsPath.isNotEmpty()) {
        val f = File(dumpUrlsPath)
        f.parentFile?.mkdirs()
        if (f.exists()) f.writeText("", Charsets.UTF_8)
        f
    } else null

    val inputFile = File(inputPath)
    val inputBytes = inputFile.readBytes()
    val inputSha256 = sha256Hex(inputBytes)
    val input = Json.parseToJsonElement(inputBytes.toString(Charsets.UTF_8)).jsonObject
    val quality = input["quality"]?.jsonPrimitive?.content ?: "320k"
    val queryStyle = input["queryStyle"]?.jsonPrimitive?.content?.trim()?.ifBlank { defaultQueryStyle } ?: defaultQueryStyle
    val intervalMs = input["intervalMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 3_000L
    val songs = input["songs"]?.jsonArray ?: emptyList()

    // 显式安装真实系统 DNS 解析器，覆盖解析后 IPv4/IPv6 私网（fail-closed）。
    AggregateUrlPolicy.installDnsResolver(
        resolver = { host ->
            withContext(Dispatchers.IO) {
                runCatching { InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }
                    .getOrDefault(emptyList())
            }
        },
        timeoutMs = 1_500L,
    )

    // 直连/代理由独立 JVM 进程的系统属性控制（init 脚本负责）：直连组清空 http(s).proxyHost，
    // 代理组显式设 -Dhttp.proxyHost=... -Dhttps.proxyHost=...。
    // 注意：JVM 默认 ProxySelector 只读系统属性，不读 HTTP_PROXY/HTTPS_PROXY 环境变量，
    // 因此直连组不会被宿主机环境变量偷偷带进代理。
    fun newClient(): HttpClient = createSharedProviderHttpClient().config { followRedirects = false }

    fun newProvider(client: HttpClient): StellarWaveProvider {
        val http = ProviderHttpClient(client)
        val dependencies = ProviderRuntimeDependencies(http, InMemoryProviderCredentialStore())
        return StellarWaveProvider(InMemoryProviderCredentialStore(), dependencies)
    }

    runBlocking {
        val sharedClient = newClient()
        // 出口指纹：直连与代理分别请求一次只读出口信息接口，只落盘 sha256 前 12 位与脱敏地理摘要。
        val directEgress = fetchEgressInfoK629(java.net.Proxy.NO_PROXY)
        val proxyEgress = if (proxyUrl.isNotEmpty()) {
            val uri = java.net.URI(proxyUrl)
            fetchEgressInfoK629(
                java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(uri.host, uri.port)),
            )
        } else null
        val directEgressHash = sha256Prefix(directEgress.ip)
        val proxyEgressHash = sha256Prefix(proxyEgress?.ip)
        val proxyEvidenceValid = proxyUrl.isEmpty() ||
            (directEgressHash != null && proxyEgressHash != null && directEgressHash != proxyEgressHash)
        println(
            "[K629-COLDSTART] proxy=$proxyUrl direct_egress_hash=$directEgressHash " +
                "proxy_egress_hash=$proxyEgressHash proxyEvidenceValid=$proxyEvidenceValid",
        )
        val sharedProvider = if (freshProviderPerSong) null else newProvider(sharedClient)
        val repo = if (mode == "B") {
            val http = ProviderHttpClient(newClient())
            KotlinProviderRepository(
                http = http,
                credentials = InMemoryProviderCredentialStore(),
            ).also { it.updateEnabledProviders(setOf("netease", "qqmusic", StellarWaveProvider.ID)) }
        } else null

        val records = mutableListOf<JsonObject>()
        val switchSamples = mutableListOf<JsonObject>()
        val backendUsage = mutableMapOf<String, Int>()
        var strictOriginalTop1 = 0
        var wrongArtistAtTop1 = 0
        var wrongTitleAtTop1 = 0
        var versionVariantAtTop1 = 0
        var top1CoverTagged = 0
        var top1HasBadTagCount = 0
        var top1DurationMissingCount = 0
        var durationVersionDiffCount = 0
        var resolvable = 0
        var rangeVerified = 0
        var kugouCovered = 0
        var kuwoCovered = 0
        var txCachedCovered = 0
        var txUsedCovered = 0
        var emptyCandidateFailures = 0
        var cooldownOrRateLimitFailures = 0
        // K6.29-D1：延迟样本覆盖全部点击尝试（含失败曲目耗时），不再只统计成功样本。
        val allClickLatencies = mutableListOf<Long>()
        val searchLatencies = mutableListOf<Long>()
        var previewRejectedTotal = 0
        var nativeDirectSuccess = 0
        var aggregateFallbackSuccess = 0
        var resolveNullCount = 0
        var switchAttemptedCount = 0
        var switchSuccessCount = 0
        // K6.29-D-2.3：切源验证候选先登记，等 30 首主冷解析循环全部完成后再统一执行，
        // 避免主循环中途穿插全败竞速污染同一 scheduler 的健康账本（触发 12s 冷却死螺旋）。
        val switchCandidates = mutableListOf<SwitchCandidateK629>()
        val tierCounts = mutableMapOf<String, Int>()
        val chartNames = mutableListOf<String>()
        var chartTrackCount = 0

        if (mode == "B") {
            val source = input["source"]?.jsonPrimitive?.content?.trim()?.ifBlank { "netease" } ?: "netease"
            val limit = input["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 15
            val chart = loadNativeChartTracksK629(repo!!, source, limit)
            chartNames += chart.chartName
            chartTrackCount = chart.chartTotalTracks
            println(
                "[K629-COLDSTART] ModeB source=$source chart=${chart.chartName} " +
                    "chartTotal=${chart.chartTotalTracks} selected=${chart.tracks.size} err=${chart.error}",
            )
            chart.tracks.forEachIndexed { idx, track ->
                val index = idx + 1
                val title = track.title
                val artist = track.artists
                val resolveStart = System.nanoTime()
                var payload: PlaybackPayload? = null
                var failure: String? = null
                var failureStage = ""
                var diagnosticFailureKind = ""
                try {
                    payload = repo.resolveTrackExcluding(track, emptySet())
                } catch (error: Exception) {
                    failure = "${error.javaClass.simpleName}:${error.message?.take(160)}"
                }
                val clickToPayloadMs = (System.nanoTime() - resolveStart) / 1_000_000L
                allClickLatencies += clickToPayloadMs
                val resolvedUrl = payload?.url
                val backendId = payload?.backendId
                val upstreamKey = payload?.upstreamKey
                val audioQuality = payload?.audioQuality
                val payloadSource = payload?.source ?: ""
                // nativeDirect：原生 provider 直出（backendId 为空且 source 为原生平台）；
                // aggregateFallback：跨源聚合池兜底（source 为 stellarwave-aggregate 且 backendId 非空）。
                val nativeDirect = payload != null && backendId.isNullOrBlank() && payloadSource == source
                val aggregateFallback = payload != null && !nativeDirect
                var rangeOk = false
                var rangeMagic: String? = null
                if (resolvedUrl != null) {
                    resolvable += 1
                    backendUsage[backendId ?: if (nativeDirect) "native-direct" else "unknown"] =
                        (backendUsage[backendId ?: if (nativeDirect) "native-direct" else "unknown"] ?: 0) + 1
                    if (nativeDirect) nativeDirectSuccess += 1
                    if (aggregateFallback) aggregateFallbackSuccess += 1
                    val range = verifyRangeMagicK629(sharedClient, resolvedUrl)
                    rangeOk = range.first
                    rangeMagic = range.second
                    if (rangeOk) rangeVerified += 1
                    if (dumpFile != null) {
                        dumpFile.appendText(
                            buildJsonObject {
                                put("index", index)
                                put("title", title)
                                put("artist", artist)
                                put("backendId", backendId ?: "native-direct")
                                put("upstreamKey", upstreamKey ?: "")
                                put("sampleSource", "main")
                                put("expectedDurationMs", track.durationMs ?: 0L)
                                put("url", resolvedUrl)
                            }.toString() + "\n",
                            Charsets.UTF_8,
                        )
                    }
                } else {
                    resolveNullCount += 1
                    if (failure == null) failure = "RESOLVE_NULL"
                    // 失败诊断：不重跑主路径，仅对失败样本调一次聚合兜底详细解析，拿到真实 failureKind。
                    val diagnosticProvider = sharedProvider ?: newProvider(newClient())
                    try {
                        when (val diagnostic = diagnosticProvider.resolveDetailed(track, quality)) {
                            is AggregateResolutionResult.Success -> {
                                diagnosticFailureKind = "UNEXPECTED_DIAGNOSTIC_SUCCESS"
                            }
                            is AggregateResolutionResult.Failure -> {
                                diagnosticFailureKind = diagnostic.failure.failureKind.name
                            }
                            null -> diagnosticFailureKind = "NULL_RESULT"
                        }
                    } catch (error: Exception) {
                        diagnosticFailureKind = "DIAGNOSTIC_${error.javaClass.simpleName}"
                    }
                    failureStage = "native_direct_and_aggregate_fallback_failed"
                }
                val fallbackPlatformIds = repo.aggregatePlatformIdsUsedFor(track)
                val fallbackPlatformMap = fallbackPlatformIds.mapNotNull { (id, songId) ->
                    AggregatePlatform.fromId(id)?.let { it to songId }
                }.toMap()
                val fallbackReach = reachableBackendsAndUpstreams(fallbackPlatformMap)
                val record = buildJsonObject {
                    put("index", index)
                    put("chartName", chart.chartName)
                    put("chartTotalTracks", chart.chartTotalTracks)
                    put("nativeTrackTitle", title)
                    put("nativeTrackArtists", artist)
                    put("nativeTrackProviderId", track.providerId ?: track.id)
                    put("nativeTrackSource", track.source)
                    put("nativeTrackDurationMs", track.durationMs ?: -1L)
                    put("clickToPayloadMs", clickToPayloadMs)
                    put("nativePayloadUsed", nativeDirect)
                    put("nativeDirect", nativeDirect)
                    put("aggregateFallback", aggregateFallback)
                    put("backendId", backendId ?: "")
                    put("upstreamKey", upstreamKey ?: "")
                    put("payloadSource", payloadSource)
                    put("audioQuality", audioQuality ?: "")
                    put("rangeVerified", rangeOk)
                    put("rangeMagic", rangeMagic ?: "")
                    put("failure", failure ?: "")
                    put("failureStage", failureStage)
                    put("diagnosticFallbackFailureKind", diagnosticFailureKind)
                    put("platformIdsUsed", buildJsonObject {
                        fallbackPlatformIds.forEach { (id, songId) -> put(id, songId) }
                    })
                    put("platformIdPlatformSet", buildJsonArray {
                        fallbackPlatformIds.keys.forEach { add(it) }
                    })
                    put("candidateBackends", buildJsonArray {
                        fallbackReach.first.forEach { add(it) }
                    })
                    put("candidateBackendCount", fallbackReach.first.size)
                    put("candidateUpstreamKeys", buildJsonArray {
                        fallbackReach.second.forEach { add(it) }
                    })
                }
                records += record
                println(
                    "[K629-COLDSTART] B #$index $title / $artist nativeDirect=$nativeDirect " +
                        "aggFallback=$aggregateFallback backend=${backendId ?: "-"} " +
                        "click=${clickToPayloadMs}ms range=$rangeOk failure=${failure ?: "-"}",
                )
                if (idx < chart.tracks.size - 1 && intervalMs > 0L) delay(intervalMs)
            }
        } else {
            songs.forEachIndexed { idx, element ->
                val obj = element.jsonObject
                val index = obj["index"]?.jsonPrimitive?.content?.toIntOrNull() ?: (idx + 1)
                val title = obj["title"]!!.jsonPrimitive.content
                val artist = obj["artist"]!!.jsonPrimitive.content
                val expectedDurationMs = obj["expectedDurationMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                // 生产输入：只允许用户 query（显式组 "歌名 歌手"，纯歌名组仅歌名）。
                // 绝不把 fixture 歌手或 expectedDurationMs 塞进搜索/解析输入。
                val query = if (queryStyle == "title") title else listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
                val provider = sharedProvider ?: newProvider(newClient())

                val searchStart = System.nanoTime()
                val searchTracks = provider.search(query).tracks
                val top1 = searchTracks.firstOrNull()
                val searchLatencyMs = (System.nanoTime() - searchStart) / 1_000_000L
                searchLatencies += searchLatencyMs

                // ---------- 离线后验 ground-truth 打分（生产代码不可见，仅在解析完成后计算） ----------
                val fixtureTitleKey = CatalogTextNormalizer.normalizeTitle(title)
                val fixtureArtistKeys = TrackIdentityAnchor.artistKeysOf(artist).ifEmpty {
                    setOf(CatalogTextNormalizer.normalizeArtist(artist))
                }
                val top1TitleKey = top1?.let { CatalogTextNormalizer.normalizeTitle(it.title) } ?: ""
                val top1TitleStrictMatch = top1 != null && top1TitleKey == fixtureTitleKey
                val top1ArtistKeys = top1?.let { TrackIdentityAnchor.effectiveArtistKeysOf(it.title, it.artists) }.orEmpty()
                val top1ArtistMatch = top1ArtistKeys.isNotEmpty() && top1ArtistKeys.any { it in fixtureArtistKeys }
                val top1Versions = top1?.let { SongVersionMatcher.kindsOf(it.title) }.orEmpty()
                val top1VersionClean = top1Versions.isEmpty()
                val top1VersionTag = top1?.let { versionTagOfK629(it.title, it.artists, it.album) }
                val top1HasBadTag = top1 != null && (
                    top1VersionTag != null ||
                        top1.providerTags.any { tag ->
                            BAD_TOP1_TAG_MARKERS_K629.any { marker -> tag.contains(marker, ignoreCase = true) }
                        }
                    )
                val top1CoverTaggedFlag = top1 != null && (
                    top1VersionTag == "翻唱" ||
                        top1.providerTags.any { tag ->
                            tag.contains("翻唱", ignoreCase = true) || tag.equals("COVER", ignoreCase = true)
                        }
                    )
                if (top1CoverTaggedFlag) top1CoverTagged += 1
                if (top1HasBadTag) top1HasBadTagCount += 1
                val top1DurationMs = top1?.durationMs
                val top1DurationMissing = top1 != null && top1DurationMs == null
                if (top1DurationMissing) top1DurationMissingCount += 1
                val durationDeltaMs = if (top1DurationMs != null && expectedDurationMs > 0L) {
                    abs(top1DurationMs - expectedDurationMs)
                } else null
                val durationToleranceMs = maxOf(5_000L, expectedDurationMs * 4 / 100)
                val durationVersionDiff = durationDeltaMs != null && durationDeltaMs > durationToleranceMs
                if (durationVersionDiff) durationVersionDiffCount += 1

                val strictFlagged = top1 != null &&
                    top1TitleStrictMatch &&
                    top1ArtistMatch &&
                    top1VersionClean &&
                    !top1HasBadTag &&
                    !durationVersionDiff &&
                    !top1DurationMissing
                if (strictFlagged) strictOriginalTop1 += 1
                if (top1 != null && !top1ArtistMatch) wrongArtistAtTop1 += 1
                if (top1 != null && !top1TitleStrictMatch) wrongTitleAtTop1 += 1
                if (top1 != null && (!top1VersionClean || durationVersionDiff || top1DurationMissing)) {
                    versionVariantAtTop1 += 1
                }
                val top1TierLabel = when {
                    top1 == null -> "no_result"
                    !top1TitleStrictMatch -> "wrong_title"
                    !top1ArtistMatch -> "other_artist_cover_or_variant"
                    strictFlagged -> "strict_studio_original"
                    else -> "original_artist_variant_version"
                }
                tierCounts[top1TierLabel] = (tierCounts[top1TierLabel] ?: 0) + 1

                // 生产视角辅助字段（仅诊断用，不参与 strictOriginal 判定）：
                // 显式组用 TrackIdentityAnchor.fromQuery(query)；
                // 纯歌名组复制 StellarWaveProvider.bootstrapEffectiveAnchor 同源规则做共识自举
                // （与生产同源逻辑复制，仅后验诊断用，不参与生产输入）。
                val queryAnchor = TrackIdentityAnchor.fromQuery(query)
                val effectiveAnchor = if (queryStyle == "title") {
                    effectiveConsensusAnchorK629(queryAnchor, searchTracks)
                } else {
                    queryAnchor
                }
                val productionIdentityMatch = top1 != null &&
                    effectiveAnchor.match(top1.title, top1.artists, top1.album, top1.durationMs).isIdentityMatch

                var clickToPayloadMs: Long? = null
                var backendId: String? = null
                var upstreamKey: String? = null
                var audioQuality: String? = null
                var rangeOk = false
                var rangeMagic: String? = null
                var failure: String? = null
                var resultFailureKind = ""
                var coveredPlatforms: List<String> = emptyList()
                var platformIdsObj = buildJsonObject {}
                var reachBackends = emptyList<String>()
                var reachUpstreamKeys = emptyList<String>()
                var requestPlatformIdsUsed = emptyList<String>()
                var switchAttempted = false
                var switchSuccess = false
                var newBackendId = ""
                var newUpstreamKey = ""
                var switchLatencyMs = -1L
                var switchFailure = ""
                var previewRejected = 0
                var durationOutlierAttempts = 0
                var attemptCount = 0
                val attemptDetails = mutableListOf<JsonObject>()
                var enrichmentDiagDetails: List<JsonObject> = emptyList()

                if (top1 != null) {
                    // K6.29-D-2：记录解析前后的补搜诊断增量（各平台 hitCount/绑定数/拒绝原因/耗时/是否超时），
                    // 用于下一轮直接分辨 QQ 搜索是超时截断还是命中后被身份门禁拒绝。
                    val enrichmentBefore = provider.enrichmentDiagnosticsSnapshot()
                    val resolveStart = System.nanoTime()
                    val resolvedUrl: String?
                    val result = try {
                        provider.resolveDetailed(
                            track = top1,
                            qualityPolicy = quality,
                            allowedBackendIds = allowedBackendIds,
                        )
                    } catch (error: Exception) {
                        failure = maskPublicIpv4K629("${error.javaClass.simpleName}:${error.message?.take(160)}")
                        null
                    }
                    when (result) {
                        is AggregateResolutionResult.Success -> {
                            val audio = result.audio
                            resolvedUrl = audio.url
                            backendId = audio.backendId
                            upstreamKey = audio.upstreamKey
                            audioQuality = audio.quality.declaredQuality
                            attemptCount = audio.attempts.size
                            attemptDetails += audio.attempts.map { attemptToJsonK629(it) }
                            previewRejected = audio.attempts.count { it.failureKind == AggregateFailureKind.PreviewOnly }
                            durationOutlierAttempts = audio.attempts.count { attempt ->
                                val coverage = attempt.durationCoverage
                                attempt.outcome.contains("durationOutlier", ignoreCase = true) ||
                                    (coverage != null && (coverage < 0.85 || coverage > 1.20))
                            }
                        }
                        is AggregateResolutionResult.Failure -> {
                            resolvedUrl = null
                            resultFailureKind = result.failure.failureKind.name
                            failure = maskPublicIpv4K629(
                                "${result.failure.failureKind.name}:${result.failure.message.take(120)}",
                            )
                            attemptCount = result.failure.attempts.size
                            attemptDetails += result.failure.attempts.map { attemptToJsonK629(it) }
                            previewRejected = result.failure.attempts.count { it.failureKind == AggregateFailureKind.PreviewOnly }
                            durationOutlierAttempts = result.failure.attempts.count { attempt ->
                                val coverage = attempt.durationCoverage
                                attempt.outcome.contains("durationOutlier", ignoreCase = true) ||
                                    (coverage != null && (coverage < 0.85 || coverage > 1.20))
                            }
                        }
                        null -> resolvedUrl = null
                    }
                    clickToPayloadMs = (System.nanoTime() - resolveStart) / 1_000_000L
                    allClickLatencies += clickToPayloadMs
                    enrichmentDiagDetails = diffEnrichmentDiagnosticsK629(
                        enrichmentBefore,
                        provider.enrichmentDiagnosticsSnapshot(),
                    ).map { diag ->
                        buildJsonObject {
                            put("query", diag.query)
                            put("hitCount", diag.hitCount)
                            put("bindableByPlatform", buildJsonObject {
                                diag.bindableByPlatform.forEach { (p, n) -> put(p.id, n) }
                            })
                            put("topRejectionReason", diag.topRejectionReason ?: "")
                            put("elapsedMs", diag.elapsedMs)
                            put("timedOut", diag.timedOut)
                        }
                    }
                    previewRejectedTotal += previewRejected
                    if (resolvedUrl == null) {
                        // K6.29-D1：真 0 候选失败（含全冷却节流返回空 candidates），取代旧 zeroMsCooldownFailureCount 伪指标。
                        if (attemptDetails.isEmpty()) emptyCandidateFailures += 1
                        // K6.29-D1：基于结构化 failureKind 的限流/冷却失败计数（不靠拼接字符串解析）。
                        if (resultFailureKind == AggregateFailureKind.RateLimited.name ||
                            failure?.contains("限流") == true ||
                            failure?.contains("冷却") == true ||
                            failure?.contains("cooldown", ignoreCase = true) == true
                        ) {
                            cooldownOrRateLimitFailures += 1
                        }
                    }
                    if (resolvedUrl != null) {
                        resolvable += 1
                        backendUsage[backendId ?: "unknown"] = (backendUsage[backendId ?: "unknown"] ?: 0) + 1
                        val range = verifyRangeMagicK629(sharedClient, resolvedUrl)
                        rangeOk = range.first
                        rangeMagic = range.second
                        if (rangeOk) rangeVerified += 1
                        // K6.29-D-2.3：主循环内只登记切源候选（前 8 首 Range64K 成功曲），
                        // 真实切源解析在全部 30 首主冷解析跑完之后独立执行（见循环后阶段）。
                        if (rangeOk && allowedBackendIds.isEmpty() && backendId != null &&
                            switchCandidates.size < SWITCH_SAMPLE_LIMIT
                        ) {
                            switchCandidates += SwitchCandidateK629(
                                recordIndex = records.size,
                                provider = provider,
                                track = top1,
                                backendId = backendId,
                                upstreamKey = upstreamKey ?: "",
                                quality = quality,
                            )
                        }
                        if (dumpFile != null) {
                            dumpFile.appendText(
                                buildJsonObject {
                                    put("index", index)
                                    put("title", title)
                                    put("artist", artist)
                                    put("backendId", backendId ?: "")
                                    put("upstreamKey", upstreamKey ?: "")
                                    put(
                                        "sampleSource",
                                        if (allowedBackendIds.isNotEmpty()) "topup_for_backend" else "main_winner",
                                    )
                                    put("expectedDurationMs", expectedDurationMs)
                                    put("url", resolvedUrl)
                                }.toString() + "\n",
                                Charsets.UTF_8,
                            )
                            // K6.29-D4：URL 刚解析出来时立即做全曲解码与 60s PCM 抓取，
                            // 避免 CDN 签名短 TTL 在批量采集与复核之间过期。
                            if (System.getenv("K629_DECODE_INLINE") == "1") {
                                val helper = ProcessBuilder(
                                    "python", "scripts/k6-29-decode-inline.py",
                                    title, backendId ?: "", upstreamKey ?: "",
                                    if (allowedBackendIds.isNotEmpty()) "topup_for_backend" else "main_winner",
                                    expectedDurationMs.toString(), resolvedUrl,
                                ).inheritIO()
                                val p = helper.start()
                                check(p.waitFor() == 0) { "K629 inline decode failed for $title / $backendId" }
                            }
                        }
                    }
                    val cached = provider.cachedPlatformIds(top1)
                    coveredPlatforms = cached.keys.map { it.id }
                    platformIdsObj = buildJsonObject {
                        cached.forEach { (platform, songId) -> put(platform.id, songId) }
                    }
                    // requestPlatformIdsUsed 必须是本次 resolveDetailed 实际送入调度器的键集合，
                    // 不能用解析后的缓存值（后台补缓存可能在解析期间迟到写入）。
                    val used = provider.platformIdsUsedFor(top1)
                    val reach = reachableBackendsAndUpstreams(used)
                    reachBackends = reach.first
                    reachUpstreamKeys = reach.second
                    requestPlatformIdsUsed = used.keys.map { it.id }
                    if (cached.containsKey(AggregatePlatform.Kugou)) kugouCovered += 1
                    if (cached.containsKey(AggregatePlatform.Kuwo)) kuwoCovered += 1
                    if (cached.containsKey(AggregatePlatform.QQMusic)) txCachedCovered += 1
                    if (used.containsKey(AggregatePlatform.QQMusic)) txUsedCovered += 1
                } else {
                    failure = "NO_SEARCH_RESULT"
                }

                val record = buildJsonObject {
                    put("index", index)
                    put("query", query)
                    put("title", title)
                    put("artist", artist)
                    put("expectedDurationMs", expectedDurationMs)
                    put("searchLatencyMs", searchLatencyMs)
                    put("top1Title", top1?.title ?: "")
                    put("top1Artists", top1?.artists ?: "")
                    put("top1Album", top1?.album ?: "")
                    put("top1TitleKey", top1TitleKey)
                    put("fixtureTitleKey", fixtureTitleKey)
                    put("top1Tags", buildJsonArray {
                        top1?.providerTags?.forEach { add(it) }
                    })
                    put("top1VersionTag", top1VersionTag ?: "")
                    put("top1VersionKinds", buildJsonArray {
                        top1Versions.forEach { add(it.name) }
                    })
                    put("top1DurationMs", top1DurationMs ?: -1L)
                    put("top1DurationMissing", top1DurationMissing)
                    put("top1PlatformIdentity", top1?.let { "${it.source}:${it.providerId ?: it.id}" } ?: "")
                    put("top1TitleStrictMatch", top1TitleStrictMatch)
                    put("top1ArtistMatch", top1ArtistMatch)
                    put("top1VersionClean", top1VersionClean)
                    put("top1HasBadTag", top1HasBadTag)
                    put("top1CoverTagged", top1CoverTaggedFlag)
                    put("strictOriginalTop1", strictFlagged)
                    put("wrongArtistAtTop1", top1 != null && !top1ArtistMatch)
                    put("wrongTitleAtTop1", top1 != null && !top1TitleStrictMatch)
                    put("versionVariantAtTop1", top1 != null && (!top1VersionClean || durationVersionDiff || top1DurationMissing))
                    put("top1TierLabel", top1TierLabel)
                    put("productionIdentityMatch", productionIdentityMatch)
                    put("durationDeltaMs", durationDeltaMs ?: -1L)
                    put("durationToleranceMs", durationToleranceMs)
                    put("durationVersionDiff", durationVersionDiff)
                    put("fixtureDurationNote", if (durationVersionDiff) {
                        "Top1 时长 ${top1DurationMs}ms 与输入参考 ${expectedDurationMs}ms 差 ${durationDeltaMs}ms " +
                            "> max(5s,4%)；按严格口径记入 versionVariantAtTop1"
                    } else "")
                    put("clickToPayloadMs", clickToPayloadMs ?: -1)
                    put("backendId", backendId ?: "")
                    put("upstreamKey", upstreamKey ?: "")
                    put("audioQuality", audioQuality ?: "")
                    put("attemptCount", attemptCount)
                    put("attempts", buildJsonArray { attemptDetails.forEach { add(it) } })
                    put("enrichmentDiagnostics", buildJsonArray { enrichmentDiagDetails.forEach { add(it) } })
                    put("previewOrPartialRejectedCount", previewRejected)
                    put("durationOutlierAttemptCount", durationOutlierAttempts)
                    put("rangeVerified", rangeOk)
                    put("rangeMagic", rangeMagic ?: "")
                    put("coveredPlatforms", buildJsonArray {
                        coveredPlatforms.forEach { add(it) }
                    })
                    put("platformIds", platformIdsObj)
                    put("requestPlatformIdsUsed", buildJsonArray {
                        requestPlatformIdsUsed.forEach { add(it) }
                    })
                    put("reachBackends", buildJsonArray { reachBackends.forEach { add(it) } })
                    put("reachUpstreamKeys", buildJsonArray { reachUpstreamKeys.forEach { add(it) } })
                    put("switchAttempted", switchAttempted)
                    put("switchSuccess", switchSuccess)
                    put("newBackendId", newBackendId)
                    put("newUpstreamKey", newUpstreamKey)
                    put("switchLatencyMs", switchLatencyMs)
                    put("switchFailure", switchFailure)
                    put("failure", failure ?: "")
                    put("failureKind", resultFailureKind)
                }
                records += record
                println(
                    "[K629-COLDSTART] A #$index q=$query top1=${top1?.title ?: "-"} / ${top1?.artists ?: "-"} " +
                        "strictOrig=$strictFlagged artist=$top1ArtistMatch title=$top1TitleStrictMatch " +
                        "verClean=$top1VersionClean tier=$top1TierLabel click=${clickToPayloadMs ?: -1}ms " +
                        "backend=${backendId ?: "-"} range=$rangeOk",
                )
                if (idx < songs.size - 1 && intervalMs > 0L) delay(intervalMs)
            }
        }

        // K6.29-D-2.3：切源验证独立阶段 —— 在 30 首主冷解析循环全部跑完之后才执行。
        // 不手工清空调度器 health；样本间隔对齐调度器自然恢复窗口（冷却基数 12s / 半开最小间隔 8s），
        // 每个样本记录真实间隔、原胜出后端与切源结果，并回写对应歌曲记录供 G10 验算器统计。
        if (switchCandidates.isNotEmpty()) {
            val switchIntervalMs = maxOf(intervalMs, SWITCH_HEALTH_RECOVERY_GAP_MS)
            var lastSampleEndMs = System.nanoTime() / 1_000_000L
            switchCandidates.forEachIndexed { switchIndex, candidate ->
                if (switchIntervalMs > 0L) delay(switchIntervalMs)
                val sampleStartMs = System.nanoTime() / 1_000_000L
                val sampleGapMs = sampleStartMs - lastSampleEndMs
                switchAttemptedCount += 1
                var newBackendId = ""
                var newUpstreamKey = ""
                var switchFailure = ""
                val switchStart = System.nanoTime()
                val switchResult = try {
                    candidate.provider.resolveDetailed(
                        track = candidate.track,
                        qualityPolicy = candidate.quality,
                        excludedBackendIds = setOf(candidate.backendId),
                    )
                } catch (error: Exception) {
                    switchFailure = maskPublicIpv4K629("${error.javaClass.simpleName}:${error.message?.take(120)}")
                    null
                }
                val switchLatencyMs = (System.nanoTime() - switchStart) / 1_000_000L
                val switchUrl = (switchResult as? AggregateResolutionResult.Success)?.audio?.url
                if (switchResult is AggregateResolutionResult.Failure) {
                    switchFailure = maskPublicIpv4K629(
                        "${switchResult.failure.failureKind.name}:${switchResult.failure.message.take(120)}",
                    )
                } else if (switchResult == null && switchFailure.isEmpty()) {
                    switchFailure = "NULL_RESULT"
                }
                var switchSuccess = false
                if (switchUrl != null) {
                    val switched = switchResult as AggregateResolutionResult.Success
                    newBackendId = switched.audio.backendId
                    newUpstreamKey = switched.audio.upstreamKey
                    val independent = newBackendId != candidate.backendId && newUpstreamKey != candidate.upstreamKey
                    val switchRange = verifyRangeMagicK629(sharedClient, switchUrl)
                    switchSuccess = independent && switchRange.first
                    if (!independent) switchFailure = "SAME_UPSTREAM_OR_BACKEND"
                    if (!switchRange.first) switchFailure = "SWITCH_RANGE_FAILED:${switchRange.second}"
                }
                if (switchSuccess) switchSuccessCount += 1
                lastSampleEndMs = System.nanoTime() / 1_000_000L
                val songIndex = records.getOrNull(candidate.recordIndex)
                    ?.get("index")?.jsonPrimitive?.content?.toIntOrNull() ?: (candidate.recordIndex + 1)
                switchSamples += buildJsonObject {
                    put("sampleIndex", switchIndex + 1)
                    put("songIndex", songIndex)
                    put("fromBackendId", candidate.backendId)
                    put("fromUpstreamKey", candidate.upstreamKey)
                    put("toBackendId", newBackendId)
                    put("toUpstreamKey", newUpstreamKey)
                    put("attempted", true)
                    put("success", switchSuccess)
                    put("latencyMs", switchLatencyMs)
                    put("failure", switchFailure)
                    put("sampleIntervalMs", switchIntervalMs)
                    put("sampleGapMs", sampleGapMs)
                }
                val existing = records.getOrNull(candidate.recordIndex)
                if (existing != null) {
                    records[candidate.recordIndex] = JsonObject(
                        existing + mapOf(
                            "switchAttempted" to JsonPrimitive(true),
                            "switchSuccess" to JsonPrimitive(switchSuccess),
                            "newBackendId" to JsonPrimitive(newBackendId),
                            "newUpstreamKey" to JsonPrimitive(newUpstreamKey),
                            "switchLatencyMs" to JsonPrimitive(switchLatencyMs),
                            "switchFailure" to JsonPrimitive(switchFailure),
                            "switchSampleGapMs" to JsonPrimitive(sampleGapMs),
                        ),
                    )
                }
                println(
                    "[K629-COLDSTART] SWITCH #${switchIndex + 1} from=${candidate.backendId}/${candidate.upstreamKey} " +
                        "to=$newBackendId/$newUpstreamKey success=$switchSuccess " +
                        "latency=${switchLatencyMs}ms gap=${sampleGapMs}ms failure=$switchFailure",
                )
            }
        }

        fun percentile(sortedValues: List<Long>, p: Double): Long {
            if (sortedValues.isEmpty()) return 0L
            val pos = kotlin.math.ceil(p * sortedValues.size).toInt().coerceIn(1, sortedValues.size) - 1
            return sortedValues[pos]
        }
        val sortedAll = allClickLatencies.sorted()
        val sortedSearch = searchLatencies.sorted()
        val total = if (mode == "B") records.size.coerceAtLeast(1) else songs.size.coerceAtLeast(1)
        val maxBackendShare = if (allClickLatencies.isEmpty()) 0.0 else {
            (backendUsage.values.maxOrNull() ?: 0) / records.size.coerceAtLeast(1).toDouble()
        }
        val summary = buildJsonObject {
            put("count", records.size)
            put("mode", mode)
            put("quality", quality)
            put("queryStyle", queryStyle)
            put("freshProviderPerSong", freshProviderPerSong)
            put("intervalMs", intervalMs)
            put("inputFile", inputPath)
            put("inputFileSha256", inputSha256)
            put("proxy_endpoint", if (proxyUrl.isNotEmpty()) "127.0.0.1:7897" else "")
            put("direct_egress_hash", directEgressHash ?: "")
            put("proxy_egress_hash", proxyEgressHash ?: "")
            put("direct_egress_country_region_isp", egressGeoJsonK629(directEgress))
            if (proxyEgress != null) {
                put("proxy_egress_country_region_isp", egressGeoJsonK629(proxyEgress))
            }
            put("proxy_evidence_valid", proxyEvidenceValid)
            put("switchAttemptedCount", switchAttemptedCount)
            put("switchSuccessCount", switchSuccessCount)
            put("switchSuccessRate", "$switchSuccessCount/$switchAttemptedCount")
            put("switchPhaseOrder", "after_main_loop")
            put("switchIntervalMs", if (switchCandidates.isNotEmpty()) maxOf(intervalMs, SWITCH_HEALTH_RECOVERY_GAP_MS) else 0L)
            put("switchSampleCount", switchSamples.size)
            if (mode == "B") {
                put("nativeSource", input["source"]?.jsonPrimitive?.content ?: "netease")
                put("chartName", chartNames.firstOrNull() ?: "")
                put("chartTotalTracks", chartTrackCount)
                put("nativeDirectSuccessCount", nativeDirectSuccess)
                put("aggregateFallbackSuccessCount", aggregateFallbackSuccess)
                put("resolveNullCount", resolveNullCount)
                put("nativeDirectRate", "$nativeDirectSuccess/$total")
                put("aggregateFallbackRate", "$aggregateFallbackSuccess/$total")
            } else {
                put("strictOriginalTop1Count", strictOriginalTop1)
                put("strictOriginalTop1Rate", "$strictOriginalTop1/$total")
                put("wrongArtistAtTop1Count", wrongArtistAtTop1)
                put("wrongTitleAtTop1Count", wrongTitleAtTop1)
                put("versionVariantAtTop1Count", versionVariantAtTop1)
                put("top1CoverTaggedCount", top1CoverTagged)
                put("top1HasBadTagCount", top1HasBadTagCount)
                put("top1DurationMissingCount", top1DurationMissingCount)
                put("durationVersionDiffCount", durationVersionDiffCount)
                put("previewOrPartialRejectedTotal", previewRejectedTotal)
                put("tierCounts", buildJsonObject { tierCounts.forEach { (k, v) -> put(k, v) } })
            }
            put("coldResolveSuccessRate", "$resolvable/$total")
            put("coldResolveSuccessCount", resolvable)
            put("range64KbVerifiedCount", rangeVerified)
            put("range64KbVerifyRate", "$rangeVerified/$total")
            put("latencySampleCount", allClickLatencies.size)
            put("latencyScope", "all_click_attempts_including_failures")
            put("clickToPayloadP50Ms", percentile(sortedAll, 0.50))
            put("clickToPayloadP90Ms", percentile(sortedAll, 0.90))
            put("clickToPayloadMaxMs", sortedAll.maxOrNull() ?: 0L)
            put("searchSampleCount", searchLatencies.size)
            put("searchP50Ms", percentile(sortedSearch, 0.50))
            put("searchP90Ms", percentile(sortedSearch, 0.90))
            put("searchMaxMs", sortedSearch.maxOrNull() ?: 0L)
            put("kugouIdCoverageRate", "$kugouCovered/$total")
            put("kuwoIdCoverageRate", "$kuwoCovered/$total")
            put("txIdCachedCoverageRate", "$txCachedCovered/$total")
            put("txIdUsedCoverageRate", "$txUsedCovered/$total")
            put("emptyCandidateFailureCount", emptyCandidateFailures)
            put("cooldownOrRateLimitFailureCount", cooldownOrRateLimitFailures)
            put("backendUsageCount", buildJsonObject {
                backendUsage.forEach { (k, v) -> put(k, v) }
            })
            put("distinctBackendCount", backendUsage.size)
            put("maxSingleBackendShare", maxBackendShare)
        }
        val root = buildJsonObject {
            put(
                "runner",
                "K629ColdStartPlaybackJvmRunner (offline ground-truth strictOriginalTop1 after resolve; " +
                    "query-only production input; all-click latency coverage; emptyCandidate/rateLimit failure split; " +
                    "excludedBackendId switch test; egress hash + geo; Range 64KB magic; no pre-filled platformIds)",
            )
            put("proxy_used", proxyUrl.isNotEmpty())
            put("dns_resolver_installed", AggregateUrlPolicy.dnsResolverInstalled)
            put("evidence_level", "STREAM_VERIFIED")
            put("device_output_verified", "NOT_RUN")
            put("player_playback_verified", "NOT_RUN")
            put("summary", summary)
            put("switchSamples", buildJsonArray { switchSamples.forEach { add(it) } })
            put("songs", buildJsonArray { records.forEach { add(it) } })
        }
        val outFile = File(outputPath)
        outFile.parentFile?.mkdirs()
        outFile.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), root), Charsets.UTF_8)
        println("[K629-COLDSTART] SUMMARY $summary -> $outputPath")
        sharedClient.close()
    }
}

/** K6.29-D2.3：主循环内登记的切源验证候选（等主循环结束后再真实解析，隔离健康账本）。 */
private data class SwitchCandidateK629(
    val recordIndex: Int,
    val provider: StellarWaveProvider,
    val track: MusicTrack,
    val backendId: String,
    val upstreamKey: String,
    val quality: String,
)

/** K6.29-D-2.3：切源样本上限（C10 要求 ≥6/8）与样本间隔（对齐调度器 12s 冷却/8s 半开窗口）。 */
private const val SWITCH_SAMPLE_LIMIT = 8
private const val SWITCH_HEALTH_RECOVERY_GAP_MS = 12_500L

/** K6.29-D1：严格原唱判定中的坏标签标记（翻唱/合辑/Remix/变体/伴奏/Live）。 */
private val BAD_TOP1_TAG_MARKERS_K629 = listOf("翻唱", "COVER", "INSTRUMENTAL", "伴奏", "合辑", "LIVE", "Remix", "变体")

/**
 * K6.29-D1：与生产 `StellarWaveProvider.versionTagOf` 同源逻辑复制，仅供后验打分使用
 * （Runner 位于 :shared 模块无法访问 provider:stellarwave 私有函数）。
 */
private fun versionTagOfK629(title: String, artist: String, album: String): String? {
    if (SongVersionMatcher.isCoverAnnotation(title, artist)) return "翻唱"
    val kinds = SongVersionMatcher.kindsOf(title)
    val coverAlbum = SongVersionKind.COVER in SongVersionMatcher.kindsOf(album)
    return when {
        SongVersionKind.COVER in kinds || coverAlbum -> "翻唱"
        SongVersionKind.LIVE in kinds -> "Live"
        SongVersionKind.INSTRUMENTAL in kinds -> "伴奏"
        SongVersionKind.REMIX in kinds -> "Remix"
        SongVersionKind.VERSION_VARIANT in kinds -> "变体"
        SongVersionKind.DEMO in kinds -> "变体"
        else -> null
    }
}

/**
 * K6.29-D1：与生产 `StellarWaveProvider.bootstrapEffectiveAnchor` 同源规则复制，仅后验诊断用。
 * 纯歌名 query 无歌手锚点时，用搜索结果中标题干净、版本干净、非翻唱注记、时长 ≥60s 的条目
 * 按歌手 key 做共识（≥2 个不同来源平台），自举有效歌手锚点。
 */
private fun effectiveConsensusAnchorK629(
    anchor: TrackIdentityAnchor,
    tracks: List<MusicTrack>,
): TrackIdentityAnchor {
    if (anchor.artistKeys.isNotEmpty()) return anchor
    val targetTitle = anchor.normalizedTitle
    if (targetTitle.isBlank() || tracks.isEmpty()) return anchor
    data class ArtistConsensus(val keys: Set<String>, val platforms: MutableSet<String>, var hits: Int)
    val consensus = LinkedHashMap<String, ArtistConsensus>()
    tracks.forEach { track ->
        val cleanTitle = CatalogTextNormalizer.normalizeTitle(
            SongVersionMatcher.stripOriginalArtistAnnotation(track.title),
        )
        if (cleanTitle != targetTitle) return@forEach
        if (SongVersionMatcher.kindsOf(track.title).isNotEmpty()) return@forEach
        if (SongVersionMatcher.isCoverAnnotation(track.title, track.artists)) return@forEach
        val durationMs = track.durationMs ?: return@forEach
        if (durationMs < 60_000L) return@forEach
        val keys = TrackIdentityAnchor.artistKeysOf(track.artists)
        if (keys.isEmpty()) return@forEach
        val consensusId = keys.sorted().joinToString(",")
        val entry = consensus.getOrPut(consensusId) { ArtistConsensus(keys, linkedSetOf(), 0) }
        entry.platforms += track.source
        entry.hits += 1
    }
    val winner = consensus.values
        .filter { it.platforms.size >= 2 }
        .maxWithOrNull(compareBy<ArtistConsensus> { it.platforms.size }.thenBy { it.hits })
        ?: return anchor
    return anchor.copy(artistKeys = winner.keys)
}

/**
 * K6.29-D-2：按环形缓冲快照差集提取本次解析新增的补搜诊断。
 * 缓冲满 50 条会从头部淘汰，因此先找 before 后缀与 after 前缀的最大重叠，再取 after 剩余尾部。
 */
private fun diffEnrichmentDiagnosticsK629(
    before: List<org.feeluown.mobile.provider.stellarwave.PlatformEnrichmentDiagnostic>,
    after: List<org.feeluown.mobile.provider.stellarwave.PlatformEnrichmentDiagnostic>,
): List<org.feeluown.mobile.provider.stellarwave.PlatformEnrichmentDiagnostic> {
    if (after.isEmpty()) return emptyList()
    if (before.isEmpty()) return after
    var overlap = 0
    val maxK = minOf(before.size, after.size)
    for (k in maxK downTo 1) {
        if (before.takeLast(k) == after.take(k)) {
            overlap = k
            break
        }
    }
    return after.drop(overlap)
}

/**
 * K6.29-D-2.1：证据落盘前的公网 IPv4 掩码。
 * 上游错误 body/msg 可能回显其内部 IP（如 `http://183.66.27.22:48006/...`），
 * 这里统一把公网 IPv4 掩码成 `a.b.x.x`，内网/回环保留原样，保证脱敏扫描 hit_count==0。
 */
private fun maskPublicIpv4K629(raw: String): String =
    Regex("""(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![\d.])""").replace(raw) { m ->
        val a = m.groupValues[1].toIntOrNull() ?: 0
        val b = m.groupValues[2].toIntOrNull() ?: 0
        val isPrivate = a == 0 || a == 10 || a == 127 || a >= 224 ||
            (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
        if (isPrivate) m.value else "${m.groupValues[1]}.${m.groupValues[2]}.x.x"
    }

/** K6.29-D1：把一次后端尝试转成证据 JSON（reason 截断到 160 字，绝不写 URL/签名参数）。 */
private fun attemptToJsonK629(attempt: org.feeluown.mobile.provider.core.aggregate.AggregateBackendAttempt): JsonObject =
    buildJsonObject {
        put("backendId", attempt.backendId)
        put("upstreamKey", attempt.upstreamKey)
        put("outcome", attempt.outcome)
        put("failureKind", attempt.failureKind?.name ?: "")
        put("reason", maskPublicIpv4K629(attempt.reason?.take(160) ?: ""))
        put("elapsedMs", attempt.elapsedMs)
        put("durationCoverage", attempt.durationCoverage ?: -1.0)
        put("hardDurationCoverage", attempt.hardDurationCoverage ?: -1.0)
    }

/** K6.29-D1：按生产后端池统计给定 platformIds 可触达的后端与独立 upstreamKey（全量 Enabled）。 */
private fun reachableBackendsAndUpstreams(
    platformIds: Map<AggregatePlatform, String>,
): Pair<List<String>, List<String>> {
    val backends = LinkedHashSet<String>()
    val upstreams = LinkedHashSet<String>()
    ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS.forEach { spec ->
        if (spec.disposition != AggregateBackendDisposition.Enabled) return@forEach
        if (spec.effectivePlatforms.any { !platformIds[it].isNullOrBlank() }) {
            backends += spec.backendId
            upstreams += spec.upstreamKey
        }
    }
    return backends.toList() to upstreams.toList()
}

/** K6.29-D1：出口信息（仅内存；落盘只保留脱敏字段与 hash）。 */
private data class EgressInfoK629(
    val ip: String?,
    val country: String,
    val region: String,
    val isp: String,
)

/**
 * K6.29-D1：通过指定代理请求只读出口信息接口（ip-api.com 提供 country/regionName/isp 摘要），
 * 失败时降级到仅取 IP 的接口；绝不落盘完整 IP 明文。
 */
private fun fetchEgressInfoK629(proxy: java.net.Proxy): EgressInfoK629 {
    val geoEndpoint = "http://ip-api.com/json/?fields=status,country,regionName,isp,query"
    val geo = runCatching {
        val conn = java.net.URL(geoEndpoint).openConnection(proxy) as java.net.HttpURLConnection
        conn.connectTimeout = 4_000
        conn.readTimeout = 4_000
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "FuoEvolve-K629-Probe/1.0")
        try {
            val body = conn.inputStream.bufferedReader().use { it.readText() }.trim()
            val obj = Json.parseToJsonElement(body).jsonObject
            if (obj["status"]?.jsonPrimitive?.content == "success") {
                EgressInfoK629(
                    ip = obj["query"]?.jsonPrimitive?.content,
                    country = obj["country"]?.jsonPrimitive?.content ?: "",
                    region = obj["regionName"]?.jsonPrimitive?.content ?: "",
                    isp = obj["isp"]?.jsonPrimitive?.content ?: "",
                )
            } else null
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
    if (geo != null) return geo
    val ip = fetchEgressIpK629(proxy)
    return EgressInfoK629(ip, "", "", "")
}

/** K6.29-D1：出口信息脱敏输出：只保留 country/region/isp 与掩码 IP（前两段 + *.*）。 */
private fun egressGeoJsonK629(info: EgressInfoK629): JsonObject = buildJsonObject {
    put("country", info.country)
    put("region", info.region)
    put("isp", info.isp)
    put("masked_ip", maskIpK629(info.ip))
}

private fun maskIpK629(ip: String?): String {
    if (ip.isNullOrBlank()) return ""
    val parts = ip.split('.')
    return if (parts.size == 4) "${parts[0]}.${parts[1]}.*.*" else "***"
}

/** K6.29-D1：仅取出口 IP（降级路径），返回原文 IP 仅用于内存中计算 hash，不落盘。 */
private fun fetchEgressIpK629(proxy: java.net.Proxy): String? {
    val endpoints = listOf(
        "https://api.ipify.org?format=json",
        "https://ifconfig.me/ip",
        "https://ipinfo.io/ip",
        "https://api.ip.sb/ip",
    )
    for (endpoint in endpoints) {
        val ip = runCatching {
            val conn = java.net.URL(endpoint).openConnection(proxy) as java.net.HttpURLConnection
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "FuoEvolve-K629-Probe/1.0")
            try {
                val body = conn.inputStream.bufferedReader().use { it.readText() }.trim()
                if (body.startsWith("{")) {
                    Json.parseToJsonElement(body).jsonObject["ip"]?.jsonPrimitive?.content
                } else {
                    body.lineSequence().firstOrNull()?.trim()
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
        if (!ip.isNullOrBlank() && ip.any { it.isDigit() } && ip.length <= 64) return ip
    }
    return null
}

/** K6.29-D1：对出口 IP 做 SHA-256 截断前 12 位，避免泄漏明文 IP 同时证明两组出口不同。 */
private fun sha256Prefix(value: String?): String? {
    if (value.isNullOrBlank()) return null
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }.take(12)
}

private fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

private data class NativeChartLoadK629(
    val chartName: String,
    val chartTotalTracks: Int,
    val tracks: List<MusicTrack>,
    val error: String = "",
)

private fun containsCjkK629(text: String): Boolean = text.any { it.code in 0x4E00..0x9FFF }

/**
 * K6.29-D1：从原生平台真实排行榜接口读取自带原生 ID 的 [MusicTrack] 列表（非关键词搜索）。
 * 网易走 `netease_toplists`，QQ 走 `qqmusic_toplists`；只保留含中文的流行曲目。
 */
private suspend fun loadNativeChartTracksK629(
    repo: KotlinProviderRepository,
    source: String,
    limit: Int,
): NativeChartLoadK629 {
    val feature = when (source) {
        "netease" -> ProviderFeature(
            id = "netease_toplists",
            providerId = "netease",
            providerName = "网易云音乐",
            title = "排行榜",
            category = ProviderFeatureCategory.Music,
            contentType = ProviderContentType.Playlists,
            requiresLogin = false,
        )
        "qqmusic" -> ProviderFeature(
            id = "qqmusic_toplists",
            providerId = "qqmusic",
            providerName = "QQ 音乐",
            title = "排行榜",
            category = ProviderFeatureCategory.Music,
            contentType = ProviderContentType.Playlists,
            requiresLogin = false,
        )
        else -> return NativeChartLoadK629("", 0, emptyList(), "UNSUPPORTED_SOURCE:$source")
    }
    val section = try {
        repo.loadFeaturePage(feature, 0, 40)
    } catch (error: Exception) {
        return NativeChartLoadK629("", 0, emptyList(), "FEATURE_FAILED:${error.javaClass.simpleName}:${error.message?.take(120)}")
    }
    val preferred = if (source == "netease") {
        listOf("飙升榜", "热歌榜", "新歌榜")
    } else {
        listOf("热歌榜", "巅峰榜", "飙升榜")
    }
    val playlist = section.playlists.firstOrNull { p -> preferred.any { p.title.contains(it) } }
        ?: section.playlists.firstOrNull()
        ?: return NativeChartLoadK629("", 0, emptyList(), "NO_PLAYLIST:${section.failure?.kind?.name ?: "EMPTY"}")
    val all = try {
        repo.playlistTracks(playlist)
    } catch (error: Exception) {
        return NativeChartLoadK629(playlist.title, 0, emptyList(), "TRACKS_FAILED:${error.javaClass.simpleName}:${error.message?.take(120)}")
    }
    val chinese = all.filter { containsCjkK629(it.title) || containsCjkK629(it.artists) }
        .distinctBy { it.providerId ?: it.id }
    val ordered = if (source == "qqmusic") {
        val jay = chinese.filter { it.artists.contains("周杰伦") }
        val rest = chinese.filterNot { it.artists.contains("周杰伦") }
        jay + rest
    } else {
        chinese
    }
    return NativeChartLoadK629(playlist.title, all.size, ordered.take(limit), "")
}

/**
 * 对 payload.url 独立发 `Range: bytes=0-65535` 校验真实音频魔数；
 * 只返回 (是否通过, 容器魔数名)，绝不返回完整 URL 或签名 query。
 */
private suspend fun verifyRangeMagicK629(client: HttpClient, url: String): Pair<Boolean, String> = try {
    val response = client.get(url) { header(HttpHeaders.Range, "bytes=0-65535") }
    val status = response.status.value
    if (status != 200 && status != 206) return false to "HTTP_$status"
    val buffer = ByteArray(16)
    val channel = response.bodyAsChannel()
    var total = 0
    while (total < buffer.size) {
        val read = channel.readAvailable(buffer, total, buffer.size - total)
        if (read <= 0) break
        total += read
    }
    val magic = buffer.copyOfRange(0, total)
    val container = when {
        total >= 3 && magic[0] == 'I'.code.toByte() && magic[1] == 'D'.code.toByte() && magic[2] == '3'.code.toByte() -> "mp3"
        total >= 2 && magic[0] == 0xFF.toByte() && (magic[1].toInt() and 0xE0) == 0xE0 -> "mp3"
        total >= 4 && magic[0] == 'f'.code.toByte() && magic[1] == 'L'.code.toByte() &&
            magic[2] == 'a'.code.toByte() && magic[3] == 'C'.code.toByte() -> "flac"
        total >= 4 && magic[0] == 'O'.code.toByte() && magic[1] == 'g'.code.toByte() &&
            magic[2] == 'g'.code.toByte() && magic[3] == 'S'.code.toByte() -> "ogg"
        total >= 8 && magic[4] == 'f'.code.toByte() && magic[5] == 't'.code.toByte() &&
            magic[6] == 'y'.code.toByte() && magic[7] == 'p'.code.toByte() -> "m4a"
        else -> "UNKNOWN"
    }
    (container != "UNKNOWN") to container
} catch (_: Exception) {
    false to "ERROR"
}
