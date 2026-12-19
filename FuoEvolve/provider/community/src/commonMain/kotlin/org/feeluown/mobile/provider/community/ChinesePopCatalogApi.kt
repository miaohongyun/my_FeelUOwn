package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 中文流行曲库模型（K6.8）：Internet Archive 上带明确 CC 许可的中文流行/粤语流行条目中的单曲。
 *
 * 与 K6.7 的 [InternetArchiveTrack]（中国民族器乐/校园民歌语境）不同，本模型只收录
 * subject 命中 Mandopop / Cantopop / C-pop 且带 licenseurl 的条目，用于覆盖中文人声流行歌曲。
 */
data class ChinesePopTrack(
    val id: String,
    val name: String,
    val fileName: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int?,
    val audioUrl: String,
    val pageUrl: String,
    val licenseUrl: String?,
    val licenseName: String?,
    val subject: String,
    /** K6.9：许可种类与版权/授权链状态分离展示，避免用 licenseurl 冒充版权授权。 */
    val licenseInfo: IaLicenseInfo = IaLicenseInfo(IaLicenseKind.UNKNOWN, "UNKNOWN", null),
    val rightsStatus: IaRightsStatus = IaRightsStatus.RIGHTS_UNVERIFIED,
    val rightsEvidence: String = "未评估",
    /** K6.10：独立权利证据与依据类型，供 UI/审计追溯。 */
    val rightsEvidenceRecord: RightsEvidence? = null,
    val rightsBasis: IaRightsBasis = IaRightsBasis.UNVERIFIED,
) {
    /** 只识别标准 CC / 公有领域；解析失败不视为已授权。 */
    val standardLicense: StandardCcLicense?
        get() = licenseInfo.standardCc

    /** K6.9：只有许可可识别且版权链核实，才允许进入普通用户播放结果。 */
    val playable: Boolean
        get() = licenseInfo.isKnown && rightsStatus == IaRightsStatus.VERIFIED_OPEN
}

data class ChinesePopSearchResult(
    val tracks: List<ChinesePopTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * 中文流行公开曲库客户端（K6.8，忆音目标替代实现）。
 *
 * 只读取 Internet Archive 的两个公开接口：
 * - `advancedsearch.php`：检索 subject 属于 Mandopop / Cantopop / C-pop 且声明 licenseurl 的音频条目；
 * - `/metadata/{identifier}`：展开条目内可播放音频文件，构造官方静态下载地址。
 *
 * 版权纪律：
 * - 没有 licenseurl 的条目不进入结果；无法解析的许可不自动认定为已授权；
 * - 只读取公开元数据与静态音频，不执行任何脚本、不使用历史 BLOCKED 凭据、不绕过访问控制；
 * - 保留上游原始标题、艺人、专辑与许可，别名只用于查询，不改写身份。
 *
 * 网络证据仅为本机代理（remote=127.0.0.1），不等价于直连或中国大陆网络可用。
 */
class ChinesePopCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 14_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 按中文/英文关键词搜索带许可的中文流行曲目，再取条目元数据展开为单曲。 */
    suspend fun search(keyword: String, limit: Int = 20): ChinesePopSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return ChinesePopSearchResult(emptyList())
        val searchUrl = buildSearchUrl(query)
        val searchBody = when (
            val response = fetchCommunityText(client, searchUrl, timeoutMillis, headers = requestHeaders())
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure ->
                return ChinesePopSearchResult(emptyList(), response.kind)
        }
        val items = parseSearch(searchBody)
        val tracks = mutableListOf<ChinesePopTrack>()
        for (item in items.take(MAX_METADATA_ITEMS)) {
            val metadata = when (
                val response = fetchCommunityText(
                    client,
                    metadataUrl(item.identifier),
                    timeoutMillis,
                    headers = requestHeaders(),
                )
            ) {
                is CommunityFetchResult.Success -> response.body
                is CommunityFetchResult.Failure -> continue
            }
            tracks += parseMetadata(metadata).map { track ->
                track.copy(
                    album = item.title.ifBlank { track.album },
                    artist = item.creator.ifNotBlank() ?: track.artist,
                    subject = item.subject,
                )
            }
        }
        val ranked = tracks
            .filter { it.playable }
            .distinctBy { it.id }
            .map { track ->
                track to ChineseQuerySupport.relevanceScore(
                    query,
                    track.name,
                    track.artist,
                    track.album,
                    track.fileName,
                    track.subject,
                )
            }
            .filter { (_, score) -> score > 0 }
            .sortedByDescending { (_, score) -> score }
            .map { (track, _) -> track }
            .take(limit.coerceIn(1, 50))
        return ChinesePopSearchResult(ranked)
    }

    /** 播放前重取条目元数据，避免把搜索时的旧音频地址当成永久有效地址。 */
    suspend fun trackByKey(trackKey: String): ChinesePopTrack? {
        val parsed = parseTrackKey(trackKey) ?: return null
        val (identifier, fileName) = parsed
        val body = when (
            val response = fetchCommunityText(
                client,
                metadataUrl(identifier),
                timeoutMillis,
                headers = requestHeaders(),
            )
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> return null
        }
        val tracks = parseMetadata(body)
        return tracks.firstOrNull { it.fileName == fileName && it.playable }
    }

    /** 仅供测试与审计：解析 advancedsearch.php 的 JSON 响应。 */
    fun parseSearch(rawJson: String): List<ChinesePopItem> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val docs = (root["response"] as? JsonObject)?.get("docs") as? JsonArray ?: return emptyList()
        return docs.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val identifier = obj.text("identifier").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (identifier.startsWith(JAMENDO_MIRROR_PREFIX, ignoreCase = true)) return@mapNotNull null
            val licenseUrl = obj.textList("licenseurl").firstOrNull { it.isNotBlank() } ?: return@mapNotNull null
            ChinesePopItem(
                identifier = identifier,
                title = obj.textList("title").joinToString(" / "),
                creator = obj.textList("creator").joinToString(" / "),
                subject = obj.textList("subject").joinToString(" / "),
                licenseUrl = licenseUrl,
            )
        }
    }

    /** 仅供测试与审计：解析条目元数据 JSON，不接触网络。 */
    fun parseMetadata(rawJson: String): List<ChinesePopTrack> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val metadata = root["metadata"] as? JsonObject ?: return emptyList()
        val identifier = metadata.text("identifier").takeIf { it.isNotBlank() } ?: return emptyList()
        if (!IA_IDENTIFIER.matches(identifier)) return emptyList()
        val collectionTitle = metadata.textList("title").joinToString(" / ")
        val creator = metadata.textList("creator").joinToString(" / ")
        val licenseUrl = metadata.textList("licenseurl").firstOrNull { it.isNotBlank() }
        val licenseInfo = parseIaLicense(licenseUrl, metadata.textList("license").firstOrNull())
        val rights = evaluateIaRights(
            licenseInfo,
            IaRightsMetadata(
                identifier = identifier,
                title = collectionTitle,
                date = metadata.textList("date").joinToString(" / "),
                creator = creator,
                uploader = metadata.textList("uploader").joinToString(" / "),
                submitter = metadata.textList("submitter").joinToString(" / "),
                rightsHolder = metadata.textList("rightsHolder").joinToString(" / "),
                rights = metadata.textList("rights").joinToString(" / "),
                collection = metadata.textList("collection").joinToString(" / "),
                description = metadata.textList("description").joinToString(" / "),
            ),
        )
        // d1/d2/server 只作为可识别性校验；真正的音频地址使用官方永久下载路径。
        val storageHosts = listOf(root.text("d1"), root.text("d2"), root.text("server"))
            .filter { it.isNotBlank() }
        if (storageHosts.isNotEmpty() && storageHosts.none { validateInternetArchiveStorageHost(it) }) {
            return emptyList()
        }
        val dir = root.text("dir").takeIf { it.isNotBlank() }
        if (dir != null && !validateInternetArchiveDir(dir, identifier)) return emptyList()
        val pageUrl = "$baseUrl/details/$identifier"
        val files = root["files"] as? JsonArray ?: return emptyList()
        return files.mapNotNull { element ->
            val file = element as? JsonObject ?: return@mapNotNull null
            val fileName = file.text("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (!AUDIO_EXTENSION.containsMatchIn(fileName)) return@mapNotNull null
            // 过滤 macOS 资源分叉（._ 前缀）与上游派生转码，避免把垃圾文件/重复曲当真实音频。
            if (fileName.startsWith("._")) return@mapNotNull null
            if (file.text("source").equals("derivative", ignoreCase = true)) return@mapNotNull null
            val audioUrl = buildInternetArchiveDownloadUrl(identifier, fileName) ?: return@mapNotNull null
            val durationSeconds = file.text("length").toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
            ChinesePopTrack(
                id = "$identifier::$fileName",
                name = displayName(fileName),
                fileName = fileName,
                artist = creator.ifBlank { "Internet Archive Uploader" },
                album = collectionTitle,
                durationSeconds = durationSeconds,
                audioUrl = audioUrl,
                pageUrl = pageUrl,
                licenseUrl = licenseInfo.url,
                licenseName = licenseInfo.displayName,
                subject = "",
                licenseInfo = licenseInfo,
                rightsStatus = rights.status,
                rightsEvidence = rights.evidence,
                rightsEvidenceRecord = rights.rightsEvidence,
                rightsBasis = rights.basis,
            )
        }
    }

    /**
     * 生成中文流行检索 URL：必须同时命中
     * 1. `mediatype:audio` + `licenseurl:*`（无许可不进结果）；
     * 2. 中文流行语境（Mandopop / Cantopop / C-pop / 华语流行）；
     * 3. 查询词命中 title / creator / subject（含中英文艺名与拼音别名）；
     * 4. 排除 jamendo-* 镜像，避免与既有 Jamendo Provider 重复曲库。
     */
    private fun buildSearchUrl(keyword: String): String {
        val terms = ChineseQuerySupport.expand(keyword)
        val termClause = terms.joinToString(" OR ") { luceneQuote(it) }
        val query = buildString {
            append("mediatype:audio AND licenseurl:*")
            append(" AND (")
            append(CHINESE_POP_CONTEXT.joinToString(" OR ") { "subject:${luceneQuote(it)}" })
            append(")")
            append(" AND (title:($termClause) OR creator:($termClause) OR subject:($termClause))")
            append(" AND NOT identifier:$JAMENDO_MIRROR_PREFIX*")
        }
        val fields = listOf("identifier", "title", "creator", "subject", "licenseurl")
        val fieldParams = fields.joinToString("&") { "fl%5B%5D=${percentEncode(it)}" }
        return "$baseUrl/advancedsearch.php?q=${percentEncode(query)}&$fieldParams&rows=50&page=1&output=json"
    }

    private fun metadataUrl(identifier: String): String = "$baseUrl/metadata/${percentEncode(identifier)}"

    private fun requestHeaders(): Map<String, String> = mapOf("User-Agent" to USER_AGENT)

    private fun parseTrackKey(trackKey: String): Pair<String, String>? {
        val index = trackKey.indexOf("::")
        if (index <= 0 || index >= trackKey.length - 1) return null
        return trackKey.substring(0, index) to trackKey.substring(index + 2)
    }

    private fun displayName(fileName: String): String = fileName
        .substringBeforeLast('.')
        .replace('_', ' ')
        .replace('-', ' ')
        .replace(Regex("""\s+"""), " ")
        .trim()
        .ifBlank { fileName }

    private fun luceneQuote(value: String): String = "\"${value.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    private fun String.ifNotBlank(): String? = takeIf { it.isNotBlank() }

    private fun JsonObject.text(key: String): String {
        val element = this[key] ?: return ""
        if (element is JsonNull) return ""
        return runCatching { element.jsonPrimitive.content }.getOrDefault("")
    }

    private fun JsonObject.textList(key: String): List<String> {
        val element = this[key] ?: return emptyList()
        if (element is JsonNull) return emptyList()
        return when (element) {
            is JsonArray -> element.mapNotNull { item ->
                if (item is JsonNull) null else runCatching { item.jsonPrimitive.content }.getOrNull()
            }.filter { it.isNotBlank() }

            else -> listOfNotNull(runCatching { element.jsonPrimitive.content }.getOrNull()).filter { it.isNotBlank() }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://archive.org"
        const val JAMENDO_MIRROR_PREFIX = "jamendo-"
        const val MAX_METADATA_ITEMS = 24
        const val USER_AGENT = "FeelUOwn-K6.8-ChinesePop/1.0"
        private val AUDIO_EXTENSION = Regex("""\.(mp3|ogg|oga|m4a|wav)$""", RegexOption.IGNORE_CASE)

        /** 中文流行语境词：只用于把搜索限制在中文人声流行条目，不把英文器乐冒充中文歌曲。 */
        val CHINESE_POP_CONTEXT = listOf(
            "Mandopop",
            "Cantopop",
            "C-pop",
            "Mandarin pop",
            "Cantonese pop",
        )
    }
}

/** 中文流行检索命中的条目。 */
data class ChinesePopItem(
    val identifier: String,
    val title: String,
    val creator: String,
    val subject: String,
    val licenseUrl: String,
)
