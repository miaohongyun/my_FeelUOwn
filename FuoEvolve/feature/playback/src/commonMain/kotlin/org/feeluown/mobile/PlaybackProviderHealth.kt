package org.feeluown.mobile

import kotlin.time.TimeSource

private val playbackHealthClockOrigin = TimeSource.Monotonic.markNow()

/** 单调递增的毫秒时钟；冷却只需要相对时间，不依赖平台系统时间。 */
private fun playbackHealthNowMillis(): Long = playbackHealthClockOrigin.elapsedNow().inWholeMilliseconds

enum class ProviderHealthStatus {
    HEALTHY,
    DEGRADED,
    UNAVAILABLE,
    COOLDOWN,
}

/** Provider 健康快照；截止时间使用单调时钟，仅用于相对比较。 */
data class ProviderHealthSnapshot(
    val providerId: String,
    val status: ProviderHealthStatus,
    val consecutiveFailures: Int = 0,
    val successfulResolves: Long = 0,
    val failedResolves: Long = 0,
    val lastFailureKind: ProviderFailureKind? = null,
    val cooldownUntilMillis: Long? = null,
    val unavailableUntilMillis: Long? = null,
) {
    val isUsable: Boolean
        get() = status == ProviderHealthStatus.HEALTHY || status == ProviderHealthStatus.DEGRADED
}

private data class ProviderHealthRecord(
    var consecutiveFailures: Int = 0,
    var successfulResolves: Long = 0,
    var failedResolves: Long = 0,
    var lastFailureKind: ProviderFailureKind? = null,
    var cooldownUntilMillis: Long = 0L,
    var unavailableUntilMillis: Long = 0L,
)

/**
 * K6.4 跨 Provider 健康状态。
 *
 * 状态语义：
 * - HEALTHY：最近无失败；
 * - DEGRADED：出现过失败但冷却已结束，允许降权重试；
 * - COOLDOWN：短冷却中，本轮调度跳过；
 * - UNAVAILABLE：连续失败达到阈值，较长冷却中，本轮调度跳过。
 *
 * 只记录失败类别，不保存原始错误信息，避免带签名的 URL / 凭据进入诊断状态。
 * 状态查询与更新都在播放协程/UI 线程完成，不引入跨线程锁。
 */
class ProviderHealthTracker(
    private val nowMillis: () -> Long = ::playbackHealthNowMillis,
    /** K6.25-C：首次源故障 15s 退避起步，避免一次抖动就拉黑整个 Provider。 */
    private val cooldownAfterFailureMillis: Long = 15_000L,
    private val unavailableAfterFailures: Int = 3,
    private val unavailableCooldownMillis: Long = 300_000L,
) {
    private val records = LinkedHashMap<String, ProviderHealthRecord>()

    /** 读取指定 Provider 的当前健康状态，冷却到期状态会即时翻转。 */
    fun snapshot(providerId: String): ProviderHealthSnapshot {
        val record = records[providerId] ?: return ProviderHealthSnapshot(
            providerId = providerId,
            status = ProviderHealthStatus.HEALTHY,
        )
        return snapshotOf(providerId, record)
    }

    /** 供设置/诊断页展示全部已观测 Provider 的健康状态。 */
    fun snapshots(): List<ProviderHealthSnapshot> =
        records.keys.toList().map { snapshot(it) }

    /** 指定 Provider 当前是否允许进入播放候选队列。 */
    fun isUsable(providerId: String): Boolean = snapshot(providerId).isUsable

    /** 按既有顺序过滤掉冷却/不可用来源，不改变调用方给的优先级。 */
    fun usableProviderIds(providerIds: Iterable<String>): List<String> =
        providerIds.filter(::isUsable).distinct()

    /** 成功解析后重置连续失败计数与冷却窗口。 */
    fun recordSuccess(providerId: String) {
        val record = records.getOrPut(providerId) { ProviderHealthRecord() }
        record.consecutiveFailures = 0
        record.successfulResolves += 1
        record.lastFailureKind = null
        record.cooldownUntilMillis = 0L
        record.unavailableUntilMillis = 0L
    }

    /**
     * K6.25-C：记录 Provider 解析失败。
     *
     * `ContentUnavailable`（单曲无版权 / 候选为 null）是内容属性，不是源故障：只累加统计，
     * 不增加连续失败计数、不触发冷却，避免连点几首无版权歌曲就把整个 Provider 拉黑。
     * 只有网络/超时/5xx 等真实源故障才进入 15s 起步的短冷却与长冷却。
     */
    fun recordFailure(providerId: String, kind: ProviderFailureKind? = null) {
        val now = nowMillis()
        val record = records.getOrPut(providerId) { ProviderHealthRecord() }
        // K6.25-C：仅显式传入 ContentUnavailable / CopyrightUnavailable 才按内容属性豁免冷却；
        // 未指定 kind 的旧调用点按源故障处理，保持既有冷却保护。
        val effectiveKind = kind ?: ProviderFailureKind.Network
        record.failedResolves += 1
        record.lastFailureKind = effectiveKind
        if (effectiveKind == ProviderFailureKind.ContentUnavailable ||
            effectiveKind == ProviderFailureKind.CopyrightUnavailable
        ) {
            return
        }
        record.consecutiveFailures += 1
        if (record.consecutiveFailures >= unavailableAfterFailures) {
            record.unavailableUntilMillis = now + unavailableCooldownMillis
            record.cooldownUntilMillis = 0L
        } else {
            record.cooldownUntilMillis = now + cooldownAfterFailureMillis
        }
    }

    /** 引擎实际播放失败属于流/网络故障，计入健康状态，避免下一轮继续选同一个坏源。 */
    fun recordPlaybackFailure(providerId: String) = recordFailure(
        providerId = providerId,
        kind = ProviderFailureKind.Network,
    )

    /** 用户手动重试或来源配置变化时清空状态。 */
    fun reset(providerId: String) {
        records.remove(providerId)
    }

    private fun snapshotOf(providerId: String, record: ProviderHealthRecord): ProviderHealthSnapshot {
        val now = nowMillis()
        val status = when {
            record.unavailableUntilMillis > now -> ProviderHealthStatus.UNAVAILABLE
            record.cooldownUntilMillis > now -> ProviderHealthStatus.COOLDOWN
            record.consecutiveFailures > 0 -> ProviderHealthStatus.DEGRADED
            else -> ProviderHealthStatus.HEALTHY
        }
        return ProviderHealthSnapshot(
            providerId = providerId,
            status = status,
            consecutiveFailures = record.consecutiveFailures,
            successfulResolves = record.successfulResolves,
            failedResolves = record.failedResolves,
            lastFailureKind = record.lastFailureKind,
            cooldownUntilMillis = record.cooldownUntilMillis.takeIf { it > now },
            unavailableUntilMillis = record.unavailableUntilMillis.takeIf { it > now },
        )
    }
}
