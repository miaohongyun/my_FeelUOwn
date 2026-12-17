package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Scott Buckley 开放音乐库曲目模型（K6.6：念心目标完整曲目替代来源）。 */
data class ScottBuckleyTrack(
    val id: String,
    val name: String,
    val artist: String,
    val description: String,
    val audioUrl: String,
    val pageUrl: String,
    val licenseUrl: String?,
    val licenseName: String?,
) {
    /** Scott Buckley 音乐库逐曲标注 CC BY 4.0；解析失败返回 null。 */
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseName)
}

data class ScottBuckleySearchResult(
    val tracks: List<ScottBuckleyTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Scott Buckley Creative Commons Music Library 的 WordPress 公开 REST 客户端（K6.6）。
 *
 * 接口：`https://www.scottbuckley.com.au/library/wp-json/wp/v2/posts`
 * （公开只读，无鉴权）。每篇曲目文章正文包含完整 MP3 下载链接与 CC BY 4.0 许可链接。
 * 不调用私有接口、不执行页面脚本、不使用登录或付费能力。
 */
class ScottBuckleyCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 10_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 按关键词搜索曲目文章；空关键词不发请求。 */
    suspend fun search(keyword: String, limit: Int = 10): ScottBuckleySearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return ScottBuckleySearchResult(emptyList())
        val url = buildString {
            append(baseUrl).append("/posts?search=").append(percentEncode(query))
            append("&per_page=").append(limit.coerceIn(1, 20))
            append("&_fields=id,link,title,content")
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> ScottBuckleySearchResult(parseSearch(response.body))
            is CommunityFetchResult.Failure -> ScottBuckleySearchResult(emptyList(), response.kind)
        }
    }

    /** 按文章 id 重新取详情与最新 MP3 链接；id 必须是数字。 */
    suspend fun trackById(trackId: String): ScottBuckleyTrack? {
        val safeId = trackId.trim().takeIf { it.matches(Regex("""\d{1,12}""")) } ?: return null
        val url = "$baseUrl/posts/$safeId?_fields=id,link,title,content"
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> parsePost(response.body)
            is CommunityFetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计：解析搜索返回的 JSON 数组，不接触网络。 */
    fun parseSearch(rawText: String): List<ScottBuckleyTrack> {
        val parsed = runCatching { json.parseToJsonElement(rawText) }.getOrNull() ?: return emptyList()
        if (parsed !is JsonArray) return emptyList()
        return parsed.mapNotNull { (it as? JsonObject)?.let(::parsePostObject) }
    }

    /** 仅供测试与审计：解析单篇文章 JSON（兼容对象或单元素数组），不接触网络。 */
    fun parsePost(rawText: String): ScottBuckleyTrack? {
        val parsed = runCatching { json.parseToJsonElement(rawText) }.getOrNull() ?: return null
        val obj = when (parsed) {
            is JsonObject -> parsed
            is JsonArray -> parsed.firstOrNull() as? JsonObject
            else -> null
        } ?: return null
        return parsePostObject(obj)
    }

    private fun parsePostObject(obj: JsonObject): ScottBuckleyTrack? {
        val id = obj.text("id").takeIf { it.isNotBlank() } ?: return null
        val titleObject = obj["title"] as? JsonObject
        val titleHtml = titleObject?.text("rendered") ?: return null
        val name = stripHtmlTags(titleHtml).takeIf { it.isNotBlank() } ?: return null
        val pageUrl = obj.text("link").takeIf { it.startsWith("https://www.scottbuckley.com.au/") }
            ?: return null
        val content = (obj["content"] as? JsonObject)?.text("rendered").orEmpty()
        val decodedContent = decodeHtmlEntities(content)
        val audioUrl = AUDIO_URL_REGEX.find(decodedContent)?.value?.takeIf(::isAllowedAudioUrl)
            ?: return null
        val licenseUrl = LICENSE_URL_REGEX.find(decodedContent)?.value
            ?.replaceFirst("http://", "https://")
        val description = stripHtmlTags(content)
            .replace(Regex("""Download MP3.*$"""), "")
            .trim()
            .take(240)
        return ScottBuckleyTrack(
            id = id,
            name = name,
            artist = ARTIST_NAME,
            description = description,
            audioUrl = audioUrl,
            pageUrl = pageUrl,
            licenseUrl = licenseUrl,
            licenseName = licenseUrl?.let { parseStandardCcLicense(it)?.let { cc -> ccLicenseDisplayName(cc.code) } },
        )
    }

    private fun isAllowedAudioUrl(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val host = url.removePrefix("https://").substringBefore('/').lowercase()
        return host == "www.scottbuckley.com.au" || host == "scottbuckley.com.au"
    }

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://www.scottbuckley.com.au/library/wp-json/wp/v2"
        const val ARTIST_NAME = "Scott Buckley"

        private val AUDIO_URL_REGEX = Regex("""https?://[^\s"'<>]+\.mp3""", RegexOption.IGNORE_CASE)
        private val LICENSE_URL_REGEX = Regex(
            """https?://creativecommons\.org/licenses/[a-z-]+/\d\.\d""",
            RegexOption.IGNORE_CASE,
        )
    }
}
