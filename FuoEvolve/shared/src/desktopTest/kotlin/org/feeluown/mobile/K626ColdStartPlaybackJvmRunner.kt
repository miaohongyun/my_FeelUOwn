package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import java.io.File
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
import org.feeluown.mobile.provider.core.aggregate.AggregatePlatform
import org.feeluown.mobile.provider.core.aggregate.AggregateResolutionResult
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.createSharedProviderHttpClient
import org.feeluown.mobile.provider.stellarwave.StellarWaveProvider

/**
 * K6.26-D：冷启动全链路真实网络 JVM runner（搜索 → 盲取 Top1 → 解析 → Range 64KB 魔数核验）。
 *
 * 与 K6.25「预灌 platformIds 直调调度器」严格分开：
 * - 输入 JSON **禁止预填 platformIds**，只有 query / artist / expectedDurationMs；
 * - 从真实 [StellarWaveProvider.search] 起跑，盲取 `tracks.first()`（不人工挑第 3 条冒充成功率），
 *   再立刻 `resolve(track, qualityPolicy)` 记录点击到拿流耗时；
 * - 对拿到的 payload.url 独立发 `Range: bytes=0-65535` 校验真实音频魔数，
 *   绝不把签名 query 写入 JSON/日志（只记 host + 去 query 后的 path + backendId）；
 * - 显式安装真实系统 DNS 解析器（dnsResolverInstalled=true）；代理组与直连组分别启动独立 JVM 进程。
 *
 * 运行方式：
 * `./gradlew.bat :shared:k626ColdStartPlaybackRunner -I scripts/k6-26-coldstart-runner.init.gradle.kts`
 *   `-PrunnerInput=... -PrunnerOutput=... [-PrunnerProxy=http://127.0.0.1:7897]`
 *
 * 证据边界：仅到 STREAM_VERIFIED（Range 64KB 魔数），不代表 DECODE_VERIFIED_FULL /
 * PLAYER_PLAYBACK_VERIFIED / DEVICE_OUTPUT_VERIFIED。
 */
fun main(args: Array<String>) {
    val inputPath = args.getOrElse(0) { "build/k6-26-runner-input.json" }
    val outputPath = args.getOrElse(1) { "docs/evidence/k6-26/cold-start-direct-320k.json" }
    val proxyUrl = args.getOrElse(2) { "" }.trim()
    val mode = args.getOrElse(3) { "A" }.trim().uppercase()
    val freshProviderPerSong = args.getOrElse(4) { "false" }.trim().equals("true", ignoreCase = true)
    val defaultQueryStyle = args.getOrElse(5) { "title_artist" }.trim()
    // 可选：定向抽验时强制只使用该后端（供 gdstudio-wy / xinghai-wy 补足 ≥5 首全曲解码样本）。
    val forceBackend = args.getOrElse(7) { "" }.trim()
    val allowedBackendIds = if (forceBackend.isNotEmpty()) setOf(forceBackend) else emptySet()
    // 仅当显式指定时把已解析 URL 写到 build/ 下的临时文件供 ffmpeg 抽验；绝不入库、不进证据 JSON/日志。
    val dumpUrlsPath = args.getOrElse(6) { "" }.trim()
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
    val songs = input["songs"]!!.jsonArray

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

    // 代理/直连由独立 JVM 进程的系统属性（http.proxyHost / https.proxyHost）控制，
    // 直连组启动时不设代理属性，代理组显式设 -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7897。
    // 复用与生产一致的 createSharedProviderHttpClient()，避免重复维护超时/UA/重定向配置。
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
        var resolvable = 0
        var rangeVerified = 0
        var kugouCovered = 0
        var kuwoCovered = 0
        var wrongArtistAtTop1 = 0

        songs.forEachIndexed { idx, element ->
            val obj = element.jsonObject
            val index = obj["index"]?.jsonPrimitive?.content?.toIntOrNull() ?: (idx + 1)
            val title = obj["title"]!!.jsonPrimitive.content
            val artist = obj["artist"]!!.jsonPrimitive.content
            val expectedDurationMs = obj["expectedDurationMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            val query = if (queryStyle == "title") title else listOf(title, artist).filter { it.isNotBlank() }.joinToString(" ")
            val targetArtistKeys = TrackIdentityAnchor.artistKeysOf(artist)
            val nativeSource = obj["source"]?.jsonPrimitive?.content ?: "netease"
            val provider = if (mode == "B") null else (sharedProvider ?: newProvider(newClient()))

            val searchStart = System.nanoTime()
            val top1 = if (mode == "B") {
                // 模式 B：用原生 netease/qqmusic Provider 搜出的真实 MusicTrack 起跑，
                // 再走 KotlinProviderRepository.resolveTrackExcluding（含匿名失败 → 主聚合池兜底）。
                repo!!.searchAll(query, nativeSource).tracks.firstOrNull()
            } else {
                provider!!.search(query).tracks.firstOrNull()
            }
            val searchLatencyMs = (System.nanoTime() - searchStart) / 1_000_000L
            val top1ArtistKeys = top1?.let { TrackIdentityAnchor.artistKeysOf(it.artists) } ?: emptySet()
            val coverTag = top1?.providerTags?.any { tag ->
                tag.contains("翻唱", ignoreCase = true) || tag.equals("COVER", ignoreCase = true) ||
                    tag.equals("INSTRUMENTAL", ignoreCase = true) || tag.equals("LIVE", ignoreCase = true)
            } ?: false
            val isOriginal = top1 != null && top1ArtistKeys.isNotEmpty() &&
                top1ArtistKeys.intersect(targetArtistKeys).isNotEmpty() && !coverTag
            if (isOriginal) blindTop1Original += 1 else wrongArtistAtTop1 += 1

            var clickToPayloadMs: Long? = null
            var backendId: String? = null
            var upstreamKey: String? = null
            var audioQuality: String? = null
            var rangeOk = false
            var rangeMagic: String? = null
            var failure: String? = null
            var coveredPlatforms: List<String> = emptyList()

            if (top1 != null) {
                val resolveStart = System.nanoTime()
                val resolvedUrl: String?
                if (mode == "B") {
                    val payload = try {
                        repo!!.resolveTrackExcluding(top1, emptySet())
                    } catch (error: Exception) {
                        failure = error.javaClass.simpleName
                        null
                    }
                    resolvedUrl = payload?.url
                    backendId = payload?.backendId
                    upstreamKey = payload?.upstreamKey
                    audioQuality = payload?.audioQuality
                } else {
                    val result = try {
                        provider!!.resolveDetailed(
                            track = top1,
                            qualityPolicy = quality,
                            allowedBackendIds = allowedBackendIds,
                        )
                    } catch (error: Exception) {
                        failure = error.javaClass.simpleName
                        null
                    }
                    when (result) {
                        is AggregateResolutionResult.Success -> {
                            val audio = result.audio
                            resolvedUrl = audio.url
                            backendId = audio.backendId
                            upstreamKey = audio.upstreamKey
                            audioQuality = audio.quality.declaredQuality
                        }
                        is AggregateResolutionResult.Failure -> {
                            resolvedUrl = null
                            failure = "${result.failure.failureKind.name}:${result.failure.message.take(120)}"
                        }
                        null -> resolvedUrl = null
                    }
                }
                clickToPayloadMs = (System.nanoTime() - resolveStart) / 1_000_000L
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
                            kotlinx.serialization.json.buildJsonObject {
                                put("index", index)
                                put("title", title)
                                put("artist", artist)
                                put("backendId", backendId ?: "")
                                put("expectedDurationMs", expectedDurationMs)
                                put("url", resolvedUrl)
                            }.toString() + "\n",
                            Charsets.UTF_8,
                        )
                    }
                }
                if (provider != null) {
                    val cached = provider.cachedPlatformIds(top1)
                    coveredPlatforms = cached.keys.map { it.id }
                    if (cached.containsKey(AggregatePlatform.Kugou)) kugouCovered += 1
                    if (cached.containsKey(AggregatePlatform.Kuwo)) kuwoCovered += 1
                }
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
                put("top1Tags", buildJsonArray {
                    top1?.providerTags?.forEach { add(it) }
                })
                put("top1IsOriginal", isOriginal)
                put("wrongArtistAtTop1", !isOriginal)
                put("clickToPayloadMs", clickToPayloadMs ?: -1)
                put("backendId", backendId ?: "")
                put("upstreamKey", upstreamKey ?: "")
                put("audioQuality", audioQuality ?: "")
                put("rangeVerified", rangeOk)
                put("rangeMagic", rangeMagic ?: "")
                put("coveredPlatforms", buildJsonArray {
                    coveredPlatforms.forEach { add(it) }
                })
                put("failure", failure ?: "")
            }
            records += record
            println(
                "[K626-COLDSTART] #$index q=$query top1=${top1?.title ?: "-"} / ${top1?.artists ?: "-"} " +
                    "orig=$isOriginal click=${clickToPayloadMs ?: -1}ms backend=${backendId ?: "-"} range=$rangeOk",
            )
            if (idx < songs.size - 1 && intervalMs > 0L) delay(intervalMs)
        }

        val sorted = resolveLatencies.sorted()
        fun percentile(p: Double): Long {
            if (sorted.isEmpty()) return 0L
            val pos = kotlin.math.ceil(p * sorted.size).toInt().coerceIn(1, sorted.size) - 1
            return sorted[pos]
        }
        val total = songs.size.coerceAtLeast(1)
        val summary = buildJsonObject {
            put("count", songs.size)
            put("mode", mode)
            put("quality", quality)
            put("queryStyle", queryStyle)
            put("freshProviderPerSong", freshProviderPerSong)
            put("blindTop1ArtistMatchRate", "$blindTop1Original/$total")
            put("blindTop1ArtistMatchCount", blindTop1Original)
            put("wrongArtistAtTop1Count", wrongArtistAtTop1)
            put("coldResolveSuccessRate", "$resolvable/$total")
            put("coldResolveSuccessCount", resolvable)
            put("range64KbVerifiedCount", rangeVerified)
            put("clickToPayloadP50Ms", percentile(0.50))
            put("clickToPayloadP90Ms", percentile(0.90))
            put("clickToPayloadMaxMs", sorted.maxOrNull() ?: 0L)
            put("kugouIdCoverageRate", "$kugouCovered/$total")
            put("kuwoIdCoverageRate", "$kuwoCovered/$total")
            put("backendUsageCount", kotlinx.serialization.json.buildJsonObject {
                backendUsage.forEach { (k, v) -> put(k, v) }
            })
            put("distinctBackendCount", backendUsage.size)
        }
        val root = buildJsonObject {
            put(
                "runner",
                "K626ColdStartPlaybackJvmRunner (real StellarWaveProvider.search -> blind top1 -> resolve -> Range 64KB magic; no pre-filled platformIds)",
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
        println("[K626-COLDSTART] SUMMARY $summary -> $outputPath")
        sharedClient.close()
    }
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
