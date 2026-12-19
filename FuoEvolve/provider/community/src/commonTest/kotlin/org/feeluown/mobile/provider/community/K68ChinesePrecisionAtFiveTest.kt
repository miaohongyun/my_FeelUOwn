package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * K6.8 固定中文检索测试集与 Precision@5（P1）。
 *
 * 测试集覆盖：中文歌名、中文歌手、简体/繁体、拼音、中英文艺名、歌手+歌曲组合、
 * 热门歌曲、翻唱/Live/伴奏等易混淆结果。每条查询用 mock 上游提供"相关/无关"混合条目，
 * 断言中文流行 Provider 的相关性过滤能把相关曲目排进前 5，并计算 Precision@5。
 *
 * 这里的"相关"是测试夹具标注，不伪造真实网络命中；真实网络证据见 K6.8 opt-in 测试与交付报告。
 */
class K68ChinesePrecisionAtFiveTest {

    private data class QueryCase(
        val query: String,
        val category: String,
        /** 相关条目的标题（应含查询命中词，模拟真实上游字段）。 */
        val relevantTitles: List<String>,
        /** 无关条目的标题（与查询无命中词）。 */
        val irrelevantTitles: List<String>,
        val minPrecision: Double,
    )

    private val cases = listOf(
        QueryCase("王菲", "中文歌手", listOf("王菲 開到荼蘼", "王菲 當時的月亮"), listOf("Instrumental", "Cover Band"), 0.5),
        QueryCase("Faye Wong", "英文艺名", listOf("Faye Wong 開到荼蘼"), listOf("Wong Instruments"), 0.5),
        QueryCase("彭羚", "粤语歌手", listOf("彭羚 我有我天地"), listOf("Random Pop"), 0.5),
        QueryCase("青花瓷", "热门中文歌名+拼音别名", listOf("青花瓷"), listOf("瓷器 纪录片", "Blue Pottery"), 0.5),
        QueryCase("余生", "中文歌名", listOf("余生 正式版"), listOf("Recording Interview"), 0.5),
        QueryCase("王菲 開到荼蘼", "歌手+歌曲组合", listOf("王菲 開到荼蘼"), listOf("Documentary"), 0.5),
        QueryCase("開到荼蘼", "繁体歌名", listOf("王菲 開到荼蘼"), listOf("Instrumental"), 0.5),
        QueryCase("wang fei", "拼音歌手名", listOf("王菲 開到荼蘼"), listOf("Instrumental"), 0.5),
        // K6.9：翻唱不再允许“空结果也算通过”，必须返回相关条目且 Precision@5 达标。
        QueryCase("翻唱", "翻唱易混淆", listOf("開到荼蘼 翻唱"), listOf("Flower", "Cover Band"), 0.5),
    )

    /** 每个 case 生成一份 advancedsearch 响应与按 identifier 索引的 metadata 响应。 */
    private fun fixtures(case: QueryCase): Pair<String, Map<String, String>> {
        val entries = case.relevantTitles.mapIndexed { i, t -> "rel-$i" to t } +
            case.irrelevantTitles.mapIndexed { i, t -> "irr-$i" to t }
        val docs = entries.joinToString(",") { (id, title) ->
            """{"identifier":"$id","title":["$title"],"creator":["$title"],"uploader":["$title"],"subject":["Mandopop"],"licenseurl":["https://creativecommons.org/licenses/by/4.0/"]}"""
        }
        val searchJson = """{"response":{"docs":[$docs]}}"""
        val metadata = entries.associate { (id, title) ->
            id to """{"metadata":{"identifier":"$id","title":["$title"],"creator":["$title"],"uploader":["$title"],"licenseurl":["https://creativecommons.org/licenses/by/4.0/"]},"d1":"ia001.us.archive.org","dir":"/0/items/$id","files":[{"name":"$title.mp3","source":"original","length":"200"}]}"""
        }
        return searchJson to metadata
    }

    private fun apiFor(case: QueryCase): ChinesePopCatalogApi {
        val (searchJson, metadata) = fixtures(case)
        val client = HttpClient(MockEngine { request ->
            val url = request.url.toString()
            val body = if ("advancedsearch" in url) {
                searchJson
            } else {
                val id = metadata.keys.firstOrNull { "/metadata/$it" in url }
                metadata[id].orEmpty()
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        })
        return ChinesePopCatalogApi(client)
    }

    @Test
    fun `precision at five for fixed chinese query set`() = runTest {
        val precisions = mutableListOf<Pair<String, Double>>()
        for (case in cases) {
            val result = apiFor(case).search(case.query)
            val top5 = result.tracks.take(5)
            assertTrue(
                top5.isNotEmpty(),
                "查询「${case.query}」(${case.category}) 返回空结果，不得计作有效搜索成功",
            )
            val relevantInTop5 = top5.count { track ->
                case.relevantTitles.any { rel -> track.name.contains(rel, ignoreCase = true) }
            }
            val precision = relevantInTop5.toDouble() / top5.size
            precisions += case.query to precision
            assertTrue(
                precision >= case.minPrecision,
                "查询「${case.query}」(${case.category}) Precision@5=$precision 低于下限 ${case.minPrecision}；" +
                    "top5=${top5.map { it.name }}",
            )
        }
        assertEqualsSize(cases.size, precisions.size)
    }

    @Test
    fun `alias expansion covers simplified traditional pinyin and artist names`() {
        assertTrue(ChineseQuerySupport.expand("王菲").any { it.equals("Faye Wong", ignoreCase = true) })
        assertTrue(ChineseQuerySupport.expand("彭羚").any { it.equals("Cass Phang", ignoreCase = true) })
        assertTrue(ChineseQuerySupport.expand("青花瓷").any { it.equals("qing hua ci", ignoreCase = true) })
        assertTrue(ChineseQuerySupport.expand("粵語").any { it.equals("Cantopop", ignoreCase = true) })
        assertTrue(ChineseQuerySupport.hasCjk("開到荼蘼"))
        assertTrue(!ChineseQuerySupport.hasCjk("Instrumental"))
    }

    private fun assertEqualsSize(expected: Int, actual: Int) {
        assertTrue(expected == actual, "期望 $expected 条查询，实际 $actual 条")
    }
}
