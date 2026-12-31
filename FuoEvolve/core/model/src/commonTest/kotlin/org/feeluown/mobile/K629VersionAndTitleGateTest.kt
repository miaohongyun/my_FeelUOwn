package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.29-B1/B2：版本词表、DJ/变体识别、严格标题与跨平台绑定门禁测试。
 *
 * 全部驱动真实 [SongVersionMatcher]、[CatalogTextNormalizer] 与 [TrackIdentityAnchor]，
 * 不触网络，覆盖 12-29/12-30 实测踩坑样本。
 */
class K629VersionAndTitleGateTest {

    @Test
    fun `DJ阿若版与DJ空格版均识别为REMIX并剥离标题`() {
        val samples = listOf(
            "云烟成雨 (DJ 阿若版)",
            "云烟成雨 (DJ阿若版)",
            "云烟成雨 DJ 阿若版",
            "云烟成雨（DJ 阿若版）",
            "云烟成雨【DJ阿若】",
        )
        samples.forEach { title ->
            assertEquals(setOf(SongVersionKind.REMIX), SongVersionMatcher.kindsOf(title), title)
            assertEquals("云烟成雨", CatalogTextNormalizer.normalizeTitle(title), "剥离后标题应还原为原歌名：$title")
        }
        assertEquals(setOf(SongVersionKind.REMIX), SongVersionMatcher.kindsOf("匆匆那年 dj版"))
        assertEquals("匆匆那年", CatalogTextNormalizer.normalizeTitle("匆匆那年 dj版"))
        // 普通英文单词内部字母组合不得误命中 dj 整词。
        assertFalse(SongVersionKind.REMIX in SongVersionMatcher.kindsOf("Adjust 晴天"))
    }

    @Test
    fun `女声童声深情催泪乐团重生等带版后缀识别为VERSION_VARIANT且无标签误判`() {
        val variants = listOf(
            "女声版", "温柔女声版", "童声版", "深情版", "催泪版", "氛围和声版",
            "乐团版", "重生版", "烟嗓版", "戏腔版", "男声版", "乐队版", "抒情版",
        )
        variants.forEach { marker ->
            val title = "晴天 ($marker)"
            assertEquals(setOf(SongVersionKind.VERSION_VARIANT), SongVersionMatcher.kindsOf(title), title)
            assertEquals("晴天", CatalogTextNormalizer.normalizeTitle(title), title)
        }
        // 裸词不加入全局 CJK 子串，避免正常歌名误伤。
        assertTrue(SongVersionMatcher.kindsOf("女声", "深情", "温柔").isEmpty())
        assertEquals("晴天", CatalogTextNormalizer.normalizeTitle("晴天 (女声)"))
    }

    @Test
    fun `完整版后缀不误判为变体`() {
        assertTrue(SongVersionMatcher.kindsOf("晴天 (完整版)").isEmpty())
        assertFalse(SongVersionKind.VERSION_VARIANT in SongVersionMatcher.kindsOf("晴天 (完整版)"))
        assertTrue(SongVersionMatcher.kindsOf("告白气球 (完整版)").isEmpty())
    }

    @Test
    fun `专辑名演唱会不误伤标题无版本词的录音室候选`() {
        val anchor = TrackIdentityAnchor.fromQuery("晴天 周杰伦")
        val clean = anchor.match("晴天", "周杰伦", album = "周杰伦演唱会", durationMs = 269_000L)
        assertFalse(clean.versionConflict, "专辑名含演唱会不得让标题干净的录音室候选判版本冲突")
        assertFalse(clean.reason.contains("versionConflict=true"))
        val live = anchor.match("晴天 (Live)", "周杰伦", album = "周杰伦演唱会", durationMs = 269_000L)
        assertTrue(live.versionConflict)
        assertTrue(live.titleMatched)
        assertTrue(live.titleExact)
    }

    @Test
    fun `中文尾部带版正则修复后可剥离`() {
        assertEquals("晴天", CatalogTextNormalizer.normalizeTitle("晴天 (中文版)"))
        assertEquals(setOf(SongVersionKind.LANGUAGE_VARIANT), SongVersionMatcher.kindsOf("晴天 (中文版)"))
        assertEquals("晴天", CatalogTextNormalizer.normalizeTitle("晴天 中文版"))
    }

    @Test
    fun `两字歌名不再因子串撞别歌`() {
        val cases = listOf(
            "夜曲" to "月半小夜曲",
            "后来" to "后来的我们",
            "模特" to "李白",
        )
        cases.forEach { (query, candidate) ->
            val m = TrackIdentityAnchor.fromQuery(query).match(candidate, "任意歌手")
            assertFalse(m.titleMatched, "严口径下「$query」不得与「$candidate」标题匹配")
            assertFalse(m.titleExact)
        }
        // 同标题 Live 版本标题匹配但版本冲突，不得判为身份匹配。
        val live = TrackIdentityAnchor.fromQuery("夜曲").match("夜曲 (Live)", "周杰伦")
        assertTrue(live.titleExact)
        assertTrue(live.versionConflict)
        assertFalse(live.isIdentityMatch)
        val exact = TrackIdentityAnchor.fromQuery("夜曲").match("夜曲", "周杰伦")
        assertTrue(exact.titleExact)
        assertTrue(exact.titleMatched)
    }

    @Test
    fun `影视主题曲括号剥离但不算版本变体`() {
        val title = "平凡之路 (电影后会无期主题曲)"
        assertEquals("平凡之路", CatalogTextNormalizer.normalizeTitle(title))
        assertTrue(SongVersionMatcher.kindsOf(title).isEmpty())
        assertEquals("晴天", CatalogTextNormalizer.normalizeTitle("晴天 (电视剧片尾曲)"))
    }

    @Test
    fun `isBindable拒绝LiveDJ与变体ID混入原唱组`() {
        val anchor = TrackIdentityAnchor.fromMetadata("云烟成雨", "房东的猫", durationMs = 240_000L)
        val rejected = listOf(
            "云烟成雨 (DJ 阿若版)",
            "云烟成雨 (Live)",
            "云烟成雨 (女声版)",
            "云烟成雨 (深情版)",
        )
        rejected.forEach { title ->
            assertFalse(anchor.isBindable(title, "房东的猫", durationMs = 240_000L), title)
        }
        assertTrue(anchor.isBindable("云烟成雨", "房东的猫", durationMs = 240_000L))
        // 锚点本身显式带 Live 时允许绑 Live 候选，双向对称。
        val liveAnchor = TrackIdentityAnchor.fromMetadata("云烟成雨 (Live)", "房东的猫", durationMs = 240_000L)
        assertTrue(liveAnchor.isBindable("云烟成雨 (Live)", "房东的猫", durationMs = 240_000L))
        assertFalse(liveAnchor.isBindable("云烟成雨", "房东的猫", durationMs = 240_000L))
    }

    @Test
    fun `isBindable拒绝空歌手字段绑定到显式歌手锚点`() {
        val anchor = TrackIdentityAnchor.fromMetadata("岁月神偷", "金玟岐", durationMs = 248_013L)
        assertFalse(anchor.isBindable("岁月神偷", "", durationMs = 248_013L))
        assertFalse(anchor.isBindable("腻味", "金玟岐", durationMs = 248_013L))
        assertTrue(anchor.isBindable("岁月神偷", "金玟岐", durationMs = 248_013L))
        val queryAnchor = TrackIdentityAnchor.fromQuery("岁月神偷 金玟岐")
        assertFalse(queryAnchor.isBindable("岁月神偷", "", durationMs = 248_013L))
    }

    @Test
    fun `AnchorMatchResult暴露结构化标题与版本字段`() {
        val anchor = TrackIdentityAnchor.fromQuery("晴天 周杰伦")
        val exact = anchor.match("晴天", "周杰伦")
        assertTrue(exact.titleExact)
        assertTrue(exact.titleMatched)
        assertTrue(exact.artistMatched)
        assertFalse(exact.versionConflict)
        assertTrue(exact.titleScore >= 0.5)
        val variant = anchor.match("晴天 (女声版)", "周杰伦")
        assertTrue(variant.titleMatched)
        assertTrue(variant.versionConflict)
        assertFalse(variant.isIdentityMatch)
    }
}
