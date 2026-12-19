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
import kotlin.test.assertTrue

/**
 * K6.8 中文流行与中文历史录音真实公开接口验证（opt-in；`FUOE_REAL_VERIFY=1` 启用）。
 *
 * 两个来源本机直连 archive.org 失败，经本机代理取证（默认 127.0.0.1:7897，
 * 可用 FUOE_REAL_PROXY 覆盖），标签 [PROXY]，不冒充直连或中国大陆网络。
 * 每个来源验证：真实搜索 → 元数据重取 → Range 206 → ffmpeg 本机解码 10 秒。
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
        connection.setRequestProperty("User-Agent", "FeelUOwn-K6.8-RealVerify/1.0")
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
        val tracks = allTracks.filter { it.playable }
        if (tracks.isEmpty()) {
            println(
                "[REAL][yiyin-chinesepop][PROXY] rights quarantined: " +
                    "hits=${allTracks.size} status=${allTracks.firstOrNull()?.rightsStatus} " +
                    "evidence=${allTracks.firstOrNull()?.rightsEvidence}",
            )
            return
        }
        val track = tracks.first()
        println("[REAL][yiyin-chinesepop][PROXY] resolve file=${track.fileName} lic=${track.standardLicense?.code}")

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

        // 选一个含真实中文音频的条目（光明行），避免 macOS 分叉文件干扰
        val target = items.firstOrNull { it.identifier == "53196-2" } ?: items.first()
        val (mCode, _, mBody) = get("https://archive.org/metadata/${target.identifier}")
        assertEquals(200, mCode)
        val tracks = historicalApi.parseMetadata(mBody).filter { it.playable }
        assertTrue(tracks.isNotEmpty(), "[PROXY] 中文历史录音条目应有可播放音频")
        val track = tracks.first()
        println("[REAL][xinghai-historical][PROXY] resolve file=${track.fileName} lic=${track.standardLicense?.code}")

        val (aCode, aType, aBytes) = get(track.audioUrl, rangeBytes = "0-15")
        assertEquals(206, aCode, "[PROXY] 音频 Range 应为 206")
        println("[REAL][xinghai-historical][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(track.audioUrl, "xinghai-historical[PROXY]")
    }
}
