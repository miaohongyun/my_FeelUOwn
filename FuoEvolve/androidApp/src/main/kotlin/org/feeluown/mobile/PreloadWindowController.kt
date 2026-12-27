package org.feeluown.mobile

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
 * - `updateLookaheadPlan` 按 `queueEntryId` 去重追加 `requests.drop(1)`，每个已失败队列项
 *   在单个播放周期内总尝试次数不超过 [maxAttemptsPerEntry]（默认初次 1 次 + 最多补试 1 次）。
 */
class PreloadWindowController<T>(
    private val scope: CoroutineScope,
    private val resolveAndPrepare: suspend (PlaybackRequest) -> T,
    private val onReady: suspend (token: Long, request: PlaybackRequest, prepared: T) -> Unit,
    private val onPreloadFailed: (PlaybackRequest, PlaybackErrorKind) -> Unit = { _, _ -> },
    private val classifyFailure: (Throwable) -> PlaybackErrorKind = { throwable -> throwable.toPlaybackErrorKind() },
    private val maxAttemptsPerEntry: Int = DEFAULT_MAX_ATTEMPTS_PER_ENTRY,
) {
    private val lock = Any()
    private val pendingQueue = ArrayDeque<PlaybackRequest>()
    private val queuedIds = mutableSetOf<Long>()
    private val attemptCounts = mutableMapOf<Long, Int>()
    private val failedPreloadsById = mutableMapOf<Long, PreloadFailureRecord>()
    private val readyIds = mutableSetOf<Long>()
    private var pumpJob: Job? = null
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
            pumpJob?.cancel()
            pumpJob = null
            inFlightIdField = null
            currentToken = token
            pendingQueue.clear()
            queuedIds.clear()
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

    /** 按 queueEntryId 去重追加新窗口 requests.drop(1)，绝不重排当前正在播的曲目。 */
    fun updateLookaheadPlan(plan: PlaybackPlan) {
        if (!shouldPreloadIntoTimeline(plan.repeatMode)) return
        synchronized(lock) {
            plan.requests.drop(1).forEach { request ->
                val entryId = request.queueEntryId
                if (entryId != null) {
                    if (entryId in queuedIds || entryId == inFlightIdField || entryId in readyIds) return@forEach
                    if ((attemptCounts[entryId] ?: 0) >= maxAttemptsPerEntry) return@forEach
                }
                appendLocked(request)
            }
            ensurePumpLocked()
        }
    }

    /** 多分段曲目当前 part 播完后把后续分段插入预载队首。 */
    fun enqueueFront(requests: List<PlaybackRequest>) {
        if (requests.isEmpty()) return
        synchronized(lock) {
            requests.asReversed().forEach { request ->
                val entryId = request.queueEntryId
                if (entryId != null && (entryId in queuedIds || entryId == inFlightIdField)) return@forEach
                pendingQueue.addFirst(request)
                if (entryId != null) queuedIds.add(entryId)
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

    /** 切到单曲循环时停止窗口并移除后续预载，不触碰当前正在播的 MediaItem。 */
    fun clearWindowAndCancelInFlight() {
        synchronized(lock) {
            pumpJob?.cancel()
            pumpJob = null
            inFlightIdField = null
            pendingQueue.clear()
            queuedIds.clear()
        }
    }

    private fun appendLocked(request: PlaybackRequest) {
        val entryId = request.queueEntryId
        if (entryId != null && entryId in queuedIds) return
        pendingQueue.addLast(request)
        if (entryId != null) queuedIds.add(entryId)
    }

    private fun ensurePumpLocked() {
        if (pumpJob?.isActive == true) return
        if (pendingQueue.isEmpty()) return
        val token = currentToken
        pumpJob = scope.launch {
            while (true) {
                val request = synchronized(lock) {
                    if (token != currentToken) {
                        pumpJob = null
                        return@launch
                    }
                    val next = pendingQueue.removeFirstOrNull()
                    if (next == null) {
                        pumpJob = null
                        return@launch
                    }
                    next.queueEntryId?.let { id ->
                        queuedIds.remove(id)
                        attemptCounts[id] = (attemptCounts[id] ?: 0) + 1
                        inFlightIdField = id
                    }
                    next
                }
                val entryId = request.queueEntryId
                try {
                    val prepared = resolveAndPrepare(request)
                    val stillCurrent = synchronized(lock) { token == currentToken }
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
                    throw cancelled
                } catch (throwable: Throwable) {
                    val kind = classifyFailure(throwable)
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
                    onPreloadFailed(request, kind)
                } finally {
                    synchronized(lock) {
                        if (token == currentToken) inFlightIdField = null
                    }
                }
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS_PER_ENTRY: Int = 2
    }
}
