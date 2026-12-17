package org.feeluown.mobile.provider.changqing

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 长青替代 Provider 的真实公开 API 验证（K6.5，Audius；opt-in，默认跳过）。
 *
 * 使用 `FUOE_REAL_VERIFY=1` 启用。这里用 `Proxy.NO_PROXY` 做直连取证，
 * 代理成功不会被写成直连成功；本机网络不等于已确认的中国大陆家庭宽带/移动网络。
 * 不执行任何社区脚本。
 */
class ChangqingIndependentProviderRealApiTest {

    private val parser = ChangqingOpenCatalogApi(
        client = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") }),
    )

    private fun directGet(url: String, rangeBytes: String? = null): Triple<Int, String, String> {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 15_000
        connection.readTimeout = 15_000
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

    private fun searchUrl(keyword: String) =
        "${ChangqingOpenCatalogApi.DEFAULT_BASE_URL}/tracks/search" +
            "?query=${java.net.URLEncoder.encode(keyword, "UTF-8")}" +
            "&app_name=${ChangqingOpenCatalogApi.DEFAULT_APP_NAME}&limit=5"

    private fun detailUrl(trackId: String) =
        "${ChangqingOpenCatalogApi.DEFAULT_BASE_URL}/tracks/$trackId" +
            "?app_name=${ChangqingOpenCatalogApi.DEFAULT_APP_NAME}"

    /** 本机 ffmpeg 实际解码 2 秒；ffmpeg 不存在时打印 SKIP，不伪造成功。 */
    private fun assertFfmpegDecodes(url: String, label: String) {
        val command = listOf(
            "ffmpeg", "-hide_banner", "-v", "error", "-t", "2",
            "-i", url, "-f", "null", "-",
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

    /**
     * 真实搜索 + URL 重取 + 音频 Range 响应。
     *
     * 注意：这一步只验证 HTTP/解析链路，不宣称已完成真实播放或设备验收。
     */
    @Test
    fun realAudiusSearchResolveAndAudioResponse() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP ChangqingIndependentProvider 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }

        val (searchCode, _, searchBody) = directGet(searchUrl("open wide"))
        assertEquals(200, searchCode, "真实搜索应 HTTP 200")
        val search = parser.parseSearch(searchBody)
        assertTrue(search.tracks.isNotEmpty(), "真实搜索必须有结果，不得伪造")
        val first = search.tracks.first()
        println("[REAL][changqing] search id=${first.id} name=${first.name} artist=${first.artist} source=audius")
        assertTrue(first.streamUrl.startsWith("https://"), "流地址必须是 HTTPS")

        val (detailCode, _, detailBody) = directGet(detailUrl(first.id))
        assertEquals(200, detailCode, "真实 URL 重取应 HTTP 200")
        val resolved = parser.parseTrack(detailBody)
        assertNotNull(resolved, "重取结果必须包含同一曲目 id")
        assertEquals(first.id, resolved.id)
        assertTrue(resolved.streamUrl.startsWith("https://"), "重取地址必须是 HTTPS")
        println("[REAL][changqing] resolve id=${resolved.id} host=${URL(resolved.streamUrl).host}")

        val (audioCode, contentType, rangeBytes) = directGet(resolved.streamUrl, rangeBytes = "0-15")
        assertEquals(206, audioCode, "音频 Range 请求应返回 206（跟随 302/307 重定向后）")
        assertTrue(contentType.contains("audio/"), "Content-Type 必须是音频：$contentType")
        assertEquals("bytes=16", rangeBytes, "Range 0-15 应返回 16 字节")
        println("[REAL][changqing] audio HTTP=$audioCode type=$contentType bytes=$rangeBytes")
        assertFfmpegDecodes(resolved.streamUrl, "changqing")
    }
}
