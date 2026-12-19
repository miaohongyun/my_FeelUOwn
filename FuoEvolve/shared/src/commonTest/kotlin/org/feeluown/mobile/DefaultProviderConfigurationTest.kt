package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DefaultProviderConfigurationTest {
    @Test
    fun freshInstallEnablesChineseMusicDiscoverySources() {
        assertEquals(
            setOf(
                "netease", "qqmusic", "bilibili", "modeb", "jamendo",
                "changqing-independent", "stellarwave-independent", "yuanli-independent",
                // K6.6：长青第二来源、念心完整曲目、全豆要独立替代。
                "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
                // K6.7：长青中文增强 Internet Archive、统一音乐源替代 Wikimedia Commons、
                // 玉宁熙替代 Incompetech、Fish-Music 替代 Open Music Archive。
                "changqing-internetarchive", "tongyi-wikimedia",
                "yuningxi-incompetech", "fish-music-openmusicarchive",
                // K6.10：K6.8 忆音/星海替代源真实可播放为 0，不再默认启用（目标与注册保留）。
                // K6.9：溯音替代与音乐下载器 V6 合法下载路径。
                "suyin-audiomusic", "music-downloader-v6-legal",
            ),
            DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(DEFAULT_ENABLED_PROVIDER_IDS))
        assertTrue("ytmusic" in DEFAULT_PROVIDER_ORDER_IDS)
        assertTrue("ytmusic" !in DEFAULT_ENABLED_PROVIDER_IDS)
        assertTrue("nianxin-preview" !in DEFAULT_ENABLED_PROVIDER_IDS, "30 秒试听不是完整曲目，不默认启用")
        assertTrue("fish-music-openverse" !in DEFAULT_ENABLED_PROVIDER_IDS, "匿名检索空结果/429 限流的来源不默认启用")
    }

    @Test
    fun jamendoIsEnabledByDefaultForOutOfBoxUse() {
        assertTrue("jamendo" in DEFAULT_ENABLED_PROVIDER_IDS,
            "开放曲库应默认启用，家人安装后无需进设置页找开关")
        assertTrue(DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V1))
    }

    @Test
    fun k65VerifiedIndependentProvidersAreEnabledByDefault() {
        assertTrue(
            DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V2),
            "通过真实搜索 / URL 重取 / 音频响应验收的独立替代 Provider 必须开箱即用",
        )
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf("changqing-independent", "stellarwave-independent", "yuanli-independent")
        assertEquals(expected, expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }, "默认搜索顺序必须稳定")
    }

    @Test
    fun k66VerifiedIndependentProvidersAreEnabledByDefault() {
        assertTrue(
            DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V3),
            "K6.6 通过真实搜索 / URL 重取 / 音频响应验收的独立替代 Provider 必须开箱即用",
        )
        assertEquals(
            setOf("changqing-fma", "nianxin-scottbuckley", "qdy-opengameart"),
            PROVIDER_DEFAULTS_ADDED_IN_V3,
        )
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf(
            "changqing-independent", "stellarwave-independent", "yuanli-independent",
            "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
        )
        assertEquals(
            expected,
            expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE },
            "K6.6 新增默认源必须排在既有默认源之后，保持默认搜索顺序稳定",
        )
        assertTrue("nianxin-preview" !in DEFAULT_PROVIDER_ORDER_IDS, "试听源不得占用默认搜索顺序")
    }

    @Test
    fun k67VerifiedProvidersAreEnabledByDefault() {
        assertTrue(
            DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V4),
            "K6.7 完成桌面真实搜索 / 重取 / 音频响应 / 解码验收的 Provider 必须开箱即用",
        )
        assertEquals(
            setOf(
                "changqing-internetarchive", "tongyi-wikimedia",
                "yuningxi-incompetech", "fish-music-openmusicarchive",
            ),
            PROVIDER_DEFAULTS_ADDED_IN_V4,
        )
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, "K6.10 不新增默认源，保留 v6 迁移基线")
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf(
            "changqing-independent", "stellarwave-independent", "yuanli-independent",
            "changqing-fma", "nianxin-scottbuckley", "qdy-opengameart",
            "changqing-internetarchive", "tongyi-wikimedia",
            "yuningxi-incompetech", "fish-music-openmusicarchive",
        )
        assertEquals(
            expected,
            expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE },
            "K6.7 新增默认源必须排在既有默认源之后，保持默认搜索顺序稳定",
        )
        // 因上游限流未通过验收的来源不得默认启用。
        listOf("fish-music-openverse").forEach { id ->
            assertTrue(id !in DEFAULT_ENABLED_PROVIDER_IDS, "$id 未通过验收，不得默认启用")
            assertTrue(id !in DEFAULT_PROVIDER_ORDER_IDS, "$id 未默认启用，不得占用默认搜索顺序")
            assertTrue(id !in PROVIDER_DEFAULTS_ADDED_IN_V4, "$id 不得进入 v4 迁移新增集合")
        }
        assertTrue("nianxin-preview" !in DEFAULT_PROVIDER_ORDER_IDS, "试听源不得占用默认搜索顺序")
    }

    @Test
    fun k68ChineseProvidersAreKeptRegisteredButNotDefaultEnabledInK610() {
        assertEquals(
            setOf("yiyin-chinesepop", "xinghai-historical"),
            PROVIDER_DEFAULTS_ADDED_IN_V5,
            "v5 迁移基线不改；老用户既有配置不被改写",
        )
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        assertEquals(
            listOf("yiyin-chinesepop", "xinghai-historical"),
            PROVIDER_DEFAULTS_ADDED_IN_V5.sortedBy { orderIndex[it] ?: Int.MAX_VALUE },
        )
        PROVIDER_DEFAULTS_ADDED_IN_V5.forEach { id ->
            assertTrue(id !in DEFAULT_ENABLED_PROVIDER_IDS, "$id 权利隔离后真实可播放为 0，新安装不得默认启用")
            assertTrue(id in DEFAULT_PROVIDER_ORDER_IDS, "$id 必须保留默认顺序，便于用户显式开启")
        }
    }

    @Test
    fun k69VerifiedProvidersAreEnabledByDefault() {
        assertEquals(
            setOf("suyin-audiomusic", "music-downloader-v6-legal"),
            PROVIDER_DEFAULTS_ADDED_IN_V6,
        )
        assertTrue(DEFAULT_ENABLED_PROVIDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V6))
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf("suyin-audiomusic", "music-downloader-v6-legal")
        assertEquals(expected, expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE })
    }

    @Test
    fun k610RemovesZeroPlayableSourcesFromFreshDefaults() {
        assertEquals(17, DEFAULT_ENABLED_PROVIDER_IDS.size)
        assertEquals(21, DEFAULT_PROVIDER_ORDER_IDS.size)
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(DEFAULT_ENABLED_PROVIDER_IDS))
        assertTrue(DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS.all { it in DEFAULT_PROVIDER_ORDER_IDS })
    }

    @Test
    fun defaultSettingsUseTheConfiguredProviderSet() {
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, AppSettings().enabledProviderIds)
        assertEquals(DEFAULT_PROVIDER_ORDER_IDS, AppSettings().providerOrderIds)
    }
}
