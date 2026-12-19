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
 * K6.9 新增两个 Provider 的真实公开接口验证（opt-in；FUOE_REAL_VERIFY=1）。
 *
 * 两个来源均通过本机代理取证（默认 127.0.0.1:7897），remote=127.0.0.1，
 * 不冒充直连或中国大陆网络。验证链路：真实搜索 → 元数据重取 → Range 206 → ffmpeg 解码 10 秒。
 */
class K69NewProvidersRealApiTest {

    private val noopClient = HttpClient(MockEngine { error("本测试只用生产解析函数") })
    private val suyinApi = SuyinAudioMusicCatalogApi(noopClient)
    private val v6Api = OpenSourceAudioDownloadCatalogApi(noopClient)

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun proxy(): Proxy {
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(raw.substringBeforeLast(':'), raw.substringAfterLast(':').toInt()))
    }

    private fun get(url: String, range: String? = null): Triple<Int, String, String> {
        val connection = URL(url).openConnection(proxy()) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "FeelUOwn-K6.9-RealVerify/1.0")
        range?.let { connection.setRequestProperty("Range", "bytes=$it") }
        val code = connection.responseCode
        val type = connection.contentType.orEmpty()
        val body = connection.inputStream.use { it.readBytes() }.let { bytes ->
            if (range == null) String(bytes, Charsets.UTF_8) else "bytes=${bytes.size}"
        }
        connection.disconnect()
        return Triple(code, type, body)
    }

    private fun assertFfmpegDecodes(url: String, label: String) {
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        val process = ProcessBuilder(
            listOf("ffmpeg", "-hide_banner", "-v", "error", "-t", "10", "-i", url, "-f", "null", "-"),
        ).redirectErrorStream(true).apply {
            listOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy").forEach {
                environment()[it] = "http://$raw"
            }
        }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw AssertionError("[$label] ffmpeg 解码超时")
        }
        assertEquals(0, process.exitValue(), "[$label] ffmpeg 解码失败：$output")
        println("[REAL][$label] ffmpeg decoded 10s ok")
    }

    private fun enabled(): Boolean {
        val on = System.getenv("FUOE_REAL_VERIFY") == "1"
        if (!on) println("SKIP K6.9 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
        return on
    }

    @Test
    fun realSuyinAudioMusicSearchResolveAudioAndDecodeViaProxy() {
        if (!enabled()) return
        val query = "collection:audio_music AND mediatype:audio AND licenseurl:* " +
            "AND (licenseurl:*publicdomain* OR licenseurl:*zero*) AND format:MP3 " +
            "AND (title:(\"music\") OR creator:(\"music\") OR subject:(\"music\"))"
        val url = "https://archive.org/advancedsearch.php?q=${enc(query)}&fl%5B%5D=identifier&rows=20&page=1&output=json"
        val (code, _, body) = get(url)
        assertEquals(200, code)
        val ids = suyinApi.parseSearch(body)
        assertTrue(ids.isNotEmpty(), "[PROXY] audio_music 搜索应有结果")
        var selected: OpenCollectionTrack? = null
        for (id in ids.take(8)) {
            val (metaCode, _, metaBody) = get("https://archive.org/metadata/${enc(id)}")
            if (metaCode != 200) continue
            selected = suyinApi.parseMetadata(metaBody).firstOrNull { it.playable }
            if (selected != null) break
        }
        val track = selected ?: throw AssertionError("[PROXY] 未找到 playable 的 audio_music 条目")
        println("[REAL][suyin-audiomusic][PROXY] id=${track.id} lic=${track.licenseInfo.displayName}")
        val (aCode, aType, aBytes) = get(track.audioUrl, "0-15")
        assertEquals(206, aCode, "[PROXY] Range 应为 206")
        println("[REAL][suyin-audiomusic][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(track.audioUrl, "suyin-audiomusic[PROXY]")
    }

    @Test
    fun realV6PublicDomainSearchResolveAudioAndDecodeViaProxy() {
        if (!enabled()) return
        val query = "collection:opensource_audio AND mediatype:audio AND licenseurl:* " +
            "AND (licenseurl:*publicdomain* OR licenseurl:*zero*) AND format:MP3 " +
            "AND (title:(\"music\") OR creator:(\"music\") OR subject:(\"music\"))"
        val url = "https://archive.org/advancedsearch.php?q=${enc(query)}&fl%5B%5D=identifier&rows=20&page=1&output=json"
        val (code, _, body) = get(url)
        assertEquals(200, code)
        val ids = v6Api.parseSearch(body)
        assertTrue(ids.isNotEmpty(), "[PROXY] opensource_audio 搜索应有结果")
        var selected: OpenCollectionTrack? = null
        for (id in ids.take(8)) {
            val (metaCode, _, metaBody) = get("https://archive.org/metadata/${enc(id)}")
            if (metaCode != 200) continue
            selected = v6Api.parseMetadata(metaBody).firstOrNull { it.playable && it.downloadAllowed }
            if (selected != null) break
        }
        val track = selected ?: throw AssertionError("[PROXY] 未找到可下载公有领域单曲")
        assertTrue(track.downloadEvidence.contains("archive.org/download"))
        println("[REAL][music-downloader-v6-legal][PROXY] id=${track.id} lic=${track.licenseInfo.displayName}")
        val (aCode, aType, aBytes) = get(track.audioUrl, "0-15")
        assertEquals(206, aCode, "[PROXY] Range 应为 206")
        println("[REAL][music-downloader-v6-legal][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(track.audioUrl, "music-downloader-v6-legal[PROXY]")
    }
}
