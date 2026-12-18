package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Openverse 音频聚合结果；保留原始来源身份，绝不伪装成 Fish-Music 历史曲库。 */
data class OpenverseAudioTrack(
    val id: String,
    val name: String,
    val creator: String,
    val licenseCode: String,
    val licenseUrl: String?,
    val audioUrl: String,
    val pageUrl: String?,
    val source: String,
    val durationSeconds: Int?,
) {
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseCode)

    val isPublicDomain: Boolean
        get() = licenseCode.equals("cc0", ignoreCase = true) ||
            licenseCode.equals("pdm", ignoreCase = true) ||
            licenseUrl?.contains("publicdomain", ignoreCase = true) == true
}

data class OpenverseAudioSearchResult(
    val tracks: List<OpenverseAudioTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Openverse 公开音频搜索 API 客户端（K6.7）。
 *
 * Openverse 是开放许可媒体聚合检索服务，本客户端只读取 `/v1/audio` 的公开 JSON，
 * 不读取登录、会员、DRM 或历史 BLOCKED 脚本。聚合结果保留 `source` 字段，
 * 后续去重时不能把 Wikimedia Commons 结果再次包装成另一个独立曲库。
 */
class OpenverseAudioCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 12_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 搜索开放许可音频，只保留有明确许可和 http(s) 音频地址的结果。 */
    suspend fun search(keyword: String, limit: Int = 20): OpenverseAudioSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return OpenverseAudioSearchResult(emptyList())
        val url = "$baseUrl/v1/audio/?q=${percentEncode(query)}&license=${percentEncode(LICENSES)}" +
            "&page_size=${limit.coerceIn(1, 50)}"
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success ->
                OpenverseAudioSearchResult(parseSearch(response.body).take(limit.coerceIn(1, 50)))

            is CommunityFetchResult.Failure -> OpenverseAudioSearchResult(emptyList(), response.kind)
        }
    }

    /** 播放前重取单条结果，避免搜索页缓存的音频地址过期。 */
    suspend fun trackById(id: String): OpenverseAudioTrack? {
        if (id.isBlank()) return null
        val url = "$baseUrl/v1/audio/${percentEncode(id)}/"
        return when (val response = fetchCommunityText(client, url, timeoutMillis)) {
            is CommunityFetchResult.Success -> parseTrack(response.body)
            is CommunityFetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计：解析 Openverse 搜索响应。 */
    fun parseSearch(rawJson: String): List<OpenverseAudioTrack> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return results.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            parseTrackObject(obj)
        }
    }

    /** 仅供测试与审计：解析 Openverse 单条结果响应。 */
    fun parseTrack(rawJson: String): OpenverseAudioTrack? {
        val obj = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return null
        return parseTrackObject(obj)
    }

    private fun parseTrackObject(obj: JsonObject): OpenverseAudioTrack? {
        val id = obj.text("id").takeIf { it.isNotBlank() } ?: return null
        val url = obj.text("url").takeIf { it.startsWith("https://") || it.startsWith("http://") }
            ?: return null
        val license = obj.text("license").takeIf { it.isNotBlank() } ?: return null
        return OpenverseAudioTrack(
            id = id,
            name = obj.text("title").ifBlank { "Openverse Audio $id" },
            creator = obj.text("creator").ifBlank { "Openverse 上传者" },
            licenseCode = license,
            licenseUrl = obj.text("license_url").ifBlank { null },
            audioUrl = url,
            pageUrl = obj.text("foreign_landing_url").ifBlank { null },
            source = obj.text("source").ifBlank { "openverse" },
            durationSeconds = obj.text("duration").toLongOrNull()?.div(1000L)?.toInt()?.takeIf { it > 0 },
        )
    }

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openverse.org"
        const val LICENSES = "cc0,pdm,by,by-sa"
    }
}
