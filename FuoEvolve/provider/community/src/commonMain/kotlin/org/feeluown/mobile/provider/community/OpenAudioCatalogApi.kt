package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** open.audio（Funkwhale 公共实例）曲目模型（K6.5 元力菌替代来源）。 */
data class OpenAudioTrack(
    val id: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int?,
    val listenUrl: String,
    val coverUrl: String,
    val license: String,
    val category: String,
    val isPlayable: Boolean,
) {
    /** 从 open.audio 的 license 代码（如 cc-by-4.0 / cc0-1.0）解析标准 CC 许可。 */
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(null, license)
}

data class OpenAudioSearchResult(
    val tracks: List<OpenAudioTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * open.audio 公开 API v2 客户端。
 *
 * 接口：`https://open.audio/api/v2/tracks/?q=...`，公开无鉴权，曲库以 CC 许可的
 * 社区音乐与播客为主；这里只保留 `content_category=music` 且可播放的曲目。
 * 本客户端不读取、不执行任何社区脚本。
 */
class OpenAudioCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 8_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    suspend fun search(keyword: String, limit: Int = 20): OpenAudioSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return OpenAudioSearchResult(emptyList())
        val url = buildString {
            append(baseUrl).append("/tracks/")
            append("?q=").append(percentEncode(query))
            append("&page_size=").append(limit.coerceIn(1, 50))
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> parseSearch(response.body)
            is CommunityFetchResult.Failure -> OpenAudioSearchResult(
                tracks = emptyList(),
                failure = response.kind,
            )
        }
    }

    suspend fun trackById(trackId: String): OpenAudioTrack? {
        if (trackId.isBlank()) return null
        val url = buildString {
            append(baseUrl).append("/tracks/").append(percentEncode(trackId)).append("/")
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> parseTrackObject(response.body)
            is CommunityFetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计：解析搜索原始 JSON，不接触网络。 */
    fun parseSearch(rawText: String): OpenAudioSearchResult {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull()
            ?: return OpenAudioSearchResult(emptyList(), failure = CommunityFailure.Upstream)
        val results = root["results"] as? JsonArray
            ?: return OpenAudioSearchResult(emptyList())
        val tracks = results.mapNotNull { element ->
            (element as? JsonObject)?.let(::toTrack)
        }
        return OpenAudioSearchResult(tracks)
    }

    /** 仅供测试与审计：解析单曲详情原始 JSON，不接触网络。 */
    fun parseTrack(rawText: String): OpenAudioTrack? = parseTrackObject(rawText)

    private fun parseTrackObject(rawText: String): OpenAudioTrack? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        return toTrack(root)
    }

    private fun toTrack(item: JsonObject): OpenAudioTrack? {
        val id = item.text("id").takeIf { it.isNotBlank() } ?: return null
        val title = item.text("title").takeIf { it.isNotBlank() } ?: return null
        val category = item.text("content_category")
        if (category.isNotBlank() && !category.equals("music", ignoreCase = true)) return null
        val playable = item.boolean("is_playable", default = true)
        if (!playable) return null
        val upload = (item["uploads"] as? JsonArray)?.firstOrNull() as? JsonObject
        // 优先使用曲目级 listen_url：实测 upload 级 `?upload=...` 地址会返回 500，
        // 曲目级 `/api/v2/listen/<uuid>/` 可正常 302 到音频并支持 Range。
        val rawListen = item.text("listen_url").takeIf { it.isNotBlank() }
            ?: upload?.text("listen_url")?.substringBefore('?').orEmpty()
        if (rawListen.isBlank()) return null
        val listenUrl = when {
            rawListen.startsWith("http://") || rawListen.startsWith("https://") -> rawListen
            rawListen.startsWith("/") -> SITE_BASE_URL + rawListen
            else -> return null
        }
        val artist = (item["artist_credit"] as? JsonArray)
            ?.mapNotNull { credit ->
                val obj = credit as? JsonObject ?: return@mapNotNull null
                obj.text("credit").takeIf { it.isNotBlank() }
                    ?: (obj["artist"] as? JsonObject)?.text("name").orEmpty()
            }
            ?.filter { it.isNotBlank() }
            ?.joinToString(", ")
            .orEmpty()
        val album = (item["album"] as? JsonObject)?.text("title").orEmpty()
        val cover = (item["cover"] as? JsonObject)?.get("urls") as? JsonObject
        val coverUrl = cover?.text("medium_square_crop")?.takeIf { it.startsWith("http") }
            ?: cover?.text("original")?.takeIf { it.startsWith("http") }
            ?: ""
        return OpenAudioTrack(
            id = id,
            name = title,
            artist = artist,
            album = album,
            durationSeconds = upload?.text("duration")?.toIntOrNull(),
            listenUrl = listenUrl,
            coverUrl = coverUrl,
            license = item.text("license"),
            category = category,
            isPlayable = playable,
        )
    }

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        // JSON null 必须按缺失处理，不能把 "null" 当成许可代码或标题。
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    private fun JsonObject.boolean(key: String, default: Boolean): Boolean =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: default

    companion object {
        const val DEFAULT_BASE_URL = "https://open.audio/api/v2"
        const val SITE_BASE_URL = "https://open.audio"
    }
}
