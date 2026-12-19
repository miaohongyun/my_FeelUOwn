package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Internet Archive 搜索命中的条目；只保留构造曲目所需的公开元数据。 */
data class InternetArchiveItem(
    val identifier: String,
    val title: String,
    val creator: String,
    val subject: String,
    val licenseUrl: String,
)

/** Internet Archive 条目内的一首可播放音频。 */
data class InternetArchiveTrack(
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
    val subject: String = "",
    /** K6.10：许可、权利状态与证据分离；只有权利依据核实的条目才可播放。 */
    val licenseInfo: IaLicenseInfo = IaLicenseInfo(IaLicenseKind.UNKNOWN, "UNKNOWN", null),
    val rightsStatus: IaRightsStatus = IaRightsStatus.RIGHTS_UNVERIFIED,
    val rightsEvidence: String = "未评估",
    val rightsEvidenceRecord: RightsEvidence? = null,
    val rightsBasis: IaRightsBasis = IaRightsBasis.UNVERIFIED,
) {
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseName)

    val playable: Boolean
        get() = licenseInfo.isKnown && rightsStatus == IaRightsStatus.VERIFIED_OPEN
}

data class InternetArchiveSearchResult(
    val tracks: List<InternetArchiveTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Internet Archive 公开搜索与元数据客户端（K6.7）。
 *
 * 只读取 `advancedsearch.php` 与 `/metadata/{identifier}` 两类公开接口：
 * - 搜索只收 `licenseurl:*` 的音频条目，未声明许可的条目不进入结果；
 * - 播放地址来自官方 `d1/d2 + dir + file.name` 元数据，不猜接口、不执行脚本；
 * - 不读取会员、登录、DRM、卡密或历史 BLOCKED 脚本内容。
 */
class InternetArchiveCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 12_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /** 按中文关键词搜索有明确开放许可的音频条目，再取各条目元数据展开为曲目。 */
    suspend fun search(keyword: String, limit: Int = 20): InternetArchiveSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return InternetArchiveSearchResult(emptyList())
        val searchUrl = buildSearchUrl(query)
        val searchBody = when (
            val response = fetchCommunityText(client, searchUrl, timeoutMillis, headers = requestHeaders())
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure ->
                return InternetArchiveSearchResult(emptyList(), response.kind)
        }
        val items = parseSearch(searchBody)
        val tracks = mutableListOf<InternetArchiveTrack>()
        // 只展开前 8 个搜索命中，避免逐条请求 /metadata 在慢网络下无限拉长搜索耗时。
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
                track to (
                    ChineseQuerySupport.relevanceScore(
                        query,
                        track.name,
                        track.artist,
                        track.album,
                        track.fileName,
                        track.subject,
                    ) + if (ChineseQuerySupport.hasCjk(track.name)) 2 else 0
                    )
            }
            // 相关性为 0 的条目不能仅因为上游返回就排在前面，直接不进入结果。
            .filter { (_, score) -> score > 0 }
            .sortedByDescending { (_, score) -> score }
            .map { (track, _) -> track }
            .take(limit.coerceIn(1, 50))
        return InternetArchiveSearchResult(ranked)
    }

    /** 播放前重新取条目元数据，避免把搜索时的旧音频地址当成永久有效地址。 */
    suspend fun trackByKey(trackKey: String): InternetArchiveTrack? {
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
        val tracks = parseMetadata(body).filter { it.playable }
        return tracks.firstOrNull { it.fileName == fileName }
            ?: tracks.firstOrNull { it.audioUrl.isNotBlank() }
    }

    /** 仅供测试与审计：解析 advancedsearch.php 的 JSON 响应。 */
    fun parseSearch(rawJson: String): List<InternetArchiveItem> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val docs = (root["response"] as? JsonObject)?.get("docs") as? JsonArray ?: return emptyList()
        return docs.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val identifier = obj.text("identifier").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            // Internet Archive 上存在 jamendo-* 的 Jamendo 镜像条目；项目已有独立 Jamendo Provider，
            // 不得通过 Internet Archive 把同一曲库换名重复登记，这里直接排除。
            if (identifier.startsWith(JAMENDO_MIRROR_PREFIX, ignoreCase = true)) return@mapNotNull null
            val licenseUrl = obj.textList("licenseurl").firstOrNull { it.isNotBlank() } ?: return@mapNotNull null
            InternetArchiveItem(
                identifier = identifier,
                title = obj.textList("title").joinToString(" / "),
                creator = obj.textList("creator").joinToString(" / "),
                subject = obj.textList("subject").joinToString(" / "),
                licenseUrl = licenseUrl,
            )
        }
    }

    /** 仅供测试与审计：解析条目元数据 JSON，不接触网络。 */
    fun parseMetadata(rawJson: String): List<InternetArchiveTrack> {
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
        // K6.10：d1/d2/server 仅作可识别性校验；音频地址使用官方永久下载地址。
        val storageHosts = listOf(root.text("d1"), root.text("d2"), root.text("server"))
            .filter { it.isNotBlank() }
        if (storageHosts.isNotEmpty() && storageHosts.none { validateInternetArchiveStorageHost(it) }) {
            return emptyList()
        }
        val dir = root.text("dir").takeIf { it.isNotBlank() }
        if (dir != null && !validateInternetArchiveDir(dir, identifier)) return emptyList()
        val licenseName = licenseInfo.displayName
        val pageUrl = "$baseUrl/details/$identifier"
        val files = root["files"] as? JsonArray ?: return emptyList()
        return files.mapNotNull { element ->
            val file = element as? JsonObject ?: return@mapNotNull null
            val fileName = file.text("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (!fileName.contains(Regex("""\.(mp3|ogg|oga|m4a|wav|flac)$""", RegexOption.IGNORE_CASE))) return@mapNotNull null
            if (fileName.startsWith("._")) return@mapNotNull null
            if (file.text("source").equals("derivative", ignoreCase = true)) return@mapNotNull null
            if (file.text("private").equals("true", ignoreCase = true)) return@mapNotNull null
            val audioUrl = buildInternetArchiveDownloadUrl(identifier, fileName) ?: return@mapNotNull null
            val durationSeconds = file.text("length").toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
            InternetArchiveTrack(
                id = "$identifier::$fileName",
                name = displayName(fileName),
                fileName = fileName,
                artist = creator.ifBlank { "Internet Archive Uploader" },
                album = collectionTitle,
                durationSeconds = durationSeconds,
                audioUrl = audioUrl,
                pageUrl = pageUrl,
                licenseUrl = licenseInfo.url,
                licenseName = licenseName,
                licenseInfo = licenseInfo,
                rightsStatus = rights.status,
                rightsEvidence = rights.evidence,
                rightsEvidenceRecord = rights.rightsEvidence,
                rightsBasis = rights.basis,
            )
        }
    }

    /**
     * 生成只查开放许可中文/民族音乐音频的公开搜索 URL，参数值全部编码，不能注入额外查询参数。
     *
     * 查询必须同时满足：
     * 1. `mediatype:audio` 且 `licenseurl:*`（没有声明许可的条目不进入结果）；
     * 2. 命中固定的中文音乐语境（避免把普通话布道、有声书等噪声当成音乐）；
     * 3. 命中用户关键词的标题或主题扩展词；
     * 4. 排除 `jamendo-*` 镜像，避免与已有 Jamendo Provider 重复。
     */
    private fun buildSearchUrl(keyword: String): String {
        val terms = ChineseQuerySupport.expand(keyword)
        val termClause = terms.joinToString(" OR ") { luceneQuote(it) }
        val query = buildString {
            append("mediatype:audio AND licenseurl:*")
            append(" AND (")
            append(CHINESE_MUSIC_CONTEXT.joinToString(" OR ") { "subject:${luceneQuote(it)}" })
            append(")")
            append(" AND (title:($termClause) OR subject:($termClause))")
            append(" AND NOT identifier:$JAMENDO_MIRROR_PREFIX*")
        }
        val fields = listOf("identifier", "title", "creator", "subject", "licenseurl")
        val fieldParams = fields.joinToString("&") { "fl%5B%5D=${percentEncode(it)}" }
        return "$baseUrl/advancedsearch.php?q=${percentEncode(query)}&$fieldParams&rows=20&page=1&output=json"
    }

    private fun metadataUrl(identifier: String): String = "$baseUrl/metadata/${percentEncode(identifier)}"

    /** 公开接口请求头：只声明可识别的客户端身份，不携带凭据。 */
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
        const val MAX_METADATA_ITEMS = 8
        const val USER_AGENT = "FeelUOwn-K6.7-Chinese-Catalog/1.0"

        /** 固定中文音乐主题词，只用于把搜索限制在音乐条目，不把英文器乐冒充中文人声。 */
        val CHINESE_MUSIC_CONTEXT = listOf(
            "Chinese music",
            "Chinese instrumental music",
            "Chinese traditional music",
            "Chinese folk music",
            "Guzheng",
            "Erhu",
            "Pipa",
            "Dizi",
            "C-pop",
            "Mandopop",
        )
    }
}
