package org.feeluown.mobile

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.feeluown.mobile.provider.core.aggregate.AggregateUrlPolicy
import java.net.InetAddress

/**
 * K6.25-C8：Android 组合根的真实 suspend DNS 解析注入。
 *
 * 在 [Dispatchers.IO] 上调用 `InetAddress.getAllByName` 返回全部 A/AAAA 记录，
 * 由 [AggregateUrlPolicy] 外层 1.5s 超时与逐条 IPv4/IPv6 私网判定做 fail-closed 校验。
 */
internal object AndroidDnsInjection {
    internal val systemDnsResolver: suspend (String) -> List<String> = { host ->
        withContext(Dispatchers.IO) {
            runCatching { InetAddress.getAllByName(host).mapNotNull { it.hostAddress } }
                .getOrDefault(emptyList())
        }
    }

    fun install() {
        // K6.26-C：通过显式入口原子安装不可变 DNS 策略（含 installed 标记），禁止零散改单个字段。
        AggregateUrlPolicy.installDnsResolver(systemDnsResolver, DNS_TIMEOUT_MS)
    }

    private const val DNS_TIMEOUT_MS = 1_500L
}
