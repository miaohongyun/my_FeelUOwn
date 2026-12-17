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
 * K6.6 新增三个独立来源（FMA / Scott Buckley / OpenGameArt）的真实公开接口验证
 * （opt-in，默认跳过；`FUOE_REAL_VERIFY=1` 启用）。
 *
 * 与 K6.5 一致：全部使用 `Proxy.NO_PROXY` 直连取证，不使用本机代理结果冒充直连；
 * 本机直连也不等于已确认的中国大陆家庭宽带/移动网络。
 * 每个来源验证：真实搜索 → 真实详情重取 → Range 206 音频响应 → 本机 ffmpeg 解码 2 秒。
 * ffmpeg 解码不等于 App 播放器或真机播放验收。
 */
class K66CommunityProvidersRealApiTest {

    private val noopClient = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") })
    private val fmaApi = FmaCatalogApi(noopClient)
    private val scottApi = ScottBuckleyCatalogApi(noopClient)
    private val ogaApi = OpenGameArtCatalogApi(noopClient)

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
        connection.connectTimeout = 20_000
        connection.readTimeout = 20_000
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

    private fun assertRangeAudio(url: String, label: String) {
        val (audioCode, contentType, rangeBytes) = directGet(url, rangeBytes = "0-15")
        assertEquals(206, audioCode, "[$label] 音频 Range 请求应返回 206")
        assertTrue(contentType.contains("audio/"), "[$label] Content-Type 必须是音频：$contentType")
        assertEquals("bytes=16", rangeBytes, "[$label] Range 0-15 应返回 16 字节")
        println("[REAL][$label] audio HTTP=$audioCode type=$contentType bytes=$rangeBytes")
    }

    private fun assertFfmpegDecodes(url: String, label: String) {
        val command = mutableListOf(
            "ffmpeg", "-hide_banner", "-v", "error", "-t", "2", "-i", url, "-f", "null", "-",
        )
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
    fun realFmaSearchResolveAudioAndDecode() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP FMA 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (searchCode, _, searchBody) = directGet(
            "${FmaCatalogApi.DEFAULT_BASE_URL}/search?quicksearch=${enc("piano")}",
        )
        assertEquals(200, searchCode, "FMA 搜索应 HTTP 200")
        val tracks = fmaApi.parseSearch(searchBody)
        assertTrue(tracks.isNotEmpty(), "FMA 真实搜索必须有结果")
        val first = tracks.first()
        println("[REAL][changqing-fma] search id=${first.id} name=${first.name} artist=${first.artist}")

        val (detailCode, _, detailBody) = directGet(first.pageUrl)
        assertEquals(200, detailCode, "FMA 曲目页应 HTTP 200")
        val resolved = fmaApi.parseTrackPage(detailBody)
        assertNotNull(resolved, "FMA 曲目页必须解析出曲目")
        assertTrue(resolved.audioUrl.startsWith("https://freemusicarchive.org/track/"), "FMA 音频地址必须是站内 stream 地址")
        println(
            "[REAL][changqing-fma] resolve id=${resolved.id} license=${resolved.licenseName} " +
                "host=${URL(resolved.audioUrl).host}",
        )

        assertRangeAudio(resolved.audioUrl, "changqing-fma")
        assertFfmpegDecodes(resolved.audioUrl, "changqing-fma")
    }

    @Test
    fun realScottBuckleySearchResolveAudioAndDecode() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP Scott Buckley 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (searchCode, _, searchBody) = directGet(
            "${ScottBuckleyCatalogApi.DEFAULT_BASE_URL}/posts?search=${enc("piano")}&per_page=5" +
                "&_fields=id,link,title,content",
        )
        assertEquals(200, searchCode, "Scott Buckley 搜索应 HTTP 200")
        val tracks = scottApi.parseSearch(searchBody)
        assertTrue(tracks.isNotEmpty(), "Scott Buckley 真实搜索必须有结果")
        val first = tracks.first()
        println("[REAL][nianxin-scottbuckley] search id=${first.id} name=${first.name} license=${first.licenseName}")

        val (detailCode, _, detailBody) = directGet(
            "${ScottBuckleyCatalogApi.DEFAULT_BASE_URL}/posts/${first.id}?_fields=id,link,title,content",
        )
        assertEquals(200, detailCode, "Scott Buckley 单篇文章应 HTTP 200")
        val resolved = scottApi.parsePost(detailBody)
        assertNotNull(resolved, "Scott Buckley 单篇必须解析出曲目")
        assertEquals(first.id, resolved.id)
        assertTrue(resolved.audioUrl.startsWith("https://www.scottbuckley.com.au/"), "音频必须位于官方主机")
        println(
            "[REAL][nianxin-scottbuckley] resolve id=${resolved.id} license=${resolved.licenseName} " +
                "host=${URL(resolved.audioUrl).host}",
        )

        assertRangeAudio(resolved.audioUrl, "nianxin-scottbuckley")
        assertFfmpegDecodes(resolved.audioUrl, "nianxin-scottbuckley")
    }

    @Test
    fun realOpenGameArtSearchResolveAudioAndDecode() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP OpenGameArt 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (searchCode, _, searchBody) = directGet(
            "${OpenGameArtCatalogApi.DEFAULT_BASE_URL}/art-search?keys=${enc("piano")}",
        )
        assertEquals(200, searchCode, "OpenGameArt 搜索应 HTTP 200")
        val items = ogaApi.parseSearch(searchBody)
        assertTrue(items.isNotEmpty(), "OpenGameArt 真实搜索必须有结果")
        println("[REAL][qdy-opengameart] search slug=${items.first().slug} name=${items.first().name}")

        // 依次尝试前几个作品，找到第一个能解析出完整音频的作品页。
        var resolved: OpenGameArtTrack? = null
        var detailCode = 0
        for (item in items.take(5)) {
            val (code, _, detailBody) = directGet("${OpenGameArtCatalogApi.DEFAULT_BASE_URL}/content/${item.slug}")
            detailCode = code
            if (code == 200) {
                resolved = ogaApi.parseDetail(detailBody, item.slug)
                if (resolved != null) break
            }
        }
        assertEquals(200, detailCode, "OpenGameArt 作品页应 HTTP 200")
        assertNotNull(resolved, "前几个 OpenGameArt 作品页中至少应有一个含完整音频")
        println(
            "[REAL][qdy-opengameart] resolve slug=${resolved.slug} author=${resolved.author} " +
                "license=${resolved.licenseName} host=${URL(resolved.audioUrl).host}",
        )

        assertRangeAudio(resolved.audioUrl, "qdy-opengameart")
        assertFfmpegDecodes(resolved.audioUrl, "qdy-opengameart")
    }
}
