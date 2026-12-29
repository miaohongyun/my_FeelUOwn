package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import java.io.File
import java.net.InetAddress
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateFailureKind
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.createSharedProviderHttpClient
import org.feeluown.mobile.provider.stellarwave.StellarWaveProvider

/**
 * K6.27-D2/D3：冷启动全链路真实网络 JVM runner v2（保留 K626 runner 原样，本文件为 K6.27 升级版）。
 *
 * 与 K626 的差异（修 G07 / G08）：
 * - 模式 A：`top1IsOriginal` 改为严格原唱判定——复用生产 [TrackIdentityAnchor.fromMetadata] +
 *   `match()`（含 B1 的有效歌手去撞车与合辑/直播串判定）、显式剔除 `翻唱/COVER/INSTRUMENTAL/伴奏/合辑/Live`
 *   标签、并要求 Top1 自身 `durationMs` 与输入 `expectedDurationMs` 差值
 *   `<= maxOf(5_000L, expectedDurationMs * 4 / 100)`；额外记录 `top1DurationMs`、
 *   `top1PlatformIdentity`、`tierOfTop1`、`previewOrPartialRejectedCount`。
 * - 模式 B：不再用 `repo.searchAll(query, source).tracks.firstOrNull()`（那测的是关键词搜索风控），
 *   改为从原生平台真实排行榜接口（网易 `/api/toplist` → 排行榜歌单详情；QQ `musicToplist` → 榜单详情）
 *   获取自带原生 `providerId` 的真实 `MusicTrack` 列表，逐条直接 `resolveTrackExcluding(track, emptySet())`，
 *   并区分 `nativeDirect`（原生直出，`backendId` 为空且 `source` 为原生平台）与
 *   `aggregateFallback`（跨源聚合兜底，`backendId` 非空）。
 * - 输入 JSON 仍禁止预填 `platformIds`；每组显式安装真实系统 DNS 解析器（`dns_resolver_installed`）。
 *
 * 运行方式（见 scripts/k6-27-coldstart-runner.init.gradle.kts）：
 * `./gradlew.bat :shared:k627ColdStartPlaybackRunner -I scripts/k6-27-coldstart-runner.init.gradle.kts`
 *   `-PrunnerInput=... -PrunnerOutput=... [-PrunnerProxy=http://127.0.0.1:7897] [-PrunnerMode=A|B]`
 *
 * 证据边界：仅到 STREAM_VERIFIED（Range 64KB 魔数），不代表 DECODE_VERIFIED_FULL /
 * PLAYER_PLAYBACK_VERIFIED / DEVICE_OUTPUT_VERIFIED。
 */
fun main(args: Array<String>) {
    val inputPath = args.getOrElse(0) { "build/k6-27-input.json" }
    val outputPath = args.getOrElse(1) { "docs/evidence/k6-27/cold-start-direct-320k.json" }
    val proxyUrl = args.getOrElse(2) { "" }.trim()
    val mode = args.getOrElse(3) { "A" }.trim().uppercase()
    val freshProviderPerSong = args.getOrElse(4) { "false" }.trim().equals("true", ignoreCase = true)
    val defaultQueryStyle = args.getOrElse(5) { "title_artist" }.trim()
    val dumpUrlsPath = args.getOrElse(6) { "" }.trim()
    // 可选：定向抽验时强制只使用该后端（供补足某后端 ≥4 首全曲解码样本）。
    val forceBackend = args.getOrElse(7) { "" }.trim()
    val allowedBackendIds = if (forceBackend.isNotEmpty()) setOf(forceBackend) else emptySet()
    val dumpFile = if (dumpUrlsPath.isNotEmpty()) {
        val f = File(dumpUrlsPath)
        f.parentFile?.mkdirs()
        if (f.exists()) f.writeText("", Charsets.UTF_8)
        f
    } else null

    val input = Json.parseToJsonElement(File(inputPath).readText(Charsets.UTF_8)).jsonObject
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

    // 直连/代理由独立 JVM 进程的系统属性控制：直连组 init 脚本清空 http(s).proxyHost，
    // 代理组显式设 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897。
    fun newClient(): HttpClient = createSharedProviderHttpClient().config { followRedirects = false }

    fun newProvider(client: HttpClient): StellarWaveProvider {
        val http = ProviderHttpClient(client)
        val dependencies = ProviderRuntimeDependencies(http, InMemoryProviderCredentialStore())
        return StellarWaveProvider(InMemoryProviderCredentialStore(), dependencies)
    }

    runBlocking {
        val sharedClient = newClient()
        val sharedProvider = if (freshProviderPerSong) null else newProvider(sharedClient)
        val repo = if (mode == "B") {
            val http = ProviderHttpClient(newClient())
            KotlinProviderRepository(
                http = http,
                credentials = InMemoryProviderCredentialStore(),
            ).also { it.updateEnabledProviders(setOf("netease", "qqmusic", StellarWaveProvider.ID)) }
        } else null

        val records = mutableListOf<JsonObject>()
        val resolveLatencies = mutableListOf<Long>()
        val backendUsage = mutableMapOf<String, Int>()
        var blindTop1Original = 0
        var top1CoverTagged = 0
        var resolvable = 0
        var rangeVerified = 0
        var kugouCovered = 0
        var kuwoCovered = 0
        var wrongArtistAtTop1 = 0
        var previewRejectedTotal = 0
        var nativeDirectSuccess = 0
        var aggregateFallbackSuccess = 0
        var resolveNullCount = 0
        val tierCounts = mutableMapOf<String, Int>()
        val chartNames = mutableListOf<String>()
        var chartTrackCount = 0

        if (mode == "B") {
            val source = input["source"]?.jsonPrimitive?.content?.trim()?.ifBlank { "netease" } ?: "netease"
            val limit = input["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 15
            val chart = loadNativeChartTracks(repo!!, source, limit)
            chartNames += chart.chartName
            chartTrackCount = chart.chartTotalTracks
            println(
                "[K627-COLDSTART] ModeB source=$source chart=${chart.chartName} " +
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
                    resolveLatencies += clickToPayloadMs
                    backendUsage[backendId ?: if (nativeDirect) "native-direct" else "unknown"] =
                        (backendUsage[backendId ?: if (nativeDirect) "native-direct" else "unknown"] ?: 0) + 1
                    if (nativeDirect) nativeDirectSuccess += 1
                    if (aggregateFallback) aggregateFallbackSuccess += 1
                    val range = verifyRangeMagic(sharedClient, resolvedUrl)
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
                }
                records += record
                println(
                    "[K627-COLDSTART] B #$index $title / $artist nativeDirect=$nativeDirect " +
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
                val query = if (queryStyle == "title") title else listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
                // 严格原唱判定复用生产身份锚点（含 B1 有效歌手去撞车、合辑/直播串、版本冲突判定）。
                val anchor = TrackIdentityAnchor.fromMetadata(
                    title = title,
                    artists = artist,
                    album = null,
                    durationMs = expectedDurationMs.takeIf { it > 0L },
                )
                val provider = sharedProvider ?: newProvider(newClient())

                val searchStart = System.nanoTime()
                val top1 = provider.search(query).tracks.firstOrNull()
                val searchLatencyMs = (System.nanoTime() - searchStart) / 1_000_000L

                val anchorMatch = top1?.let { anchor.match(it.title, it.artists, it.album, it.durationMs) }
                val top1DurationMs = top1?.durationMs
                val durationDeltaMs = if (top1DurationMs != null && expectedDurationMs > 0L) {
                    abs(top1DurationMs - expectedDurationMs)
                } else null
                val durationToleranceMs = maxOf(5_000L, expectedDurationMs * 4 / 100)
                val durationWithinTolerance = durationDeltaMs != null && durationDeltaMs <= durationToleranceMs
                val badTag = top1?.providerTags?.any { tag ->
                    BAD_TOP1_TAGS.any { marker -> tag.contains(marker, ignoreCase = true) }
                } ?: false
                val coverTagged = top1?.providerTags?.any { tag ->
                    tag.contains("翻唱", ignoreCase = true) || tag.equals("COVER", ignoreCase = true)
                } ?: false
                if (coverTagged) top1CoverTagged += 1
                val tier = tierOf(top1)
                tierCounts[tier] = (tierCounts[tier] ?: 0) + 1
                // 严格原唱：非空 + 无坏标签 + 生产身份锚点 match().isIdentityMatch + Top1 自身时长在容差内。
                val isOriginal = top1 != null && !badTag && anchorMatch?.isIdentityMatch == true && durationWithinTolerance
                if (isOriginal) blindTop1Original += 1 else wrongArtistAtTop1 += 1

                var clickToPayloadMs: Long? = null
                var backendId: String? = null
                var upstreamKey: String? = null
                var audioQuality: String? = null
                var rangeOk = false
                var rangeMagic: String? = null
                var failure: String? = null
                var coveredPlatforms: List<String> = emptyList()
                var previewRejected = 0
                var durationOutlierAttempts = 0
                var attemptCount = 0
                val attemptDetails = mutableListOf<JsonObject>()

                if (top1 != null) {
                    val resolveStart = System.nanoTime()
                    val resolvedUrl: String?
                    val result = try {
                        provider.resolveDetailed(
                            track = top1,
                            qualityPolicy = quality,
                            allowedBackendIds = allowedBackendIds,
                        )
                    } catch (error: Exception) {
                        failure = "${error.javaClass.simpleName}:${error.message?.take(160)}"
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
                            attemptDetails += audio.attempts.map { attemptToJson(it) }
                            previewRejected = audio.attempts.count { it.failureKind == AggregateFailureKind.PreviewOnly }
                            durationOutlierAttempts = audio.attempts.count { attempt ->
                                val coverage = attempt.durationCoverage
                                attempt.outcome.contains("durationOutlier", ignoreCase = true) ||
                                    (coverage != null && (coverage < 0.85 || coverage > 1.20))
                            }
                        }
                        is AggregateResolutionResult.Failure -> {
                            resolvedUrl = null
                            failure = "${result.failure.failureKind.name}:${result.failure.message.take(120)}"
                            attemptCount = result.failure.attempts.size
                            attemptDetails += result.failure.attempts.map { attemptToJson(it) }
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
                    previewRejectedTotal += previewRejected
                    if (resolvedUrl != null) {
                        resolvable += 1
                        resolveLatencies += clickToPayloadMs
                        backendUsage[backendId ?: "unknown"] = (backendUsage[backendId ?: "unknown"] ?: 0) + 1
                        val range = verifyRangeMagic(sharedClient, resolvedUrl)
                        rangeOk = range.first
                        rangeMagic = range.second
                        if (rangeOk) rangeVerified += 1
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
                                        if (allowedBackendIds.isNotEmpty()) "targeted_supplement" else "main",
                                    )
                                    put("expectedDurationMs", expectedDurationMs)
                                    put("url", resolvedUrl)
                                }.toString() + "\n",
                                Charsets.UTF_8,
                            )
                        }
                    }
                    val cached = provider.cachedPlatformIds(top1)
                    coveredPlatforms = cached.keys.map { it.id }
                    if (cached.containsKey(org.feeluown.mobile.provider.core.aggregate.AggregatePlatform.Kugou)) kugouCovered += 1
                    if (cached.containsKey(org.feeluown.mobile.provider.core.aggregate.AggregatePlatform.Kuwo)) kuwoCovered += 1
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
                    put("top1Tags", buildJsonArray {
                        top1?.providerTags?.forEach { add(it) }
                    })
                    put("top1DurationMs", top1DurationMs ?: -1L)
                    put("top1PlatformIdentity", top1?.let { "${it.source}:${it.providerId ?: it.id}" } ?: "")
                    put("tierOfTop1", tier)
                    put("durationDeltaMs", durationDeltaMs ?: -1L)
                    put("durationToleranceMs", durationToleranceMs)
                    put("durationWithinTolerance", durationWithinTolerance)
                    put("top1IsOriginal", isOriginal)
                    put("wrongArtistAtTop1", !isOriginal)
                    put("top1IdentityMatchReason", anchorMatch?.reason ?: "")
                    put("top1CoverTagged", coverTagged)
                    put("clickToPayloadMs", clickToPayloadMs ?: -1)
                    put("backendId", backendId ?: "")
                    put("upstreamKey", upstreamKey ?: "")
                    put("audioQuality", audioQuality ?: "")
                    put("attemptCount", attemptCount)
                    put("attempts", buildJsonArray { attemptDetails.forEach { add(it) } })
                    put("previewOrPartialRejectedCount", previewRejected)
                    put("durationOutlierAttemptCount", durationOutlierAttempts)
                    put("rangeVerified", rangeOk)
                    put("rangeMagic", rangeMagic ?: "")
                    put("coveredPlatforms", buildJsonArray {
                        coveredPlatforms.forEach { add(it) }
                    })
                    put("failure", failure ?: "")
                }
                records += record
                println(
                    "[K627-COLDSTART] A #$index q=$query top1=${top1?.title ?: "-"} / ${top1?.artists ?: "-"} " +
                        "orig=$isOriginal tier=$tier dur=${top1DurationMs ?: -1} click=${clickToPayloadMs ?: -1}ms " +
                        "backend=${backendId ?: "-"} previewRejected=$previewRejected range=$rangeOk",
                )
                if (idx < songs.size - 1 && intervalMs > 0L) delay(intervalMs)
            }
        }

        val sorted = resolveLatencies.sorted()
        fun percentile(p: Double): Long {
            if (sorted.isEmpty()) return 0L
            val pos = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size) - 1
            return sorted[pos]
        }
        val total = if (mode == "B") records.size.coerceAtLeast(1) else songs.size.coerceAtLeast(1)
        val summary = buildJsonObject {
            put("count", records.size)
            put("mode", mode)
            put("quality", quality)
            put("queryStyle", queryStyle)
            put("freshProviderPerSong", freshProviderPerSong)
            put("intervalMs", intervalMs)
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
                put("blindTop1StrictOriginalRate", "$blindTop1Original/$total")
                put("blindTop1StrictOriginalCount", blindTop1Original)
                put("wrongArtistAtTop1Count", wrongArtistAtTop1)
                put("top1CoverTaggedCount", top1CoverTagged)
                put("previewOrPartialRejectedTotal", previewRejectedTotal)
                put("tierCounts", buildJsonObject { tierCounts.forEach { (k, v) -> put(k, v) } })
            }
            put("coldResolveSuccessRate", "$resolvable/$total")
            put("coldResolveSuccessCount", resolvable)
            put("range64KbVerifiedCount", rangeVerified)
            put("clickToPayloadP50Ms", percentile(0.50))
            put("clickToPayloadP90Ms", percentile(0.90))
            put("clickToPayloadMaxMs", sorted.maxOrNull() ?: 0L)
            put("kugouIdCoverageRate", "$kugouCovered/$total")
            put("kuwoIdCoverageRate", "$kuwoCovered/$total")
            put("backendUsageCount", buildJsonObject {
                backendUsage.forEach { (k, v) -> put(k, v) }
            })
            put("distinctBackendCount", backendUsage.size)
        }
        val root = buildJsonObject {
            put(
                "runner",
                "K627ColdStartPlaybackJvmRunner (strict original via production TrackIdentityAnchor.match; " +
                    "Mode B from native chart playlists -> resolveTrackExcluding; Range 64KB magic; no pre-filled platformIds)",
            )
            put("proxy_used", proxyUrl.isNotEmpty())
            put("dns_resolver_installed", AggregateUrlPolicy.dnsResolverInstalled)
            put("evidence_level", "STREAM_VERIFIED")
            put("device_output_verified", "NOT_RUN")
            put("player_playback_verified", "NOT_RUN")
            put("summary", summary)
            put("songs", buildJsonArray { records.forEach { add(it) } })
        }
        val outFile = File(outputPath)
        outFile.parentFile?.mkdirs()
        outFile.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), root), Charsets.UTF_8)
        println("[K627-COLDSTART] SUMMARY $summary -> $outputPath")
        sharedClient.close()
    }
}

/** K6.27-D2：严格原唱判定中直接拒绝的 Top1 标签（棚录测试集不允许 Live/翻唱/伴奏/合辑）。 */
private val BAD_TOP1_TAGS = listOf("翻唱", "COVER", "INSTRUMENTAL", "伴奏", "合辑", "LIVE")

/** K6.27-D2：由 Top1 的 providerTags 推断层级，便于报告解释。 */
private fun tierOf(track: MusicTrack?): String {
    val tags = track?.providerTags.orEmpty()
    return when {
        tags.any { it.contains("合辑", ignoreCase = true) } -> "compilation"
        tags.any { it.contains("翻唱", ignoreCase = true) || it.equals("COVER", ignoreCase = true) } -> "cover"
        tags.any { it.contains("伴奏", ignoreCase = true) || it.equals("INSTRUMENTAL", ignoreCase = true) } -> "instrumental"
        tags.any { it.equals("LIVE", ignoreCase = true) || it.contains("Live", ignoreCase = true) } -> "live"
        track != null -> "studio_original_untagged"
        else -> "no_result"
    }
}

/** K6.27-D2：把一次后端尝试转成证据 JSON（reason 截断到 160 字，绝不写 URL/签名参数）。 */
private fun attemptToJson(attempt: org.feeluown.mobile.provider.core.aggregate.AggregateBackendAttempt): JsonObject =
    buildJsonObject {
        put("backendId", attempt.backendId)
        put("upstreamKey", attempt.upstreamKey)
        put("outcome", attempt.outcome)
        put("failureKind", attempt.failureKind?.name ?: "")
        put("reason", attempt.reason?.take(160) ?: "")
        put("elapsedMs", attempt.elapsedMs)
        put("durationCoverage", attempt.durationCoverage ?: -1.0)
    }

private data class NativeChartLoad(
    val chartName: String,
    val chartTotalTracks: Int,
    val tracks: List<MusicTrack>,
    val error: String = "",
)

private fun containsCjk(text: String): Boolean = text.any { it.code in 0x4E00..0x9FFF }

/**
 * K6.27-D2：从原生平台真实排行榜接口读取自带原生 ID 的 [MusicTrack] 列表（非关键词搜索）。
 *
 * - 网易：`netease_toplists`（`/api/toplist`）→ 选「飙升榜/热歌榜/新歌榜」→ 歌单详情 `playlistTracks`；
 * - QQ：`qqmusic_toplists`（`musicToplist.GetAll`）→ 选「热歌榜/巅峰榜/飙升榜」→ 榜单详情 `playlistTracks`。
 * 只保留含中文的流行曲目；QQ 榜单优先把周杰伦（VIP 代表）曲目纳入样本，再按榜单顺序补足。
 */
private suspend fun loadNativeChartTracks(
    repo: KotlinProviderRepository,
    source: String,
    limit: Int,
): NativeChartLoad {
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
        else -> return NativeChartLoad("", 0, emptyList(), "UNSUPPORTED_SOURCE:$source")
    }
    val section = try {
        repo.loadFeaturePage(feature, 0, 40)
    } catch (error: Exception) {
        return NativeChartLoad("", 0, emptyList(), "FEATURE_FAILED:${error.javaClass.simpleName}:${error.message?.take(120)}")
    }
    val preferred = if (source == "netease") {
        listOf("飙升榜", "热歌榜", "新歌榜")
    } else {
        listOf("热歌榜", "巅峰榜", "飙升榜")
    }
    val playlist = section.playlists.firstOrNull { p -> preferred.any { p.title.contains(it) } }
        ?: section.playlists.firstOrNull()
        ?: return NativeChartLoad("", 0, emptyList(), "NO_PLAYLIST:${section.failure?.kind?.name ?: "EMPTY"}")
    val all = try {
        repo.playlistTracks(playlist)
    } catch (error: Exception) {
        return NativeChartLoad(playlist.title, 0, emptyList(), "TRACKS_FAILED:${error.javaClass.simpleName}:${error.message?.take(120)}")
    }
    val chinese = all.filter { containsCjk(it.title) || containsCjk(it.artists) }
        .distinctBy { it.providerId ?: it.id }
    val ordered = if (source == "qqmusic") {
        val jay = chinese.filter { it.artists.contains("周杰伦") }
        val rest = chinese.filterNot { it.artists.contains("周杰伦") }
        jay + rest
    } else {
        chinese
    }
    return NativeChartLoad(playlist.title, all.size, ordered.take(limit), "")
}

/**
 * 对 payload.url 独立发 `Range: bytes=0-65535` 校验真实音频魔数；
 * 只返回 (是否通过, 容器魔数名)，绝不返回完整 URL 或签名 query。
 */
private suspend fun verifyRangeMagic(client: HttpClient, url: String): Pair<Boolean, String> = try {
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
