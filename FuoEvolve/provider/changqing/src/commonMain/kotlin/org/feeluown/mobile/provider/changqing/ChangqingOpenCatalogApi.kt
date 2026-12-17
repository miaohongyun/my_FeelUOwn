package org.feeluown.mobile.provider.changqing

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded

/**
 * 长青替代 Provider 的 Audius 公开 API 客户端（K6.5）。
 *
 * 接口来源：Audius 公开 API v1（`https://api.audius.co/v1`），只需公开的 `app_name`
 * 标识，不涉及任何账号、会员、付费或第三方脚本内嵌凭据。本客户端独立实现解析与错误分类，
 * 不读取、不执行、不复制长青历史 JS 脚本中的任何接口或混淆字符串。
 *
 * 流地址说明：`/tracks/{id}/stream` 会经 302/307 跳转到带时效签名的 CDN 地址；
 * 播放前必须重新调用详情接口并重新生成流地址，不能复用搜索结果里的旧签名。
 */
class ChangqingOpenCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val appName: String = DEFAULT_APP_NAME,
    private val timeoutMillis: Long = 8_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /**
     * 按关键词搜索 Audius 曲库。
     *
     * 只返回可播放且可用的曲目；无匹配是正常空结果，网络/HTTP 失败单独分类。
     */
    suspend fun search(keyword: String, limit: Int = 20): ChangqingCatalogSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return ChangqingCatalogSearchResult(emptyList())
        val url = buildString {
            append(baseUrl).append("/tracks/search")
            append("?query=").append(encode(query))
            append("&app_name=").append(encode(appName))
            append("&limit=").append(limit.coerceIn(1, 50))
        }
        return when (val response = fetch(url)) {
            is FetchResult.Success -> parseSearch(response.body)
            is FetchResult.Failure -> ChangqingCatalogSearchResult(
                tracks = emptyList(),
                failure = when (response.kind) {
                    ChangqingCatalogFailure.Network -> ChangqingCatalogFailure.Network
                    else -> ChangqingCatalogFailure.Upstream
                },
            )
        }
    }

    /**
     * 重新取一次曲目详情并生成新的流地址。
     *
     * 返回 null 表示曲目不存在、不可播放或请求失败，调用方不得伪造地址。
     */
    suspend fun trackById(trackId: String): ChangqingCatalogTrack? {
        if (trackId.isBlank()) return null
        val url = buildString {
            append(baseUrl).append("/tracks/").append(encode(trackId))
            append("?app_name=").append(encode(appName))
        }
        return when (val response = fetch(url)) {
            is FetchResult.Success -> parseTrack(response.body)?.takeIf { it.id == trackId }
            is FetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计使用：解析搜索原始 JSON，不接触网络。 */
    fun parseSearch(rawText: String): ChangqingCatalogSearchResult {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull()
            ?: return ChangqingCatalogSearchResult(emptyList(), failure = ChangqingCatalogFailure.Upstream)
        val data = root["data"] ?: return ChangqingCatalogSearchResult(emptyList())
        val items = when (data) {
            is JsonArray -> data.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(data)
            else -> emptyList()
        }
        val tracks = items.mapNotNull { parseTrackObject(it) }
        return ChangqingCatalogSearchResult(tracks = tracks, totalCount = tracks.size)
    }

    /** 仅供测试与审计使用：解析单曲详情原始 JSON，不接触网络。 */
    fun parseTrack(rawText: String): ChangqingCatalogTrack? {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return null
        val data = root["data"] ?: return null
        val item = when (data) {
            is JsonObject -> data
            is JsonArray -> data.firstOrNull() as? JsonObject
            else -> null
        } ?: return null
        return parseTrackObject(item)
    }

    private fun parseTrackObject(item: JsonObject): ChangqingCatalogTrack? {
        val id = item.text("id").takeIf { it.isNotBlank() } ?: return null
        val title = item.text("title").takeIf { it.isNotBlank() } ?: return null
        val streamable = item.boolean("is_streamable", default = true)
        val available = item.boolean("is_available", default = true)
        if (!streamable || !available) return null
        val artwork = item["artwork"] as? JsonObject
        val artworkUrl = artwork?.text("480x480")?.takeIf { it.isNotBlank() }
            ?: artwork?.text("150x150").orEmpty()
        val permalink = item.text("permalink")
        val shareUrl = when {
            permalink.startsWith("http") -> permalink
            permalink.startsWith("/") -> "https://audius.co$permalink"
            else -> ""
        }
        val streamUrl = buildString {
            append(baseUrl).append("/tracks/").append(encode(id))
            append("/stream?app_name=").append(encode(appName))
        }
        return ChangqingCatalogTrack(
            id = id,
            name = title,
            artist = item.objectOrNull("user")?.text("name")?.takeIf { it.isNotBlank() }.orEmpty(),
            durationSeconds = item.text("duration").toIntOrNull(),
            artworkUrl = artworkUrl,
            shareUrl = shareUrl,
            isStreamable = streamable,
            streamUrl = streamUrl,
            license = item.text("license"),
        )
    }

    private sealed interface FetchResult {
        data class Success(val body: String) : FetchResult
        data class Failure(val kind: ChangqingCatalogFailure) : FetchResult
    }

    /**
     * 在真实调度器上计时，避免测试虚拟时间导致“请求未发出即超时”的假象。
     */
    private suspend fun fetch(url: String): FetchResult = withContext(Dispatchers.Default) {
        val result = withTimeoutOrNull(timeoutMillis) {
            try {
                val response = client.get(url)
                if (response.status.value !in 200..299) {
                    FetchResult.Failure(ChangqingCatalogFailure.Upstream)
                } else {
                    when (val bounded = readProviderBodyBounded(response)) {
                        is BoundedBodyRead.Ok -> FetchResult.Success(bounded.text)
                        is BoundedBodyRead.TooLarge -> FetchResult.Failure(ChangqingCatalogFailure.Upstream)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FetchResult.Failure(ChangqingCatalogFailure.Network)
            }
        }
        result ?: FetchResult.Failure(ChangqingCatalogFailure.Network)
    }

    private fun JsonObject.text(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.content.orEmpty() }.getOrDefault("")

    private fun JsonObject.boolean(key: String, default: Boolean): Boolean =
        runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: default

    private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

    /** 只编码参数值；不允许调用方注入额外查询参数。 */
    private fun encode(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xff
            if (code in 0x30..0x39 || code in 0x41..0x5a || code in 0x61..0x7a ||
                code == 0x2d || code == 0x2e
            ) {
                append(code.toChar())
            } else {
                append('%')
                append("0123456789ABCDEF"[code ushr 4])
                append("0123456789ABCDEF"[code and 15])
            }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.audius.co/v1"
        const val DEFAULT_APP_NAME = "feeluown"
    }
}
