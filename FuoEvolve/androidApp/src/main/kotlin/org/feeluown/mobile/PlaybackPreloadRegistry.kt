package org.feeluown.mobile

/**
 * K6.27-C1：后台预载结果注册表（纯 Kotlin，不依赖 Android / ExoPlayer）。
 *
 * 预载键为 `queueEntryId:partIndex`（无 queueEntryId 的兜底请求退回 `track.id:partIndex`）。
 * 职责：
 * - 维护键到队列项 ID 与所属 generation 的映射，拒绝旧 generation 迟到回调污染新计划；
 * - 保存已就绪预载对象与失败键，向播放状态发布 ready/failed 队列项 ID 集合；
 * - 新 Plan 到达时保留仍在窗口内的预载成果并清理窗口外旧项；
 * - 消费首项预载时校验可用性（起播位置、替换选择、排除集合），不匹配则丢弃。
 *
 * 线程约定：所有方法须在单线程（Service 主线程）调用，内部不加锁。
 */
class PlaybackPreloadRegistry<T> {
    private val readyByKey = linkedMapOf<String, T>()
    private val failedKeys = linkedSetOf<String>()
    private val generationByKey = mutableMapOf<String, Long>()
    private val entryIdByKey = mutableMapOf<String, Long>()

    /** 稳定的预载键：队列项 ID（或兜底 track.id）加分段序号，保证同曲多分段互不覆盖。 */
    fun keyOf(request: PlaybackRequest): String =
        "${request.queueEntryId ?: request.track.id}:${request.requestedPartIndex ?: 0}"

    /** 登记窗口请求所属 generation 与队列项 ID，供后续回调校验与状态发布。 */
    fun registerWindow(token: Long, requests: List<PlaybackRequest>) {
        requests.forEach { request ->
            val key = keyOf(request)
            generationByKey[key] = token
            request.queueEntryId?.let { entryIdByKey[key] = it }
        }
    }

    /** 预载成功回调：仅接受属于当前 generation 窗口的键，返回是否被接纳。 */
    fun onReady(token: Long, activeGeneration: Long, request: PlaybackRequest, prepared: T): Boolean {
        if (token != activeGeneration) return false
        val key = keyOf(request)
        if (generationByKey[key] != activeGeneration) return false
        readyByKey[key] = prepared
        failedKeys.remove(key)
        return true
    }

    /** 预载失败回调：仅接受属于当前 generation 窗口的键，返回是否被记录。 */
    fun onPreloadFailed(token: Long, activeGeneration: Long, request: PlaybackRequest): Boolean {
        if (token != activeGeneration) return false
        val key = keyOf(request)
        if (generationByKey[key] != activeGeneration) return false
        failedKeys.add(key)
        readyByKey.remove(key)
        return true
    }

    /** 新 Plan 到达时清理不在新窗口内的旧预载/失败标记/generation，保留仍在窗口内的就绪成果。 */
    fun retainWindow(plan: PlaybackPlan) {
        val windowEntryIds = plan.requests.mapNotNullTo(mutableSetOf()) { it.queueEntryId }
        val windowTrackIds = plan.requests.mapTo(mutableSetOf()) { it.track.id }
        fun keep(key: String): Boolean {
            val entryId = entryIdByKey[key]
            return if (entryId != null) entryId in windowEntryIds else key.substringBeforeLast(':') in windowTrackIds
        }
        readyByKey.keys.retainAll(::keep)
        failedKeys.retainAll(::keep)
        generationByKey.keys.retainAll(::keep)
        entryIdByKey.keys.retainAll(::keep)
    }

    /** 取出并消费首项预载：键命中且可用才返回，同时清除该项的失败/代次标记。 */
    fun consume(request: PlaybackRequest, usable: (T, PlaybackRequest) -> Boolean): T? {
        val key = keyOf(request)
        val cached = readyByKey.remove(key)
        failedKeys.remove(key)
        generationByKey.remove(key)
        return cached?.takeIf { usable(it, request) }
    }

    /** 某项是否已有可用预载（用于窗口去重，不消费）。 */
    fun peekUsable(request: PlaybackRequest, usable: (T, PlaybackRequest) -> Boolean): Boolean {
        val cached = readyByKey[keyOf(request)] ?: return false
        return usable(cached, request)
    }

    /** 已就绪的预载队列项 ID 集合（无 queueEntryId 的兜底键不发布）。 */
    fun readyEntryIds(): Set<Long> =
        readyByKey.keys.mapNotNullTo(mutableSetOf()) { entryIdByKey[it] }

    /** 预载失败的队列项 ID 集合（无 queueEntryId 的兜底键不发布）。 */
    fun failedEntryIds(): Set<Long> =
        failedKeys.mapNotNullTo(mutableSetOf()) { entryIdByKey[it] }

    /** 清理全部预载与标记（停止播放时调用）。 */
    fun clear() {
        readyByKey.clear()
        failedKeys.clear()
        generationByKey.clear()
        entryIdByKey.clear()
    }
}

/**
 * K6.27-C1：判断已解析的预载结果能否被本次起播请求直接消费。
 *
 * 起播位置、手动替换选择、排除后端/上游/线路与排除候选均需匹配；任一不满足即丢弃并重新解析。
 */
fun isPreloadReusableForRequest(
    request: PlaybackRequest,
    backendId: String?,
    upstreamKey: String?,
    lineAttemptKey: String?,
    isSmartReplacement: Boolean,
    replacementId: String?,
): Boolean {
    if (request.startPositionMs > 0L) return false
    if (request.resolveOnlySelectedReplacement) return false
    if (request.excludedBackendKeys.isNotEmpty()) {
        val excluded = request.excludedBackendKeys
        if (backendId != null && backendId in excluded) return false
        if (upstreamKey != null && upstreamKey in excluded) return false
        if (lineAttemptKey != null && lineAttemptKey in excluded) return false
    }
    if (request.excludedCandidateTrackIds.isNotEmpty()) {
        val candidateId = if (isSmartReplacement || !replacementId.isNullOrBlank()) {
            replacementId?.takeIf { it.isNotBlank() } ?: request.resolveTrack.id
        } else {
            request.resolveTrack.id
        }
        if (candidateId in request.excludedCandidateTrackIds) return false
    }
    return true
}
