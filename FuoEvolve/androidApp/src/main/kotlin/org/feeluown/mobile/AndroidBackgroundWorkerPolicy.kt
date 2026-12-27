package org.feeluown.mobile

/**
 * K6.25-D：后台脚本类 Worker 调度门控。
 *
 * 默认 4 个来源（主聚合 + netease + qqmusic + bilibili）都不依赖脚本，
 * 不在后台自动跑社区脚本发现/更新；只有用户显式启用脚本类来源时才调度。
 */
internal object AndroidBackgroundWorkerPolicy {
    fun shouldScheduleScriptWorkers(enabledProviderIds: Set<String>): Boolean =
        enabledProviderIds.any { id ->
            val lower = id.trim().lowercase()
            lower == "lxscript" ||
                lower.startsWith("script") ||
                lower.contains("-script") ||
                lower.contains("script-")
        }

    /** 纯调度决策：返回实际 enqueue 的 Worker 次数，便于 JVM 单测断言 0 / 2。 */
    fun scheduleScriptWorkersIfNeeded(
        enabledProviderIds: Set<String>,
        enqueueUpdate: () -> Unit,
        enqueueDiscovery: () -> Unit,
    ): Int {
        if (!shouldScheduleScriptWorkers(enabledProviderIds)) return 0
        enqueueUpdate()
        enqueueDiscovery()
        return 2
    }
}
