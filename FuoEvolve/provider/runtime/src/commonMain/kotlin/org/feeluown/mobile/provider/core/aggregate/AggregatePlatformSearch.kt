package org.feeluown.mobile.provider.core.aggregate

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded

/**
 * K6.19 平台公开搜索客户端（任务 E2 搜索与播放解析分开评价）。
 *
 * 只访问已验证可返回真实 JSON 的四平台公开搜索接口；咪咕搜索接口实测返回 HTML 非 JSON，
 * 明确不作为搜索来源，避免把解析失败写成"曲库为空"。所有出站走 HTTPS + host 白名单 +
 * 有界读取 + JSON 深度上限，不与会员/付费/登录态交互。
 */
class AggregatePlatformSearch(
    private val client: HttpClient,
    private val config: AggregateSchedulerConfig = AggregateSchedulerConfig(),
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {
    data class PlatformSearchOutcome(
        val platform: AggregatePlatform,
        val hits: List<AggregateSongHit>,
        val failureKind: AggregateFailureKind? = null,
        val reason: String? = null,
    )

    /**
     * K6.25-B：并发搜索多个平台，单平台失败独立记录，不影响其它平台。
     * 每个平台独立 3.2s 超时（与外层 6s 超时协调，消除 4.5s < 5.5s 的倒挂），
     * 结果按平台输入顺序返回。
     */
    suspend fun search(
        keyword: String,
        platforms: List<AggregatePlatform> = DEFAULT_SEARCH_PLATFORMS,
        limit: Int = 20,
    ): List<PlatformSearchOutcome> {
        val byPlatform = LinkedHashMap<AggregatePlatform, PlatformSearchOutcome>()
        searchProgressively(keyword, platforms, limit).collect { byPlatform[it.platform] = it }
        return platforms.mapNotNull { byPlatform[it] }
    }

    /**
     * K6.25-B：渐进式平台搜索——每个平台完成即 emit 一个结果，不等最慢平台；
     * 供上层先到先合并/上屏，同时保留平台失败隔离与有界超时。
     */
    fun searchProgressively(
        keyword: String,
        platforms: List<AggregatePlatform> = DEFAULT_SEARCH_PLATFORMS,
        limit: Int = 20,
    ): Flow<PlatformSearchOutcome> = channelFlow {
        platforms.forEach { platform ->
            launch {
                val outcome = try {
                    searchPlatform(keyword, platform, limit)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    PlatformSearchOutcome(
                        platform = platform,
                        hits = emptyList(),
                        failureKind = AggregateFailureKind.Network,
                        reason = AggregateUrlPolicy.redact(error.message.orEmpty()).take(160),
                    )
                }
                send(outcome)
            }
        }
    }

    private suspend fun searchPlatform(
        keyword: String,
        platform: AggregatePlatform,
        limit: Int,
    ): PlatformSearchOutcome {
        val query = keyword.trim()
        if (query.isEmpty()) return PlatformSearchOutcome(platform, emptyList())
        val url = buildUrl(platform, query, limit.coerceIn(1, 50))
        val rejection = AggregateUrlPolicy.apiRejectionReasonWithDns(url, allowedHosts(platform))
        if (rejection != null) {
            return PlatformSearchOutcome(platform, emptyList(), AggregateFailureKind.RejectedByPolicy, rejection)
        }
        val body = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            // K6.29-D-2.2：c.y.qq.com 的 client_search_cp 现已退化（响应 5s+ 后 500 空包，3.2s 预算必截断），
            // 同域 search_for_qq_cp 需带 Referer: https://y.qq.com/ 才不返回「禁止跨域访问」，返回结构一致。
            val read = readProviderBodyBounded(
                client.get(url) {
                    if (platform == AggregatePlatform.QQMusic) {
                        header(HttpHeaders.Referrer, "https://y.qq.com/")
                    }
                },
                config.maxResponseBytes,
            )
            when (read) {
                is BoundedBodyRead.Ok -> read.text
                is BoundedBodyRead.TooLarge -> null
            }
        } ?: return PlatformSearchOutcome(
            platform,
            emptyList(),
            AggregateFailureKind.EmptyResult,
            "搜索响应超时或超过大小上限",
        )
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull()
            ?: return PlatformSearchOutcome(
                platform,
                emptyList(),
                AggregateFailureKind.ParseError,
                "搜索响应非 JSON（可能接口失效或返回风控页）",
            )
        if (exceedsDepth(root, config.maxJsonDepth)) {
            return PlatformSearchOutcome(
                platform,
                emptyList(),
                AggregateFailureKind.RejectedByPolicy,
                "搜索响应 JSON 深度超过上限",
            )
        }
        val hits = parseHits(platform, root as? JsonObject ?: return PlatformSearchOutcome(
            platform, emptyList(), AggregateFailureKind.ParseError, "搜索响应根节点不是对象",
        )).take(limit)
        return PlatformSearchOutcome(platform, hits)
    }

    private fun buildUrl(platform: AggregatePlatform, query: String, limit: Int): String = when (platform) {
        AggregatePlatform.Netease ->
            "https://music.163.com/api/search/get?s=${encode(query)}&type=1&offset=0&limit=$limit"
        AggregatePlatform.QQMusic ->
            "https://c.y.qq.com/soso/fcgi-bin/search_for_qq_cp?w=${encode(query)}&format=json&p=1&n=$limit"
        AggregatePlatform.Kuwo ->
            "https://search.kuwo.cn/r.s?all=${encode(query)}&client=kt&uid=794762570" +
                "&ver=kwplayer_ar_9.2.2.1&vipver=1&show_copyright_off=1&newver=1&ft=music" +
                "&cluster=0&strategy=2012&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1" +
                "&rn=$limit&pn=0"
        AggregatePlatform.Kugou ->
            "https://songsearch.kugou.com/song_search_v2?keyword=${encode(query)}" +
                "&page=1&pagesize=$limit&platform=WebFilter&userid=-1&clientver=2000" +
                "&iscorrection=1&privilege_filter=0&filter=10"
        AggregatePlatform.Migu, AggregatePlatform.Qishui -> ""
    }

    private fun allowedHosts(platform: AggregatePlatform): Set<String> = when (platform) {
        AggregatePlatform.Netease -> setOf("music.163.com")
        AggregatePlatform.QQMusic -> setOf("c.y.qq.com")
        AggregatePlatform.Kuwo -> setOf("search.kuwo.cn")
        AggregatePlatform.Kugou -> setOf("songsearch.kugou.com")
        AggregatePlatform.Migu, AggregatePlatform.Qishui -> emptySet()
    }

    private fun parseHits(platform: AggregatePlatform, root: JsonObject): List<AggregateSongHit> = when (platform) {
        AggregatePlatform.Netease -> root.obj("result")?.array("songs").orEmpty().mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val id = item.text("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.text("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            AggregateSongHit(
                platform = platform,
                songId = id,
                title = unescape(title),
                artist = unescape(item["artists"]?.jsonArray?.joinToString(",") { (it as? JsonObject)?.text("name").orEmpty() }.orEmpty()),
                album = unescape(item.obj("album")?.text("name").orEmpty()),
                durationMs = item.text("duration").toLongOrNull()?.takeIf { it > 0 },
                coverUrl = item.obj("album")?.text("picUrl")?.takeIf { it.startsWith("https://") },
            )
        }
        AggregatePlatform.QQMusic -> root.obj("data")?.obj("song")?.array("list").orEmpty().mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val mid = item.text("songmid").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.text("songname").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            AggregateSongHit(
                platform = platform,
                songId = mid,
                title = unescape(title),
                artist = unescape(item["singer"]?.jsonArray?.joinToString(",") { (it as? JsonObject)?.text("name").orEmpty() }.orEmpty()),
                album = unescape(item.text("albumname")),
                durationMs = item.text("interval").toLongOrNull()?.times(1000),
                coverUrl = "https://y.qq.com/music/photo_new/T002R300x300M000${item.text("albummid")}.jpg",
            )
        }
        AggregatePlatform.Kuwo -> root.array("abslist").mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val id = item.text("MUSICRID").substringAfterLast('_').takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val title = item.text("SONGNAME").ifBlank { item.text("NAME") }.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            AggregateSongHit(
                platform = platform,
                songId = id,
                title = unescape(title),
                artist = unescape(item.text("ARTIST").ifBlank { item.text("FARTIST") }),
                album = unescape(item.text("ALBUM")),
                durationMs = item.text("DURATION").toLongOrNull()?.times(1000),
            )
        }
        AggregatePlatform.Kugou -> root.obj("data")?.array("lists").orEmpty().mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val hash = item.text("FileHash").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val title = item.text("SongName").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            AggregateSongHit(
                platform = platform,
                songId = hash,
                title = unescape(title),
                artist = unescape(item.text("SingerName")),
                album = unescape(item.text("AlbumName")),
                durationMs = item.text("Duration").toLongOrNull()?.times(1000),
                coverUrl = item.text("Image").takeIf { it.startsWith("https://") },
            )
        }
        AggregatePlatform.Migu, AggregatePlatform.Qishui -> emptyList()
    }

    private fun exceedsDepth(element: JsonElement, maxDepth: Int, depth: Int = 1): Boolean {
        if (depth > maxDepth) return true
        return when (element) {
            is JsonObject -> element.values.any { exceedsDepth(it, maxDepth, depth + 1) }
            is JsonArray -> element.any { exceedsDepth(it, maxDepth, depth + 1) }
            else -> false
        }
    }

    private fun JsonObject.text(key: String): String =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull().orEmpty()

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())

    private fun unescape(value: String): String = value
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .trim()

    private fun encode(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val code = byte.toInt() and 0xff
            if (code in 0x30..0x39 || code in 0x41..0x5a || code in 0x61..0x7a || code in setOf(45, 46, 95, 126)) {
                append(code.toChar())
            } else {
                append('%')
                append("0123456789ABCDEF"[code ushr 4])
                append("0123456789ABCDEF"[code and 15])
            }
        }
    }

    companion object {
        val DEFAULT_SEARCH_PLATFORMS = listOf(
            AggregatePlatform.Netease,
            AggregatePlatform.QQMusic,
            AggregatePlatform.Kuwo,
            AggregatePlatform.Kugou,
        )
        // K6.24-C：单平台搜索超时从 8s 收紧到 5.5s，四平台并发取先返回者合并，
        // 空结果或超时的平台不阻塞其余平台（每平台独立 try/withTimeoutOrNull）。
        const val SEARCH_TIMEOUT_MS = 3_200L
    }
}
