package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 预载窗口内某队列项失败记录（按 queueEntryId 索引）。 */
data class PreloadFailureRecord(
    val queueEntryId: Long,
    val kind: PlaybackErrorKind,
    val reason: String,
    val attemptCount: Int,
)

/** 非单曲循环才将后续队列曲预载进 ExoPlayer 时间线（纯函数，便于 JVM 直测）。 */
internal fun shouldPreloadIntoTimeline(repeatMode: RepeatMode): Boolean = repeatMode != RepeatMode.SINGLE

/**
 * K6.26-A：纯 Kotlin 后台预载窗口控制器（不 import Android / ExoPlayer）。
 *
 * 职责：
 * - 顺序预载窗口请求，某首失败只记 [failedPreloads] 并立即继续下一项，绝不向当前首写 Error；
 * - 预载窗口耗尽即停止协程，不产生自旋；
 * - `updateLookaheadPlan` 按 requestKey 去重更新窗口，每个已失败队列项
 *   在单个播放周期内总尝试次数不超过 [maxAttemptsPerEntry]（默认初次 1 次 + 最多补试 1 次）。
 *
 * K6.27-C1：预载职责收敛为「解析并构造好 PreparedPlayback 缓存在内存」，
 * 每次在途解析登记为可按 requestKey 接管的 [Deferred]，起播命中同一项时复用同一次上游解析。
 */
class PreloadWindowController<T>(
    private val scope: CoroutineScope,
    private val resolveAndPrepare: suspend (PlaybackRequest) -> T,
    private val onReady: suspend (token: Long, request: PlaybackRequest, prepared: T) -> Unit,
    private val onPreloadFailed: (token: Long, request: PlaybackRequest, kind: PlaybackErrorKind) -> Unit = { _, _, _ -> },
    private val classifyFailure: (Throwable) -> PlaybackErrorKind = { throwable -> throwable.toPlaybackErrorKind() },
    private val maxAttemptsPerEntry: Int = DEFAULT_MAX_ATTEMPTS_PER_ENTRY,
    private val requestKeyOf: (PlaybackRequest) -> String = { request ->
        "${request.queueEntryId ?: request.track.id}:${request.requestedPartIndex ?: 0}"
    },
) {
    /** 单次在途预载：Deferred 供起播接管复用，Job 用于窗口切换时真正取消上游解析。 */
    private class InFlight<T>(
        val deferred: CompletableDeferred<T>,
        val job: Job,
    )

    private val lock = Any()
    private val pendingQueue = ArrayDeque<PlaybackRequest>()
    private val queuedKeys = mutableSetOf<String>()
    private val inFlight = mutableMapOf<String, InFlight<T>>()
    private val attemptCounts = mutableMapOf<Long, Int>()
    private val failedPreloadsById = mutableMapOf<Long, PreloadFailureRecord>()
    private val readyIds = mutableSetOf<Long>()
    /** K6.31 G-FIX 修复轮 2：按活跃 worker 计数管理并发槽，滚动窗口追加时即时补位。 */
    private val workerJobs = mutableListOf<Job>()
    private var currentToken: Long = 0L
    private var inFlightIdField: Long? = null

    /** 当前剩余待预载请求快照。 */
    val windowRequests: List<PlaybackRequest>
        get() = synchronized(lock) { pendingQueue.toList() }

    val inFlightEntryId: Long?
        get() = synchronized(lock) { inFlightIdField }

    val failedPreloads: Map<Long, PreloadFailureRecord>
        get() = synchronized(lock) { failedPreloadsById.toMap() }

    val readyEntryIds: Set<Long>
        get() = synchronized(lock) { readyIds.toSet() }

    /** 重置窗口（切换新 Plan 时调用）；autoStart=true 时立即开始后台预载。 */
    fun reset(token: Long, requests: List<PlaybackRequest>, autoStart: Boolean = false) {
        synchronized(lock) {
            cancelPumpAndInFlightLocked()
            currentToken = token
            pendingQueue.clear()
            queuedKeys.clear()
            attemptCounts.clear()
            failedPreloadsById.clear()
            readyIds.clear()
            requests.forEach { appendLocked(it) }
            if (autoStart) ensurePumpLocked()
        }
    }

    /** 启动窗口预载（幂等）。 */
    fun start() {
        synchronized(lock) { ensurePumpLocked() }
    }

    /**
     * K6.27-C1：返回并接管指定键的在途预载 Deferred（从登记表移除，调用方负责 await/取消）。
     * 起播请求命中在途预载时复用同一次上游解析，避免重复请求。
     */
    fun takeInFlight(key: String): Deferred<T>? = synchronized(lock) {
        inFlight.remove(key)?.deferred
    }

    /**
     * K6.27-C1：替换待预载窗口但保留已尝试次数、失败记录与已就绪集合。
     * 供循环模式切换与滚动 lookahead 更新使用，避免同一无源队列项因窗口重置而无限重试。
     */
    fun updateWindowPreservingStats(token: Long, requests: List<PlaybackRequest>) {
        synchronized(lock) {
            if (token != currentToken) {
                // 跨 generation 不允许沿用旧统计：按全新窗口重置。
                cancelPumpAndInFlightLocked()
                pendingQueue.clear()
                queuedKeys.clear()
                attemptCounts.clear()
                failedPreloadsById.clear()
                readyIds.clear()
                currentToken = token
                requests.forEach { appendLocked(it) }
                ensurePumpLocked()
                return
            }
            val newKeys = requests.mapTo(mutableSetOf()) { requestKeyOf(it) }
            // 仍在途且仍属于新窗口的预载继续保留，其余取消。
            val staleKeys = inFlight.keys.filter { it !in newKeys }
            staleKeys.forEach { key ->
                inFlight.remove(key)?.let { entry ->
                    entry.deferred.cancel()
                    entry.job.cancel()
                }
            }
            pendingQueue.clear()
            queuedKeys.clear()
            requests.forEach { request ->
                val key = requestKeyOf(request)
                val entryId = request.queueEntryId
                if (key in inFlight) return@forEach
                if (entryId != null && entryId in readyIds) return@forEach
                if (entryId != null && (attemptCounts[entryId] ?: 0) >= maxAttemptsPerEntry) return@forEach
                appendLocked(request)
            }
            ensurePumpLocked()
        }
    }

    /** 按 requestKey 去重更新 lookahead 窗口，绝不重排当前正在播的曲目。 */
    fun updateLookaheadPlan(plan: PlaybackPlan) {
        if (!shouldPreloadIntoTimeline(plan.repeatMode)) return
        updateWindowPreservingStats(plan.generation, plan.requests.drop(1))
    }

    /** 多分段曲目当前 part 播完后把后续分段插入预载队首。 */
    fun enqueueFront(requests: List<PlaybackRequest>) {
        if (requests.isEmpty()) return
        synchronized(lock) {
            requests.asReversed().forEach { request ->
                val key = requestKeyOf(request)
                if (key in queuedKeys || key in inFlight) return@forEach
                pendingQueue.addFirst(request)
                queuedKeys.add(key)
            }
            ensurePumpLocked()
        }
    }

    /** 停止全部后台预载并清空窗口与失败记录。 */
    fun stop() {
        clearWindowAndCancelInFlight()
        synchronized(lock) {
            attemptCounts.clear()
            failedPreloadsById.clear()
            readyIds.clear()
        }
    }

    /** 切到单曲循环时停止窗口并取消在途预载，不触碰当前正在播的 MediaItem。 */
    fun clearWindowAndCancelInFlight() {
        synchronized(lock) {
            cancelPumpAndInFlightLocked()
            pendingQueue.clear()
            queuedKeys.clear()
        }
    }

    private fun cancelPumpAndInFlightLocked() {
        workerJobs.forEach { it.cancel() }
        workerJobs.clear()
        inFlightIdField = null
        inFlight.values.forEach { entry ->
            entry.deferred.cancel()
            entry.job.cancel()
        }
        inFlight.clear()
    }

    private fun appendLocked(request: PlaybackRequest) {
        val key = requestKeyOf(request)
        if (key in queuedKeys) return
        pendingQueue.addLast(request)
        queuedKeys.add(key)
    }

    private fun ensurePumpLocked() {
        if (pendingQueue.isEmpty()) return
        // K6.28-A3 / K6.31 G-FIX 修复轮 2：小并发预载（并发度 2），按空闲 worker 槽即时补位；
        // 滚动窗口在途追加环绕项时可立即启用空闲 worker，不再等待旧 pumpJob 全部 worker 结束。
        val freeSlots = MAX_CONCURRENT_PRELOADS - workerJobs.count { it.isActive }
        if (freeSlots <= 0) return
        val token = currentToken
        repeat(minOf(freeSlots, pendingQueue.size)) {
            val job = scope.launch { pumpWorker(token) }
            workerJobs += job
            job.invokeOnCompletion { synchronized(lock) { workerJobs.remove(job) } }
        }
    }

    /** 单个预载 worker：循环领取队首请求并完成一次解析，完成后继续领取下一项。 */
    private suspend fun pumpWorker(token: Long) {
        while (true) {
            val request = synchronized(lock) {
                if (token != currentToken) return@synchronized null
                val next = pendingQueue.removeFirstOrNull() ?: return@synchronized null
                queuedKeys.remove(requestKeyOf(next))
                next.queueEntryId?.let { id ->
                    attemptCounts[id] = (attemptCounts[id] ?: 0) + 1
                    inFlightIdField = id
                }
                next
            } ?: return
            val entryId = request.queueEntryId
            val key = requestKeyOf(request)
            val deferred = CompletableDeferred<T>()
            // K6.27-C1：解析放独立 lazy Job 并把异常封进 Deferred，避免失败向父作用域传播。
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    deferred.complete(resolveAndPrepare(request))
                } catch (cancelled: CancellationException) {
                    deferred.cancel(cancelled)
                    throw cancelled
                } catch (throwable: Throwable) {
                    deferred.completeExceptionally(throwable)
                }
            }
            val registered = synchronized(lock) {
                if (token != currentToken) {
                    false
                } else {
                    inFlight[key] = InFlight(deferred, job)
                    true
                }
            }
            if (!registered) {
                job.cancel()
                synchronized(lock) {
                    if (token == currentToken && inFlightIdField == entryId) inFlightIdField = null
                }
                continue
            }
            job.start()
            try {
                val prepared = deferred.await()
                val stillCurrent = synchronized(lock) {
                    if (inFlight[key]?.deferred === deferred) inFlight.remove(key)
                    token == currentToken
                }
                if (stillCurrent) {
                    if (entryId != null) {
                        synchronized(lock) {
                            readyIds.add(entryId)
                            failedPreloadsById.remove(entryId)
                        }
                    }
                    onReady(token, request, prepared)
                }
            } catch (cancelled: CancellationException) {
                synchronized(lock) {
                    if (inFlight[key]?.deferred === deferred) inFlight.remove(key)
                }
                throw cancelled
            } catch (throwable: Throwable) {
                val kind = classifyFailure(throwable)
                val stillCurrent = synchronized(lock) {
                    if (inFlight[key]?.deferred === deferred) inFlight.remove(key)
                    token == currentToken
                }
                if (stillCurrent) {
                    if (entryId != null) {
                        synchronized(lock) {
                            failedPreloadsById[entryId] = PreloadFailureRecord(
                                queueEntryId = entryId,
                                kind = kind,
                                reason = throwable.message.orEmpty().take(120),
                                attemptCount = attemptCounts[entryId] ?: 1,
                            )
                        }
                    }
                    onPreloadFailed(token, request, kind)
                }
            } finally {
                synchronized(lock) {
                    if (inFlight[key]?.deferred === deferred) inFlight.remove(key)
                    if (token == currentToken && inFlightIdField == entryId) inFlightIdField = null
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS_PER_ENTRY: Int = 2
        /** K6.28-A3：后台预载同时在途解析上限。 */
        const val MAX_CONCURRENT_PRELOADS: Int = 2
    }
}
