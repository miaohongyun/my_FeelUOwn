package org.feeluown.mobile

import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.25-C8 / D5 包 C/D 必写单测：Android 后台脚本 Worker 门控与真实 DNS 注入证明。
 */
class K625AndroidSafetyTest {

    @Test
    fun `默认四源不调度脚本后台 Worker 启用 lxscript 后才调度`() {
        val defaultSources = setOf("stellarwave-aggregate", "netease", "qqmusic", "bilibili")
        assertFalse(AndroidBackgroundWorkerPolicy.shouldScheduleScriptWorkers(defaultSources))
        var update = 0
        var discovery = 0
        assertEquals(
            0,
            AndroidBackgroundWorkerPolicy.scheduleScriptWorkersIfNeeded(
                enabledProviderIds = defaultSources,
                enqueueUpdate = { update++ },
                enqueueDiscovery = { discovery++ },
            ),
        )
        assertEquals(0, update)
        assertEquals(0, discovery)

        val withScript = defaultSources + "lxscript"
        assertTrue(AndroidBackgroundWorkerPolicy.shouldScheduleScriptWorkers(withScript))
        assertEquals(
            2,
            AndroidBackgroundWorkerPolicy.scheduleScriptWorkersIfNeeded(
                enabledProviderIds = withScript,
                enqueueUpdate = { update++ },
                enqueueDiscovery = { discovery++ },
            ),
        )
        assertEquals(1, update)
        assertEquals(1, discovery)
    }

    @Test
    fun `Android 组合根安装非空真实 suspend DNS 解析器而非默认空实现`() {
        val previous = AggregateUrlPolicy.dnsResolver
        try {
            AndroidDnsInjection.install()
            assertEquals(1_500L, AggregateUrlPolicy.dnsTimeoutMs)
            // 默认空实现解析 localhost 会返回空列表；真实系统 DNS 一定至少返回回环地址
            val resolved = runBlocking { AggregateUrlPolicy.dnsResolver("localhost") }
            assertTrue(resolved.isNotEmpty(), "Android DNS 解析器必须非空且非默认 emptyList")
            assertTrue(resolved.any { it.contains("127.0.0.1") || it == "::1" }, "应解析出 localhost 回环地址：$resolved")
        } finally {
            AggregateUrlPolicy.dnsResolver = previous
        }
    }
}
