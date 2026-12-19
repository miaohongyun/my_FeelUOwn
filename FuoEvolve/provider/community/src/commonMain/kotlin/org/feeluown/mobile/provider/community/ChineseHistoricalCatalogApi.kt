package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 中文历史录音曲库模型（K6.8）：Internet Archive `78rpm` 馆藏里带许可的中文历史唱片单曲。
 *
 * 与 K6.8 的 [ChinesePopTrack]（现代中文人声流行）不同，本模型只收录 78rpm 的历史录音
 * （早期中文唱片、民族器乐、戏曲），许可多为 Public domain mark / CC，用于覆盖中文音乐历史内容。
 */
data class ChineseHistoricalTrack(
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
    /** K6.9：许可种类与版权/授权链状态分离展示。 */
    val licenseInfo: IaLicenseInfo = IaLicenseInfo(IaLicenseKind.UNKNOWN, "UNKNOWN", null),
    val rightsStatus: IaRightsStatus = IaRightsStatus.RIGHTS_UNVERIFIED,
    val rightsEvidence: String = "未评估",
    /** K6.10：独立权利证据与依据类型，供 UI/审计追溯。 */
    val rightsEvidenceRecord: RightsEvidence? = null,
    val rightsBasis: IaRightsBasis = IaRightsBasis.UNVERIFIED,
) {
    val standardLicense: StandardCcLicense?
        get() = licenseInfo.standardCc

    /** K6.9：未知许可或版权链未核实的历史录音不进入普通播放结果。 */
    val playable: Boolean
        get() = licenseInfo.isKnown && rightsStatus == IaRightsStatus.VERIFIED_OPEN
}

data class ChineseHistoricalSearchResult(
    val tracks: List<ChineseHistoricalTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * 中文历史录音公开曲库客户端（K6.8，星海目标替代实现）。
 *
 * 只读取 Internet Archive 的 `advancedsearch.php`（collection:78rpm + 中文语境 + licenseurl:*）
 * 与 `/metadata/{identifier}` 两类公开接口。曲库内容是现代中文流行之外的历史唱片馆藏，
 * 不是把同一曲库换名登记。没有 licenseurl 的条目不进入结果。
 * 网络证据为本机代理（remote=127.0.0.1），不得写成直连或中国大陆网络成功。
 */
class ChineseHistoricalCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 14_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {

    /**
     * 按中文关键词搜索带许可的 78rpm 中文历史录音，再取元数据展开为单曲。
     *
     * 默认只返回权利依据已核实的可播放条目；[includeUnverified] 仅供审计/报告保留历史音乐
     * 搜索能力，返回隔离条目及其证据，不改变 Provider 的普通搜索结果。
     */
    suspend fun search(
        keyword: String,
        limit: Int = 20,
        includeUnverified: Boolean = false,
    ): ChineseHistoricalSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return ChineseHistoricalSearchResult(emptyList())
        val searchUrl = buildSearchUrl(query)
        val searchBody = when (
            val response = fetchCommunityText(client, searchUrl, timeoutMillis, headers = requestHeaders())
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> return ChineseHistoricalSearchResult(emptyList(), response.kind)
        }
        val items = parseSearch(searchBody)
        val tracks = mutableListOf<ChineseHistoricalTrack>()
        for (item in items.take(MAX_METADATA_ITEMS)) {
            val metadata = when (
                val response = fetchCommunityText(
                    client, metadataUrl(item.identifier), timeoutMillis, headers = requestHeaders(),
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
            .filter { includeUnverified || it.playable }
            .distinctBy { it.id }
            .map { track ->
                track to ChineseQuerySupport.relevanceScore(
                    query, track.name, track.artist, track.album, track.fileName, track.subject,
                )
            }
            .filter { (_, score) -> score > 0 }
            .sortedByDescending { (_, score) -> score }
            .map { (track, _) -> track }
            .take(limit.coerceIn(1, 50))
        return ChineseHistoricalSearchResult(ranked)
    }

    /** 播放前重取条目元数据，避免把搜索时的旧音频地址当成永久有效地址。 */
    suspend fun trackByKey(trackKey: String): ChineseHistoricalTrack? {
        val parsed = parseTrackKey(trackKey) ?: return null
        val (identifier, fileName) = parsed
        val body = when (
            val response = fetchCommunityText(
                client, metadataUrl(identifier), timeoutMillis, headers = requestHeaders(),
            )
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> return null
        }
        return parseMetadata(body).firstOrNull { it.fileName == fileName && it.playable }
    }

    /** 仅供测试与审计：解析 advancedsearch.php 响应。 */
    fun parseSearch(rawJson: String): List<ChineseHistoricalItem> {
        val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
        val docs = (root["response"] as? JsonObject)?.get("docs") as? JsonArray ?: return emptyList()
        return docs.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val identifier = obj.text("identifier").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (identifier.startsWith(JAMENDO_MIRROR_PREFIX, ignoreCase = true)) return@mapNotNull null
            val licenseUrl = obj.textList("licenseurl").firstOrNull { it.isNotBlank() } ?: return@mapNotNull null
            ChineseHistoricalItem(
                identifier = identifier,
                title = obj.textList("title").joinToString(" / "),
                creator = obj.textList("creator").joinToString(" / "),
                subject = obj.textList("subject").joinToString(" / "),
                licenseUrl = licenseUrl,
            )
        }
    }

    /** 仅供测试与审计：解析条目元数据 JSON，不接触网络。 */
    fun parseMetadata(rawJson: String): List<ChineseHistoricalTrack> {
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
                historicalCollection = true,
            ),
        )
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
            if (fileName.startsWith("._")) return@mapNotNull null
            if (file.text("source").equals("derivative", ignoreCase = true)) return@mapNotNull null
            val audioUrl = buildInternetArchiveDownloadUrl(identifier, fileName) ?: return@mapNotNull null
            val durationSeconds = file.text("length").toDoubleOrNull()?.toInt()?.takeIf { it > 0 }
            ChineseHistoricalTrack(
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
     * 中文历史录音检索 URL：
     * 1. `collection:78rpm` + `licenseurl:*`；
     * 2. 中文/音乐语境（chinese / chinese recording / 中文主题词）；
     * 3. 查询词命中 title / creator / subject；
     * 4. 排除 jamendo-* 镜像。
     */
    private fun buildSearchUrl(keyword: String): String {
        val terms = (ChineseQuerySupport.expand(keyword) + EXTRA_HISTORICAL_TERMS).distinct()
        val termClause = terms.joinToString(" OR ") { luceneQuote(it) }
        val query = buildString {
            append("collection:78rpm AND mediatype:audio AND licenseurl:*")
            append(" AND (")
            append(HISTORICAL_CONTEXT.joinToString(" OR ") { "subject:${luceneQuote(it)}" })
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
        const val USER_AGENT = "FeelUOwn-K6.8-ChineseHistorical/1.0"
        private val AUDIO_EXTENSION = Regex("""\.(mp3|ogg|oga|m4a|wav|flac)$""", RegexOption.IGNORE_CASE)
        private val EXTRA_HISTORICAL_TERMS = listOf("chinese", "China", "中文", "中國", "Chinese recording")

        /** 历史录音语境词：把搜索限制在中文/中国主题唱片，不把西方 78rpm 冒充中文内容。 */
        val HISTORICAL_CONTEXT = listOf(
            "Chinese",
            "Chinese recording",
            "China",
            "Mandarin",
            "Cantonese",
        )
    }
}

/** 中文历史录音检索命中的条目。 */
data class ChineseHistoricalItem(
    val identifier: String,
    val title: String,
    val creator: String,
    val subject: String,
    val licenseUrl: String,
)
