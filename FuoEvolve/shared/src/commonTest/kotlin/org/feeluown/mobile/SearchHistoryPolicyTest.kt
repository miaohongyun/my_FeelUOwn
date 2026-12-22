package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** K6.16-D：搜索历史持久化规则与页面状态恢复测试。 */
class SearchHistoryPolicyTest {
    @Test
    fun blankKeywordDoesNotWriteHistory() {
        assertEquals(emptyList(), SearchHistoryPolicy.record(emptyList(), "   "))
        assertEquals(listOf("晴天"), SearchHistoryPolicy.record(listOf("晴天"), ""))
    }

    @Test
    fun sameKeywordIgnoreCaseIsNotDuplicated() {
        val first = SearchHistoryPolicy.record(emptyList(), "晴天")
        val second = SearchHistoryPolicy.record(first, " 晴天 ")
        assertEquals(listOf("晴天"), first)
        assertEquals(listOf("晴天"), second)
        val englishFirst = SearchHistoryPolicy.record(emptyList(), "Hello")
        val englishSecond = SearchHistoryPolicy.record(englishFirst, " HELLO ")
        assertEquals(1, englishSecond.size)
        assertEquals("HELLO", englishSecond.single())
    }

    @Test
    fun reSearchMovesExistingKeywordToTopWithoutDuplication() {
        val history = SearchHistoryPolicy.record(
            SearchHistoryPolicy.record(SearchHistoryPolicy.record(emptyList(), "晴天"), "稻香"),
            "夜曲",
        )
        assertEquals(listOf("夜曲", "稻香", "晴天"), history)
        val after = SearchHistoryPolicy.record(history, "稻香")
        assertEquals(listOf("稻香", "夜曲", "晴天"), after)
    }

    @Test
    fun historyIsCappedAtLimit() {
        var history = emptyList<String>()
        repeat(30) { index -> history = SearchHistoryPolicy.record(history, "关键词$index") }
        assertEquals(MAX_SEARCH_HISTORY_ITEMS, history.size)
        assertEquals("关键词29", history.first())
    }

    @Test
    fun removeDeletesOnlyMatchingKeyword() {
        val history = SearchHistoryPolicy.record(SearchHistoryPolicy.record(emptyList(), "晴天"), "稻香")
        assertEquals(listOf("晴天"), SearchHistoryPolicy.remove(history, "稻香"))
        assertEquals(listOf("晴天"), SearchHistoryPolicy.remove(history, " 稻香 "))
    }

    @Test
    fun corruptHistoryPayloadIsIgnoredSafely() {
        assertEquals(emptyList(), SearchHistoryPolicy.load("{not-json"))
        assertEquals(emptyList(), SearchHistoryPolicy.load("null"))
        assertEquals(emptyList(), decodeSearchHistory(""))
    }

    @Test
    fun decodeDeduplicatesAndTrimsStoredEntries() {
        assertEquals(
            listOf("晴天", "稻香"),
            decodeSearchHistory("""[" 晴天 ", "", "晴天", "稻香"]"""),
        )
    }

    @Test
    fun encodeDecodeRoundTripPreservesOrder() {
        val history = SearchHistoryPolicy.record(
            SearchHistoryPolicy.record(emptyList(), "晴天"),
            "稻香",
        )
        assertEquals(history, SearchHistoryPolicy.load(encodeSearchHistory(history)))
    }

    @Test
    fun normalizeStripsBlankAndDuplicateEntries() {
        assertEquals(
            listOf("晴天", "稻香"),
            SearchHistoryPolicy.normalize(listOf(" 晴天 ", "晴天", "", "稻香", "  ")),
        )
    }
}
