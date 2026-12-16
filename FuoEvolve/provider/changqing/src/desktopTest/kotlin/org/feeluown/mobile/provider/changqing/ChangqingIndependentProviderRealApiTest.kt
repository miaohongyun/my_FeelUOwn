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
 * 长青替代 Provider 的真实公开 API 验证（opt-in，默认跳过）。
 *
 * 使用 `FUOE_REAL_VERIFY=1` 启用。这里用 `Proxy.NO_PROXY` 做直连取证，
 * 代理成功不会被写成直连成功；本机网络不等于已确认的中国大陆家庭宽带/移动网络。
 * 不执行任何社区脚本，不做真实音乐播放。
 */
class ChangqingIndependentProviderRealApiTest {

    private val clientId = System.getenv("JAMENDO_CLIENT_ID")?.takeIf { it.isNotBlank() } ?: "5ace5988"
    private val parser = ChangqingOpenCatalogApi(
        client = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") }),
        clientIdProvider = { clientId },
    )

    private fun directGet(url: String, rangeBytes: String? = null): Pair<Int, String> {
        val connection = URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 12_000
        connection.readTimeout = 12_000
        rangeBytes?.let { connection.setRequestProperty("Range", "bytes=$it") }
        val code = connection.responseCode
        val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        connection.disconnect()
        return code to body
    }

    private fun searchUrl(keyword: String) =
        "${ChangqingOpenCatalogApi.DEFAULT_BASE_URL}/tracks/?client_id=$clientId" +
            "&format=json&limit=5&audioformat=mp32&include=musicinfo&imagesize=400" +
            "&search=${java.net.URLEncoder.encode(keyword, "UTF-8")}"

    private fun detailUrl(trackId: String) =
        "${ChangqingOpenCatalogApi.DEFAULT_BASE_URL}/tracks/?client_id=$clientId" +
            "&format=json&id=$trackId&audioformat=mp32"

    /**
     * 真实搜索 + URL 重取 + 音频 Range 响应。
     *
     * 注意：这一步只验证 HTTP/解析链路，不宣称已完成真实播放或设备验收。
     */
    @Test
    fun realOpenCatalogSearchResolveAndAudioResponse() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP ChangqingIndependentProvider 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }

        val (searchCode, searchBody) = directGet(searchUrl("open road"))
        assertEquals(200, searchCode, "真实搜索应 HTTP 200")
        val search = parser.parseSearch(searchBody)
        assertTrue(search.tracks.isNotEmpty(), "真实搜索必须有结果，不得伪造")
        val first = search.tracks.first()
        println("[REAL] search id=${first.id} name=${first.name} artist=${first.artist} license=${first.licenseCcUrl}")
        assertTrue(first.audioUrl.startsWith("https://"), "音频地址必须是 HTTPS")

        val (detailCode, detailBody) = directGet(detailUrl(first.id))
        assertEquals(200, detailCode, "真实 URL 重取应 HTTP 200")
        val resolved = parser.parseSearch(detailBody).tracks.firstOrNull { it.id == first.id }
        assertNotNull(resolved, "重取结果必须包含同一曲目 id")
        assertTrue(resolved.audioUrl.startsWith("https://"), "重取地址必须是 HTTPS")
        println("[REAL] resolve id=${resolved.id} audioHost=${URL(resolved.audioUrl).host}")

        val connection = URL(resolved.audioUrl).openConnection(Proxy.NO_PROXY) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.setRequestProperty("Range", "bytes=0-15")
        connection.connectTimeout = 12_000
        connection.readTimeout = 12_000
        val audioCode = connection.responseCode
        val contentType = connection.contentType.orEmpty()
        val contentRange = connection.getHeaderField("Content-Range").orEmpty()
        val bytes = connection.inputStream.use { it.readBytes() }
        connection.disconnect()
        assertEquals(206, audioCode, "音频 Range 请求应返回 206")
        assertTrue(contentType.contains("audio/"), "Content-Type 必须是音频：$contentType")
        assertEquals(16, bytes.size, "Range 0-15 应返回 16 字节")
        println("[REAL] audio HTTP=$audioCode type=$contentType range=$contentRange bytes=${bytes.size}")
    }
}
