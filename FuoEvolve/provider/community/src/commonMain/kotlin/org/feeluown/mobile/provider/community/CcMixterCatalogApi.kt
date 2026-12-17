package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** ccMixter 曲目模型（K6.5 星澜替代来源）。 */
data class CcMixterTrack(
    val id: String,
    val name: String,
    val artist: String,
    val durationSeconds: Int?,
    val audioUrl: String,
    val pageUrl: String,
    val licenseUrl: String,
    val licenseName: String,
    val tags: List<String>,
) {
    /** 从 ccMixter 的 license_url 解析标准 CC 代码；自定义许可返回 null。 */
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseName)
}

data class CcMixterSearchResult(
    val tracks: List<CcMixterTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * ccMixter 公开查询 API 客户端。
 *
 * 接口：`https://ccmixter.org/api/query?f=json&search=...`，公开无鉴权，
 * 返回 CC 许可的混音与原创曲目。本客户端不读取、不执行任何社区脚本。
 */
class CcMixterCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 8_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    suspend fun search(keyword: String, limit: Int = 20): CcMixterSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return CcMixterSearchResult(emptyList())
        val url = buildString {
            append(baseUrl).append("?f=json")
            append("&search=").append(percentEncode(query))
            append("&limit=").append(limit.coerceIn(1, 50))
            append("&sort=rank")
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> parseSearch(response.body)
            is CommunityFetchResult.Failure -> CcMixterSearchResult(
                tracks = emptyList(),
                failure = response.kind,
            )
        }
    }

    suspend fun trackById(trackId: String): CcMixterTrack? {
        if (trackId.isBlank()) return null
        val url = buildString {
            append(baseUrl).append("?f=json")
            append("&ids=").append(percentEncode(trackId))
        }
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success ->
                parseTracks(response.body).firstOrNull { it.id == trackId }
            is CommunityFetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计：解析原始 JSON，不接触网络。 */
    fun parseSearch(rawText: String): CcMixterSearchResult {
        val parsed = runCatching { json.parseToJsonElement(rawText) }.getOrNull()
            ?: return CcMixterSearchResult(emptyList(), failure = CommunityFailure.Upstream)
        if (parsed !is JsonArray) return CcMixterSearchResult(emptyList())
        return CcMixterSearchResult(parseTracks(parsed))
    }

    private fun parseTracks(rawText: String): List<CcMixterTrack> {
        val parsed = runCatching { json.parseToJsonElement(rawText) }.getOrNull() ?: return emptyList()
        if (parsed !is JsonArray) return emptyList()
        return parseTracks(parsed)
    }

    private fun parseTracks(array: JsonArray): List<CcMixterTrack> = array.mapNotNull { element ->
        val item = element as? JsonObject ?: return@mapNotNull null
        val id = item.text("upload_id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val name = item.text("upload_name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val files = item["files"] as? JsonArray ?: JsonArray(emptyList())
        val mp3 = files.mapNotNull { it as? JsonObject }
            .firstOrNull { file ->
                val nick = file.text("file_nicname").lowercase()
                val mime = (file["file_format_info"] as? JsonObject)?.text("mime_type").orEmpty()
                val url = file.text("download_url")
                url.startsWith("http") && (nick == "mp3" || mime.contains("mpeg"))
            }
        val audioUrl = mp3?.text("download_url") ?: return@mapNotNull null
        val duration = (mp3["file_format_info"] as? JsonObject)?.text("ps")?.let(::parseClockDuration)
        CcMixterTrack(
            id = id,
            name = name,
            artist = item.text("user_name"),
            durationSeconds = duration,
            audioUrl = audioUrl,
            pageUrl = item.text("file_page_url"),
            licenseUrl = item.text("license_url"),
            licenseName = item.text("license_name"),
            tags = item.text("upload_tags").split(',').map { it.trim() }.filter { it.isNotBlank() },
        )
    }

    private fun JsonObject.text(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.content.orEmpty() }.getOrDefault("")

    private fun JsonObject.boolean(key: String, default: Boolean): Boolean =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: default

    companion object {
        const val DEFAULT_BASE_URL = "https://ccmixter.org/api/query"

        /** ccMixter 音频文件要求带站内 Referer，否则返回 403；播放时必须透传该请求头。 */
        const val AUDIO_REFERER = "https://ccmixter.org/"
    }
}
