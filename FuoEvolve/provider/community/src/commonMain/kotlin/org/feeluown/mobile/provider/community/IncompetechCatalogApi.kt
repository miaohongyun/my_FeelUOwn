package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Incompetech 公开曲目目录中的一首作品（K6.7）。 */
data class IncompetechPiece(
    val title: String,
    val fileName: String,
    val durationSeconds: Int?,
    val instruments: String,
    val genre: String,
    val bpm: String,
    val description: String,
    val feel: String,
    val uploaded: String,
    val isrc: String,
) {
    /** 官方静态音频地址；文件名按段编码，支持空格与特殊字符。 */
    val audioUrl: String
        get() = "$AUDIO_BASE_URL/${percentEncode(fileName)}"

    /** 作品目录页；曲目级许可来自站点 FAQ，不在 pieces.json 中。 */
    val pageUrl: String
        get() = "$SITE_BASE_URL/music.html"

    companion object {
        const val SITE_BASE_URL = "https://incompetech.com/music/royalty-free"
        const val AUDIO_BASE_URL = "$SITE_BASE_URL/mp3-royaltyfree"
        const val CATALOG_URL = "$SITE_BASE_URL/pieces.json"
        /** pieces.json 实测约 881 KiB，是固定公开目录文件，单独给 2 MiB 上限而不是放宽全局 512 KiB。 */
        const val CATALOG_MAX_BYTES = 2 * 1024 * 1024
    }
}

data class IncompetechSearchResult(
    val tracks: List<IncompetechPiece>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Incompetech（Kevin MacLeod）公开曲目目录客户端（K6.7）。
 *
 * - 只读取 `pieces.json` 公开静态目录，不读取登录、会员、DRM 或历史 BLOCKED 脚本；
 * - 曲目许可来自站点 FAQ 明示的 CC BY 4.0，逐曲只使用目录字段，不伪造逐曲许可链接；
 * - 播放前重新拉取目录并按文件名匹配，避免把搜索时的旧地址当作永久地址。
 */
class IncompetechCatalogApi(
    private val client: HttpClient,
    private val timeoutMillis: Long = 20_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 按关键词匹配标题、乐器、描述与氛围，并保留中国民族器乐相关作品。 */
    suspend fun search(keyword: String, limit: Int = 20): IncompetechSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return IncompetechSearchResult(emptyList())
        val pieces = when (val result = loadPieces()) {
            is PiecesLoadResult.Failure -> return IncompetechSearchResult(emptyList(), result.kind)
            is PiecesLoadResult.Success -> result.pieces
        }
        val terms = ChineseQuerySupport.expand(query).map { it.lowercase() }
        val ranked = pieces.mapNotNull { piece ->
            val score = score(piece, terms)
            if (score > 0) piece to score else null
        }.sortedWith(
            compareByDescending<Pair<IncompetechPiece, Int>> { it.second }
                .thenBy { it.first.title.lowercase() },
        ).map { it.first }
            .distinctBy { it.fileName }
            .take(limit.coerceIn(1, 50))
        return IncompetechSearchResult(ranked)
    }

    /** 播放前重取目录并按文件名取最新音频地址。 */
    suspend fun pieceByFileName(fileName: String): IncompetechPiece? {
        if (fileName.isBlank()) return null
        val pieces = when (val result = loadPieces()) {
            is PiecesLoadResult.Failure -> return null
            is PiecesLoadResult.Success -> result.pieces
        }
        return pieces.firstOrNull { it.fileName == fileName }
    }

    /** 仅供测试与审计：解析 pieces.json 数组。 */
    fun parsePieces(rawJson: String): List<IncompetechPiece> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonArray }.getOrNull() ?: return emptyList()
        return root.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val title = obj.text("title").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val fileName = obj.text("filename").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            IncompetechPiece(
                title = title,
                fileName = fileName,
                durationSeconds = parseClockDuration(obj.text("length")),
                instruments = obj.text("instruments"),
                genre = obj.text("genre"),
                bpm = obj.text("bpm"),
                description = obj.text("description"),
                feel = obj.text("feel"),
                uploaded = obj.text("uploaded"),
                isrc = obj.text("isrc"),
            )
        }
    }

    private suspend fun loadPieces(): PiecesLoadResult {
        val body = when (
            val response = fetchCommunityText(
                client = client,
                url = IncompetechPiece.CATALOG_URL,
                timeoutMillis = timeoutMillis,
                maxBytes = IncompetechPiece.CATALOG_MAX_BYTES,
            )
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> return PiecesLoadResult.Failure(response.kind)
        }
        val pieces = parsePieces(body)
        if (pieces.isEmpty()) return PiecesLoadResult.Failure(CommunityFailure.Upstream)
        return PiecesLoadResult.Success(pieces)
    }

    private fun score(piece: IncompetechPiece, terms: List<String>): Int {
        var total = 0
        val title = piece.title.lowercase()
        val instruments = piece.instruments.lowercase()
        val description = piece.description.lowercase()
        val feel = piece.feel.lowercase()
        for (term in terms) {
            if (term.isBlank()) continue
            total += when {
                title == term -> 12
                title.contains(term) -> 8
                instruments.contains(term) -> 7
                description.contains(term) -> 4
                feel.contains(term) -> 3
                else -> 0
            }
        }
        return total
    }

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    private sealed interface PiecesLoadResult {
        data class Success(val pieces: List<IncompetechPiece>) : PiecesLoadResult
        data class Failure(val kind: CommunityFailure) : PiecesLoadResult
    }
}
