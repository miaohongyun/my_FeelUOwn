package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * K6.9：两个不同 Internet Archive 馆藏的独立解析类。
 *
 * - [SuyinAudioMusicCatalogApi] 只检索 `audio_music` 馆藏中的明确公有领域音频；
 * - [OpenSourceAudioDownloadCatalogApi] 只检索 `opensource_audio` 馆藏中允许个人保存的公有领域音频。
 *
 * 两者共用安全 URL 构造和许可解析，但检索式、曲库范围、权利证据和下载策略完全不同；
 * 不是把同一曲库换 Provider ID。所有音频地址仍使用官方永久下载地址并逐跳校验重定向。
 */

/** K6.9：开放馆藏单曲模型。 */
data class OpenCollectionTrack(
    val id: String,
    val name: String,
    val fileName: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int?,
    val audioUrl: String,
    val pageUrl: String,
    val licenseInfo: IaLicenseInfo,
    val rightsStatus: IaRightsStatus,
    val rightsEvidence: String,
    val downloadAllowed: Boolean,
    val downloadEvidence: String,
    val subject: String,
    /** K6.10：完整权利证据记录，供 UI/审计追溯。 */
    val rightsEvidenceRecord: RightsEvidence? = null,
    val rightsBasis: IaRightsBasis = IaRightsBasis.UNVERIFIED,
) {
    val playable: Boolean
        get() = licenseInfo.isKnown && rightsStatus == IaRightsStatus.VERIFIED_OPEN
}

data class OpenCollectionSearchResult(
    val tracks: List<OpenCollectionTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/** 溯音替代：Internet Archive `audio_music` 馆藏，公开播放但不开放批量下载。 */
class SuyinAudioMusicCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 14_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {
    suspend fun search(keyword: String, limit: Int = 20): OpenCollectionSearchResult =
        searchCollection(client, baseUrl, timeoutMillis, json, keyword, limit, COLLECTION, allowDownload = false)

    suspend fun trackByKey(trackKey: String): OpenCollectionTrack? = trackByKeyInternal(
        client, baseUrl, timeoutMillis, json, trackKey, COLLECTION, allowDownload = false,
    )

    /** 仅供测试与审计：解析搜索响应中的 identifier。 */
    fun parseSearch(rawJson: String): List<String> = parseSearchIdentifiers(rawJson, json)

    fun parseMetadata(rawJson: String): List<OpenCollectionTrack> = parseMetadataInternal(
        rawJson, json, COLLECTION, allowDownload = false,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://archive.org"
        const val COLLECTION = "audio_music"
        const val USER_AGENT = "FeelUOwn-K6.9-SuyinAudioMusic/1.0"
    }
}

/** 音乐下载器 V6 合法路径：Internet Archive `opensource_audio` 馆藏中明确公有领域的单曲。 */
class OpenSourceAudioDownloadCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 14_000L,
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) {
    suspend fun search(keyword: String, limit: Int = 20): OpenCollectionSearchResult =
        searchCollection(client, baseUrl, timeoutMillis, json, keyword, limit, COLLECTION, allowDownload = true)

    suspend fun trackByKey(trackKey: String): OpenCollectionTrack? = trackByKeyInternal(
        client, baseUrl, timeoutMillis, json, trackKey, COLLECTION, allowDownload = true,
    )

    /** 仅供测试与审计：解析搜索响应中的 identifier。 */
    fun parseSearch(rawJson: String): List<String> = parseSearchIdentifiers(rawJson, json)

    fun parseMetadata(rawJson: String): List<OpenCollectionTrack> = parseMetadataInternal(
        rawJson, json, COLLECTION, allowDownload = true,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://archive.org"
        const val COLLECTION = "opensource_audio"
        const val USER_AGENT = "FeelUOwn-K6.9-V6LegalDownload/1.0"
    }
}

/** 解析 advancedsearch.php 响应中的 identifier，只保留合法条目 ID。 */
private fun parseSearchIdentifiers(rawJson: String, json: Json): List<String> {
    val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
    val docs = (root["response"] as? JsonObject)?.get("docs") as? JsonArray ?: return emptyList()
    return docs.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        obj.text("identifier").takeIf { IA_IDENTIFIER.matches(it) }
    }.distinct()
}

private suspend fun searchCollection(
    client: HttpClient,
    baseUrl: String,
    timeoutMillis: Long,
    json: Json,
    keyword: String,
    limit: Int,
    collection: String,
    allowDownload: Boolean,
): OpenCollectionSearchResult {
    val query = keyword.trim()
    if (query.isEmpty()) return OpenCollectionSearchResult(emptyList())
    val searchUrl = buildOpenCollectionSearchUrl(baseUrl, collection, query)
    val searchBody = when (
        val response = fetchCommunityText(client, searchUrl, timeoutMillis, headers = requestHeaders(collection))
    ) {
        is CommunityFetchResult.Success -> response.body
        is CommunityFetchResult.Failure -> return OpenCollectionSearchResult(emptyList(), response.kind)
    }
    val root = runCatching { json.parseToJsonElement(searchBody) as? JsonObject }.getOrNull()
        ?: return OpenCollectionSearchResult(emptyList(), CommunityFailure.Upstream)
    val docs = (root["response"] as? JsonObject)?.get("docs") as? JsonArray
        ?: return OpenCollectionSearchResult(emptyList(), CommunityFailure.Upstream)
    val identifiers = docs.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        obj.text("identifier").takeIf { IA_IDENTIFIER.matches(it) }
    }.distinct().take(MAX_METADATA_ITEMS)
    val tracks = mutableListOf<OpenCollectionTrack>()
    for (identifier in identifiers) {
        val metadataUrl = "$baseUrl/metadata/${percentEncode(identifier)}"
        val body = when (
            val response = fetchCommunityText(
                client, metadataUrl, timeoutMillis, headers = requestHeaders(collection),
            )
        ) {
            is CommunityFetchResult.Success -> response.body
            is CommunityFetchResult.Failure -> continue
        }
        tracks += parseMetadataInternal(body, json, collection, allowDownload)
    }
    val ranked = tracks
        .filter { it.playable && (!allowDownload || it.downloadAllowed) }
        .distinctBy { it.id }
        .map { track ->
            track to ChineseQuerySupport.relevanceScore(
                query, track.name, track.artist, track.album, track.fileName, track.subject,
            )
        }
        .sortedByDescending { (_, score) -> score }
        .map { (track, _) -> track }
        .take(limit.coerceIn(1, 50))
    return OpenCollectionSearchResult(ranked)
}

private suspend fun trackByKeyInternal(
    client: HttpClient,
    baseUrl: String,
    timeoutMillis: Long,
    json: Json,
    trackKey: String,
    collection: String,
    allowDownload: Boolean,
): OpenCollectionTrack? {
    val index = trackKey.indexOf("::")
    if (index <= 0 || index >= trackKey.length - 1) return null
    val identifier = trackKey.substring(0, index)
    val fileName = trackKey.substring(index + 2)
    if (!IA_IDENTIFIER.matches(identifier)) return null
    val url = "$baseUrl/metadata/${percentEncode(identifier)}"
    val body = when (
        val response = fetchCommunityText(client, url, timeoutMillis, headers = requestHeaders(collection))
    ) {
        is CommunityFetchResult.Success -> response.body
        is CommunityFetchResult.Failure -> return null
    }
    return parseMetadataInternal(body, json, collection, allowDownload)
        .firstOrNull { it.fileName == fileName && it.playable && (!allowDownload || it.downloadAllowed) }
}

private fun parseMetadataInternal(
    rawJson: String,
    json: Json,
    collection: String,
    allowDownload: Boolean,
): List<OpenCollectionTrack> {
    val root = runCatching { json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull() ?: return emptyList()
    val metadata = root["metadata"] as? JsonObject ?: return emptyList()
    val identifier = metadata.text("identifier").takeIf { IA_IDENTIFIER.matches(it) } ?: return emptyList()
    val collections = metadata.textList("collection")
    if (collection !in collections) return emptyList()
    val licenseUrl = metadata.textList("licenseurl").firstOrNull { it.isNotBlank() }
    val licenseInfo = parseIaLicense(licenseUrl, metadata.textList("license").firstOrNull())
    // K6.10：不再把馆藏名称 + PDM/CC0 直接当作权利链已核实；逐条生成 RightsEvidence。
    val rights = evaluateIaRights(
        licenseInfo,
        IaRightsMetadata(
            identifier = identifier,
            title = metadata.textList("title").joinToString(" / "),
            date = metadata.textList("date").joinToString(" / "),
            creator = metadata.textList("creator").joinToString(" / "),
            uploader = metadata.textList("uploader").joinToString(" / "),
            submitter = metadata.textList("submitter").joinToString(" / "),
            rightsHolder = metadata.textList("rightsHolder").joinToString(" / "),
            rights = metadata.textList("rights").joinToString(" / "),
            collection = collections.joinToString(" / "),
            description = metadata.textList("description").joinToString(" / "),
        ),
    )
    val storageHosts = listOf(root.text("d1"), root.text("d2"), root.text("server"))
        .filter { it.isNotBlank() }
    if (storageHosts.isNotEmpty() && storageHosts.none { validateInternetArchiveStorageHost(it) }) return emptyList()
    val dir = root.text("dir").takeIf { it.isNotBlank() }
    if (dir != null && !validateInternetArchiveDir(dir, identifier)) return emptyList()
    val creator = metadata.textList("creator").joinToString(" / ")
        .ifBlank { metadata.textList("artist").joinToString(" / ") }
        .ifBlank { "Internet Archive Uploader" }
    val album = metadata.textList("title").joinToString(" / ").ifBlank { identifier }
    val subject = metadata.textList("subject").joinToString(" / ")
    val pageUrl = "https://archive.org/details/$identifier"
    // K6.10：下载只在权利依据充分且许可允许个人非商业原样保存时成立；
    // PDM 标签本身不授予下载许可，必须先核验作品与录音两层公有领域依据。
    val downloadAllowed = allowDownload &&
        rights.status == IaRightsStatus.VERIFIED_OPEN &&
        iaPersonalDownloadAllowed(licenseInfo, rights.basis)
    val downloadConditions = buildString {
        if (licenseInfo.requiresAttribution) append("保留署名；")
        if (licenseInfo.nonCommercialOnly) append("仅限非商业；")
        if (licenseInfo.noDerivatives) append("禁止演绎；")
        append("个人非商业原样保存")
    }
    val downloadEvidence = if (downloadAllowed) {
        "官方永久下载地址 archive.org/download/$identifier；原始文件集合 $collection；" +
            "许可 ${licenseInfo.displayName}（${licenseInfo.url.orEmpty()}）；" +
            "权利依据 ${rights.basis}；下载条件 $downloadConditions；${rights.evidence}；" +
            "${rights.rightsEvidence.digitizationTerms}"
    } else {
        ""
    }
    val files = root["files"] as? JsonArray ?: return emptyList()
    return files.mapNotNull { element ->
        val file = element as? JsonObject ?: return@mapNotNull null
        val fileName = file.text("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        if (!AUDIO_EXTENSION.containsMatchIn(fileName) || fileName.startsWith("._")) return@mapNotNull null
        if (file.text("source").equals("derivative", ignoreCase = true)) return@mapNotNull null
        if (file.text("private").equals("true", ignoreCase = true)) return@mapNotNull null
        val audioUrl = buildInternetArchiveDownloadUrl(identifier, fileName) ?: return@mapNotNull null
        OpenCollectionTrack(
            id = "$identifier::$fileName",
            name = displayName(fileName),
            fileName = fileName,
            artist = creator,
            album = album,
            durationSeconds = parseClockDuration(file.text("length"))?.takeIf { it > 0 },
            audioUrl = audioUrl,
            pageUrl = pageUrl,
            licenseInfo = licenseInfo,
            rightsStatus = rights.status,
            rightsEvidence = rights.evidence,
            downloadAllowed = downloadAllowed,
            downloadEvidence = downloadEvidence,
            subject = subject,
            rightsEvidenceRecord = rights.rightsEvidence,
            rightsBasis = rights.basis,
        )
    }
}

internal fun buildOpenCollectionSearchUrl(baseUrl: String, collection: String, keyword: String): String {
    val terms = ChineseQuerySupport.expand(keyword).distinct()
    val termClause = terms.joinToString(" OR ") { "\"${it.replace("\\", "\\\\").replace("\"", "\\\"")}\"" }
    val query = buildString {
        append("collection:$collection AND mediatype:audio AND licenseurl:*")
        // K6.10：IA Elasticsearch 对含斜杠的 licenseurl 通配符（creativecommons.org/licenses*）
        // 返回 BACKEND_ERROR；改用不含斜杠的 *creativecommons*，仍由 parseIaLicense 严格识别标准 CC。
        append(" AND (licenseurl:*publicdomain* OR licenseurl:*zero* OR licenseurl:*creativecommons*)")
        append(" AND format:MP3")
        append(" AND (title:($termClause) OR creator:($termClause) OR subject:($termClause))")
    }
    val fields = listOf("identifier")
    val fieldParams = fields.joinToString("&") { "fl%5B%5D=${percentEncode(it)}" }
    return "$baseUrl/advancedsearch.php?q=${percentEncode(query)}&$fieldParams&rows=20&page=1&output=json"
}

private fun requestHeaders(collection: String): Map<String, String> = mapOf(
    "User-Agent" to if (collection == SuyinAudioMusicCatalogApi.COLLECTION) {
        SuyinAudioMusicCatalogApi.USER_AGENT
    } else {
        OpenSourceAudioDownloadCatalogApi.USER_AGENT
    },
)

private const val MAX_METADATA_ITEMS = 24

private val AUDIO_EXTENSION = Regex("""\.(mp3|ogg|oga|m4a|wav|flac)$""", RegexOption.IGNORE_CASE)

private fun displayName(fileName: String): String = fileName
    .substringBeforeLast('.')
    .replace('_', ' ')
    .replace('-', ' ')
    .replace(Regex("""\s+"""), " ")
    .trim()
    .ifBlank { fileName }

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
