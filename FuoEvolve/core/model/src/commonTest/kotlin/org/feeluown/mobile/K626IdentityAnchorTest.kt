package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.26-B 身份锚点补漏单测：查询词歌手锚点提取、无注记翻唱降权、括号别名安全拆分。
 */
class K626IdentityAnchorTest {

    @Test
    fun `查询词带两个token时提取歌手锚点且规范化标题为歌名`() {
        val anchor = TrackIdentityAnchor.fromQuery("晴天 周杰伦")
        assertTrue("周杰伦" in anchor.artistKeys, "必须包含周杰伦规范化 key，实际=${anchor.artistKeys}")
        assertEquals("晴天", anchor.normalizedTitle)

        val lucky = anchor.match("晴天", "Lucky小爱", durationMs = 269_000L)
        val jay = anchor.match("晴天", "周杰伦", durationMs = 269_000L)
        assertTrue(lucky.isCoverMismatch, "歌手不在查询锚点内应判翻唱")
        assertFalse(lucky.isIdentityMatch)
        assertTrue(jay.isIdentityMatch, "周杰伦原唱应判身份匹配")
        assertTrue(jay.score > lucky.score + 0.3, "原唱分 ${jay.score} 必须远高于无注记翻唱分 ${lucky.score}")
    }

    @Test
    fun `多种查询写法都能提取周杰伦歌手锚点`() {
        for (query in listOf("周杰伦 晴天", "晴天 周杰伦", "周杰伦-晴天", "晴天 - 周杰伦", "晴天(周杰伦)", "周杰伦 晴天 原唱")) {
            val anchor = TrackIdentityAnchor.fromQuery(query)
            assertTrue("周杰伦" in anchor.artistKeys, "$query 必须包含周杰伦 key，实际=${anchor.artistKeys}")
            val jay = anchor.match("晴天", "周杰伦")
            val cover = anchor.match("晴天", "舟子")
            assertTrue(jay.score > cover.score, "$query 原唱分 ${jay.score} 应高于翻唱分 ${cover.score}")
            assertTrue(cover.isCoverMismatch, "$query 下无注记翻唱舟子应判翻唱")
        }
    }

    @Test
    fun `单词查询不硬猜歌手且给中性分不冒充原唱匹配`() {
        val anchor = TrackIdentityAnchor.fromQuery("晴天")
        assertTrue(anchor.artistKeys.isEmpty(), "单词查询不能硬猜歌手，实际=${anchor.artistKeys}")
        val jay = anchor.match("晴天", "周杰伦", durationMs = 269_000L)
        val lucky = anchor.match("晴天", "Lucky小爱", durationMs = 269_000L)
        assertFalse(jay.isIdentityMatch, "未确认歌手锚点时不得宣称身份匹配")
        assertFalse(lucky.isIdentityMatch)
        assertEquals(jay.score, lucky.score, "中性分下原唱与翻唱同分，交由排序层跨平台共识自举区分")
        assertFalse(lucky.isCoverMismatch, "未确认歌手锚点时不直接判翻唱")
    }

    @Test
    fun `括号别名安全拆分覆盖起风了原版艺名双向匹配`() {
        val keys = TrackIdentityAnchor.artistKeysOf("冯沁苑(买辣椒也用券)")
        assertTrue("冯沁苑" in keys, "必须拆出括号外主名，实际=$keys")
        assertTrue("买辣椒也用券" in keys, "必须拆出括号内别名，实际=$keys")

        val byAlias = TrackIdentityAnchor.fromMetadata("起风了", "买辣椒也用券", durationMs = 325_000L)
        assertTrue(
            byAlias.isBindable("起风了", "冯沁苑(买辣椒也用券)", durationMs = 325_000L),
            "别名锚点必须能绑定带括号别名的原版条目",
        )
        val byFullName = TrackIdentityAnchor.fromMetadata("起风了", "冯沁苑(买辣椒也用券)", durationMs = 325_000L)
        assertTrue(
            byFullName.isBindable("起风了", "买辣椒也用券", durationMs = 325_000L),
            "括号别名锚点必须能绑定仅写别名的条目",
        )
        assertFalse(
            byFullName.isBindable("起风了", "周深", durationMs = 325_000L),
            "与别名/主名都无交集的翻唱歌手不得绑定",
        )
    }

    @Test
    fun `括号内版本词不拆成歌手别名也不当原唱通行证`() {
        val coverArtistKeys = TrackIdentityAnchor.artistKeysOf("某人(翻唱版)")
        assertFalse("翻唱版" in coverArtistKeys, "翻唱版不得成为歌手别名：$coverArtistKeys")
        assertFalse("某人" in coverArtistKeys, "带翻唱版的括号外主名不得被拆成原唱绑定通行证：$coverArtistKeys")

        val liveKeys = TrackIdentityAnchor.artistKeysOf("周杰伦 (Live)")
        assertFalse("live" in liveKeys, "Live 不得成为歌手别名：$liveKeys")
        val instrumentalKeys = TrackIdentityAnchor.artistKeysOf("周杰伦 (伴奏)")
        assertFalse("伴奏" in instrumentalKeys, "伴奏不得成为歌手别名：$instrumentalKeys")

        val anchor = TrackIdentityAnchor.fromMetadata("晴天", "周杰伦", durationMs = 269_000L)
        assertFalse(anchor.isBindable("晴天", "某人(翻唱版)", durationMs = 269_000L))
        assertFalse(anchor.isBindable("晴天", "周杰伦 (Live)", durationMs = 269_000L))
    }
}
