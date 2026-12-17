package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Free Music Archive 曲目模型（K6.6：长青目标第二独立来源）。 */
data class FmaTrack(
    val id: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int?,
    /** 曲目页上用于播放的 stream 地址（会 302 到 files.freemusicarchive.org 的 mp3）。 */
    val audioUrl: String,
    /** 曲目详情页；播放前重取详情时也用它。 */
    val pageUrl: String,
    val licenseUrl: String?,
    val licenseName: String?,
) {
    /** 从曲目页 rel=license 链接解析标准 CC 组合；非标准许可返回 null。 */
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseName)
}

data class FmaSearchResult(
    val tracks: List<FmaTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Free Music Archive 公开页面客户端（K6.6）。
 *
 * 接口：`https://freemusicarchive.org/search?quicksearch=...`（公开 HTML 页面，无鉴权），
 * 搜索结果内嵌 `data-track-info='{...}'` JSON；曲目页包含同样的 JSON 与 CC 许可链接。
 * 不调用私有 API、不执行任何脚本、不使用登录或付费能力。
 */
class FmaCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 10_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 按关键词搜索 FMA 曲目；空关键词不发请求。 */
    suspend fun search(keyword: String, limit: Int = 10): FmaSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return FmaSearchResult(emptyList())
        val url = "$baseUrl/search?quicksearch=${percentEncode(query)}"
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success ->
                FmaSearchResult(parseSearch(response.body).take(limit.coerceIn(1, 20)))
            is CommunityFetchResult.Failure -> FmaSearchResult(emptyList(), response.kind)
        }
    }

    /**
     * 按曲目页 URL 重新取详情与最新 stream 地址。
     *
     * 只接受 `https://freemusicarchive.org/` 下的曲目页，拒绝其它主机，避免把外部 URL 当详情源。
     */
    suspend fun trackByPageUrl(pageUrl: String): FmaTrack? {
        val safeUrl = safePageUrl(pageUrl) ?: return null
        return when (val response = fetchCommunityText(client, safeUrl, timeoutMillis)) {
            is CommunityFetchResult.Success -> parseTrackPage(response.body)
            is CommunityFetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计：解析搜索结果页 HTML，不接触网络。 */
    fun parseSearch(rawHtml: String): List<FmaTrack> {
        val marker = "data-track-info='"
        val tracks = mutableListOf<FmaTrack>()
        var cursor = rawHtml.indexOf(marker)
        while (cursor >= 0) {
            val start = cursor + marker.length
            val end = rawHtml.indexOf('\'', start)
            if (end <= start) break
            val rawJson = rawHtml.substring(start, end)
            val next = rawHtml.indexOf(marker, end + 1).let { if (it < 0) rawHtml.length else it }
            val block = rawHtml.substring(end + 1, next.coerceAtMost(end + 1 + 4_000))
            val duration = Regex(""">\s*(\d{1,2}:\d{2})\s*<""").find(block)
                ?.groupValues?.get(1)?.let(::parseClockDuration)
            parseTrackJson(rawJson, duration)?.let(tracks::add)
            cursor = rawHtml.indexOf(marker, end + 1)
        }
        return tracks
    }

    /** 仅供测试与审计：解析曲目详情页 HTML，不接触网络。 */
    fun parseTrackPage(rawHtml: String): FmaTrack? {
        val track = parseSearch(rawHtml).firstOrNull() ?: return null
        val licenseUrl = Regex(
            """href=["'](https?://creativecommons\.org/[^"']+)["']""",
            RegexOption.IGNORE_CASE,
        ).find(rawHtml)?.groupValues?.get(1)?.replaceFirst("http://", "https://")
        return track.copy(
            licenseUrl = licenseUrl,
            licenseName = licenseUrl?.let { parseStandardCcLicense(it)?.let { cc -> ccLicenseDisplayName(cc.code) } },
        )
    }

    private fun parseTrackJson(rawJson: String, durationSeconds: Int?): FmaTrack? {
        val obj = runCatching {
            json.parseToJsonElement(decodeHtmlEntities(rawJson)) as? JsonObject
        }.getOrNull() ?: return null
        val id = obj.text("id").takeIf { it.isNotBlank() } ?: return null
        val name = obj.text("title").takeIf { it.isNotBlank() } ?: return null
        val pageUrl = obj.text("url").takeIf { it.startsWith("https://freemusicarchive.org/") } ?: return null
        val audioUrl = obj.text("playbackUrl").takeIf { it.startsWith("https://freemusicarchive.org/track/") }
            ?: obj.text("fileUrl").takeIf { it.startsWith("https://files.freemusicarchive.org/") }
            ?: return null
        return FmaTrack(
            id = id,
            name = name,
            artist = obj.text("artistName"),
            album = obj.text("albumTitle"),
            durationSeconds = durationSeconds,
            audioUrl = audioUrl,
            pageUrl = pageUrl,
            licenseUrl = null,
            licenseName = null,
        )
    }

    private fun safePageUrl(pageUrl: String): String? {
        val trimmed = pageUrl.trim()
        if (trimmed.any { it.isWhitespace() }) return null
        if (!trimmed.startsWith("https://freemusicarchive.org/")) return null
        val path = trimmed.removePrefix("https://freemusicarchive.org/")
        if (!path.startsWith("music/") && !path.startsWith("track/")) return null
        return trimmed
    }

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://freemusicarchive.org"
    }
}
