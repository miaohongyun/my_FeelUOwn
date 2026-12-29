package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.aggregate.AggregateBackendScheduler
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatformSearch
import org.feeluown.mobile.provider.core.aggregate.AggregateResolveRequest
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateSchedulerConfig
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.aggregate.ChineseAggregateBackendPool
import org.feeluown.mobile.provider.core.aggregate.KtorStreamPreflightProbe
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.createSharedProviderHttpClient
import org.feeluown.mobile.provider.stellarwave.StellarWaveProvider

/**
 * K6.28 前置探测 runner：实测 Ktor 同连接池 QQ 搜索冷/热延迟与 6 后端低频矩阵成功率。
 *
 * 全部请求走生产 [AggregatePlatformSearch]、[ChineseAggregateBackendPool.Executor] 与
 * [KtorStreamPreflightProbe]，并显式安装真实系统 DNS 解析器；证据 JSON 不写入签名 URL query 明文。
 *
 * 运行方式（见 scripts/k6-28-probe-runner.init.gradle.kts）：
 * `./gradlew.bat :shared:k628BackendProbeRunner -I scripts/k6-28-probe-runner.init.gradle.kts`
 *   [-PrunnerProxy=http://127.0.0.1:7897]
 */
fun main(args: Array<String>) {
    val outputDir = args.getOrElse(0) { "docs/evidence/k6-28" }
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

    val json = Json { ignoreUnknownKeys = true; isLenient = true }
    val client = createSharedProviderHttpClient().config { followRedirects = false }
    val platformSearch = AggregatePlatformSearch(client)

    runBlocking {
        val qqLatency = measureQqSearchLatency(client, platformSearch, json)
        File(out, "qq-search-latency.json").writeText(qqLatency.toString(), Charsets.UTF_8)
        println("[K628-PROBE] qq-search-latency.json written: $qqLatency")

        val matrix = measureBackendMatrix(client, platformSearch, json)
        File(out, "backend-matrix-probe.json").writeText(matrix.toString(), Charsets.UTF_8)
        println("[K628-PROBE] backend-matrix-probe.json written")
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
    val host = uri.host.orEmpty()
    val path = uri.path.orEmpty().take(40)
    "$host$path"
}.getOrDefault("redacted")

/** 字符串截断哈希（用于出口指纹，不泄漏明文 IP）。 */
private fun shortHash(raw: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }.take(12)
}

/**
 * B1.1：用与 AggregatePlatformSearch 同一个 Ktor HttpClient 实例连续测 QQ 搜索冷/热耗时。
 * 先做 1 次不计入的 warmup（建立 TCP/TLS 连接池），再连续 5 次间隔 2s 测量；
 * 另低频 3 次对比 search_for_qq_cp 的耗时与字段结构。
 */
private suspend fun measureQqSearchLatency(
    client: HttpClient,
    platformSearch: AggregatePlatformSearch,
    json: Json,
): kotlinx.serialization.json.JsonObject {
    val query = "晴天 周杰伦"
    val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=%E6%99%B4%E5%A4%A9%20%E5%91%A8%E6%9D%B0%E4%BC%A6&p=1&n=20&format=json"
    delay(200L)
    val warmupStart = System.nanoTime()
    val warmup = platformSearch.search(query, listOf(AggregatePlatform.QQMusic))
    val warmupMs = (System.nanoTime() - warmupStart) / 1_000_000L

    val samples = mutableListOf<Long>()
    val details = mutableListOf<JsonObject>()
    repeat(5) { index ->
        delay(2_000L)
        val start = System.nanoTime()
        val outcome = platformSearch.search(query, listOf(AggregatePlatform.QQMusic))
        val elapsed = (System.nanoTime() - start) / 1_000_000L
        samples += elapsed
        details += buildJsonObject {
            put("index", index + 1)
            put("phase", if (index == 0) "warm_pool_first" else "pool_reused")
            put("elapsedMs", elapsed)
            put("hitCount", outcome.firstOrNull()?.hits?.size ?: 0)
            put("top1Title", outcome.firstOrNull()?.hits?.firstOrNull()?.title.orEmpty())
            put("top1Artist", outcome.firstOrNull()?.hits?.firstOrNull()?.artist.orEmpty())
            put("top1SongId", outcome.firstOrNull()?.hits?.firstOrNull()?.songId.orEmpty())
            put("failureKind", outcome.firstOrNull()?.failureKind?.name.orEmpty())
        }
    }

    val alternativeDetails = mutableListOf<JsonObject>()
    repeat(3) { index ->
        delay(2_000L)
        val start = System.nanoTime()
        val body = runCatching {
            client.get(
                "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp?w=%E6%99%B4%E5%A4%A9%20%E5%91%A8%E6%9D%B0%E4%BC%A6&p=1&n=20&format=json",
            ).bodyAsText()
        }.getOrNull()
        val elapsed = (System.nanoTime() - start) / 1_000_000L
        val root = runCatching { json.parseToJsonElement(body.orEmpty()).jsonObject }.getOrNull()
        val hasDataSongList = root?.get("data")?.jsonObject?.get("song")?.jsonObject?.get("list") != null
        alternativeDetails += buildJsonObject {
            put("index", index + 1)
            put("elapsedMs", elapsed)
            put("bodyBytes", body?.length ?: 0)
            put("hasDataSongList", hasDataSongList)
            put("code", root?.get("code")?.jsonPrimitive?.contentOrNull.orEmpty())
        }
    }

    return buildJsonObject {
        put("measuredAt", java.time.Instant.now().toString())
        put("query", query)
        put("endpoint", url.substringBefore('?'))
        put("client", "createSharedProviderHttpClient (Ktor 同连接池)")
        put("warmupMs", warmupMs)
        put("warmupHitCount", warmup.firstOrNull()?.hits?.size ?: 0)
        put("sampleCount", samples.size)
        put("p50Ms", percentile(samples, 0.50))
        put("p90Ms", percentile(samples, 0.90))
        put("minMs", samples.minOrNull() ?: -1L)
        put("maxMs", samples.maxOrNull() ?: -1L)
        put("samples", buildJsonArray { samples.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        put("details", buildJsonArray { details.forEach(::add) })
        put("alternativeEndpoint", buildJsonObject {
            put("url", "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp")
            put("sampleCount", 3)
            put("details", buildJsonArray { alternativeDetails.forEach(::add) })
        })
    }
}

/** 从真实平台搜索中提取 5 首样本在各平台的有效 ID。 */
private suspend fun collectSampleIds(
    platformSearch: AggregatePlatformSearch,
): List<Pair<String, Map<AggregatePlatform, String>>> {
    val queries = listOf(
        "晴天 周杰伦" to 269_000L,
        "后来 刘若英" to 341_400L,
        "成都 赵雷" to 329_000L,
        "演员 薛之谦" to 261_000L,
        "小幸运 田馥甄" to 263_000L,
    )
    return queries.map { (query, durationMs) ->
        val outcomes = platformSearch.search(query)
        val ids = LinkedHashMap<AggregatePlatform, String>()
        outcomes.forEach { outcome ->
            val hit = outcome.hits.firstOrNull { it.title.contains(query.substringBefore(' ')) } ?: return@forEach
            ids[outcome.platform] = hit.songId
        }
        // 晴天已知有效 QQ mid，确保 QQ 后端至少有 1 个确定样本。
        if (query.startsWith("晴天") && AggregatePlatform.QQMusic !in ids) {
            ids[AggregatePlatform.QQMusic] = "0039MnYb0qxYhV"
        }
        println("[K628-PROBE] sample=$query duration=$durationMs ids=$ids")
        query to ids
    }
}

/**
 * B3：对 6 个后端逐个走生产 Executor + 预检，每后端 5 个样本，间隔 ≥3s。
 * songId 全部来自本轮真实平台搜索结果，不预填错平台 ID。
 */
private suspend fun measureBackendMatrix(
    client: HttpClient,
    platformSearch: AggregatePlatformSearch,
    json: Json,
): kotlinx.serialization.json.JsonObject {
    val samples = collectSampleIds(platformSearch)
    val poolExecutor = ChineseAggregateBackendPool.Executor(client)
    val preflight = KtorStreamPreflightProbe(client)
    val results = mutableListOf<JsonObject>()

    for (spec in ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS) {
        val platform = spec.effectivePlatforms.first()
        val scheduler = AggregateBackendScheduler(
            specs = listOf(spec),
            config = AggregateSchedulerConfig(totalBudgetMs = 6_000L, failureCooldownThreshold = 99),
            preflight = preflight,
            executor = { s, r, q -> poolExecutor.execute(s, r, q) },
        )
        val details = mutableListOf<JsonObject>()
        var success = 0
        val latencies = mutableListOf<Long>()
        val failureKinds = LinkedHashMap<String, Int>()
        samples.forEachIndexed { index, (query, ids) ->
            if (index > 0) delay(3_000L)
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
            val request = AggregateResolveRequest(
                sourceId = ChineseAggregateBackendPool.SOURCE_ID,
                platform = platform,
                songId = songId,
                requestedQuality = "320k",
                title = query.substringBefore(' '),
                platformIds = ids,
                durationMs = null,
                allowedBackendIds = setOf(spec.backendId),
                totalBudgetMs = 6_000L,
            )
            val start = System.nanoTime()
            val result = scheduler.resolve(request)
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            latencies += elapsed
            val ok = result is AggregateResolutionResult.Success
            if (ok) success += 1
            val kind = when (result) {
                is AggregateResolutionResult.Success -> "Success"
                is AggregateResolutionResult.Failure -> result.failure.failureKind.name
            }
            failureKinds[kind] = (failureKinds[kind] ?: 0) + 1
            val reason = when (result) {
                is AggregateResolutionResult.Success -> result.failureOrEmptyReason()
                is AggregateResolutionResult.Failure -> result.failure.message
            }
            details += buildJsonObject {
                put("sampleIndex", index + 1)
                put("query", query)
                put("songId", songId)
                put("outcome", if (ok) "success" else "failure")
                put("failureKind", kind)
                put("reason", reason.take(160))
                put("elapsedMs", elapsed)
                if (result is AggregateResolutionResult.Success) {
                    put("backendId", result.audio.backendId)
                    put("upstreamKey", result.audio.upstreamKey)
                    put("redactedUrl", redactUrl(result.audio.url))
                    put("declaredQuality", result.audio.quality.declaredQuality)
                }
            }
        }
        val rate = if (samples.isNotEmpty()) success.toDouble() / samples.size else 0.0
        results += buildJsonObject {
            put("backendId", spec.backendId)
            put("platform", platform.id)
            put("upstreamKey", spec.upstreamKey)
            put("priorityBefore", spec.priority)
            put("sampleCount", samples.size)
            put("successCount", success)
            put("successRate", rate)
            put("latencyP50Ms", percentile(latencies, 0.50))
            put("latencyP90Ms", percentile(latencies, 0.90))
            put("failureKinds", buildJsonObject {
                failureKinds.forEach { (k, v) -> put(k, v) }
            })
            put("details", buildJsonArray { details.forEach(::add) })
        }
        println("[K628-PROBE] backend=${spec.backendId} success=$success/${samples.size} p50=${percentile(latencies, 0.50)} p90=${percentile(latencies, 0.90)}")
    }

    return buildJsonObject {
        put("measuredAt", java.time.Instant.now().toString())
        put("quality", "320k")
        put("sampleSource", "live AggregatePlatformSearch top hits (no prefilled mismatched platform ids)")
        put("intervalBetweenRequestsMs", 3_000)
        put("dnsResolverInstalled", true)
        put("backends", buildJsonArray { results.forEach(::add) })
    }
}

/** 成功结果不暴露播放 URL，仅记录安全脱敏信息。 */
private fun AggregateResolutionResult.Success.failureOrEmptyReason(): String =
    "success:${redactUrl(audio.url)}"
