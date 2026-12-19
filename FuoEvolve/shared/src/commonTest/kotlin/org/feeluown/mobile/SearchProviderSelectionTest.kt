package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchProviderSelectionTest {
    @Test
    fun freshInstallSearchesAllEnabledChineseDiscoverySources() {
        assertEquals(
            listOf(
                "netease", "qqmusic", "bilibili", "modeb", "jamendo",
                "changqing-independent", "stellarwave-independent", "yuanli-independent",
                "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
                "changqing-internetarchive", "tongyi-wikimedia",
                "yuningxi-incompetech", "fish-music-openmusicarchive",
                "suyin-audiomusic", "music-downloader-v6-legal",
            ),
            AppSettings().searchProviderIdsForFeature(),
        )
    }

    @Test
    fun k610ZeroPlayableSourcesAreDeprioritizedButRemainExplicitlySelectable() {
        // 老用户已启用这两个来源：默认搜索仍包含它们，但排到最后，不占默认搜索优先级。
        val legacy = AppSettings(
            enabledProviderIds = setOf(
                "netease", "yiyin-chinesepop", "xinghai-historical", "suyin-audiomusic",
            ),
            providerOrderIds = listOf("yiyin-chinesepop", "netease", "xinghai-historical", "suyin-audiomusic"),
        )
        assertEquals(
            listOf("netease", "suyin-audiomusic", "yiyin-chinesepop", "xinghai-historical"),
            legacy.searchProviderIdsForFeature(),
        )
        assertEquals(
            setOf("yiyin-chinesepop", "xinghai-historical"),
            DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS,
        )
        // 用户显式指定搜索来源时尊重其顺序，不擅自重排。
        val explicit = legacy.copy(searchProviderIds = setOf("yiyin-chinesepop", "netease"))
        assertEquals(
            listOf("yiyin-chinesepop", "netease"),
            explicit.searchProviderIdsForFeature(),
        )
    }

    @Test
    fun explicitSearchProviderSelectionIsRespected() {
        val settings = AppSettings(
            enabledProviderIds = setOf("netease", "qqmusic", "bilibili"),
            providerOrderIds = listOf("qqmusic", "netease", "bilibili"),
            searchProviderIds = setOf("qqmusic", "bilibili"),
        )

        assertEquals(
            listOf("qqmusic", "bilibili"),
            settings.searchProviderIdsForFeature(),
        )
    }

    @Test
    fun disabledProviderIsNeverIncludedInSearch() {
        val settings = AppSettings(
            enabledProviderIds = setOf("netease", "qqmusic"),
            providerOrderIds = listOf("netease", "qqmusic", "bilibili"),
            searchProviderIds = setOf("netease", "qqmusic", "bilibili"),
        )

        assertEquals(
            listOf("netease", "qqmusic"),
            settings.searchProviderIdsForFeature(),
        )
    }

    @Test
    fun allDisabledSelectionProducesNoSearchProviders() {
        val settings = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )

        assertTrue(settings.isAllProvidersDisabled(), "显式关闭全部音源应判定为全部关闭")
        assertTrue(
            settings.searchProviderIdsForFeature().isEmpty(),
            "K6.2.3：全部关闭后搜索来源必须为空，不得回退默认集",
        )
        assertFalse(settings.hasSearchProvider("netease"), "已关闭来源不得出现在搜索里")
    }

    @Test
    fun allDisabledFlagOnlyReflectsExplicitUserSelection() {
        // 首次安装 / 未显式控制：不算「全部关闭」。
        assertFalse(AppSettings().isAllProvidersDisabled())
        assertFalse(
            AppSettings(enabledProviderIds = emptySet(), providerSelectionUserControlled = false)
                .isAllProvidersDisabled(),
            "未显式控制的空集合会被归一化成默认集，不是全部关闭",
        )
        // 有启用来源：不算全部关闭（无论搜索是否有结果/网络是否报错）。
        assertFalse(
            AppSettings(enabledProviderIds = setOf("netease"), providerSelectionUserControlled = true)
                .isAllProvidersDisabled(),
        )
    }

    @Test
    fun reEnablingProviderRestoresSearch() {
        val disabled = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(disabled.searchProviderIdsForFeature().isEmpty())

        // 用户在设置里主动开启一个音源后，搜索恢复正常。
        val reEnabled = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS - "netease",
        )
        assertFalse(reEnabled.isAllProvidersDisabled())
        assertEquals(listOf("netease"), reEnabled.searchProviderIdsForFeature())
        assertTrue(reEnabled.hasSearchProvider("netease"))
    }

    @Test
    fun allDisabledCopyIsFamilyFriendly() {
        assertEquals("所有音源都已关闭", ALL_PROVIDERS_DISABLED_TITLE)
        assertTrue(ALL_PROVIDERS_DISABLED_MESSAGE.contains("开启至少一个音源"))
        assertEquals("去开启音源", ALL_PROVIDERS_DISABLED_ACTION)
        listOf("准入", "脚本", "Provider", "LX", "隔离", "BLOCK").forEach { term ->
            assertFalse(
                ALL_PROVIDERS_DISABLED_MESSAGE.contains(term),
                "空状态文案不应出现内部术语：$term",
            )
        }
    }
}
