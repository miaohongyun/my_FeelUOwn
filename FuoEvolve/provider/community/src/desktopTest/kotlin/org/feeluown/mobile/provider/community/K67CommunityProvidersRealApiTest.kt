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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * K6.7 新增来源的真实公开接口验证（opt-in，默认跳过；`FUOE_REAL_VERIFY=1` 启用）。
 *
 * 证据分层：
 * - Incompetech 与 Open Music Archive 使用 `Proxy.NO_PROXY` 本机直连取证；
 * - Internet Archive 与 Wikimedia Commons 本机直连失败，经本机代理取证（默认 127.0.0.1:7897，
 *   可用 `FUOE_REAL_PROXY` 覆盖），标签明确写 `[PROXY]`，不冒充直连或中国大陆网络；
 * - 每个来源验证真实搜索 → 重取 → Range 206 → ffmpeg 本机解码 10 秒；
 * - ffmpeg 解码不等于 App 播放器、真机或模拟器播放验收；本测试不执行 adb。
 */
class K67CommunityProvidersRealApiTest {

    private val noopClient = HttpClient(MockEngine { error("本测试只用生产解析函数，不使用 MockEngine 请求") })
    private val iaApi = InternetArchiveCatalogApi(noopClient)
    private val commonsApi = WikimediaCommonsCatalogApi(noopClient)
    private val incompetechApi = IncompetechCatalogApi(noopClient)
    private val omaApi = OpenMusicArchiveCatalogApi(noopClient)

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun iaHeaders(): Map<String, String> =
        mapOf("User-Agent" to ChangqingInternetArchiveProvider.USER_AGENT)

    private fun commonsHeaders(): Map<String, String> =
        mapOf("User-Agent" to TongyiWikimediaProvider.USER_AGENT)

    private fun proxy(): Proxy {
        val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
        val host = raw.substringBeforeLast(':')
        val port = raw.substringAfterLast(':').toIntOrNull() ?: 7897
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    private fun directGet(
        url: String,
        rangeBytes: String? = null,
        headers: Map<String, String> = emptyMap(),
        proxy: Proxy = Proxy.NO_PROXY,
    ): Triple<Int, String, String> {
        val connection = URL(url).openConnection(proxy) as HttpURLConnection
        connection.requestMethod = "GET"
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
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

    private fun postForm(
        url: String,
        form: Map<String, String>,
        proxy: Proxy = Proxy.NO_PROXY,
    ): Pair<Int, String> {
        val connection = URL(url).openConnection(proxy) as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.instanceFollowRedirects = true
        connection.connectTimeout = 30_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        val body = form.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, "UTF-8")}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        connection.disconnect()
        return code to text
    }

    private fun assertRangeAudio(
        url: String,
        label: String,
        proxy: Proxy,
        allowOctet: Boolean = false,
        headers: Map<String, String> = emptyMap(),
    ) {
        val (audioCode, contentType, rangeBytes) = directGet(url, rangeBytes = "0-15", headers = headers, proxy = proxy)
        assertEquals(206, audioCode, "[$label] 音频 Range 请求应返回 206")
        assertTrue(
            contentType.contains("audio/") || (allowOctet && contentType.contains("application/octet-stream")),
            "[$label] Content-Type 必须是音频：$contentType",
        )
        assertEquals("bytes=16", rangeBytes, "[$label] Range 0-15 应返回 16 字节")
        println("[REAL][$label] audio HTTP=$audioCode type=$contentType bytes=$rangeBytes")
    }

    private fun assertFfmpegDecodes(url: String, label: String, useProxy: Boolean) {
        val command = mutableListOf(
            "ffmpeg", "-hide_banner", "-v", "error", "-t", "10", "-i", url, "-f", "null", "-",
        )
        try {
            val builder = ProcessBuilder(command).redirectErrorStream(true)
            val env = builder.environment()
            if (useProxy) {
                val raw = System.getenv("FUOE_REAL_PROXY") ?: "127.0.0.1:7897"
                val proxyUrl = "http://$raw"
                listOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy").forEach { env[it] = proxyUrl }
            } else {
                listOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy").forEach { env.remove(it) }
                env["NO_PROXY"] = "*"
                env["no_proxy"] = "*"
            }
            val process = builder.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(90, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                throw AssertionError("[$label] ffmpeg 解码超时")
            }
            assertEquals(0, process.exitValue(), "[$label] ffmpeg 实际解码失败：$output")
            println("[REAL][$label] ffmpeg decoded 10s ok")
        } catch (e: java.io.IOException) {
            println("[REAL][$label] SKIP ffmpeg 不可用：${e.message}")
        }
    }

    @Test
    fun realIncompetechSearchResolveAudioAndDecodeDirect() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP Incompetech 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (code, _, body) = directGet(IncompetechPiece.CATALOG_URL)
        assertEquals(200, code, "Incompetech pieces.json 应 HTTP 200")
        val pieces = incompetechApi.parsePieces(body)
        assertTrue(pieces.size > 1000, "Incompetech 目录应有完整曲目：${pieces.size}")
        val chinese = pieces.filter { piece ->
            val haystack = listOf(piece.title, piece.instruments, piece.description).joinToString(" ").lowercase()
            listOf("guzheng", "erhu", "pipa", "dizi", "yangqin", "chinese").any { it in haystack }
        }
        assertTrue(chinese.isNotEmpty(), "Incompetech 应含中国民族器乐相关作品")
        val piece = chinese.firstOrNull { it.title == "Shenyang" } ?: chinese.first()
        println(
            "[REAL][yuningxi-incompetech][DIRECT] pieces=${pieces.size} chinese_hits=${chinese.size} " +
                "pick=${piece.title} instruments=${piece.instruments}",
        )

        // 播放前重新取目录并按文件名匹配（与生产 resolve 相同的数据路径）。
        val (freshCode, _, freshBody) = directGet(IncompetechPiece.CATALOG_URL)
        assertEquals(200, freshCode)
        val fresh = incompetechApi.parsePieces(freshBody).firstOrNull { it.fileName == piece.fileName }
        assertNotNull(fresh, "重取目录后必须仍能匹配同一文件名")
        println("[REAL][yuningxi-incompetech][DIRECT] resolve file=${fresh.fileName} host=${URL(fresh.audioUrl).host}")

        assertRangeAudio(fresh.audioUrl, "yuningxi-incompetech", Proxy.NO_PROXY, allowOctet = true)
        assertFfmpegDecodes(fresh.audioUrl, "yuningxi-incompetech", useProxy = false)
    }

    @Test
    fun realOpenMusicArchiveSearchResolveAudioAndDecodeDirect() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP Open Music Archive 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val (code, html) = postForm(
            "https://www.openmusicarchive.org/search.php",
            mapOf("keyword" to "blues", "searchterm" to "SongTitle", "Submit" to "Search"),
        )
        assertEquals(200, code, "Open Music Archive 搜索页应 HTTP 200")
        val tracks = omaApi.parseSearchPage(html, "blues")
        assertTrue(tracks.isNotEmpty(), "Open Music Archive 真实搜索必须有许可明确的录音")
        val first = tracks.first()
        println(
            "[REAL][fish-music-openmusicarchive][DIRECT] entries=${tracks.size} pick=${first.artist} - ${first.title} " +
                "license=${first.licenseName}",
        )

        val (freshCode, freshHtml) = postForm(
            "https://www.openmusicarchive.org/search.php",
            mapOf("keyword" to first.title, "searchterm" to "SongTitle", "Submit" to "Search"),
        )
        assertEquals(200, freshCode)
        val fresh = omaApi.parseSearchPage(freshHtml, first.title).firstOrNull { it.audioPath == first.audioPath }
        assertNotNull(fresh, "重取搜索页后必须仍能匹配同一音频路径")
        println("[REAL][fish-music-openmusicarchive][DIRECT] resolve path=${fresh.audioPath} host=${URL(fresh.audioUrl).host}")

        assertRangeAudio(fresh.audioUrl, "fish-music-openmusicarchive", Proxy.NO_PROXY)
        assertFfmpegDecodes(fresh.audioUrl, "fish-music-openmusicarchive", useProxy = false)
    }

    @Test
    fun realInternetArchiveSearchResolveAudioAndDecodeViaProxy() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP Internet Archive 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val proxy = proxy()
        val terms = "\"古筝\" OR \"古箏\" OR \"guzheng\" OR \"zheng\""
        val context = InternetArchiveCatalogApi.CHINESE_MUSIC_CONTEXT.joinToString(" OR ") { "subject:\"$it\"" }
        val query = "mediatype:audio AND licenseurl:* AND ($context) " +
            "AND (title:($terms) OR subject:($terms)) AND NOT identifier:jamendo-*"
        val searchUrl = "https://archive.org/advancedsearch.php?q=${enc(query)}" +
            "&fl%5B%5D=identifier&fl%5B%5D=title&fl%5B%5D=creator&fl%5B%5D=subject&fl%5B%5D=licenseurl" +
            "&rows=20&page=1&output=json"
        val (code, _, body) = directGet(searchUrl, headers = iaHeaders(), proxy = proxy)
        assertEquals(200, code, "Internet Archive 搜索应 HTTP 200")
        val items = iaApi.parseSearch(body)
        assertTrue(items.isNotEmpty(), "Internet Archive 生产查询必须有结果")
        val item = items.first()
        println("[REAL][changqing-internetarchive][PROXY] identifier=${item.identifier} license=${item.licenseUrl}")

        val (metaCode, _, metaBody) = directGet(
            "https://archive.org/metadata/${enc(item.identifier)}",
            headers = iaHeaders(),
            proxy = proxy,
        )
        assertEquals(200, metaCode, "Internet Archive 元数据应 HTTP 200")
        val tracks = iaApi.parseMetadata(metaBody)
        assertTrue(tracks.isNotEmpty(), "Internet Archive 元数据必须解析出音频条目")
        tracks.forEach { track ->
            assertTrue(
                track.rightsEvidenceRecord != null,
                "Internet Archive 每个条目必须生成独立 RightsEvidence：${track.id}",
            )
        }
        val playable = tracks.filter { it.playable }
        if (playable.isEmpty()) {
            // K6.10：权利链无法核实的条目被隔离；保留真实搜索/元数据能力，不冒充可播放。
            println(
                "[REAL][changqing-internetarchive][PROXY] rights quarantined: " +
                    "items=${tracks.size} statuses=${tracks.map { "${it.id}:${it.rightsStatus}:${it.rightsBasis}" }.distinct()} " +
                    "evidence=${tracks.first().rightsEvidence}",
            )
            assertTrue(tracks.all { it.rightsStatus != IaRightsStatus.VERIFIED_OPEN })
            return
        }
        val track = playable.first()
        println(
            "[REAL][changqing-internetarchive][PROXY] resolve file=${track.fileName} " +
                "host=${URL(track.audioUrl).host} basis=${track.rightsBasis}",
        )

        assertRangeAudio(track.audioUrl, "changqing-internetarchive", proxy, headers = iaHeaders())
        assertFfmpegDecodes(track.audioUrl, "changqing-internetarchive", useProxy = true)
    }

    @Test
    fun realWikimediaSearchResolveAudioAndDecodeViaProxy() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP Wikimedia Commons 真实验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val proxy = proxy()
        val url = "https://commons.wikimedia.org/w/api.php?action=query&generator=categorymembers" +
            "&gcmtitle=${enc(WikimediaCommonsCatalogApi.CATEGORY)}&gcmnamespace=6&gcmlimit=50" +
            "&prop=imageinfo&iiprop=url%7Cmime%7Csize%7Cextmetadata" +
            "&iiextmetadatafilter=LicenseShortName%7CLicenseUrl%7CArtist%7CUsageTerms&format=json"
        val (code, _, body) = directGet(url, headers = commonsHeaders(), proxy = proxy)
        assertEquals(200, code, "Commons 分类查询应 HTTP 200")
        val tracks = commonsApi.parseImageInfo(body)
        assertTrue(tracks.isNotEmpty(), "Commons 中文传统音乐分类必须含音频文件")
        val track = tracks.first()
        println(
            "[REAL][tongyi-wikimedia][PROXY] pageid=${track.pageId} title=${track.title} " +
                "license=${track.licenseName}",
        )

        val freshUrl = "https://commons.wikimedia.org/w/api.php?action=query&pageids=${enc(track.pageId)}" +
            "&prop=imageinfo&iiprop=url%7Cmime%7Csize%7Cextmetadata" +
            "&iiextmetadatafilter=LicenseShortName%7CLicenseUrl%7CArtist%7CUsageTerms&format=json"
        val (freshCode, _, freshBody) = directGet(freshUrl, headers = commonsHeaders(), proxy = proxy)
        assertEquals(200, freshCode)
        val fresh = commonsApi.parseImageInfo(freshBody).firstOrNull { it.pageId == track.pageId }
        assertNotNull(fresh, "按 pageid 重取必须仍能解析同一文件")
        println("[REAL][tongyi-wikimedia][PROXY] resolve pageid=${fresh.pageId} host=${URL(fresh.audioUrl).host}")

        assertRangeAudio(fresh.audioUrl, "tongyi-wikimedia", proxy, headers = commonsHeaders())
        assertFfmpegDecodes(fresh.audioUrl, "tongyi-wikimedia", useProxy = true)
    }

    @Test
    fun realOpenverseAnonymousSearchReportsEmptyOrThrottledWithoutFakeTracks() {
        if (System.getenv("FUOE_REAL_VERIFY") != "1") {
            println("SKIP Openverse 诊断验证：设置 FUOE_REAL_VERIFY=1 启用")
            return
        }
        val proxy = proxy()
        val url = "https://api.openverse.org/v1/audio/?q=${enc("中文音乐")}" +
            "&license=cc0%2Cpdm%2Cby%2Cby-sa&page_size=10"
        val (code, _, body) = directGet(url, proxy = proxy)
        println("[REAL][fish-music-openverse][PROXY] search HTTP=$code body=${body.take(160)}")
        if (code == 200) {
            val parsed = OpenverseAudioCatalogApi(noopClient).parseSearch(body)
            println("[REAL][fish-music-openverse][PROXY] parsed tracks=${parsed.size}（空结果不伪造曲目）")
        } else {
            assertTrue(code == 429 || code in 500..599, "Openverse 非 200 只应是限流或上游错误，实际 $code")
        }
    }
}
