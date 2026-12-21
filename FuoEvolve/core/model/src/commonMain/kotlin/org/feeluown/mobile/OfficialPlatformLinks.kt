package org.feeluown.mobile

import kotlinx.serialization.Serializable

@Serializable
enum class OfficialMusicPlatform {
    BILIBILI,
    APPLE_MUSIC,
    SPOTIFY,
    YOUTUBE_MUSIC,
}

@Serializable
enum class OfficialLinkKind {
    WEB,
    APP,
}

@Serializable
enum class OfficialLinkOpenMode {
    ANDROID_APP_OR_BROWSER,
    IOS_UNIVERSAL_LINK,
    DESKTOP_BROWSER,
    WEB_FALLBACK,
}

@Serializable
data class OfficialExternalLink(
    val platform: OfficialMusicPlatform,
    val url: String,
    val webFallbackUrl: String,
    val label: String,
    val kind: OfficialLinkKind = OfficialLinkKind.WEB,
    val validated: Boolean = false,
)

/**
 * 官方平台外链解析器。只生成/校验官方页面或官方应用链接，不提取平台音频流，
 * 也不接受用户 Cookie/Token/会员凭据。跳转成功不代表 App 内播放成功。
 */
object OfficialPlatformLinks {
    fun search(platform: OfficialMusicPlatform, query: String): OfficialExternalLink {
        val encoded = encodeQuery(query.trim())
        val web = when (platform) {
            OfficialMusicPlatform.BILIBILI -> "https://search.bilibili.com/all?keyword=$encoded"
            OfficialMusicPlatform.APPLE_MUSIC -> "https://music.apple.com/cn/search?term=$encoded"
            OfficialMusicPlatform.SPOTIFY -> "https://open.spotify.com/search/$encoded"
            OfficialMusicPlatform.YOUTUBE_MUSIC -> "https://music.youtube.com/search?q=$encoded"
        }
        return OfficialExternalLink(
            platform = platform,
            url = web,
            webFallbackUrl = web,
            label = platformLabel(platform),
            kind = OfficialLinkKind.WEB,
            validated = validateOfficialUrl(platform, web),
        )
    }

    /** 官方外链播放器只用于发现/跳转，不能作为音源 Provider。 */
    fun bilibiliOfficialPlayer(bvid: String): OfficialExternalLink? {
        val normalized = bvid.trim().takeIf { BV_ID.matches(it) } ?: return null
        val url = "https://player.bilibili.com/player.html?bvid=$normalized"
        return OfficialExternalLink(
            platform = OfficialMusicPlatform.BILIBILI,
            url = url,
            webFallbackUrl = "https://www.bilibili.com/video/$normalized",
            label = "在 B 站官方播放器查看",
            kind = OfficialLinkKind.WEB,
            validated = validateOfficialUrl(OfficialMusicPlatform.BILIBILI, url),
        )
    }

    fun resolveUrl(
        platform: OfficialMusicPlatform,
        rawUrl: String,
        kind: OfficialLinkKind = OfficialLinkKind.WEB,
    ): OfficialExternalLink? {
        val url = rawUrl.trim()
        if (!validateOfficialUrl(platform, url)) return null
        val webFallback = when (platform) {
            OfficialMusicPlatform.BILIBILI -> url
            OfficialMusicPlatform.APPLE_MUSIC -> url
            OfficialMusicPlatform.SPOTIFY -> url
            OfficialMusicPlatform.YOUTUBE_MUSIC -> url
        }
        return OfficialExternalLink(
            platform = platform,
            url = url,
            webFallbackUrl = webFallback,
            label = platformLabel(platform),
            kind = kind,
            validated = true,
        )
    }

    fun validateOfficialUrl(platform: OfficialMusicPlatform, url: String): Boolean {
        val host = hostOf(url) ?: return false
        if (!url.startsWith("https://", ignoreCase = true)) return false
        if (url.any { it.isWhitespace() } || url.substringBefore('/').contains('@')) return false
        val allowed = when (platform) {
            OfficialMusicPlatform.BILIBILI -> setOf("www.bilibili.com", "player.bilibili.com", "search.bilibili.com", "m.bilibili.com")
            OfficialMusicPlatform.APPLE_MUSIC -> setOf("music.apple.com")
            OfficialMusicPlatform.SPOTIFY -> setOf("open.spotify.com")
            OfficialMusicPlatform.YOUTUBE_MUSIC -> setOf("music.youtube.com", "www.youtube.com", "youtube.com", "youtu.be")
        }
        return host in allowed
    }

    fun openMode(link: OfficialExternalLink, clientPlatform: SourcePlatform): OfficialLinkOpenMode {
        if (!link.validated) return OfficialLinkOpenMode.WEB_FALLBACK
        return when (clientPlatform) {
            SourcePlatform.ANDROID -> OfficialLinkOpenMode.ANDROID_APP_OR_BROWSER
            SourcePlatform.IOS -> OfficialLinkOpenMode.IOS_UNIVERSAL_LINK
            SourcePlatform.DESKTOP -> OfficialLinkOpenMode.DESKTOP_BROWSER
        }
    }

    private fun hostOf(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val rest = url.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank() || authority.contains('@')) return null
        val host = authority.substringBefore(':').lowercase()
        return host.takeIf { it.isNotBlank() }
    }

    private fun platformLabel(platform: OfficialMusicPlatform): String = when (platform) {
        OfficialMusicPlatform.BILIBILI -> "B 站官方页面"
        OfficialMusicPlatform.APPLE_MUSIC -> "Apple Music"
        OfficialMusicPlatform.SPOTIFY -> "Spotify"
        OfficialMusicPlatform.YOUTUBE_MUSIC -> "YouTube Music"
    }

    private fun encodeQuery(value: String): String {
        val bytes = value.encodeToByteArray()
        val builder = StringBuilder(bytes.size * 3)
        bytes.forEach { byte ->
            val valueInt = byte.toInt() and 0xFF
            val char = valueInt.toChar()
            if (char.isLetterOrDigit() && valueInt < 0x80 || char in "-_.~") {
                builder.append(char)
            } else {
                builder.append('%')
                builder.append(HEX[valueInt ushr 4])
                builder.append(HEX[valueInt and 0x0F])
            }
        }
        return builder.toString()
    }

    private const val HEX = "0123456789ABCDEF"
    private val BV_ID = Regex("BV[0-9A-Za-z]{10}")
}
