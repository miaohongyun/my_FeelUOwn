package org.feeluown.mobile

import io.ktor.client.HttpClient
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendScheduler
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateSchedulerConfig
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.aggregate.KtorStreamPreflightProbe
import org.feeluown.mobile.provider.core.network.createSharedProviderHttpClient

/**
 * K6.29-C5：6 后端直连矩阵重测（每后端 8 个真实有效平台 songId，请求间隔 ≥2.5s）。
 *
 * 显式直连（init 脚本清空 `-Dhttp(s).proxyHost`）、安装真实系统 DNS resolver，
 * 全部请求走生产 [ChineseAggregateBackendPool.Executor] + [KtorStreamPreflightProbe]，
 * 证据 JSON 不写入签名 URL query 明文，只记录脱敏 host/path 与失败分类。
 *
 * 运行方式：
 * `./gradlew.bat :shared:k629BackendProbeRunner -I scripts/k6-29-probe-runner.init.gradle.kts`
 *   [-PrunnerOutput=docs/evidence/k6-29]
 */
fun main(args: Array<String>) {
    val outputDir = args.getOrElse(0) { "docs/evidence/k6-29" }
    val out = File(outputDir)
    out.mkdirs()

    AggregateUrlPolicy.installDnsResolver(
        resolver = { host ->
            withContext(Dispatchers.IO) {
                runCatching { InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }
                    .getOrDefault(emptyList())
            }
        },
        timeoutMs = 1_500L,
    )

    val client = createSharedProviderHttpClient().config { followRedirects = false }
    val platformSearch = AggregatePlatformSearch(client)
    runBlocking {
        val matrix = measureK629BackendMatrix(client, platformSearch)
        File(out, "backend-matrix-probe.json").writeText(matrix.toString(), Charsets.UTF_8)
        println("[K629-PROBE] backend-matrix-probe.json written")
    }
}

/** 计算百分位延迟（升序取最近秩）。 */
private fun percentile(values: List<Long>, p: Double): Long {
    if (values.isEmpty()) return -1L
    val sorted = values.sorted()
    val index = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.lastIndex)
    return sorted[index]
}

/** URL 脱敏：只保留 host 与路径前 40 字符，绝不落盘签名 query。 */
private fun redactUrl(raw: String): String = runCatching {
    val uri = java.net.URI(raw)
    "${uri.host.orEmpty()}${uri.path.orEmpty().take(40)}"
}.getOrDefault("redacted")

/**
 * K6.29-D-2.1：失败原因脱敏。
 * 上游错误 body 可能回显其内部 IP（如 `http://183.66.27.22:48006/...`），
 * 证据落盘前统一把公网 IPv4 掩码成 `a.b.x.x`，内网/回环地址保留原样；
 * 这样既保留定位价值，也保证脱敏扫描 hit_count==0（不放宽扫描规则）。
 */
private fun maskPublicIpv4(raw: String): String =
    Regex("""(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![\d.])""").replace(raw) { m ->
        val a = m.groupValues[1].toIntOrNull() ?: 0
        val b = m.groupValues[2].toIntOrNull() ?: 0
        val isPrivate = a == 0 || a == 10 || a == 127 || a >= 224 ||
            (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
        if (isPrivate) m.value else "${m.groupValues[1]}.${m.groupValues[2]}.x.x"
    }

/** 字符串截断哈希（用于出口指纹，不泄漏明文 IP）。 */
private fun shortHash(raw: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }.take(12)
}

/** K6.28 基线优先级（调整前后对照用；矩阵数据仍来自本轮直连实测）。 */
private val K628_PRIORITY_BEFORE = mapOf(
    "gdstudio-wy" to 90,
    "vkeys-v3-tx" to 10,
    "xunhuisi-qq" to 15,
    "bileizhen-wy" to 30,
    "xinghai-wy" to 60,
    "xinghai-kg" to 60,
)

/** 8 条真实中文查询（歌名 + 歌手），用于从真实平台搜索获取有效 songId。 */
private val K629_SAMPLE_QUERIES = listOf(
    "晴天 周杰伦",
    "后来 刘若英",
    "成都 赵雷",
    "演员 薛之谦",
    "小幸运 田馥甄",
    "夜曲 周杰伦",
    "红豆 王菲",
    "平凡之路 朴树",
)

/** 从实时平台搜索中提取 8 条样本在各平台的有效 ID；找不到即留空，绝不填假 ID 做分母。 */
private suspend fun collectK629SampleIds(
    platformSearch: AggregatePlatformSearch,
): List<Pair<String, Map<AggregatePlatform, String>>> = K629_SAMPLE_QUERIES.map { query ->
    val outcomes = platformSearch.search(query)
    val title = query.substringBefore(' ')
    val artist = query.substringAfter(' ')
    val ids = LinkedHashMap<AggregatePlatform, String>()
    outcomes.forEach { outcome ->
        val hit = outcome.hits.firstOrNull {
            it.title.contains(title) && (it.artist.contains(artist) || artist.contains(it.artist))
        } ?: outcome.hits.firstOrNull { it.title.contains(title) }
        if (hit != null) ids[outcome.platform] = hit.songId
    }
    println("[K629-PROBE] sample=$query ids=$ids")
    query to ids
}

/** 每后端 8 样本、间隔 ≥2.5s 的直连矩阵实测（K6.29-D-2.1：显式 320k 主组 + gdstudio flac 对照）。 */
private suspend fun measureK629BackendMatrix(
    client: HttpClient,
    platformSearch: AggregatePlatformSearch,
): JsonObject {
    val samples = collectK629SampleIds(platformSearch)
    val poolExecutor = ChineseAggregateBackendPool.Executor(client)
    val preflight = KtorStreamPreflightProbe(client)
    val results = mutableListOf<JsonObject>()

    // K6.29-D-2.1：主组显式请求 "320k"（不再写 "exhigh"，旧版会落到 flac/br=740 造成指标错位）。
    for (spec in ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS) {
        results += runK629MatrixGroup(spec, "320k", "main", samples, poolExecutor, preflight)
    }
    // 对照：gdstudio 用 "flac" 复测 br=740（与主组 br=320 对照定位差异）。
    ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS
        .firstOrNull { it.backendId == "gdstudio-wy" }
        ?.let { spec ->
            results += runK629MatrixGroup(spec, "flac", "control_flac", samples, poolExecutor, preflight)
        }

    return buildJsonObject {
        put("measuredAt", java.time.Instant.now().toString())
        put("quality", "320k")
        put("controlGroups", buildJsonArray {
            add(kotlinx.serialization.json.JsonPrimitive("gdstudio-wy:flac(br=740)"))
        })
        put("sampleQueryCount", K629_SAMPLE_QUERIES.size)
        put("sampleSource", "live AggregatePlatformSearch top hits (no prefilled mismatched platform ids)")
        put("intervalBetweenRequestsMs", 2_500)
        put("rangeMagicPassBasis", "scheduler preflight passed (Range + audio magic + duration coverage); not decode/player/device verification")
        put("dnsResolverInstalled", AggregateUrlPolicy.dnsResolverInstalled)
        put("directConnection", System.getProperty("http.proxyHost").isNullOrBlank() &&
            System.getProperty("https.proxyHost").isNullOrBlank())
        put("backends", buildJsonArray { results.forEach(::add) })
    }
}

/** K6.29-D-2.1：单个后端在指定 requestedQuality 下跑满 8 样本（每样本间隔 ≥2.5s）。 */
private suspend fun runK629MatrixGroup(
    spec: org.feeluown.mobile.provider.core.aggregate.AggregateBackendSpec,
    requestedQuality: String,
    groupLabel: String,
    samples: List<Pair<String, Map<AggregatePlatform, String>>>,
    poolExecutor: ChineseAggregateBackendPool.Executor,
    preflight: KtorStreamPreflightProbe,
): JsonObject {
    val platform = spec.effectivePlatforms.first()
    val scheduler = AggregateBackendScheduler(
        specs = listOf(spec),
        config = AggregateSchedulerConfig(totalBudgetMs = 6_500L, failureCooldownThreshold = 99),
        preflight = preflight,
        executor = { s, r, q -> poolExecutor.execute(s, r, q) },
    )
    val details = mutableListOf<JsonObject>()
    var validIdCount = 0
    var successCount = 0
    var rangeMagicPassCount = 0
    val latencies = mutableListOf<Long>()
    val failureKinds = LinkedHashMap<String, Int>()
    val rejectedReasons = mutableListOf<String>()
    val failureReasons = mutableListOf<String>()

    samples.forEachIndexed { index, (query, ids) ->
        if (index > 0) delay(2_500L)
        val songId = ids[platform]
        if (songId.isNullOrBlank()) {
            failureKinds["NO_VALID_PLATFORM_ID"] = (failureKinds["NO_VALID_PLATFORM_ID"] ?: 0) + 1
            details += buildJsonObject {
                put("sampleIndex", index + 1)
                put("query", query)
                put("songId", "")
                put("outcome", "skipped")
                put("failureKind", "NO_VALID_PLATFORM_ID")
                put("elapsedMs", 0)
            }
            return@forEachIndexed
        }
        validIdCount += 1
        val request = AggregateResolveRequest(
            sourceId = ChineseAggregateBackendPool.SOURCE_ID,
            platform = platform,
            songId = songId,
            requestedQuality = requestedQuality,
            title = query.substringBefore(' '),
            platformIds = ids,
            durationMs = null,
            allowedBackendIds = setOf(spec.backendId),
            totalBudgetMs = 6_500L,
        )
        val start = System.nanoTime()
        val result = scheduler.resolve(request)
        val elapsed = (System.nanoTime() - start) / 1_000_000L
        latencies += elapsed
        val ok = result is AggregateResolutionResult.Success
        if (ok) successCount += 1
        val kind = when (result) {
            is AggregateResolutionResult.Success -> "Success"
            is AggregateResolutionResult.Failure -> result.failure.failureKind.name
        }
        failureKinds[kind] = (failureKinds[kind] ?: 0) + 1
        val failureAttempts = (result as? AggregateResolutionResult.Failure)?.failure?.attempts.orEmpty()
        val rawReason = when (result) {
            is AggregateResolutionResult.Success -> "success:${redactUrl(result.audio.url)}"
            is AggregateResolutionResult.Failure ->
                failureAttempts.lastOrNull { !it.reason.isNullOrBlank() }?.reason ?: result.failure.message
        }
        val reason = maskPublicIpv4(rawReason.take(200))
        if (kind == "RejectedByPolicy") rejectedReasons += reason.take(160)
        if (!ok) failureReasons += reason.take(200)
        // 调度器把「Range 64KB 音频魔数 + 时长覆盖率预检通过」作为 Success 的必要条件；
        // 这里按预检通过计 rangeMagicPass，仅代表流级预检，不等于解码/播放器/真机出声。
        val streamVerified = ok
        if (streamVerified) rangeMagicPassCount += 1
        details += buildJsonObject {
            put("sampleIndex", index + 1)
            put("query", query)
            put("songId", shortHash(songId))
            put("outcome", if (ok) "success" else "failure")
            put("failureKind", kind)
            put("reason", reason.take(200))
            put("elapsedMs", elapsed)
            put("rangeMagicPass", streamVerified)
            put("schedulerMessage", maskPublicIpv4(
                (result as? AggregateResolutionResult.Failure)?.failure?.message.orEmpty().take(200),
            ))
            if (failureAttempts.isNotEmpty()) {
                put("attempts", buildJsonArray {
                    failureAttempts.forEach { attempt ->
                        add(buildJsonObject {
                            put("backendId", attempt.backendId)
                            put("upstreamKey", attempt.upstreamKey)
                            put("outcome", attempt.outcome)
                            put("failureKind", attempt.failureKind?.name ?: "")
                            put("reason", maskPublicIpv4(attempt.reason.orEmpty().take(200)))
                            put("elapsedMs", attempt.elapsedMs)
                        })
                    }
                })
            }
            if (result is AggregateResolutionResult.Success) {
                put("backendId", result.audio.backendId)
                put("upstreamKey", result.audio.upstreamKey)
                put("redactedUrl", redactUrl(result.audio.url))
                put("declaredQuality", result.audio.quality.declaredQuality)
            }
        }
    }
    val rate = if (validIdCount > 0) successCount.toDouble() / validIdCount else 0.0
    return buildJsonObject {
        put("groupLabel", groupLabel)
        put("requestedQuality", requestedQuality)
        put("backendId", spec.backendId)
        put("platform", platform.id)
        put("upstreamKey", spec.upstreamKey)
        put("priorityBefore", K628_PRIORITY_BEFORE[spec.backendId] ?: -1)
        put("priorityAfter", spec.priority)
        put("validIdSampleCount", validIdCount)
        put("successCount", successCount)
        put("successRate", rate)
        put("rangeMagicPassCount", rangeMagicPassCount)
        put("latencyP50Ms", percentile(latencies, 0.50))
        put("latencyP90Ms", percentile(latencies, 0.90))
        put("failureKinds", buildJsonObject { failureKinds.forEach { (k, v) -> put(k, v) } })
        put("failureReasons", buildJsonArray {
            failureReasons.take(8).forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
        })
        put("rejectedByPolicyReasons", buildJsonArray {
            rejectedReasons.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
        })
        put("details", buildJsonArray { details.forEach(::add) })
    }.also {
        println(
            "[K629-PROBE] group=$groupLabel quality=$requestedQuality backend=${spec.backendId} " +
                "success=$successCount/$validIdCount rangeMagic=$rangeMagicPassCount " +
                "p50=${percentile(latencies, 0.50)} p90=${percentile(latencies, 0.90)}",
        )
    }
}
