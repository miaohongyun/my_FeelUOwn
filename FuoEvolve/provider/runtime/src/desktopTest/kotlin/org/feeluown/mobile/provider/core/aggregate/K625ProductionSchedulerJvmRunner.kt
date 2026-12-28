package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * K6.25 生产调度器真实网络 JVM runner（非模拟调度）。
 *
 * 直接复用线上 `StellarWaveProvider` 完全相同的三件套：
 * - [ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS] 与 [ChineseAggregateBackendPool.Executor]
 * - [AggregateBackendScheduler]（默认 [AggregateSchedulerConfig]：8s 总预算、2s stagger、2.5s 预检超时）
 * - [KtorStreamPreflightProbe]（真实 Range 请求 + magic + 32kbps 试听拦截 + fLaC 魔数校验 + DNS SSRF 校验）
 *
 * 运行方式（仓库根目录）：
 * 1. Python 脚本或手工导出输入 JSON（只含公开 songId、标题、歌手、期望时长与三平台 ID）。
 * 2. `./gradlew.bat :provider:runtime:k625ProductionSchedulerRunner -I scripts/k6-25-jvm-runner.init.gradle.kts`
 *    `-PrunnerInput=... -PrunnerOutput=... [-PrunnerProxy=http://127.0.0.1:7897]`。
 *
 * 证据边界：本 runner 验证到 STREAM_VERIFIED（首条通过预检流），不代表 DECODE_VERIFIED /
 * PLAYER_PLAYBACK_VERIFIED / DEVICE_OUTPUT_VERIFIED。输出绝不写入音频签名 URL，只写 host 无关的后端名、ID、状态与耗时。
 */
fun main(args: Array<String>) {
    val inputPath = args.getOrElse(0) { "build/k6-25-runner-input.json" }
    val outputPath = args.getOrElse(1) { "docs/evidence/k6-25/production-scheduler-direct.json" }
    val proxyUrl = args.getOrElse(2) { "" }.trim()

    val input = Json.parseToJsonElement(File(inputPath).readText(Charsets.UTF_8)).jsonObject
    val quality = input["quality"]?.jsonPrimitive?.content ?: "320k"
    val songs = input["songs"]!!.jsonArray

    // K6.26-C：联网 runner 必须显式安装真实系统 DNS 解析器（Dispatchers.IO + 1.5s 超时），
    // 否则默认未安装策略会跳过 DNS 校验，形成“以为开了 DNS 检查其实没查”的盲区。
    AggregateUrlPolicy.installDnsResolver(
        resolver = { host ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { java.net.InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }
                    .getOrDefault(emptyList())
            }
        },
        timeoutMs = 1_500L,
    )

    val client = HttpClient(OkHttp) {
        followRedirects = false
        if (proxyUrl.isNotEmpty()) {
            val uri = java.net.URI(proxyUrl)
            engine {
                proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(uri.host, uri.port))
            }
        }
    }

    runBlocking {
        val executor = ChineseAggregateBackendPool.Executor(client)
        val preflight = KtorStreamPreflightProbe(client.config { followRedirects = false })
        val scheduler = AggregateBackendScheduler(
            specs = ChineseAggregateBackendPool.UNIFIED_BACKEND_SPECS,
            config = AggregateSchedulerConfig(),
            executor = executor::execute,
            preflight = preflight,
        )

        val records = mutableListOf<JsonObject>()
        val latencies = mutableListOf<Long>()
        var playable = 0
        var within8s = 0

        songs.forEach { element ->
            val obj = element.jsonObject
            val index = obj["index"]!!.jsonPrimitive.content.toInt()
            val title = obj["title"]!!.jsonPrimitive.content
            val artist = obj["artist"]!!.jsonPrimitive.content
            val expectedDurationMs = obj["expectedDurationMs"]!!.jsonPrimitive.content.toLong()
            val platformIds = mutableMapOf<AggregatePlatform, String>()
            obj["platformIds"]!!.jsonObject.forEach { (k, v) ->
                AggregatePlatform.fromId(k)?.let { p -> platformIds[p] = v.jsonPrimitive.content }
            }
            val firstPlatform = platformIds.keys.first()
            val request = AggregateResolveRequest(
                sourceId = ChineseAggregateBackendPool.SOURCE_ID,
                platform = firstPlatform,
                songId = platformIds[firstPlatform]!!,
                requestedQuality = quality,
                title = title,
                artist = artist,
                durationMs = expectedDurationMs,
                platformIds = platformIds,
                artists = artist,
                totalBudgetMs = 8_000L,
            )
            val startNs = System.nanoTime()
            val result = scheduler.resolve(request)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            latencies += elapsedMs

            val attemptsJson: JsonArray = buildJsonArray {
                val list = when (result) {
                    is AggregateResolutionResult.Success -> result.audio.attempts
                    is AggregateResolutionResult.Failure -> result.failure.attempts
                }
                list.forEach { a ->
                    add(
                        buildJsonObject {
                            put("backendId", a.backendId)
                            put("outcome", a.outcome)
                            a.failureKind?.let { put("failureKind", it.name) }
                            put("elapsedMs", a.elapsedMs)
                        },
                    )
                }
            }

            val record = when (result) {
                is AggregateResolutionResult.Success -> {
                    playable += 1
                    if (elapsedMs <= 8_000L) within8s += 1
                    val audio = result.audio
                    buildJsonObject {
                        put("index", index)
                        put("title", title)
                        put("artist", artist)
                        put("ok", true)
                        put("end_to_end_first_verified_ms", elapsedMs)
                        put("backendId", audio.backendId)
                        put("resolvedPlatform", audio.resolvedPlatform.id)
                        put("sourceIdUsed", audio.sourceIdUsed)
                        put("declaredQuality", audio.quality.declaredQuality)
                        put("declaredBitrateKbps", audio.quality.declaredBitrateKbps ?: 0)
                        put("degradedFromRequest", audio.degradedFromRequest)
                        put("attempts", attemptsJson)
                    }
                }
                is AggregateResolutionResult.Failure -> {
                    buildJsonObject {
                        put("index", index)
                        put("title", title)
                        put("artist", artist)
                        put("ok", false)
                        put("end_to_end_first_verified_ms", elapsedMs)
                        put("failureKind", result.failure.failureKind.name)
                        put("message", result.failure.message.take(200))
                        put("attempts", attemptsJson)
                    }
                }
            }
            records += record
            println(
                "[K625-PROD-RUNNER] #$index $title elapsed=${elapsedMs}ms ok=${record["ok"]?.jsonPrimitive?.content} " +
                    "backend=${record["backendId"]?.jsonPrimitive?.content ?: "-"}",
            )
        }

        val sorted = latencies.sorted()
        fun percentile(p: Double): Long {
            if (sorted.isEmpty()) return 0L
            val idx = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size) - 1
            return sorted[idx]
        }

        val summary = buildJsonObject {
            put("count", songs.size)
            put("playable_stream_verified", playable)
            put("within_8s_count", within8s)
            put("p50_ms", percentile(0.50))
            put("p95_ms", percentile(0.95))
            put("max_ms", sorted.maxOrNull() ?: 0L)
        }
        val root = buildJsonObject {
            put("runner", "K625ProductionSchedulerJvmRunner (production AggregateBackendScheduler + ChineseAggregateBackendPool.Executor + KtorStreamPreflightProbe)")
            put("quality", quality)
            put("proxy_used", proxyUrl.isNotEmpty())
            put("dns_resolver_installed", AggregateUrlPolicy.dnsResolverInstalled)
            put("evidence_level", "STREAM_VERIFIED")
            put("player_playback_verified", "NOT_RUN")
            put("device_output_verified", "NOT_RUN")
            put("summary", summary)
            put("songs", JsonArray(records))
        }
        val outFile = File(outputPath)
        outFile.parentFile?.mkdirs()
        outFile.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), root), Charsets.UTF_8)
        println("[K625-PROD-RUNNER] SUMMARY $summary -> $outputPath")
        client.close()
    }
}
