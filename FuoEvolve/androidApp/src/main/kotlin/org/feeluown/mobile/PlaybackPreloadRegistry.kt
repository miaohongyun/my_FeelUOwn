package org.feeluown.mobile

/**
 * K6.27-C1 / K6.28-A2/A3：后台预载结果注册表（纯 Kotlin，不依赖 Android Uri 与 ExoPlayer，可被 JVM 单测直接驱动）。
 *
 * 预载键为 `queueEntryId:partIndex`（无 queueEntryId 的兜底请求退回 `track.id:partIndex`）。
 * 职责：
 * - 维护键到队列项 ID 与所属 generation 的映射，拒绝旧 generation 迟到回调污染新计划；
 * - 保存已就绪预载对象与失败键/失败类型，向播放状态发布 ready/failed/skippable 队列项 ID 集合；
 * - K6.28-A3：预载 TTL 120s 与 URL 过期参数校验，杜绝拿旧签名 URL 起播；
 * - 新 Plan 到达时保留仍在窗口内的预载成果并清理窗口外旧项；
 * - 消费首项预载时校验可用性（起播位置、替换选择、排除集合），不匹配则丢弃。
 *
 * K6.29-A3：所有公开方法由同一把锁保护，允许主线程与预载 IO 线程并发访问；
 * 过期清理一律先收集 key 快照再删除，绝不在迭代器活跃期间修改 map。
 */
class PlaybackPreloadRegistry<T>(
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** K6.29-A3：预载 URL 是否已过期；默认 false 保持旧构造行为，Service 注入 isPreloadUrlExpired。 */
    private val urlExpired: (T) -> Boolean = { false },
) {
    private val registryLock = Any()
    private val readyByKey = linkedMapOf<String, T>()
    private val readyAtMsByKey = mutableMapOf<String, Long>()
    private val failedKeys = linkedSetOf<String>()
    private val failedKindByKey = mutableMapOf<String, PlaybackErrorKind>()
    private val generationByKey = mutableMapOf<String, Long>()
    private val entryIdByKey = mutableMapOf<String, Long>()

    /** K6.28-A3：预载就绪成果有效期（120s），超时视为未命中并清理，避免拿过期签名 URL 起播。 */
    companion object {
        const val PRELOAD_TTL_MS = 120_000L
        /** URL query 中过期时间戳参数距当前时间的最小安全余量（10s）。 */
        const val URL_EXPIRY_SAFETY_MARGIN_MS = 10_000L
    }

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

    private inline fun <R> guarded(block: () -> R): R = synchronized(registryLock, block)

    /** 预载成功回调：仅接受属于当前 generation 窗口的键，返回是否被接纳。 */
    fun onReady(token: Long, activeGeneration: Long, request: PlaybackRequest, prepared: T): Boolean = guarded {
        if (token != activeGeneration) return@guarded false
        val key = keyOf(request)
        if (generationByKey[key] != activeGeneration) return@guarded false
        readyByKey[key] = prepared
        readyAtMsByKey[key] = clock()
        failedKeys.remove(key)
        failedKindByKey.remove(key)
        true
    }

    /** 预载失败回调：仅接受属于当前 generation 窗口的键，返回是否被记录。 */
    fun onPreloadFailed(
        token: Long,
        activeGeneration: Long,
        request: PlaybackRequest,
        kind: PlaybackErrorKind = PlaybackErrorKind.UNKNOWN,
    ): Boolean = guarded {
        if (token != activeGeneration) return@guarded false
        val key = keyOf(request)
        if (generationByKey[key] != activeGeneration) return@guarded false
        failedKeys.add(key)
        failedKindByKey[key] = kind
        readyByKey.remove(key)
        readyAtMsByKey.remove(key)
        true
    }

    /** 新 Plan 到达时清理不在新窗口内的旧预载/失败标记/generation，保留仍在窗口内的就绪成果。 */
    fun retainWindow(plan: PlaybackPlan) = guarded {
        val windowEntryIds = plan.requests.mapNotNullTo(mutableSetOf()) { it.queueEntryId }
        val windowTrackIds = plan.requests.mapTo(mutableSetOf()) { it.track.id }
        fun keep(key: String): Boolean {
            val entryId = entryIdByKey[key]
            return if (entryId != null) entryId in windowEntryIds else key.substringBeforeLast(':') in windowTrackIds
        }
        readyByKey.keys.retainAll(::keep)
        readyAtMsByKey.keys.retainAll(::keep)
        failedKeys.retainAll(::keep)
        failedKindByKey.keys.retainAll(::keep)
        generationByKey.keys.retainAll(::keep)
        entryIdByKey.keys.retainAll(::keep)
    }

    /** 取出并消费首项预载：键命中、未过期且可用才返回，同时清除该项的失败/代次标记。 */
    fun consume(request: PlaybackRequest, usable: (T, PlaybackRequest) -> Boolean): T? {
        val key = keyOf(request)
        // K6.29-A3：锁内只读写集合并取走候选快照；usable/过期判定等外部回调一律出锁后调用，
        // 避免持锁期间回调重入注册表造成死锁或长时间占锁。
        val snapshot = guarded {
            val cached = readyByKey.remove(key)
            val readyAt = readyAtMsByKey.remove(key)
            failedKeys.remove(key)
            failedKindByKey.remove(key)
            generationByKey.remove(key)
            if (cached == null || readyAt == null) null else cached to readyAt
        } ?: return null
        val (cached, readyAt) = snapshot
        if (isExpiredAt(readyAt, cached)) return null
        return cached.takeIf { usable(it, request) }
    }

    /** 某项是否已有可用预载（用于窗口去重，不消费）。 */
    fun peekUsable(request: PlaybackRequest, usable: (T, PlaybackRequest) -> Boolean): Boolean {
        val key = keyOf(request)
        val snapshot = guarded {
            val prepared = readyByKey[key]
            val readyAt = readyAtMsByKey[key]
            if (prepared == null || readyAt == null) null else prepared to readyAt
        } ?: return false
        val (cached, readyAt) = snapshot
        if (isExpiredAt(readyAt, cached)) {
            // 仅当该键仍指向同一对象时才清理，避免误删期间被 onReady 刷新的新条目。
            guarded {
                if (readyByKey[key] === cached) {
                    readyByKey.remove(key)
                    readyAtMsByKey.remove(key)
                }
            }
            return false
        }
        return usable(cached, request)
    }

    /** 已就绪且未过期的预载队列项 ID 集合（无 queueEntryId 的兜底键不发布）。 */
    fun readyEntryIds(): Set<Long> {
        val liveKeys = pruneExpiredKeys()
        return guarded { liveKeys.mapNotNullTo(mutableSetOf()) { entryIdByKey[it] } }
    }

    /** 预载失败的队列项 ID 集合（无 queueEntryId 的兜底键不发布）。 */
    fun failedEntryIds(): Set<Long> = guarded {
        failedKeys.mapNotNullTo(mutableSetOf()) { entryIdByKey[it] }
    }

    /**
     * K6.28-A2：仅「确定全池无源」的预载失败项允许自然切歌时预跳过；
     * TIMEOUT / NETWORK / ADDRESS_EXPIRED 等瞬时失败不剥夺曲目试播权。
     */
    fun skippablePreloadFailedEntryIds(): Set<Long> = guarded {
        failedKeys.filter { failedKindByKey[it] == PlaybackErrorKind.NO_SOURCE }
            .mapNotNullTo(mutableSetOf()) { entryIdByKey[it] }
    }

    /** K6.28-A2：重新入队重试时只清失败标记，不动已就绪预载。 */
    fun clearFailedForRetry(request: PlaybackRequest) = guarded {
        val key = keyOf(request)
        failedKeys.remove(key)
        failedKindByKey.remove(key)
    }

    /** 清理全部预载与标记（停止播放时调用）。 */
    fun clear() = guarded {
        readyByKey.clear()
        readyAtMsByKey.clear()
        failedKeys.clear()
        failedKindByKey.clear()
        generationByKey.clear()
        entryIdByKey.clear()
    }

    /**
     * K6.29-A3：先收集过期 key 快照（锁内只做集合复制，urlExpired 回调在锁外判定），
     * 再统一删除，绝不在 readyByKey.keys 的迭代器活跃期间 remove。
     * 返回当前未过期 key 集合。
     */
    private fun pruneExpiredKeys(): Set<String> {
        val now = clock()
        val snapshot = guarded {
            readyByKey.map { (key, prepared) -> key to (prepared to readyAtMsByKey[key]) }
        }
        val expiredKeys = snapshot.mapNotNull { (key, pair) ->
            val (prepared, readyAt) = pair
            val expired = readyAt == null || now - readyAt > PRELOAD_TTL_MS || urlExpired(prepared)
            if (expired) key to readyAt else null
        }
        if (expiredKeys.isNotEmpty()) {
            guarded {
                expiredKeys.forEach { (key, snapshotReadyAt) ->
                    // 仅当快照见到的过期项期间未被 onReady 刷新才删除，防止误杀新条目。
                    if (readyAtMsByKey[key] == snapshotReadyAt) {
                        readyByKey.remove(key)
                        readyAtMsByKey.remove(key)
                    }
                }
            }
        }
        return guarded { readyByKey.keys.toSet() }
    }

    /** TTL 与 URL 过期参数双重校验（纯判定，不修改集合；调用方需在锁外调用）。 */
    private fun isExpiredAt(readyAtMs: Long, prepared: T): Boolean {
        val now = clock()
        return now - readyAtMs > PRELOAD_TTL_MS || urlExpired(prepared)
    }
}

/**
 * K6.28-A3 / K6.29-A3：检查预载 URL query 中的过期时间戳参数是否已在 10s 安全余量内过期。
 *
 * 仅认明确的过期语义键（expires / expire / exp / deadline），支持秒级与毫秒级时间戳；
 * **绝不把 ts / timestamp 当过期时间**（它们通常是签发/请求时间，K6.28 误加会误杀刚生成的 URL）。
 * 不解析签名明文，大小写不敏感。
 */
fun isPreloadUrlExpired(url: String?, nowMs: Long = System.currentTimeMillis()): Boolean {
    if (url.isNullOrBlank()) return true
    // 纯 Kotlin 解析 query：避免 android.net.Uri 在本地 JVM 单测中抛 "Stub!" 被误判为已过期。
    val query = url.substringAfter('?', "").substringBefore('#')
    if (query.isEmpty()) return false
    val expiryKeys = setOf("expires", "expire", "exp", "deadline")
    for (part in query.split('&')) {
        val name = part.substringBefore('=', "").trim().lowercase()
        if (name !in expiryKeys) continue
        val raw = part.substringAfter('=', "").trim()
        val numeric = raw.toLongOrNull() ?: continue
        val expiryMs = if (numeric < 10_000_000_000L) numeric * 1_000L else numeric
        if (expiryMs < nowMs + PlaybackPreloadRegistry.URL_EXPIRY_SAFETY_MARGIN_MS) return true
    }
    return false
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

/**
 * K6.28-A3：播放期 HTTP 401/403（或 ADDRESS_EXPIRED）过期刷新闸门。
 * 每首每 generation 最多放行 1 次强制重解析；第二次失败直接发布 Error 交 Owner 处理。
 */
class ExpiredUrlRefreshGate {
    private val refreshedGenerations = mutableSetOf<Long>()

    fun shouldRefresh(generation: Long, kind: PlaybackErrorKind, statusCode: Int): Boolean {
        val isExpired = kind == PlaybackErrorKind.ADDRESS_EXPIRED || statusCode in 401..403
        if (!isExpired) return false
        return refreshedGenerations.add(generation)
    }

    /** 仅清理小于当前活跃代际的旧记录，防止同一 generation 重入无限刷新。 */
    fun pruneForActiveGeneration(currentGeneration: Long) {
        refreshedGenerations.removeAll { it < currentGeneration }
    }

    fun reset() {
        refreshedGenerations.clear()
    }
}
