package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * K6.9 中文搜索真实指标记录（opt-in，FUOE_REAL_VERIFY=1）。
 *
 * 本测试不设“必须命中”断言：真实网络无结果就是 0。输出区分搜索命中、相关结果、
 * 版权链核实后可播放结果；Mock Precision@5 只证明排序逻辑，不能从这里推导。
 */
class K69ChineseRealMetricsTest {

    private val api = ChinesePopCatalogApi(HttpClient(MockEngine { error("本测试只用生产解析函数") }))

    private data class QueryCase(val query: String, val category: String)

    private val cases = listOf(
        QueryCase("余生", "中文歌名"),
        QueryCase("王菲", "中文歌手"),
        QueryCase("Faye Wong", "英文艺名"),
        QueryCase("wang fei", "拼音歌手名"),
        QueryCase("彭羚", "粤语歌手"),
        QueryCase("青花瓷", "热门歌曲"),
        QueryCase("qing hua ci", "拼音歌名"),
        QueryCase("王菲 開到荼蘼", "歌手+歌曲"),
        QueryCase("開到荼蘼", "繁体歌名"),
        QueryCase("張學友", "繁体歌手"),
        QueryCase("翻唱", "翻唱"),
        QueryCase("Live", "Live"),
        QueryCase("伴奏", "伴奏"),
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun proxy(): Proxy {
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(raw.substringBeforeLast(':'), raw.substringAfterLast(':').toInt()))
    }

    private fun get(rawUrl: String): Pair<Int, String> {
        val connection = URL(rawUrl).openConnection(proxy()) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "FeelUOwn-K6.9-RealMetrics/1.0")
        val code = connection.responseCode
        val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        connection.disconnect()
        return code to body
    }

    @Test
    fun recordRealChineseSearchMetrics() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP K6.9 中文真实指标：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        println("[REAL][K6.9][PROXY remote=127.0.0.1] query|category|search_hits|metadata_items|relevant|playable|licenses|status")
        cases.forEach { case ->
            val terms = ChineseQuerySupport.expand(case.query).distinct()
            val termClause = terms.joinToString(" OR ") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" }
            val lucene = "mediatype:audio AND licenseurl:* AND (" +
                ChinesePopCatalogApi.CHINESE_POP_CONTEXT.joinToString(" OR ") { "subject:\"$it\"" } +
                ") AND (title:($termClause) OR creator:($termClause) OR subject:($termClause))"
            val url = "https://archive.org/advancedsearch.php?q=${enc(lucene)}" +
                "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&fl%5B%5D=subject" +
                "&fl%5B%5D=licenseurl&rows=20&page=1&output=json"
            val (code, body) = get(url)
            if (code != 200) {
                println("${case.query}|${case.category}|0|0|0|0|-|HTTP_$code")
                return@forEach
            }
            val ids = api.parseSearch(body).map { it.identifier }.distinct().take(8)
            val tracks = mutableListOf<ChinesePopTrack>()
            ids.forEach { id ->
                val (mCode, mBody) = get("https://archive.org/metadata/${enc(id)}")
                if (mCode == 200) tracks += api.parseMetadata(mBody)
            }
            val relevant = tracks.count { track ->
                val haystack = listOf(track.name, track.artist, track.album, track.fileName, track.subject)
                    .joinToString(" ").lowercase()
                terms.any { term -> haystack.contains(term.lowercase()) }
            }
            val playable = tracks.filter { it.playable }
            val licenses = playable.map { it.licenseInfo.displayName }.distinct().joinToString("/").ifBlank { "-" }
            val status = if (playable.isNotEmpty() && relevant > 0) "PLAYABLE" else "NO_VERIFIED_PLAYBACK"
            println(
                "${case.query}|${case.category}|${ids.size}|${tracks.size}|$relevant|${playable.size}|$licenses|$status",
            )
        }
        assertTrue(true, "真实指标只记录，不把空结果写成成功")
    }
}
