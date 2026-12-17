package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 社区目标独立替代 Provider 的真实公开 API 验证（K6.5；opt-in，默认跳过）。
 *
 * 使用 `FUOE_REAL_VERIFY=1` 启用。全部使用 `Proxy.NO_PROXY` 直连取证：
 * 代理成功不会被写成直连成功，本机直连也不等于已确认的中国大陆家庭宽带/移动网络。
 * 不执行任何社区脚本。
 *
 * 每个来源验证四步：
 * 1. 真实搜索；
 * 2. 真实 URL 重取；
 * 3. 音频 Range 响应（206 且 Content-Type 为 audio 类型）；
 * 4. 本机 ffmpeg 实际解码 2 秒（存在 ffmpeg 时），作为“真实解码”证据；
 *    仍不等于 App 播放器或真机播放验收。
 */
class CommunityProvidersRealApiTest {

    private val ccMixterApi = CcMixterCatalogApi(
        client = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") }),
    )
    private val openAudioApi = OpenAudioCatalogApi(
        client = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") }),
    )
    private val itunesApi = ItunesPreviewApi(
        client = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") }),
    )

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun directGet(
        url: String,
        rangeBytes: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Triple<Int, String, String> {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        rangeBytes?.let { connection.setRequestProperty("Range", "bytes=$it") }
        val code = connection.responseCode
        val contentType = connection.contentType.orEmpty()
        val body = if (rangeBytes == null) {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } else {
            connection.inputStream.use { it.readBytes() }.let { "bytes=${it.size}" }
        }
        connection.disconnect()
        return Triple(code, contentType, body)
    }

    private fun assertRangeAudio(url: String, headers: Map<String, String> = emptyMap(), label: String) {
        val (audioCode, contentType, rangeBytes) = directGet(url, rangeBytes = "0-15", headers = headers)
        assertEquals(206, audioCode, "[$label] 音频 Range 请求应返回 206")
        assertTrue(contentType.contains("audio/"), "[$label] Content-Type 必须是音频：$contentType")
        assertEquals("bytes=16", rangeBytes, "[$label] Range 0-15 应返回 16 字节")
        println("[REAL][$label] audio HTTP=$audioCode type=$contentType bytes=$rangeBytes")
    }

    /** 本机 ffmpeg 实际解码 2 秒；ffmpeg 不存在时打印 SKIP，不伪造成功。 */
    private fun assertFfmpegDecodes(url: String, headers: Map<String, String> = emptyMap(), label: String) {
        val command = mutableListOf("ffmpeg", "-hide_banner", "-v", "error", "-t", "2")
        if (headers.isNotEmpty()) {
            val headerBlock = headers.entries.joinToString("") { (name, value) -> "$name: $value\r\n" }
            command += listOf("-headers", headerBlock)
        }
        command += listOf("-i", url, "-f", "null", "-")
        try {
            val process = ProcessBuilder(command).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw AssertionError("[$label] ffmpeg 解码超时")
            }
            assertEquals(0, process.exitValue(), "[$label] ffmpeg 实际解码失败：$output")
            println("[REAL][$label] ffmpeg decoded 2s ok")
        } catch (e: java.io.IOException) {
            println("[REAL][$label] SKIP ffmpeg 不可用：${e.message}")
        }
    }

    @Test
    fun realCcMixterSearchResolveAudioAndDecode() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP ccMixter 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (searchCode, _, searchBody) = directGet(
            "${CcMixterCatalogApi.DEFAULT_BASE_URL}?f=json&search=${enc("piano")}&limit=5&sort=rank",
        )
        assertEquals(200, searchCode, "ccMixter 搜索应 HTTP 200")
        val search = ccMixterApi.parseSearch(searchBody)
        assertTrue(search.tracks.isNotEmpty(), "ccMixter 真实搜索必须有结果")
        val first = search.tracks.first()
        println("[REAL][stellarwave] search id=${first.id} name=${first.name} license=${first.licenseUrl}")

        val (detailCode, _, detailBody) = directGet(
            "${CcMixterCatalogApi.DEFAULT_BASE_URL}?f=json&ids=${enc(first.id)}",
        )
        assertEquals(200, detailCode, "ccMixter 详情应 HTTP 200")
        val resolved = ccMixterApi.parseSearch(detailBody).tracks.firstOrNull { it.id == first.id }
        assertNotNull(resolved, "ccMixter 重取必须包含同一曲目")
        assertTrue(resolved.audioUrl.startsWith("https://"), "ccMixter 音频必须是 HTTPS")
        println("[REAL][stellarwave] resolve id=${resolved.id} host=${URL(resolved.audioUrl).host}")

        val headers = mapOf("Referer" to CcMixterCatalogApi.AUDIO_REFERER)
        assertRangeAudio(resolved.audioUrl, headers, "stellarwave")
        assertFfmpegDecodes(resolved.audioUrl, headers, "stellarwave")
    }

    @Test
    fun realOpenAudioSearchResolveAudioAndDecode() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP open.audio 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (searchCode, _, searchBody) = directGet(
            "${OpenAudioCatalogApi.DEFAULT_BASE_URL}/tracks/?q=${enc("piano")}&page_size=10",
        )
        assertEquals(200, searchCode, "open.audio 搜索应 HTTP 200")
        val search = openAudioApi.parseSearch(searchBody)
        assertTrue(search.tracks.isNotEmpty(), "open.audio 真实搜索必须有结果")
        val first = search.tracks.first()
        println("[REAL][yuanli] search id=${first.id} name=${first.name} license=${first.license}")

        val (detailCode, _, detailBody) = directGet(
            "${OpenAudioCatalogApi.DEFAULT_BASE_URL}/tracks/${enc(first.id)}/",
        )
        assertEquals(200, detailCode, "open.audio 详情应 HTTP 200")
        val resolved = openAudioApi.parseTrack(detailBody)
        assertNotNull(resolved, "open.audio 重取必须返回曲目")
        assertEquals(first.id, resolved.id)
        assertTrue(resolved.listenUrl.startsWith("https://"), "open.audio 流地址必须是 HTTPS")
        println("[REAL][yuanli] resolve id=${resolved.id} host=${URL(resolved.listenUrl).host}")

        assertRangeAudio(resolved.listenUrl, label = "yuanli")
        assertFfmpegDecodes(resolved.listenUrl, label = "yuanli")
    }

    @Test
    fun realItunesPreviewSearchLookupAudioAndDecode() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP iTunes 试听真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (searchCode, _, searchBody) = directGet(
            "${ItunesPreviewApi.DEFAULT_BASE_URL}/search?term=${enc("周杰伦")}&media=music&entity=song&limit=5",
        )
        assertEquals(200, searchCode, "iTunes 搜索应 HTTP 200")
        val search = itunesApi.parseSearch(searchBody)
        assertTrue(search.tracks.isNotEmpty(), "iTunes 中文关键词真实搜索必须有结果")
        val first = search.tracks.first()
        println("[REAL][nianxin] search id=${first.id} name=${first.name} artist=${first.artist} previewOnly=true")

        val (lookupCode, _, lookupBody) = directGet(
            "${ItunesPreviewApi.DEFAULT_BASE_URL}/lookup?id=${enc(first.id)}&entity=song",
        )
        assertEquals(200, lookupCode, "iTunes lookup 应 HTTP 200")
        val resolved = itunesApi.parseLookup(lookupBody)
        assertNotNull(resolved, "iTunes lookup 必须返回试听曲目")
        assertEquals(first.id, resolved.id)
        assertTrue(resolved.previewUrl.startsWith("https://"), "试听地址必须是 HTTPS")
        println("[REAL][nianxin] resolve id=${resolved.id} host=${URL(resolved.previewUrl).host}")

        assertRangeAudio(resolved.previewUrl, label = "nianxin")
        assertFfmpegDecodes(resolved.previewUrl, label = "nianxin")
    }
}
