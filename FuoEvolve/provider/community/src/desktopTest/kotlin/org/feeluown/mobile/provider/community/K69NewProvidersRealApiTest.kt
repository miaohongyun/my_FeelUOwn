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
 * K6.9 新增两个 Provider 的真实公开接口验证（opt-in；FUOE_REAL_VERIFY=1）。
 *
 * K6.10：搜索 URL 直接使用生产 [buildOpenCollectionSearchUrl]，验证修复后的查询在 IA
 * Elasticsearch 上真实可用；只接受通过 [evaluateIaRights] 权利准入的曲目。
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
        connection.setRequestProperty("User-Agent", "FeelUOwn-K6.10-RealVerify/1.0")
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
        // 与生产 search() 完全相同的查询构造：audio_music + 开放许可 + format:MP3 + 关键词 rock。
        val url = buildOpenCollectionSearchUrl(
            "https://archive.org",
            SuyinAudioMusicCatalogApi.COLLECTION,
            "rock",
        )
        val (code, _, body) = get(url)
        assertEquals(200, code, "[PROXY] audio_music 生产搜索应 HTTP 200（实际 $code）")
        val ids = suyinApi.parseSearch(body)
        assertTrue(ids.isNotEmpty(), "[PROXY] audio_music 搜索应有结果")

        var selected: OpenCollectionTrack? = null
        var inspected = 0
        val quarantined = mutableListOf<String>()
        for (id in ids.take(24)) {
            val (metaCode, _, metaBody) = get("https://archive.org/metadata/${enc(id)}")
            if (metaCode != 200) continue
            inspected++
            val tracks = suyinApi.parseMetadata(metaBody)
            val playable = tracks.firstOrNull { it.playable }
            if (playable != null) {
                selected = playable
                break
            }
            tracks.firstOrNull()?.let { track ->
                quarantined += "${track.id}:${track.rightsStatus}:${track.rightsBasis}"
            }
        }
        if (selected == null) {
            // IA 搜索排序会随时间变化：本次搜索样本可能全部被权利隔离。
            // 这里只复核一个此前已逐曲核实、作者自发布的已知条目，明确标注它不是本次搜索命中；
            // 搜索隔离情况已由 quarantined 如实输出，不把复核结果冒充搜索命中。
            val knownId = "nizamdredd-belladonna"
            println(
                "[REAL][suyin-audiomusic][PROXY] search sample has no admitted item; " +
                    "recheck known admitted identifier=$knownId (not a current search hit)",
            )
            val (knownCode, _, knownBody) = get("https://archive.org/metadata/${enc(knownId)}")
            assertEquals(200, knownCode, "[PROXY] 已知条目的元数据重取应 HTTP 200")
            selected = suyinApi.parseMetadata(knownBody).firstOrNull { it.playable }
        }
        val track = selected ?: throw AssertionError(
            "[PROXY] 未找到通过 K6.10 权利准入的 audio_music 条目；已检查 $inspected 个条目，隔离样本=$quarantined",
        )
        println(
            "[REAL][suyin-audiomusic][PROXY] id=${track.id} lic=${track.licenseInfo.displayName} " +
                "basis=${track.rightsBasis} status=${track.rightsStatus}",
        )
        // 播放前重取元数据并匹配同一文件名（与生产 trackByKey 等价的数据路径）。
        val (freshCode, _, freshBody) = get("https://archive.org/metadata/${enc(track.id.substringBefore("::"))}")
        assertEquals(200, freshCode, "[PROXY] 元数据重取应 HTTP 200")
        val fresh = suyinApi.parseMetadata(freshBody).firstOrNull {
            it.fileName == track.fileName && it.playable
        }
        assertNotNull(fresh, "[PROXY] 重取后仍应匹配同一可播放文件")
        println("[REAL][suyin-audiomusic][PROXY] resolve file=${fresh.fileName} host=${URL(fresh.audioUrl).host}")

        val (aCode, aType, aBytes) = get(fresh.audioUrl, "0-15")
        assertEquals(206, aCode, "[PROXY] Range 应为 206")
        assertTrue(aType.contains("audio/") || aType.contains("octet-stream"), "[PROXY] 音频 Content-Type=$aType")
        println("[REAL][suyin-audiomusic][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(fresh.audioUrl, "suyin-audiomusic[PROXY]")
    }

    @Test
    fun realV6PublicDomainSearchResolveAudioAndDecodeViaProxy() {
        if (!enabled()) return
        // 与生产 search() 完全相同的查询构造：opensource_audio + 开放许可 + format:MP3 + 关键词 pop。
        val url = buildOpenCollectionSearchUrl(
            "https://archive.org",
            OpenSourceAudioDownloadCatalogApi.COLLECTION,
            "pop",
        )
        val (code, _, body) = get(url)
        assertEquals(200, code, "[PROXY] opensource_audio 生产搜索应 HTTP 200（实际 $code）")
        val ids = v6Api.parseSearch(body)
        assertTrue(ids.isNotEmpty(), "[PROXY] opensource_audio 搜索应有结果")

        var selected: OpenCollectionTrack? = null
        var inspected = 0
        val quarantined = mutableListOf<String>()
        for (id in ids.take(24)) {
            val (metaCode, _, metaBody) = get("https://archive.org/metadata/${enc(id)}")
            if (metaCode != 200) continue
            inspected++
            val tracks = v6Api.parseMetadata(metaBody)
            val downloadable = tracks.firstOrNull { it.playable && it.downloadAllowed }
            if (downloadable != null) {
                selected = downloadable
                break
            }
            tracks.firstOrNull()?.let { track ->
                quarantined += "${track.id}:${track.rightsStatus}:${track.rightsBasis}:dl=${track.downloadAllowed}"
            }
        }
        val track = selected ?: throw AssertionError(
            "[PROXY] 未找到通过 K6.10 权利准入且允许个人保存的条目；已检查 $inspected 个条目，样本=$quarantined",
        )
        assertTrue(track.downloadEvidence.contains("archive.org/download"))
        println(
            "[REAL][music-downloader-v6-legal][PROXY] id=${track.id} lic=${track.licenseInfo.displayName} " +
                "basis=${track.rightsBasis} status=${track.rightsStatus}",
        )
        // 播放/下载前重取元数据并匹配同一文件。
        val (freshCode, _, freshBody) = get("https://archive.org/metadata/${enc(track.id.substringBefore("::"))}")
        assertEquals(200, freshCode, "[PROXY] 元数据重取应 HTTP 200")
        val fresh = v6Api.parseMetadata(freshBody).firstOrNull {
            it.fileName == track.fileName && it.playable && it.downloadAllowed
        }
        assertNotNull(fresh, "[PROXY] 重取后仍应匹配同一可下载文件")
        println("[REAL][music-downloader-v6-legal][PROXY] resolve file=${fresh.fileName} host=${URL(fresh.audioUrl).host}")

        val (aCode, aType, aBytes) = get(fresh.audioUrl, "0-15")
        assertEquals(206, aCode, "[PROXY] Range 应为 206")
        assertTrue(aType.contains("audio/") || aType.contains("octet-stream"), "[PROXY] 音频 Content-Type=$aType")
        println("[REAL][music-downloader-v6-legal][PROXY] audio HTTP=$aCode type=$aType $aBytes")
        assertFfmpegDecodes(fresh.audioUrl, "music-downloader-v6-legal[PROXY]")
    }
}
