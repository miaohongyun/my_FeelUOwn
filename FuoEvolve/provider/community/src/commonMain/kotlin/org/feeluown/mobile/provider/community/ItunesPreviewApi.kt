package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Apple iTunes Search API 返回的试听曲目模型（K6.5 念心部分替代来源）。 */
data class ItunesPreviewTrack(
    val id: String,
    val name: String,
    val artist: String,
    val album: String,
    val previewUrl: String,
    val pageUrl: String,
    val artworkUrl: String,
    val fullDurationMillis: Long?,
)

data class ItunesPreviewSearchResult(
    val tracks: List<ItunesPreviewTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Apple iTunes Search API 客户端（仅使用公开的 30 秒官方试听片段）。
 *
 * 接口：`https://itunes.apple.com/search` 与 `/lookup`，公开无鉴权。
 * 该来源只提供约 30 秒的官方预览，不提供完整曲目，也不提供下载；
 * 因此对应 Provider 明确标记为 preview-only，不计入完整播放验收。
 */
class ItunesPreviewApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 8_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    suspend fun search(keyword: String, limit: Int = 20): ItunesPreviewSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return ItunesPreviewSearchResult(emptyList())
        val url = buildString {
            append(baseUrl).append("/search?term=").append(percentEncode(query))
            append("&media=music&entity=song")
            append("&limit=").append(limit.coerceIn(1, 50))
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> parse(response.body)
            is CommunityFetchResult.Failure -> ItunesPreviewSearchResult(
                tracks = emptyList(),
                failure = response.kind,
            )
        }
    }

    suspend fun trackById(trackId: String): ItunesPreviewTrack? {
        if (trackId.isBlank()) return null
        val url = buildString {
            append(baseUrl).append("/lookup?id=").append(percentEncode(trackId))
            append("&entity=song")
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success ->
                parse(response.body).tracks.firstOrNull { it.id == trackId }
            is CommunityFetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计：解析原始 JSON，不接触网络。 */
    fun parseSearch(rawText: String): ItunesPreviewSearchResult = parse(rawText)

    /** 仅供测试与审计：解析 lookup 原始 JSON，不接触网络。 */
    fun parseLookup(rawText: String): ItunesPreviewTrack? =
        parse(rawText).tracks.firstOrNull()

    private fun parse(rawText: String): ItunesPreviewSearchResult {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull()
            ?: return ItunesPreviewSearchResult(emptyList(), failure = CommunityFailure.Upstream)
        val results = root["results"] as? JsonArray ?: return ItunesPreviewSearchResult(emptyList())
        val tracks = results.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            if (!item.text("kind").equals("song", ignoreCase = true)) return@mapNotNull null
            val id = item.text("trackId").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = item.text("trackName").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val previewUrl = item.text("previewUrl").takeIf { it.startsWith("http") }
                ?: return@mapNotNull null
            ItunesPreviewTrack(
                id = id,
                name = name,
                artist = item.text("artistName"),
                album = item.text("collectionName"),
                previewUrl = previewUrl,
                pageUrl = item.text("trackViewUrl"),
                artworkUrl = item.text("artworkUrl100"),
                fullDurationMillis = item.text("trackTimeMillis").toLongOrNull(),
            )
        }
        return ItunesPreviewSearchResult(tracks)
    }

    private fun JsonObject.text(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.content.orEmpty() }.getOrDefault("")

    companion object {
        const val DEFAULT_BASE_URL = "https://itunes.apple.com"
    }
}
