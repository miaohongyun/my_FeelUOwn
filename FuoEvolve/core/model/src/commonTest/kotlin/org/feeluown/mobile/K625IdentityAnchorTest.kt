package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.25-A 身份锚点与「原唱 XXX」注记单测。
 *
 * 直接守护 P0-1：翻唱不能被当成原唱，也不能写入原唱的跨平台 platformIds；
 * 专辑名含 Live 差异但标题/歌手/时长一致的同曲仍要能跨平台绑定。
 */
class K625IdentityAnchorTest {

    private fun jayChouQingTianAnchor() = TrackIdentityAnchor.fromMetadata(
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        durationMs = 269_000L,
    )

    @Test
    fun `晴天原唱注记翻唱被判 COVER 且不允许绑定周杰伦原唱锚点`() {
        val coverTitle = "晴天 (原唱 周杰伦)"
        val coverArtist = "RyaVocal"

        assertTrue(SongVersionMatcher.isCoverAnnotation(coverTitle, coverArtist))
        assertEquals("晴天", SongVersionMatcher.stripOriginalArtistAnnotation(coverTitle))
        assertEquals("晴天", CatalogTextNormalizer.normalizeTitle(coverTitle))
        val resolved = LibraryTrackIdentityResolver.resolve(coverTitle, coverArtist, album = "翻唱集")
        assertTrue(SongVersionKind.COVER in resolved.versionKinds)
        // 原唱录音身份与翻唱录音身份必须不同，绝不归并
        val original = LibraryTrackIdentityResolver.resolve("晴天", "周杰伦", album = "叶惠美")
        assertFalse(original.recordingKey == resolved.recordingKey)

        val anchor = jayChouQingTianAnchor()
        val match = anchor.match(coverTitle, coverArtist, durationMs = 269_000L)
        assertTrue(match.isCoverMismatch, "歌手无交集且带他人原唱标注 must be cover")
        assertFalse(match.isIdentityMatch)
        assertFalse(anchor.isBindable(coverTitle, coverArtist, durationMs = 269_000L))
    }

    @Test
    fun `原唱注记识别与剥离覆盖多种括号而正常括号不误判翻唱`() {
        for (annotation in listOf("(原唱 周杰伦)", "（原唱：周杰伦）", "[原唱 周杰伦]", "【原唱：周杰伦】")) {
            val title = "晴天 $annotation"
            assertEquals("周杰伦", SongVersionMatcher.originalArtistAnnotation(title), title)
            assertEquals("晴天", SongVersionMatcher.stripOriginalArtistAnnotation(title), title)
            assertEquals("晴天", CatalogTextNormalizer.normalizeTitle(title), title)
            assertTrue(SongVersionMatcher.isCoverAnnotation(title, "RyaVocal"), title)
            assertFalse(SongVersionMatcher.isCoverAnnotation(title, "周杰伦"), "$title 标注与歌手一致不应判翻唱")
        }
        // 正常标题含括号（电影插曲）且歌手就是周杰伦，不误判为翻唱
        val movieTitle = "晴天(电影插曲)"
        assertFalse(SongVersionMatcher.isCoverAnnotation(movieTitle, "周杰伦"))
        assertNull(SongVersionMatcher.originalArtistAnnotation(movieTitle))
        val anchor = jayChouQingTianAnchor()
        assertTrue(anchor.isBindable(movieTitle, "周杰伦", durationMs = 269_000L))
    }

    @Test
    fun `专辑名带 Live 差异但标题歌手时长一致可绑定而歌手不同同名翻唱不绑定`() {
        val anchor = jayChouQingTianAnchor()
        // 专辑名带 Live 字样，但标题/歌手/时长完全一致 —— 门禁允许跨平台绑定
        assertTrue(
            anchor.isBindable(
                title = "晴天",
                artists = "周杰伦",
                album = "叶惠美 (Live)",
                durationMs = 269_000L,
            ),
        )
        // 时长差在 max(3s, 2%) 内可绑定
        assertTrue(anchor.isBindable("晴天", "周杰伦", durationMs = 270_000L))
        // 歌手完全不同的同名翻唱不绑定
        assertFalse(anchor.isBindable("晴天", "RyaVocal", durationMs = 269_000L))
        // 时长差 > max(3s, 2%) 不绑定
        assertFalse(anchor.isBindable("晴天", "周杰伦", durationMs = 30_000L))
        // 伴奏/翻唱等硬版本冲突不绑定
        assertFalse(anchor.isBindable("晴天 (伴奏)", "周杰伦", durationMs = 269_000L))
        assertFalse(anchor.isBindable("晴天 (翻唱)", "周杰伦", durationMs = 269_000L))
    }

    @Test
    fun `锚点评分使原唱身份匹配优于翻唱且歌手权重最高`() {
        val anchor = TrackIdentityAnchor.fromMetadata("晴天", "周杰伦", durationMs = 269_000L)
        val original = anchor.match("晴天", "周杰伦", durationMs = 269_000L)
        val cover = anchor.match("晴天 (原唱 周杰伦)", "RyaVocal", durationMs = 269_000L)
        assertTrue(original.isIdentityMatch)
        assertTrue(original.score > cover.score)
        assertEquals("晴天", CatalogTextNormalizer.normalizeTitle("晴天 (原唱 周杰伦)"))
    }

    @Test
    fun `查询词带歌手名时锚点歌手匹配权重最高`() {
        val anchor = TrackIdentityAnchor.fromQuery("周杰伦 晴天")
        val jay = anchor.match("晴天", "周杰伦")
        val cover = anchor.match("晴天 (原唱 周杰伦)", "RyaVocal")
        assertTrue(jay.score > cover.score)
        assertTrue(cover.isCoverMismatch)
    }
}
