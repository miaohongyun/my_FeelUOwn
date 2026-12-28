package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.27-B1 身份去撞车与合辑防护单测。
 *
 * 覆盖三类历史假原唱根因：
 * 1. 歌名撞歌手字段（`title=告白气球 / artist=告白气球`）成为歌手通行证；
 * 2. 多歌手串/合辑/直播剪辑（`Jxbb;刘若英`、`船长—每晚8点弹唱直播,孙燕姿`）沾边即过；
 * 3. 英文分号 `;` 未被拆分。
 */
class K627TrackIdentityAnchorTest {

    @Test
    fun `歌名撞歌手字段判为翻唱且不当歌手匹配`() {
        val anchor = TrackIdentityAnchor.fromQuery("告白气球 周杰伦")
        val fake = anchor.match("告白气球", "告白气球", durationMs = 215_000L)
        val real = anchor.match("告白气球", "周杰伦", durationMs = 215_000L)
        assertTrue(fake.isCoverMismatch, "歌手字段恰好等于歌名时应判翻唱，实际=${fake.reason}")
        assertFalse(fake.isIdentityMatch)
        assertTrue(anchor.effectiveArtistIntersection("告白气球", "告白气球").isEmpty(), "有效歌手交集必须为空")
        assertTrue(real.isIdentityMatch, "周杰伦原唱应身份匹配，实际=${real.reason}")
        assertTrue(real.score > fake.score + 0.3, "原唱分 ${real.score} 应远高于撞车分 ${fake.score}")
    }

    @Test
    fun `歌手在前与歌名在前两种词序对原唱对称`() {
        for (query in listOf("周杰伦 晴天", "晴天 周杰伦")) {
            val anchor = TrackIdentityAnchor.fromQuery(query)
            val jay = anchor.match("晴天", "周杰伦", durationMs = 269_000L)
            assertTrue(jay.isIdentityMatch, "$query 下周杰伦《晴天》应身份匹配，实际=${jay.reason}")
            assertFalse(jay.isCoverMismatch, "$query 下周杰伦原唱不应判翻唱")
        }
    }

    @Test
    fun `英文分号被拆成多歌手key`() {
        val keys = TrackIdentityAnchor.artistKeysOf("Jxbb;刘若英")
        assertTrue("jxbb" in keys, "英文分号后必须拆出 jxbb，实际=$keys")
        assertTrue("刘若英" in keys, "英文分号后必须拆出刘若英，实际=$keys")
    }

    @Test
    fun `多歌手合辑直播剪辑串全部判合辑且不可绑定`() {
        val cases = listOf(
            Triple("后来 刘若英", "后来", "Jxbb;刘若英"),
            Triple("遇见 孙燕姿", "遇见", "船长—每晚8点弹唱直播,孙燕姿"),
            Triple("云烟成雨 房东的猫", "云烟成雨", "吃一颗糖,房东的猫"),
        )
        for ((query, title, artists) in cases) {
            val anchor = TrackIdentityAnchor.fromQuery(query)
            val match = anchor.match(title, artists)
            assertTrue(
                TrackIdentityAnchor.isCompilationOrMultiArtistEntry(title, artists, anchor.artistKeys),
                "$artists 必须判为合辑/多陌生主名串",
            )
            assertTrue(match.isCoverMismatch, "$artists 必须判翻唱/非原唱，实际=${match.reason}")
            assertFalse(anchor.isBindable(title, artists), "$artists 不得绑定进干净原唱跨平台组")
        }
    }

    @Test
    fun `干净原唱与括号别名正常绑定不受合辑防护误伤`() {
        val later = TrackIdentityAnchor.fromQuery("后来 刘若英")
        assertTrue(later.isBindable("后来", "刘若英", durationMs = 300_000L))
        assertFalse(TrackIdentityAnchor.isCompilationOrMultiArtistEntry("后来", "刘若英", later.artistKeys))

        val meet = TrackIdentityAnchor.fromQuery("遇见 孙燕姿")
        assertTrue(meet.isBindable("遇见", "孙燕姿", durationMs = 221_000L))
        assertFalse(TrackIdentityAnchor.isCompilationOrMultiArtistEntry("遇见", "孙燕姿", meet.artistKeys))

        val wind = TrackIdentityAnchor.fromMetadata("起风了", "买辣椒也用券", durationMs = 325_000L)
        assertTrue(
            wind.isBindable("起风了", "冯沁苑(买辣椒也用券)", durationMs = 325_000L),
            "括号别名不是多歌手串，必须正常绑定",
        )
        assertFalse(
            TrackIdentityAnchor.isCompilationOrMultiArtistEntry("起风了", "冯沁苑(买辣椒也用券)", wind.artistKeys),
        )
    }

    @Test
    fun `feat真合唱主歌手在锚点内豁免合辑判定`() {
        val anchor = TrackIdentityAnchor.fromQuery("告白气球 周杰伦")
        val feat = "周杰伦 feat. 蔡依林"
        assertFalse(
            TrackIdentityAnchor.isCompilationOrMultiArtistEntry("告白气球", feat, anchor.artistKeys),
            "主歌手在锚点内的 feat 真合唱不应被一刀切判成合辑",
        )
        assertTrue(anchor.isBindable("告白气球", feat, durationMs = 215_000L))
    }
}
