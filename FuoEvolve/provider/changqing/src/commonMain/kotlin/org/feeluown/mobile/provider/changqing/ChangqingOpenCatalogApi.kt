package org.feeluown.mobile.provider.changqing

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded

/**
 * 长青替代 Provider 的开放曲库 API 客户端。
 *
 * 接口来源：Jamendo API v3.0 `/tracks/`，公开文档与 CC 授权元数据见
 * https://developer.jamendo.com/v3.0/tracks 。本客户端独立实现解析与错误分类，
 * 不读取、不执行、不复制长青历史 JS 脚本中的任何接口或混淆字符串。
 *
 * 请求必须带调用方提供的 client_id；没有凭据时不发请求，也不返回假数据。
 */
class ChangqingOpenCatalogApi(
    private val client: HttpClient,
    private val clientIdProvider: suspend () -> String?,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 8_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /**
     * 按关键词搜索开放曲库。
     *
     * 只返回携带有效 `audio` 的曲目；无匹配是正常空结果，网络/HTTP 失败单独分类。
     */
    suspend fun search(keyword: String, limit: Int = 20): ChangqingCatalogSearchResult {
        val query = keyword.trim()
        val clientId = clientIdProvider()?.trim()
        if (query.isEmpty()) return ChangqingCatalogSearchResult(emptyList())
        if (clientId.isNullOrEmpty()) {
            return ChangqingCatalogSearchResult(
                emptyList(), failure = ChangqingCatalogFailure.MissingClientId,
            )
        }

        val url = buildString {
            append(baseUrl).append("/tracks/")
            append("?client_id=").append(encode(clientId))
            append("&format=json&limit=").append(limit.coerceIn(1, 50))
            append("&search=").append(encode(query))
            append("&audioformat=mp32&include=musicinfo&imagesize=400")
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
     * 重新取一次播放地址。
     *
     * 开放曲库的 `audio` 带时效，搜索结果不能直接作为长期播放地址使用。
     */
    suspend fun trackById(trackId: String): ChangqingCatalogTrack? {
        val clientId = clientIdProvider()?.trim()
        if (trackId.isBlank() || clientId.isNullOrEmpty()) return null
        val url = buildString {
            append(baseUrl).append("/tracks/")
            append("?client_id=").append(encode(clientId))
            append("&format=json&id=").append(encode(trackId))
            append("&audioformat=mp32")
        }
        return when (val response = fetch(url)) {
            is FetchResult.Success -> parseTracks(response.body).firstOrNull { it.id == trackId }
            is FetchResult.Failure -> null
        }
    }

    /** 仅供测试与审计使用：解析原始 JSON，不接触网络。 */
    fun parseSearch(rawText: String): ChangqingCatalogSearchResult {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull()
            ?: return ChangqingCatalogSearchResult(emptyList())
        val total = runCatching {
            (root["headers"] as? JsonObject)?.get("results_count")?.jsonPrimitive?.content?.toIntOrNull()
        }.getOrNull() ?: 0
        return ChangqingCatalogSearchResult(parseTracks(rawText), total)
    }

    private fun parseTracks(rawText: String): List<ChangqingCatalogTrack> {
        val root = runCatching { json.parseToJsonElement(rawText).jsonObject }.getOrNull() ?: return emptyList()
        val results = root["results"] as? JsonArray ?: return emptyList()
        return results.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = item.text("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val audio = item.text("audio").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            ChangqingCatalogTrack(
                id = id,
                name = item.text("name"),
                artist = item.text("artist_name"),
                album = item.text("album_name"),
                durationSeconds = item.text("duration").toIntOrNull(),
                audioUrl = audio,
                imageUrl = item.text("image"),
                shareUrl = item.text("shareurl"),
                licenseCcUrl = item.text("license_ccurl"),
            )
        }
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
        const val DEFAULT_BASE_URL = "https://api.jamendo.com/v3.0"
    }
}
