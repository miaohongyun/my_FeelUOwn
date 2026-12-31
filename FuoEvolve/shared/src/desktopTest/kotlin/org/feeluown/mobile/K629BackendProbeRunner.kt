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

/** 每后端 8 样本、间隔 ≥2.5s 的直连矩阵实测。 */
private suspend fun measureK629BackendMatrix(
    client: HttpClient,
    platformSearch: AggregatePlatformSearch,
): JsonObject {
    val samples = collectK629SampleIds(platformSearch)
    val poolExecutor = ChineseAggregateBackendPool.Executor(client)
    val preflight = KtorStreamPreflightProbe(client)
    val results = mutableListOf<JsonObject>()

    for (spec in ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS) {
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
                requestedQuality = "exhigh",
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
            val reason = when (result) {
                is AggregateResolutionResult.Success -> "success:${redactUrl(result.audio.url)}"
                is AggregateResolutionResult.Failure -> result.failure.message
            }
            if (kind == "RejectedByPolicy") rejectedReasons += reason.take(160)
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
                put("reason", reason.take(160))
                put("elapsedMs", elapsed)
                put("rangeMagicPass", streamVerified)
                if (result is AggregateResolutionResult.Success) {
                    put("backendId", result.audio.backendId)
                    put("upstreamKey", result.audio.upstreamKey)
                    put("redactedUrl", redactUrl(result.audio.url))
                    put("declaredQuality", result.audio.quality.declaredQuality)
                }
            }
        }
        val rate = if (validIdCount > 0) successCount.toDouble() / validIdCount else 0.0
        results += buildJsonObject {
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
            put("rejectedByPolicyReasons", buildJsonArray {
                rejectedReasons.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) }
            })
            put("details", buildJsonArray { details.forEach(::add) })
        }
        println("[K629-PROBE] backend=${spec.backendId} success=$successCount/$validIdCount rangeMagic=$rangeMagicPassCount p50=${percentile(latencies, 0.50)} p90=${percentile(latencies, 0.90)}")
    }

    return buildJsonObject {
        put("measuredAt", java.time.Instant.now().toString())
        put("quality", "exhigh")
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
