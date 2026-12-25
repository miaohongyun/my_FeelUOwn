package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DefaultProviderConfigurationTest {
    @Test
    fun k624FreshInstallEnablesConvergedChineseDiscoverySources() {
        // K6.24：零配置默认收敛为少而精的中文有效来源，主中文聚合源承载统一后端池。
        assertEquals(
            setOf("stellarwave-aggregate", "netease", "qqmusic", "bilibili"),
            DEFAULT_ENABLED_PROVIDER_IDS,
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(DEFAULT_ENABLED_PROVIDER_IDS))
        assertEquals(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID, DEFAULT_PROVIDER_ORDER_IDS.first(),
            "主中文聚合源必须排在中文来源前列，不再拿 Int.MAX_VALUE")
        assertTrue("ytmusic" in DEFAULT_PROVIDER_ORDER_IDS)
        assertTrue("ytmusic" !in DEFAULT_ENABLED_PROVIDER_IDS)
        assertTrue("nianxin-preview" !in DEFAULT_ENABLED_PROVIDER_IDS, "30 秒试听不是完整曲目，不默认启用")
        assertTrue("fish-music-openverse" !in DEFAULT_ENABLED_PROVIDER_IDS, "匿名检索空结果/429 限流的来源不默认启用")
        assertTrue("quandouya-aggregate" !in DEFAULT_ENABLED_PROVIDER_IDS, "重复搜索壳不默认启用")
        assertTrue("publicweb-aggregate" !in DEFAULT_ENABLED_PROVIDER_IDS, "重复搜索壳不默认启用")
        assertTrue("lxscript" !in DEFAULT_ENABLED_PROVIDER_IDS, "零配置不依赖外部脚本目录")
    }

    @Test
    fun k624OpenCatalogSourcesAreRegisteredButNotDefaultEnabled() {
        // 原 v1..v6 默认 CC 源保留生产注册和默认顺序，移出新装默认启用集，用户可手动开启。
        assertTrue(K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS.isNotEmpty())
        assertTrue("jamendo" in K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS)
        assertTrue(K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS.none { it in DEFAULT_ENABLED_PROVIDER_IDS })
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(K624_OPT_IN_OPEN_CATALOG_PROVIDER_IDS))
        assertTrue(DEFAULT_ENABLED_PROVIDER_IDS.none { it in PROVIDER_DEFAULTS_ADDED_IN_V1 },
            "v1 历史新增源不再随新安装默认启用")
    }

    @Test
    fun k65VerifiedIndependentProvidersKeepMigrationConstantsAndOrder() {
        assertTrue(
            DEFAULT_PROVIDER_ORDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V2),
            "K6.5 历史迁移常量与默认顺序保留，老用户既有配置不被改写",
        )
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf("changqing-independent", "stellarwave-independent", "yuanli-independent")
        assertEquals(expected, expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE }, "默认搜索顺序必须稳定")
    }

    @Test
    fun k66VerifiedIndependentProvidersKeepMigrationConstantsAndOrder() {
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V3))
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
            "K6.6 历史默认顺序保持稳定",
        )
        assertTrue("nianxin-preview" !in DEFAULT_PROVIDER_ORDER_IDS, "试听源不得占用默认搜索顺序")
    }

    @Test
    fun k67VerifiedProvidersKeepMigrationConstantsAndOrder() {
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V4))
        assertEquals(
            setOf(
                "changqing-internetarchive", "tongyi-wikimedia",
                "yuningxi-incompetech", "fish-music-openmusicarchive",
            ),
            PROVIDER_DEFAULTS_ADDED_IN_V4,
        )
        assertEquals(6, CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, "v1..v6 迁移基线保持不变")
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
            "K6.7 历史默认顺序保持稳定",
        )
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
    fun k69VerifiedProvidersKeepMigrationConstantAndOrder() {
        assertEquals(
            setOf("suyin-audiomusic", "music-downloader-v6-legal"),
            PROVIDER_DEFAULTS_ADDED_IN_V6,
        )
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(PROVIDER_DEFAULTS_ADDED_IN_V6))
        val orderIndex = DEFAULT_PROVIDER_ORDER_IDS.withIndex().associate { it.value to it.index }
        val expected = listOf("suyin-audiomusic", "music-downloader-v6-legal")
        assertEquals(expected, expected.sortedBy { orderIndex[it] ?: Int.MAX_VALUE })
    }

    @Test
    fun k624ConvergedDefaultsSizeAndOrder() {
        assertEquals(4, DEFAULT_ENABLED_PROVIDER_IDS.size)
        assertTrue(DEFAULT_PROVIDER_ORDER_IDS.containsAll(DEFAULT_ENABLED_PROVIDER_IDS))
        assertTrue(DEFAULT_SEARCH_DEPRIORITIZED_PROVIDER_IDS.all { it in DEFAULT_PROVIDER_ORDER_IDS })
    }

    @Test
    fun defaultSettingsUseTheConfiguredProviderSet() {
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, AppSettings().enabledProviderIds)
        assertEquals(DEFAULT_PROVIDER_ORDER_IDS, AppSettings().providerOrderIds)
        assertEquals(0, AppSettings().providerPresetMigrationVersion)
    }
}
