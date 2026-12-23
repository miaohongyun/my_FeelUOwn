package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfficialPlatformLinksTest {
    @Test
    fun searchLinksEncodeChineseAndUseOfficialHosts() {
        OfficialMusicPlatform.entries.forEach { platform ->
            val link = OfficialPlatformLinks.search(platform, "周杰伦 晴天")
            assertTrue(link.validated, platform.name)
            assertTrue(link.url.startsWith("https://"), platform.name)
            assertTrue(link.url.contains("%E5%91%A8%E6%9D%B0%E4%BC%A6"), platform.name)
            assertEquals(link.url, link.webFallbackUrl)
        }
    }

    @Test
    fun rejectsNonOfficialHostAndCredentialBearingUrl() {
        assertFalse(OfficialPlatformLinks.validateOfficialUrl(OfficialMusicPlatform.SPOTIFY, "https://evil.example/track/1"))
        assertFalse(OfficialPlatformLinks.validateOfficialUrl(OfficialMusicPlatform.SPOTIFY, "https://open.spotify.com.evil.example/track/1"))
        assertFalse(OfficialPlatformLinks.validateOfficialUrl(OfficialMusicPlatform.SPOTIFY, "https://user:pass@open.spotify.com/track/1"))
        assertFalse(OfficialPlatformLinks.validateOfficialUrl(OfficialMusicPlatform.SPOTIFY, "http://open.spotify.com/track/1"))
        assertNull(OfficialPlatformLinks.resolveUrl(OfficialMusicPlatform.SPOTIFY, "javascript:alert(1)"))
    }

    @Test
    fun acceptsOfficialTrackUrlsAndRejectsWrongPlatform() {
        val apple = OfficialPlatformLinks.resolveUrl(
            OfficialMusicPlatform.APPLE_MUSIC,
            "https://music.apple.com/cn/song/123456",
        )
        assertNotNull(apple)
        assertTrue(apple.validated)
        assertEquals(OfficialLinkKind.WEB, apple.kind)

        assertNull(
            OfficialPlatformLinks.resolveUrl(
                OfficialMusicPlatform.SPOTIFY,
                "https://music.apple.com/cn/song/123456",
            ),
        )
    }

    @Test
    fun bilibiliPlayerOnlyAcceptsBvidAndDoesNotExtractAudio() {
        val player = OfficialPlatformLinks.bilibiliOfficialPlayer("BV1oTCjYsEmt")
        assertNotNull(player)
        assertTrue(player.validated)
        assertEquals("https://player.bilibili.com/player.html?bvid=BV1oTCjYsEmt", player.url)
        assertFalse(player.url.contains("audio", ignoreCase = true))
        assertNull(OfficialPlatformLinks.bilibiliOfficialPlayer("not-a-bvid"))
    }

    @Test
    fun openModeUsesPlatformAppropriateEntryAndWebFallback() {
        val valid = OfficialPlatformLinks.search(OfficialMusicPlatform.APPLE_MUSIC, "晴天")
        assertEquals(OfficialLinkOpenMode.ANDROID_APP_OR_BROWSER, OfficialPlatformLinks.openMode(valid, SourcePlatform.ANDROID))
        assertEquals(OfficialLinkOpenMode.IOS_UNIVERSAL_LINK, OfficialPlatformLinks.openMode(valid, SourcePlatform.IOS))
        assertEquals(OfficialLinkOpenMode.DESKTOP_BROWSER, OfficialPlatformLinks.openMode(valid, SourcePlatform.DESKTOP))
        assertEquals(
            OfficialLinkOpenMode.WEB_FALLBACK,
            OfficialPlatformLinks.openMode(valid.copy(validated = false), SourcePlatform.IOS),
        )
    }

    @Test
    fun k620_chinesePlatformSearchLinksUseOfficialHostsAndEncodeQuery() {
        val hosts = mapOf(
            OfficialMusicPlatform.NETEASE to "music.163.com",
            OfficialMusicPlatform.QQ_MUSIC to "y.qq.com",
            OfficialMusicPlatform.KUWO to "www.kuwo.cn",
            OfficialMusicPlatform.KUGOU to "www.kugou.com",
            OfficialMusicPlatform.MIGU to "music.migu.cn",
        )
        hosts.forEach { (platform, host) ->
            val link = OfficialPlatformLinks.search(platform, "平凡之路 朴树")
            assertTrue(link.validated, platform.name)
            assertTrue(link.url.startsWith("https://$host/"), platform.name)
            assertTrue(link.url.contains("%E5%B9%B3%E5%87%A1%E4%B9%8B%E8%B7%AF"), platform.name)
        }
        assertFalse(OfficialPlatformLinks.validateOfficialUrl(OfficialMusicPlatform.NETEASE, "https://music.163.com.evil.example/song?id=1"))
        assertFalse(OfficialPlatformLinks.validateOfficialUrl(OfficialMusicPlatform.QQ_MUSIC, "http://y.qq.com/n/ryqq/songDetail/abc"))
    }

    @Test
    fun k620_detailLinksOnlyAcceptValidIdsAndNeverCarryCredentials() {
        assertEquals(
            "https://music.163.com/song?id=28815250",
            OfficialPlatformLinks.detail(OfficialMusicPlatform.NETEASE, "28815250")?.url,
        )
        assertEquals(
            "https://y.qq.com/n/ryqq/songDetail/000T1Ws32MWrUj",
            OfficialPlatformLinks.detail(OfficialMusicPlatform.QQ_MUSIC, "000T1Ws32MWrUj")?.url,
        )
        assertNull(OfficialPlatformLinks.detail(OfficialMusicPlatform.NETEASE, "abc?cookie=1"))
        assertNull(OfficialPlatformLinks.detail(OfficialMusicPlatform.QQ_MUSIC, "../../etc/passwd"))
        assertNull(OfficialPlatformLinks.detail(OfficialMusicPlatform.SPOTIFY, "123"))
    }

    @Test
    fun k620_fallbackForTrackPrefersPlatformShareLinkThenSearch() {
        val wy = OfficialPlatformLinks.fallbackForTrack("stellarwave-aggregate", "stellarwave-aggregate:wy:28815250", "平凡之路", "朴树")
        assertNotNull(wy)
        assertEquals(OfficialMusicPlatform.NETEASE, wy.platform)
        assertEquals("https://music.163.com/song?id=28815250", wy.url)
        assertEquals("在官方音乐平台打开", wy.label)

        val tx = OfficialPlatformLinks.fallbackForTrack("publicweb-aggregate", "publicweb-aggregate:tx:000T1Ws32MWrUj", "平凡之路", "朴树")
        assertEquals(OfficialMusicPlatform.QQ_MUSIC, tx?.platform)
        assertEquals("https://y.qq.com/n/ryqq/songDetail/000T1Ws32MWrUj", tx?.url)

        // 平台未知时退回官方搜索页，不生成站外或带凭据链接。
        val unknown = OfficialPlatformLinks.fallbackForTrack("unknown-provider", "u1", "晴天", "周杰伦")
        assertNotNull(unknown)
        assertEquals(OfficialMusicPlatform.NETEASE, unknown.platform)
        assertTrue(unknown.url.startsWith("https://music.163.com/#/search/m/?s="))
        assertTrue(unknown.validated)
        assertFalse(unknown.url.contains("http://"))
    }
}
