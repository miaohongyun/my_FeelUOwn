package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient

/** Open Music Archive 一条公有领域/CC 录音（K6.7）。 */
data class OpenMusicArchiveTrack(
    val audioPath: String,
    val title: String,
    val artist: String,
    val durationSeconds: Int?,
    val licenseName: String,
    val licenseUrl: String?,
    val standardLicense: StandardCcLicense?,
    val isPublicDomain: Boolean,
) {
    /** 站点音频为公开静态文件，文件名可能含空格，必须逐段编码。 */
    val audioUrl: String
        get() = "$BASE_URL/${percentEncodePath(audioPath)}"

    /** 站点没有逐曲详情页，搜索结果页即许可与录音信息的公开证据页。 */
    val pageUrl: String
        get() = "$BASE_URL/search.php"

    companion object {
        const val BASE_URL = "https://www.openmusicarchive.org"
        const val PUBLIC_DOMAIN_URL = "https://wiki.creativecommons.org/wiki/Public_domain"
    }
}

data class OpenMusicArchiveSearchResult(
    val tracks: List<OpenMusicArchiveTrack>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * Open Music Archive 公开检索客户端（K6.7）。
 *
 * - 搜索页只接受 `application/x-www-form-urlencoded` POST 表单（`keyword` / `searchterm` / `Submit`）；
 * - 逐条解析艺人、曲名、时长、许可链接与 `audio/` 下的 mp3 地址，不读取登录、会员、DRM 或脚本；
 * - 站点页脚声明录音为 Public Domain 或 CC BY-SA 4.0，但页面也存在其它许可条目，
 *   因此只接收逐条可识别的 Public Domain / 标准 CC 条目，未知许可一律丢弃；
 * - 播放前按曲名/艺人重新搜索并匹配同一音频路径，不把搜索结果缓存当成永久地址。
 */
class OpenMusicArchiveCatalogApi(
    private val client: HttpClient,
    private val timeoutMillis: Long = 12_000L,
) {

    /** 分别按曲名与艺人搜索并合并去重；两条请求都失败才返回失败。 */
    suspend fun search(keyword: String, limit: Int = 20): OpenMusicArchiveSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return OpenMusicArchiveSearchResult(emptyList())
        val results = listOf(
            postSearch(query, FIELD_TITLE),
            postSearch(query, FIELD_ARTIST),
        )
        val successes = results.filterIsInstance<CommunityFetchResult.Success>()
        if (successes.isEmpty()) {
            val failure = results.filterIsInstance<CommunityFetchResult.Failure>().firstOrNull()?.kind
                ?: CommunityFailure.Network
            return OpenMusicArchiveSearchResult(emptyList(), failure)
        }
        val merged = successes.flatMap { parseSearchPage(it.body, query) }
            .distinctBy { it.audioPath }
            .sortedWith(
                compareByDescending<OpenMusicArchiveTrack> {
                    ChineseQuerySupport.relevanceScore(query, it.title, it.artist)
                }.thenBy { it.title.lowercase() },
            )
            .take(limit.coerceIn(1, 50))
        return OpenMusicArchiveSearchResult(merged)
    }

    /** 播放前按曲名/艺人重取搜索结果，并匹配同一音频路径。 */
    suspend fun trackByKey(trackKey: String): OpenMusicArchiveTrack? {
        val parts = trackKey.split('|')
        if (parts.size != 3) return null
        val artist = decodePercent(parts[0])
        val title = decodePercent(parts[1])
        val audioPath = decodePercent(parts[2])
        if (title.isBlank() || audioPath.isBlank()) return null
        val attempts = listOf(title to FIELD_TITLE, artist to FIELD_ARTIST).filter { it.first.isNotBlank() }
        for ((keyword, field) in attempts) {
            val response = postSearch(keyword, field)
            if (response !is CommunityFetchResult.Success) continue
            val matched = parseSearchPage(response.body, keyword).firstOrNull { it.audioPath == audioPath }
            if (matched != null) return matched
        }
        return null
    }

    /** 仅供测试与审计：解析搜索结果页 HTML，只保留许可明确的条目。 */
    fun parseSearchPage(rawHtml: String, query: String = ""): List<OpenMusicArchiveTrack> {
        if (rawHtml.isBlank()) return emptyList()
        val blocks = rawHtml.split(BLOCK_SPLIT).drop(1)
        return blocks.mapNotNull { block -> parseBlock(block.substringBefore("</p>")) }
            .distinctBy { it.audioPath }
            .sortedByDescending { ChineseQuerySupport.relevanceScore(query, it.title, it.artist) }
    }

    /** 生成可重建的曲目键：编码后的艺人、曲名与音频路径，分隔符不会出现在编码结果中。 */
    fun trackKey(track: OpenMusicArchiveTrack): String =
        "${percentEncode(track.artist)}|${percentEncode(track.title)}|${percentEncode(track.audioPath)}"

    private fun parseBlock(block: String): OpenMusicArchiveTrack? {
        val artistRaw = ARTIST_REGEX.find(block)?.groupValues?.getOrNull(1) ?: return null
        val titleRaw = TITLE_REGEX.find(block)?.groupValues?.getOrNull(1) ?: return null
        val audioHrefRaw = AUDIO_REGEX.find(block)?.groupValues?.getOrNull(1) ?: return null
        val licenseMatch = LICENSE_REGEX.find(block) ?: return null
        val artist = stripHtmlTags(artistRaw)
        val title = stripHtmlTags(titleRaw)
        if (title.isBlank()) return null
        val audioPath = decodeHtmlEntities(audioHrefRaw)
            .trim()
            .removePrefix("./")
            .trimStart('/')
        if (!audioPath.startsWith("audio/", ignoreCase = true) ||
            !audioPath.endsWith(".mp3", ignoreCase = true)
        ) {
            return null
        }
        val licenseHref = decodeHtmlEntities(licenseMatch.groupValues[1]).trim()
        val licenseText = stripHtmlTags(licenseMatch.groupValues[2])
        val publicDomain = licenseHref.contains("public_domain", ignoreCase = true) ||
            licenseText.contains("public domain", ignoreCase = true)
        val standard = if (publicDomain) null else parseStandardCcLicense(licenseHref, licenseText)
        if (!publicDomain && standard == null) return null
        val licenseName = if (publicDomain) "Public domain" else ccLicenseDisplayName(standard!!.code)
        val licenseUrl = if (publicDomain) {
            licenseHref.ifBlank { OpenMusicArchiveTrack.PUBLIC_DOMAIN_URL }
        } else {
            standard!!.url
        }
        val decodedText = stripHtmlTags(block)
        val duration = DURATION_REGEX.find(decodedText)?.let { match ->
            val minutes = match.groupValues[1].toIntOrNull()
            val seconds = match.groupValues[2].toIntOrNull()
            if (minutes != null && seconds != null && seconds < 60) minutes * 60 + seconds else null
        }
        return OpenMusicArchiveTrack(
            audioPath = audioPath,
            title = title,
            artist = artist.ifBlank { "Open Music Archive" },
            durationSeconds = duration,
            licenseName = licenseName,
            licenseUrl = licenseUrl,
            standardLicense = standard,
            isPublicDomain = publicDomain,
        )
    }

    private suspend fun postSearch(keyword: String, field: String): CommunityFetchResult =
        fetchCommunityFormText(
            client = client,
            url = SEARCH_URL,
            form = mapOf(
                "keyword" to keyword,
                "searchterm" to field,
                "Submit" to "Search",
            ),
            timeoutMillis = timeoutMillis,
            headers = mapOf("User-Agent" to USER_AGENT),
        )

    companion object {
        const val SEARCH_URL = "${OpenMusicArchiveTrack.BASE_URL}/search.php"
        const val USER_AGENT = "FeelUOwn-K6.7-OpenMusicArchive/1.0"
        const val FIELD_TITLE = "SongTitle"
        const val FIELD_ARTIST = "Artist"

        private val BLOCK_SPLIT = Regex("""<p\s+align="left">""", RegexOption.IGNORE_CASE)
        private val ARTIST_REGEX = Regex(
            """<span\s+class="bodytitles">(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val TITLE_REGEX = Regex(
            """<span\s+class="bodytrackname">(.*?)</span>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val AUDIO_REGEX = Regex(
            "href=\"(audio/[^\"]+?\\.mp3)\"",
            RegexOption.IGNORE_CASE,
        )
        private val LICENSE_REGEX = Regex(
            """License:\s*<a\s+href="([^"]+)"[^>]*>(.*?)</a>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val DURATION_REGEX = Regex("""Duration:\s*(\d+)\s*[:']\s*(\d+)""")
    }
}
