package org.feeluown.mobile.provider.community

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.feeluown.mobile.provider.core.network.BoundedBodyRead
import org.feeluown.mobile.provider.core.network.readProviderBodyBounded

/** OpenGameArt 搜索结果条目（尚未取详情，因此没有音频地址与逐曲许可）。 */
data class OpenGameArtSearchItem(
    val slug: String,
    val name: String,
    val pageUrl: String,
)

/** OpenGameArt 作品详情（含作者、许可与完整音频地址）。 */
data class OpenGameArtTrack(
    val slug: String,
    val name: String,
    val author: String,
    val audioUrl: String,
    val pageUrl: String,
    val licenseUrl: String?,
    val licenseName: String?,
) {
    val standardLicense: StandardCcLicense?
        get() = parseStandardCcLicense(licenseUrl, licenseName)
}

data class OpenGameArtSearchResult(
    val tracks: List<OpenGameArtSearchItem>,
    val failure: CommunityFailure = CommunityFailure.None,
)

/**
 * OpenGameArt 公开页面客户端（K6.6：全豆要目标独立替代来源）。
 *
 * 接口：`https://opengameart.org/art-search?keys=...` 与 `https://opengameart.org/content/{slug}`，
 * 公开 HTML 页面，无鉴权。只解析页面内的标题、作者、CC 许可链接与完整音频文件地址；
 * 不下载、不执行任何脚本，也不调用需要登录或付费的接口。
 */
class OpenGameArtCatalogApi(
    private val client: HttpClient,
    private val baseUrl: String = DEFAULT_BASE_URL,
    private val timeoutMillis: Long = 10_000L,
) {

    /** 按关键词搜索 OpenGameArt 音乐/音频作品；空关键词不发请求。 */
    suspend fun search(keyword: String, limit: Int = 10): OpenGameArtSearchResult {
        val query = keyword.trim()
        if (query.isEmpty()) return OpenGameArtSearchResult(emptyList())
        val url = "$baseUrl/art-search?keys=${percentEncode(query)}"
        return when (val response = fetchHtml(url)) {
            is HtmlFetch.Success -> OpenGameArtSearchResult(
                parseSearch(response.body).take(limit.coerceIn(1, 20)),
            )
            is HtmlFetch.Failure -> OpenGameArtSearchResult(emptyList(), response.kind)
        }
    }

    /** 按 slug 重新取作品详情与最新音频地址；slug 只允许字母数字下划线连字符。 */
    suspend fun trackBySlug(slug: String): OpenGameArtTrack? {
        val safeSlug = slug.trim().takeIf { it.matches(SLUG_REGEX) } ?: return null
        val url = "$baseUrl/content/$safeSlug"
        return when (val response = fetchHtml(url)) {
            is HtmlFetch.Success -> parseDetail(response.body, safeSlug, url)
            is HtmlFetch.Failure -> null
        }
    }

    /** 仅供测试与审计：解析搜索页 HTML，不接触网络。 */
    fun parseSearch(rawHtml: String): List<OpenGameArtSearchItem> {
        val items = mutableListOf<OpenGameArtSearchItem>()
        val seen = mutableSetOf<String>()
        val regex = Regex("""<a href="/content/([^"]+)"[^>]*>([^<]{2,160})</a>""")
        for (match in regex.findAll(rawHtml)) {
            val slug = match.groupValues[1].trim()
            if (slug == "faq" || !slug.matches(SLUG_REGEX)) continue
            val name = decodeHtmlEntities(match.groupValues[2]).trim()
            if (name.isBlank() || !seen.add(slug)) continue
            items += OpenGameArtSearchItem(
                slug = slug,
                name = name,
                pageUrl = "$baseUrl/content/$slug",
            )
        }
        return items
    }

    /** 仅供测试与审计：解析作品详情页 HTML，不接触网络。 */
    fun parseDetail(rawHtml: String, slug: String, pageUrl: String = "$baseUrl/content/$slug"): OpenGameArtTrack? {
        val title = Regex("""<meta name="dcterms\.title" content="([^"]*)"""")
            .find(rawHtml)?.groupValues?.get(1)?.let(::decodeHtmlEntities)?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: Regex("""<title>([^<]+)</title>""").find(rawHtml)?.groupValues?.get(1)
                ?.substringBefore("| OpenGameArt.org")?.let(::decodeHtmlEntities)?.trim()
                ?.takeIf { it.isNotBlank() }
            ?: return null
        val author = Regex("""<meta name="dcterms\.creator" content="([^"]*)"""")
            .find(rawHtml)?.groupValues?.get(1)?.let(::decodeHtmlEntities)?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: "OpenGameArt 作者"

        val licenseBlock = rawHtml.indexOf("field-name-field-art-licenses").let { index ->
            if (index >= 0) rawHtml.substring(index, (index + 2_000).coerceAtMost(rawHtml.length)) else rawHtml
        }
        val licenseUrl = Regex("""href=['"]([^'"]*creativecommons\.org[^'"]*)['"]""")
            .find(licenseBlock)?.groupValues?.get(1)
            ?.let(::decodeHtmlEntities)
            ?.replaceFirst("http://", "https://")
        val licenseName = Regex("""license-name'>([^<]+)<""")
            .find(licenseBlock)?.groupValues?.get(1)?.let(::decodeHtmlEntities)?.trim()
            ?: licenseUrl?.let { parseStandardCcLicense(it)?.let { cc -> ccLicenseDisplayName(cc.code) } }

        val audioCandidates = Regex(
            """https?://opengameart\.org/sites/default/files/[^"'\s<>]+\.(?:mp3|ogg)(?:\?[^"'\s<>]*)? """.trim(),
            RegexOption.IGNORE_CASE,
        ).findAll(rawHtml).map { it.value }.filter { url ->
            !url.contains("/styles/") && !url.contains("audio_preview")
        }.toList()
        val audioUrl = audioCandidates.firstOrNull { it.endsWith(".mp3", ignoreCase = true) }
            ?: audioCandidates.firstOrNull()
            ?: return null

        return OpenGameArtTrack(
            slug = slug,
            name = title,
            author = author,
            audioUrl = audioUrl,
            pageUrl = pageUrl,
            licenseUrl = licenseUrl,
            licenseName = licenseName,
        )
    }

    private sealed interface HtmlFetch {
        data class Success(val body: String) : HtmlFetch
        data class Failure(val kind: CommunityFailure) : HtmlFetch
    }

    private suspend fun fetchHtml(url: String): HtmlFetch = withContext(Dispatchers.Default) {
        val result = withTimeoutOrNull(timeoutMillis) {
            try {
                val response = client.get(url)
                if (response.status.value !in 200..299) {
                    HtmlFetch.Failure(CommunityFailure.Upstream)
                } else {
                    when (val bounded = readProviderBodyBounded(response)) {
                        is BoundedBodyRead.Ok -> HtmlFetch.Success(bounded.text)
                        is BoundedBodyRead.TooLarge -> HtmlFetch.Failure(CommunityFailure.Upstream)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HtmlFetch.Failure(CommunityFailure.Network)
            }
        }
        result ?: HtmlFetch.Failure(CommunityFailure.Network)
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://opengameart.org"
        private val SLUG_REGEX = Regex("""[A-Za-z0-9_-]{1,120}""")
    }
}
