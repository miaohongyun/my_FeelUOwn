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
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        try {
            AndroidDnsInjection.install()
            assertEquals(1_500L, AggregateUrlPolicy.dnsTimeoutMs)
            assertTrue(AggregateUrlPolicy.dnsResolverInstalled, "安装后必须标记 dnsResolverInstalled=true")
            // 默认空实现解析 localhost 会返回空列表；真实系统 DNS 一定至少返回回环地址
            val resolved = runBlocking { AggregateUrlPolicy.dnsResolver("localhost") }
            assertTrue(resolved.isNotEmpty(), "Android DNS 解析器必须非空且非默认 emptyList")
            assertTrue(resolved.any { it.contains("127.0.0.1") || it == "::1" }, "应解析出 localhost 回环地址：$resolved")
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }

    @Test
    fun `未安装真实 DNS 解析器时默认跳过 DNS 校验而安装后空结果按 fail-closed 拒绝`() {
        val previous = AggregateUrlPolicy.currentDnsPolicy()
        try {
            // 显式恢复默认未安装状态，避免受其它用例执行顺序影响。
            AggregateUrlPolicy.restoreDnsPolicy(
                org.feeluown.mobile.provider.core.aggregate.AggregateDnsPolicy(
                    resolver = { emptyList() },
                    timeoutMs = 1_500L,
                    installed = false,
                ),
            )
            // 默认未安装：离线单测环境不做 DNS 校验（不伪造联网结论）。
            assertFalse(AggregateUrlPolicy.dnsResolverInstalled)
            val defaultResult = runBlocking {
                AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
            }
            kotlin.test.assertNull(defaultResult, "未安装解析器时离线单测默认跳过 DNS 校验")
            // 显式安装一个返回空列表的解析器：域名解析无结果必须 fail-closed 拒绝。
            AggregateUrlPolicy.installDnsResolver({ emptyList() }, 1_500L)
            assertTrue(AggregateUrlPolicy.dnsResolverInstalled)
            val emptyResult = runBlocking {
                AggregateUrlPolicy.dangerousTargetReasonWithDns("https://cdn.example.com/a.mp3", httpsOnly = true)
            }
            kotlin.test.assertNotNull(emptyResult, "已安装解析器返回空列表必须 fail-closed 拒绝")
            // 安装真实系统解析器后 localhost 解析仍可用（但 URL 字面量 localhost 已先被拒）。
            AndroidDnsInjection.install()
            val resolved = runBlocking { AggregateUrlPolicy.dnsResolver("localhost") }
            assertTrue(resolved.isNotEmpty(), "真实系统 DNS 解析 localhost 不应为空")
        } finally {
            AggregateUrlPolicy.restoreDnsPolicy(previous)
        }
    }
}
