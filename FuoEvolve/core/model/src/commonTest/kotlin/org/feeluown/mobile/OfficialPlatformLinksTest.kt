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
}
