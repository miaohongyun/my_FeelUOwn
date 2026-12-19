package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.8 中文流行与中文历史录音真实公开接口验证（opt-in；`FUOE_REAL_VERIFY=1` 启用）。
 *
 * K6.10：权利准入收紧后，真实搜索命中不等于可播放。测试记录每个条目的权利状态与证据；
 * 只有 VERIFIED_OPEN 的条目才进入音频 Range / ffmpeg 解码，隔离条目必须带有 RightsEvidence。
 *
 * 两个来源本机直连 archive.org 失败，经本机代理取证（默认 127.0.0.1:7897，
 * 可用 FUOE_REAL_PROXY 覆盖），标签 [PROXY]，不冒充直连或中国大陆网络。
 * ffmpeg 解码不等于 App 播放器、真机或模拟器播放；本测试不执行 adb。
 */
class K68ChineseSourcesRealApiTest {

    private val noopClient = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") })
    private val popApi = ChinesePopCatalogApi(noopClient)
    private val historicalApi = ChineseHistoricalCatalogApi(noopClient)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun proxy(): Proxy {
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        val host = raw.substringBeforeLast(':')
        val port = raw.substringAfterLast(':').toIntOrNull() ?: 7897
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    private fun get(url: String, rangeBytes: String? = null): Triple<Int, String, String> {
        val connection = URL(url).openConnection(proxy()) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "FeelUOwn-K6.10-RealVerify/1.0")
        rangeBytes?.let { connection.setRequestProperty("Range", "bytes=$it") }
        val code = connection.responseCode
        val type = connection.contentType.orEmpty()
        val body = if (rangeBytes == null) {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } else {
            connection.inputStream.use { it.readBytes() }.let { "bytes=${it.size}" }
        }
        connection.disconnect()
        return Triple(code, type, body)
    }

    private fun assertFfmpegDecodes(url: String, label: String) {
        val command = listOf("ffmpeg", "-hide_banner", "-v", "error", "-t", "10", "-i", url, "-f", "null", "-")
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        val proxyUrl = "http://$raw"
        listOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy").forEach { builder.environment()[it] = proxyUrl }
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(90, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw AssertionError("[$label] ffmpeg 解码超时")
        }
        assertEquals(0, process.exitValue(), "[$label] ffmpeg 实际解码失败：$output")
        println("[REAL][$label] ffmpeg decoded 10s ok")
    }

    private fun enabled(): Boolean {
        val on = System.getenv("FUOE_REAL_VERIFY") == "1"
        if (!on) println("SKIP K6.8 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
        return on
    }

    @Test
    fun realChinesePopSearchResolveAudioAndDecodeViaProxy() {
        if (!enabled()) return
        // 用与生产 buildSearchUrl 等价的约束：mandopop 语境 + licenseurl + 中文歌名
        val query = "mediatype:audio AND licenseurl:* AND (subject:\"Mandopop\" OR subject:\"Cantopop\") AND (title:(\"余生\") OR creator:(\"余生\") OR subject:(\"余生\"))"
        val url = "https://archive.org/advancedsearch.php?q=${enc(query)}&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=licenseurl&rows=5&page=1&output=json"
        val (code, _, body) = get(url)
        assertEquals(200, code)
        val items = popApi.parseSearch(body)
        assertTrue(items.isNotEmpty(), "[PROXY] 中文流行搜索应返回带许可条目")
        println("[REAL][yiyin-chinesepop][PROXY] search hits=${items.size} first=${items.first().identifier}")

        val (mCode, _, mBody) = get("https://archive.org/metadata/${items.first().identifier}")
        assertEquals(200, mCode)
        val allTracks = popApi.parseMetadata(mBody)
        assertTrue(allTracks.isNotEmpty(), "[PROXY] 元数据应能解析出音频文件")
        allTracks.forEach { track ->
            assertTrue(
                track.rightsEvidenceRecord != null,
                "[PROXY] 每个条目必须生成独立 RightsEvidence：${track.id}",
            )
        }
        val tracks = allTracks.filter { it.playable }
        if (tracks.isEmpty()) {
            // 真实结果：权利链无法核实的现代中文流行被隔离，不冒充可播放。
            println(
                "[REAL][yiyin-chinesepop][PROXY] rights quarantined: " +
                    "items=${allTracks.size} statuses=${allTracks.map { "${it.id}:${it.rightsStatus}:${it.rightsBasis}" }.distinct()} " +
                    "evidence=${allTracks.first().rightsEvidence}",
            )
            assertTrue(allTracks.all { it.rightsStatus != IaRightsStatus.VERIFIED_OPEN })
            return
        }
        val track = tracks.first()
        println("[REAL][yiyin-chinesepop][PROXY] resolve file=${track.fileName} lic=${track.licenseInfo.displayName} basis=${track.rightsBasis}")

        val (aCode, aType, aBytes) = get(track.audioUrl, rangeBytes = "0-15")
        assertEquals(206, aCode, "[PROXY] 音频 Range 应为 206")
        assertTrue(aType.contains("audio/") || aType.contains("octet-stream"), "[PROXY] 音频 Content-Type=$aType")
        println("[REAL][yiyin-chinesepop][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(track.audioUrl, "yiyin-chinesepop[PROXY]")
    }

    @Test
    fun realChineseHistoricalSearchResolveAudioAndDecodeViaProxy() {
        if (!enabled()) return
        val query = "collection:78rpm AND mediatype:audio AND licenseurl:* AND subject:\"Chinese\""
        val url = "https://archive.org/advancedsearch.php?q=${enc(query)}&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=licenseurl&rows=10&page=1&output=json"
        val (code, _, body) = get(url)
        assertEquals(200, code)
        val items = historicalApi.parseSearch(body)
        assertTrue(items.isNotEmpty(), "[PROXY] 中文历史录音搜索应返回带许可条目")
        println("[REAL][xinghai-historical][PROXY] search hits=${items.size} first=${items.first().identifier}")

        // 逐个检查前几个条目：保留历史音乐搜索能力，但只有权利依据核实的条目才可播放。
        val inspected = mutableListOf<ChineseHistoricalTrack>()
        var playable: ChineseHistoricalTrack? = null
        for (item in items.take(6)) {
            val (mCode, _, mBody) = get("https://archive.org/metadata/${item.identifier}")
            if (mCode != 200) continue
            val parsed = historicalApi.parseMetadata(mBody)
            inspected += parsed
            playable = parsed.firstOrNull { it.playable }
            if (playable != null) break
        }
        assertTrue(inspected.isNotEmpty(), "[PROXY] 中文历史录音元数据应可解析")
        inspected.forEach { track ->
            assertTrue(
                track.rightsEvidenceRecord != null,
                "[PROXY] 历史录音条目必须生成 RightsEvidence：${track.id}",
            )
        }
        var guangmingxing = inspected.firstOrNull { it.id.startsWith("53196-2::") }
        if (guangmingxing == null) {
            // K6.10 明确复核《光明行》所在条目 53196-2 的权利状态（即使不在搜索结果前几条）。
            val (gCode, _, gBody) = get("https://archive.org/metadata/53196-2")
            if (gCode == 200) {
                val parsed = historicalApi.parseMetadata(gBody)
                inspected += parsed
                guangmingxing = parsed.firstOrNull { it.id.startsWith("53196-2::") }
            }
        }
        if (guangmingxing != null) {
            assertFalse(guangmingxing.playable, "[PROXY] 《光明行》当前授权链未核实，不得进入普通播放")
            println(
                "[REAL][xinghai-historical][PROXY] 53196-2 status=${guangmingxing.rightsStatus} " +
                    "basis=${guangmingxing.rightsBasis} evidence=${guangmingxing.rightsEvidence}",
            )
        }
        val locRecording = inspected.firstOrNull { it.rightsStatus == IaRightsStatus.RECORDING_PD_WORK_UNVERIFIED }
        if (locRecording != null) {
            println(
                "[REAL][xinghai-historical][PROXY] LOC 78rpm status=${locRecording.rightsStatus} " +
                    "work=${locRecording.rightsEvidenceRecord?.workCopyrightBasis} " +
                    "recording=${locRecording.rightsEvidenceRecord?.recordingCopyrightBasis}",
            )
        }
        val track = playable
        if (track == null) {
            println(
                "[REAL][xinghai-historical][PROXY] no verified-open playback in inspected=${inspected.size} " +
                    "statuses=${inspected.map { "${it.id}:${it.rightsStatus}" }.distinct()}",
            )
            assertTrue(
                inspected.all { it.rightsStatus != IaRightsStatus.VERIFIED_OPEN },
                "[PROXY] 无 VERIFIED_OPEN 条目时不得出现 playable",
            )
            return
        }
        println("[REAL][xinghai-historical][PROXY] resolve file=${track.fileName} lic=${track.licenseInfo.displayName} basis=${track.rightsBasis}")

        val (aCode, aType, aBytes) = get(track.audioUrl, rangeBytes = "0-15")
        assertEquals(206, aCode, "[PROXY] 音频 Range 应为 206")
        println("[REAL][xinghai-historical][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(track.audioUrl, "xinghai-historical[PROXY]")
    }
}
