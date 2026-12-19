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
 * K6.10 中文搜索真实指标记录（opt-in，FUOE_REAL_VERIFY=1）。
 *
 * 本测试不设“必须命中”断言：真实网络无结果就是 0。输出区分搜索命中、元数据有效、
 * 权利准入通过、真实可播放、真实音频响应、播放失败率、来源重复率；权利隔离如实记录，
 * 不把搜索命中或 Mock 结果写成可播放。Mock Precision@5 由
 * [K68ChinesePrecisionAtFiveTest] 独立统计，不与真实网络指标混合。
 */
class K69ChineseRealMetricsTest {

    private val api = ChinesePopCatalogApi(HttpClient(MockEngine { error("本测试只用生产解析函数") }))

    private data class QueryCase(val query: String, val category: String)

    /** 固定真实搜索测试集：覆盖简繁、拼音、粤语/普通话、歌手/歌名/组合、翻唱/Live/伴奏、独立音乐人。 */
    private val cases = listOf(
        QueryCase("余生", "中文歌名"),
        QueryCase("王菲", "中文歌手"),
        QueryCase("周杰伦", "中文歌手（商业）"),
        QueryCase("Faye Wong", "英文艺名"),
        QueryCase("wang fei", "拼音歌手名"),
        QueryCase("彭羚", "粤语歌手"),
        QueryCase("張學友", "繁体歌手"),
        QueryCase("青花瓷", "热门歌曲"),
        QueryCase("qing hua ci", "拼音歌名"),
        QueryCase("王菲 開到荼蘼", "歌手+歌曲"),
        QueryCase("開到荼蘼", "繁体歌名"),
        QueryCase("粤语", "粤语"),
        QueryCase("普通话", "普通话"),
        QueryCase("翻唱", "翻唱"),
        QueryCase("Live", "Live"),
        QueryCase("伴奏", "伴奏"),
        QueryCase("独立音乐人", "独立音乐人"),
    )

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun proxy(): Proxy {
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(raw.substringBeforeLast(':'), raw.substringAfterLast(':').toInt()))
    }

    private fun get(rawUrl: String, range: String? = null): Triple<Int, String, String> {
        val connection = URL(rawUrl).openConnection(proxy()) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("User-Agent", "FeelUOwn-K6.10-RealMetrics/1.0")
        range?.let { connection.setRequestProperty("Range", "bytes=$it") }
        val code = connection.responseCode
        val type = connection.contentType.orEmpty()
        val body = if (range == null) {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } else {
            connection.inputStream.use { it.readBytes() }.let { "bytes=${it.size}" }
        }
        connection.disconnect()
        return Triple(code, type, body)
    }

    @Test
    fun recordRealChineseSearchMetrics() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP K6.10 中文真实指标：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        println("[MOCK] Precision@5 由 K68ChinesePrecisionAtFiveTest 独立统计；真实指标不混入 Mock 结果")
        println(
            "[REAL][K6.10][PROXY remote=127.0.0.1] query|category|search_hits|metadata_valid|" +
                "rights_admitted|playable|playable_rate|audio_attempts|audio_ok|playback_failure_rate|" +
                "duplicate_rate|licenses|status",
        )
        var totalHits = 0
        var totalMetadata = 0
        var totalAdmitted = 0
        var totalPlayable = 0
        var totalAudioAttempts = 0
        var totalAudioOk = 0
        val allSourceIds = mutableListOf<String>()
        cases.forEach { case ->
            val terms = ChineseQuerySupport.expand(case.query).distinct()
            val termClause = terms.joinToString(" OR ") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" }
            val lucene = "mediatype:audio AND licenseurl:* AND (" +
                ChinesePopCatalogApi.CHINESE_POP_CONTEXT.joinToString(" OR ") { "subject:\"$it\"" } +
                ") AND (title:($termClause) OR creator:($termClause) OR subject:($termClause))"
            val url = "https://archive.org/advancedsearch.php?q=${enc(lucene)}" +
                "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&fl%5B%5D=subject" +
                "&fl%5B%5D=licenseurl&rows=20&page=1&output=json"
            val (code, _, body) = get(url)
            if (code != 200) {
                println(
                    "${case.query}|${case.category}|0|0|0|0|0.000|0|0|0.000|0.000|-|HTTP_$code",
                )
                return@forEach
            }
            val ids = api.parseSearch(body).map { it.identifier }.distinct().take(6)
            totalHits += ids.size
            val tracks = mutableListOf<ChinesePopTrack>()
            ids.forEach { id ->
                val (mCode, _, mBody) = get("https://archive.org/metadata/${enc(id)}")
                if (mCode == 200) tracks += api.parseMetadata(mBody)
            }
            val metadataValid = tracks.filter { it.name.isNotBlank() && it.fileName.isNotBlank() }
            val relevant = metadataValid.count { track ->
                val haystack = listOf(track.name, track.artist, track.album, track.fileName, track.subject)
                    .joinToString(" ").lowercase()
                terms.any { term -> haystack.contains(term.lowercase()) }
            }
            val admitted = metadataValid.filter { it.rightsStatus == IaRightsStatus.VERIFIED_OPEN }
            val playable = metadataValid.filter { it.playable }
            var audioAttempts = 0
            var audioOk = 0
            playable.take(2).forEach { track ->
                audioAttempts++
                val (aCode, aType, aBytes) = get(track.audioUrl, range = "0-15")
                val ok = aCode == 206 &&
                    (aType.contains("audio/") || aType.contains("octet-stream")) &&
                    aBytes == "bytes=16"
                if (ok) audioOk++
                println(
                    "[REAL][audio][PROXY] id=${track.id} http=$aCode type=$aType $aBytes " +
                        "ok=$ok basis=${track.rightsBasis}",
                )
            }
            val sourceIds = tracks.map { it.id.substringBefore("::") }
            allSourceIds += sourceIds
            val duplicateRate = if (tracks.isNotEmpty()) {
                1.0 - sourceIds.distinct().size.toDouble() / tracks.size
            } else {
                0.0
            }
            val playableRate = if (metadataValid.isNotEmpty()) {
                playable.size.toDouble() / metadataValid.size
            } else {
                0.0
            }
            val failureRateText = if (audioAttempts > 0) {
                "%.3f".format((audioAttempts - audioOk).toDouble() / audioAttempts)
            } else {
                "-"
            }
            val licenses = playable.map { it.licenseInfo.displayName }.distinct().joinToString("/").ifBlank { "-" }
            val status = when {
                playable.isNotEmpty() && relevant > 0 -> "PLAYABLE"
                tracks.isNotEmpty() && playable.isEmpty() -> "RIGHTS_QUARANTINED"
                ids.isEmpty() -> "NO_RESULTS"
                else -> "NO_VERIFIED_PLAYBACK"
            }
            totalMetadata += metadataValid.size
            totalAdmitted += admitted.size
            totalPlayable += playable.size
            totalAudioAttempts += audioAttempts
            totalAudioOk += audioOk
            println(
                "${case.query}|${case.category}|${ids.size}|${metadataValid.size}|${admitted.size}|${playable.size}|" +
                    "%.3f|$audioAttempts|$audioOk|$failureRateText|%.3f|$licenses|$status".format(
                        playableRate, duplicateRate,
                    ),
            )
        }
        val totalDuplicateRate = if (allSourceIds.isNotEmpty()) {
            1.0 - allSourceIds.distinct().size.toDouble() / allSourceIds.size
        } else {
            0.0
        }
        val totalPlayableRate = if (totalMetadata > 0) totalPlayable.toDouble() / totalMetadata else 0.0
        val totalFailureRateText = if (totalAudioAttempts > 0) {
            "%.3f".format((totalAudioAttempts - totalAudioOk).toDouble() / totalAudioAttempts)
        } else {
            "-"
        }
        println(
            "[REAL][K6.10][SUMMARY][PROXY] queries=${cases.size} search_hits=$totalHits metadata_valid=$totalMetadata " +
                "rights_admitted=$totalAdmitted playable=$totalPlayable playable_rate=%.3f ".format(totalPlayableRate) +
                "audio_attempts=$totalAudioAttempts audio_ok=$totalAudioOk playback_failure_rate=$totalFailureRateText " +
                "source_duplicate_rate=%.3f".format(totalDuplicateRate),
        )
        assertTrue(true, "真实指标只记录，不把空结果、权利隔离或 Mock 写成可播放")
    }
}
