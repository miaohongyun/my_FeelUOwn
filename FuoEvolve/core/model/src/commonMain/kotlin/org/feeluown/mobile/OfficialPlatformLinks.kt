package org.feeluown.mobile

import kotlinx.serialization.Serializable

@Serializable
enum class OfficialMusicPlatform {
    BILIBILI,
    APPLE_MUSIC,
    SPOTIFY,
    YOUTUBE_MUSIC,
    NETEASE,
    QQ_MUSIC,
    KUWO,
    KUGOU,
    MIGU,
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
 *
 * K6.20：新增网易云音乐 / QQ 音乐 / 酷我 / 酷狗 / 咪咕的官方搜索页与公开歌曲分享页，
 * 用于「在官方音乐平台打开」兜底；链接必须由用户主动点击，不自动打开、不自动跳转，
 * 也不计入 App 内完整播放成功率。
 */
object OfficialPlatformLinks {
    fun search(platform: OfficialMusicPlatform, query: String): OfficialExternalLink {
        val encoded = encodeQuery(query.trim())
        val web = when (platform) {
            OfficialMusicPlatform.BILIBILI -> "https://search.bilibili.com/all?keyword=$encoded"
            OfficialMusicPlatform.APPLE_MUSIC -> "https://music.apple.com/cn/search?term=$encoded"
            OfficialMusicPlatform.SPOTIFY -> "https://open.spotify.com/search/$encoded"
            OfficialMusicPlatform.YOUTUBE_MUSIC -> "https://music.youtube.com/search?q=$encoded"
            OfficialMusicPlatform.NETEASE -> "https://music.163.com/#/search/m/?s=$encoded&type=1"
            OfficialMusicPlatform.QQ_MUSIC -> "https://y.qq.com/n/ryqq/search?w=$encoded&t=song"
            OfficialMusicPlatform.KUWO -> "https://www.kuwo.cn/search/list?key=$encoded"
            OfficialMusicPlatform.KUGOU -> "https://www.kugou.com/yy/html/search.html#searchType=song&searchKeyWord=$encoded"
            OfficialMusicPlatform.MIGU -> "https://music.migu.cn/v3/search?keyword=$encoded"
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

    /**
     * K6.20：已知平台歌曲 ID 时生成公开分享页链接（网页）；ID 形态不合法返回 null。
     * 不生成 App Scheme，不携带任何用户凭据。
     */
    fun detail(platform: OfficialMusicPlatform, rawId: String): OfficialExternalLink? {
        val id = rawId.trim()
        if (id.isEmpty()) return null
        val web = when (platform) {
            OfficialMusicPlatform.NETEASE -> id.takeIf { NUMERIC_ID.matches(it) }?.let { "https://music.163.com/song?id=$it" }
            OfficialMusicPlatform.QQ_MUSIC -> id.takeIf { SONG_MID.matches(it) }?.let { "https://y.qq.com/n/ryqq/songDetail/$it" }
            OfficialMusicPlatform.KUWO -> id.takeIf { NUMERIC_ID.matches(it) }?.let { "https://www.kuwo.cn/play_detail/$it" }
            OfficialMusicPlatform.KUGOU -> id.takeIf { FILE_HASH.matches(it) }?.let { "https://www.kugou.com/song/#hash=$it" }
            OfficialMusicPlatform.MIGU -> id.takeIf { SONG_MID.matches(it) }?.let { "https://music.migu.cn/v3/music/song/$it" }
            OfficialMusicPlatform.BILIBILI -> id.takeIf { BV_ID.matches(it) }?.let { "https://www.bilibili.com/video/$it" }
            else -> null
        } ?: return null
        return OfficialExternalLink(
            platform = platform,
            url = web,
            webFallbackUrl = web,
            label = "在官方音乐平台打开",
            kind = OfficialLinkKind.WEB,
            validated = validateOfficialUrl(platform, web),
        )
    }

    /**
     * K6.20：为「搜索到但 App 内无法播放」的歌曲生成官方平台兜底链接。
     *
     * 规则：优先使用该来源所属平台的公开歌曲分享页；平台未知或 ID 形态不符时退回官方搜索页
     * （已知平台用该平台搜索，未知平台默认网易云音乐搜索）。返回的链接只用于用户主动点击。
     */
    fun fallbackForTrack(
        providerId: String?,
        trackId: String?,
        title: String,
        artist: String,
    ): OfficialExternalLink? {
        val query = listOf(title.trim(), artist.trim()).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return null
        val platform = platformForSource(providerId, trackId)
        val songId = songIdFor(trackId, platform)
        val base = (platform?.let { p -> songId?.let { detail(p, it) } })
            ?: search(platform ?: OfficialMusicPlatform.NETEASE, query)
        return base.copy(label = "在官方音乐平台打开")
    }

    /** 由 Provider ID 或聚合身份（`<source>:<platform>:<songId>`）推断所属官方平台。 */
    fun platformForSource(providerId: String?, trackId: String?): OfficialMusicPlatform? {
        val pid = providerId?.trim()?.lowercase().orEmpty()
        when {
            pid.contains("bilibili") -> return OfficialMusicPlatform.BILIBILI
            pid.contains("netease") || pid.contains("163") -> return OfficialMusicPlatform.NETEASE
            pid.contains("qqmusic") -> return OfficialMusicPlatform.QQ_MUSIC
            pid.contains("kuwo") -> return OfficialMusicPlatform.KUWO
            pid.contains("kugou") -> return OfficialMusicPlatform.KUGOU
            pid.contains("migu") -> return OfficialMusicPlatform.MIGU
        }
        val segments = trackId.orEmpty().trim().lowercase().split(':')
        val platformSegment = when {
            segments.size >= 3 -> segments[segments.size - 2]
            segments.size == 2 -> segments[0]
            else -> return null
        }
        return when (platformSegment) {
            "wy", "netease" -> OfficialMusicPlatform.NETEASE
            "tx", "qq", "qqmusic" -> OfficialMusicPlatform.QQ_MUSIC
            "kw", "kuwo" -> OfficialMusicPlatform.KUWO
            "kg", "kugou" -> OfficialMusicPlatform.KUGOU
            "mg", "migu" -> OfficialMusicPlatform.MIGU
            "bilibili", "bili" -> OfficialMusicPlatform.BILIBILI
            else -> null
        }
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
        return OfficialExternalLink(
            platform = platform,
            url = url,
            webFallbackUrl = url,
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
            OfficialMusicPlatform.NETEASE -> setOf("music.163.com")
            OfficialMusicPlatform.QQ_MUSIC -> setOf("y.qq.com")
            OfficialMusicPlatform.KUWO -> setOf("www.kuwo.cn")
            OfficialMusicPlatform.KUGOU -> setOf("www.kugou.com")
            OfficialMusicPlatform.MIGU -> setOf("music.migu.cn")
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

    private fun songIdFor(trackId: String?, platform: OfficialMusicPlatform?): String? {
        val segments = trackId.orEmpty().trim().split(':')
        if (segments.size >= 3) {
            val platformSegment = segments[segments.size - 2].lowercase()
            val matches = when (platform) {
                OfficialMusicPlatform.NETEASE -> platformSegment in setOf("wy", "netease")
                OfficialMusicPlatform.QQ_MUSIC -> platformSegment in setOf("tx", "qq", "qqmusic")
                OfficialMusicPlatform.KUWO -> platformSegment in setOf("kw", "kuwo")
                OfficialMusicPlatform.KUGOU -> platformSegment in setOf("kg", "kugou")
                OfficialMusicPlatform.MIGU -> platformSegment in setOf("mg", "migu")
                else -> false
            }
            if (matches) return segments.last().takeIf { it.isNotBlank() }
        }
        if (segments.size == 2) return segments[1].takeIf { it.isNotBlank() }
        return null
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
        OfficialMusicPlatform.NETEASE -> "网易云音乐"
        OfficialMusicPlatform.QQ_MUSIC -> "QQ 音乐"
        OfficialMusicPlatform.KUWO -> "酷我音乐"
        OfficialMusicPlatform.KUGOU -> "酷狗音乐"
        OfficialMusicPlatform.MIGU -> "咪咕音乐"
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
    private val NUMERIC_ID = Regex("\\d{1,20}")
    private val SONG_MID = Regex("[0-9A-Za-z]{4,32}")
    private val FILE_HASH = Regex("[0-9A-Fa-f]{16,40}")
}
