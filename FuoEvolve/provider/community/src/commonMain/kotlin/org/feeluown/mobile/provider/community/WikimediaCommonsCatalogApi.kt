package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Wikimedia Commons 文件的一条公开音频元数据。 */
data class WikimediaCommonsTrack(
    val pageId: String,
    val title: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int?,
    val audioUrl: String,
    val pageUrl: String,
    val licenseUrl: String?,
    val licenseName: String?,
) {
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseName)

    /** Commons 的 Public domain 标记没有统一 canonical URL，按元数据文本保守识别。 */
    val isPublicDomain: Boolean
        get() = licenseName?.contains("public domain", ignoreCase = true) == true ||
            licenseUrl?.contains("publicdomain", ignoreCase = true) == true
}

data class WikimediaCommonsSearchResult(
    val tracks: List<WikimediaCommonsTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Wikimedia Commons 公开音频目录客户端（K6.7）。
 *
 * 只通过 MediaWiki Action API 读取公开文件与 `imageinfo`，不登录、不上传、不执行页面脚本。
 * 许可直接来自文件页 extmetadata；Public domain / CC0 / CC BY 等才允许在线播放映射，
 * 下载权限仍保持 UNKNOWN，避免把平台下载条款与作品许可混为一谈。
 */
class WikimediaCommonsCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 12_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 先从中文传统音乐分类读取文件，再按关键词补充搜索；只保留音频文件。 */
    suspend fun search(keyword: String, limit: Int = 20): WikimediaCommonsSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return WikimediaCommonsSearchResult(emptyList())
        val categoryUrl = buildCategoryUrl()
        val categoryBody = when (
            val response = fetchCommunityText(client, categoryUrl, timeoutMillis, headers = requestHeaders())
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> return WikimediaCommonsSearchResult(emptyList(), response.kind)
        }
        val fromCategory = parseImageInfo(categoryBody)
        val searchUrl = buildSearchUrl(query)
        val fromSearch = when (
            val response = fetchCommunityText(client, searchUrl, timeoutMillis, headers = requestHeaders())
        ) {
            is CommunityFetchResult.Success -> parseImageInfo(response.body)
            is CommunityFetchResult.Failure -> emptyList()
        }
        val merged = (fromCategory + fromSearch)
            .distinctBy { it.pageId }
            .filter { track ->
                val score = ChineseQuerySupport.relevanceScore(query, track.name, track.artist, track.album)
                score > 0 || ChineseQuerySupport.hasCjk(track.name)
            }
            .sortedByDescending { item -> ChineseQuerySupport.relevanceScore(query, item.name, item.artist, item.album) }
            .take(limit.coerceIn(1, 50))
        return WikimediaCommonsSearchResult(merged)
    }

    /** 播放前按 pageid 重新取 imageinfo，避免把搜索时缓存的音频地址当作永久地址。 */
    suspend fun trackByPageId(pageId: String): WikimediaCommonsTrack? {
        if (pageId.isBlank()) return null
        val url = imageInfoUrl("pageids=${percentEncode(pageId)}")
        val body = when (
            val response = fetchCommunityText(client, url, timeoutMillis, headers = requestHeaders())
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> return null
        }
        val parsed = parseImageInfo(body)
        return parsed.firstOrNull { it.pageId == pageId } ?: parsed.firstOrNull()
    }

    /** 仅供测试与审计：解析 action=query&prop=imageinfo 响应。 */
    fun parseImageInfo(rawJson: String): List<WikimediaCommonsTrack> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val pages = root["query"]?.let { query ->
            (query as? JsonObject)?.get("pages") as? JsonObject
        } ?: return emptyList()
        return pages.values.mapNotNull { element ->
            val page = element as? JsonObject ?: return@mapNotNull null
            if (page.containsKey("missing")) return@mapNotNull null
            val pageId = page.text("pageid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = page.text("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val info = (page["imageinfo"] as? kotlinx.serialization.json.JsonArray)
                ?.firstOrNull() as? JsonObject ?: return@mapNotNull null
            val mime = info.text("mime")
            if (!mime.startsWith("audio/", ignoreCase = true)) return@mapNotNull null
            val audioUrl = info.text("url").takeIf { it.startsWith("https://upload.wikimedia.org/") }
                ?: return@mapNotNull null
            val ext = info["extmetadata"] as? JsonObject
            val licenseName = ext?.extValue("LicenseShortName")?.let(::stripHtmlTags).orEmpty()
            val licenseUrl = ext?.extValue("LicenseUrl")?.let(::stripHtmlTags).orEmpty()
            val artist = ext?.extValue("Artist")?.let(::stripHtmlTags).orEmpty()
            val name = title.removePrefix("File:").substringBeforeLast('.')
            WikimediaCommonsTrack(
                pageId = pageId,
                title = title,
                name = name,
                artist = artist.ifBlank { "Wikimedia Commons 上传者" },
                album = "Wikimedia Commons · Chinese traditional music",
                durationSeconds = info.text("duration").toDoubleOrNull()?.toInt()?.takeIf { it > 0 },
                audioUrl = audioUrl,
                pageUrl = info.text("descriptionurl").takeIf { it.isNotBlank() }
                    ?: "$baseUrl/wiki/${percentEncode(title.replace(' ', '_'))}",
                licenseUrl = licenseUrl.ifBlank { null },
                licenseName = licenseName.ifBlank { null },
            )
        }
    }

    private fun buildCategoryUrl(): String = imageInfoUrl(
        buildList {
            add("generator=categorymembers")
            add("gcmtitle=${percentEncode(CATEGORY)}")
            add("gcmnamespace=6")
            add("gcmlimit=50")
        }.joinToString("&"),
    )

    private fun buildSearchUrl(keyword: String): String {
        val terms = ChineseQuerySupport.expand(keyword).take(3)
        val search = terms.joinToString(" ") { "\"$it\"" }
        return imageInfoUrl(
            buildList {
                add("generator=search")
                add("gsrsearch=${percentEncode("$search filetype:audio")}")
                add("gsrnamespace=6")
                add("gsrlimit=20")
            }.joinToString("&"),
        )
    }

    private fun imageInfoUrl(extra: String): String =
        "$baseUrl/w/api.php?action=query&$extra&prop=imageinfo" +
            "&iiprop=url%7Cmime%7Csize%7Cextmetadata" +
            "&iiextmetadatafilter=LicenseShortName%7CLicenseUrl%7CArtist%7CUsageTerms" +
            "&format=json"

    /**
     * Wikimedia 要求客户端声明可识别的 User-Agent；Java 默认 UA 会被直接 403。
     * 该请求头只用于公开 API 读取，不包含任何凭据。
     */
    private fun requestHeaders(): Map<String, String> = mapOf("User-Agent" to USER_AGENT)

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    /** MediaWiki extmetadata 的值是 `{ "value": "...", "source": "..." }`，不是普通字符串。 */
    private fun JsonObject.extValue(key: String): String = (this[key] as? JsonObject)?.text("value").orEmpty()

    companion object {
        const val DEFAULT_BASE_URL = "https://commons.wikimedia.org"
        const val CATEGORY = "Category:Chinese traditional music"
        const val USER_AGENT = "FeelUOwn-K6.7-Commons-Catalog/1.0"
    }
}
