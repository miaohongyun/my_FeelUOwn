package org.feeluown.mobile.feature.onboarding

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * K6.25-D 包 D 必写单测：从设置页进入引导不意外改写搜索源集合。
 */
class K625OnboardingPreferencesTest {

    private fun current() = OnboardingProviderPreferences(
        enabledProviderIds = setOf("stellarwave-aggregate", "netease", "qqmusic", "bilibili"),
        searchProviderIds = setOf("stellarwave-aggregate", "bilibili"),
        recommendProviderIds = setOf("stellarwave-aggregate"),
        exploreProviderIds = setOf("bilibili"),
        mineProviderIds = setOf("netease"),
        smartReplacementProviderIds = setOf("stellarwave-aggregate"),
        unavailablePlaybackPolicy = "smart",
        smartReplacementMinScore = 0.55,
    )

    @Test
    fun `从设置页进入引导默认保留原有 searchProviderIds`() {
        val before = current()
        val after = onboardingProviderPreferences(
            current = before,
            selectedProviderIds = setOf("stellarwave-aggregate", "netease", "qqmusic", "bilibili"),
            contentProviderIds = setOf("stellarwave-aggregate", "netease", "qqmusic"),
            replacementProviderIds = setOf("stellarwave-aggregate"),
            smartReplacementEnabled = true,
            smartReplacementMinScore = 0.6,
            smartReplacePolicy = "smart",
            skipPolicy = "skip",
        )
        assertEquals(before.searchProviderIds, after.searchProviderIds)
        assertEquals(before.recommendProviderIds, after.recommendProviderIds)
        assertEquals(before.exploreProviderIds, after.exploreProviderIds)
        assertEquals(before.mineProviderIds, after.mineProviderIds)
    }

    @Test
    fun `用户明确改动内容源时才同步展示源集合`() {
        val content = setOf("stellarwave-aggregate", "netease", "qqmusic")
        val after = onboardingProviderPreferences(
            current = current(),
            selectedProviderIds = content + "bilibili",
            contentProviderIds = content,
            replacementProviderIds = setOf("stellarwave-aggregate"),
            smartReplacementEnabled = false,
            smartReplacementMinScore = 0.8,
            smartReplacePolicy = "smart",
            skipPolicy = "skip",
            contentProviderIdsChanged = true,
        )
        assertEquals(content, after.searchProviderIds)
        assertEquals("skip", after.unavailablePlaybackPolicy)
    }
}
