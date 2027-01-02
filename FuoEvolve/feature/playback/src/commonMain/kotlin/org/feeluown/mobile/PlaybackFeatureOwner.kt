package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val PLAYBACK_OWNER_DYNAMIC_QUEUE_PREFETCH_REMAINING = 2

/** K6.24-E：首次原线路失败后最多再尝试 4 条不同后端/跨源候选线路。 */
private const val MAX_PROVIDER_FAILOVER_RETRIES = 4
private const val BACKEND_FAILURE_COOLDOWN_MS = 60_000L
private const val LOOKAHEAD_DEBOUNCE_MS = 500L
/** K6.27-C1：自然播完推进到非预载命中曲目时的解析预算上限（≤5s，避免播完干等过久）。 */
private const val NATURAL_ADVANCE_RESOLVE_TIMEOUT_MS = 5_000L

/**
 * K6.31 G-FIX-2：预载窗口构建纯函数（便于 JVM 单测）。
 *
 * 窗口 = 当前曲之后的前向 [windowSize] 项；当 [wrapEntry]（QUEUE 循环下的主队列首项，
 * 由 [PlaybackQueueController.wrapAroundEntry] 按模式/位置/乱序条件给出）存在且不在窗口、
 * 也不是当前曲时，追加到窗口尾部，保证循环队列自然绕回目标在曲目结束前已被预载。
 * 前向窗口已满（≥windowSize）或无 wrapEntry 时保持原行为（SINGLE/OFF 模式由控制器
 * 直接返回 null wrapEntry，天然不环绕）。
 */
internal fun buildLookaheadWindowEntries(
    currentEntryId: Long?,
    afterCurrent: List<PlaybackQueueEntry>,
    wrapEntry: PlaybackQueueEntry?,
    windowSize: Int = 8,
): List<PlaybackQueueEntry> {
    val forward = afterCurrent.take(windowSize)
    if (forward.size >= windowSize) return forward
    if (wrapEntry == null) return forward
    if (wrapEntry.id == currentEntryId) return forward
    if (forward.any { it.id == wrapEntry.id }) return forward
    return forward + wrapEntry
}

private data class PlaybackOwnerPendingManualReplacement(
    val requestSerial: Long,
    val previousTrack: MusicTrack?,
    val originalTrackId: String,
    val selection: SmartReplacementSelection,
)

/** Playback-scoped application owner, independent from app shell and concrete providers. */
interface PlaybackFeatureOwner {
    val playbackState: StateFlow<PlaybackState>
    val transport: PlaybackTransportCoordinator
    val startFailureSource: PlaybackStartFailureSource
    val navigation: PlaybackNavigationPort
    val sleepTimer: PlaybackSleepTimerPort
    val lyrics: PlaybackLyricsPort
    val replacement: ReplacementActionPort

    fun updateTrackCopies(trackId: String, updatedTrack: MusicTrack)

    /** K6.25-C：用户主动暂停时通知恢复状态机，禁止后续恢复协程自动 `play()`。 */
    fun notifyUserPauseRequested()

    /** K6.25-C：用户主动恢复播放时清回暂停恢复标志。 */
    fun notifyUserResumeRequested()
}

fun createPlaybackFeatureOwner(
    providerRepository: PlaybackProviderPort,
    playbackEngine: PlaybackEngine,
    playbackQueueStore: PlaybackQueueStore,
    settings: PlaybackSettingsPort,
    downloads: PlaybackDownloadPort,
    navigation: PlaybackNavigationPort,
    scope: CoroutineScope,
    openTrackDetail: (MusicTrack) -> Unit,
    nowMillis: () -> Long,
    playbackDiagnostic: (String) -> Unit = {},
): PlaybackFeatureOwner = DefaultPlaybackFeatureOwner(
    providerRepository = providerRepository,
    playbackEngine = playbackEngine,
    playbackQueueStore = playbackQueueStore,
    settings = settings,
    downloads = downloads,
    navigationOwner = navigation,
    scope = scope,
    openTrackDetail = openTrackDetail,
    nowMillis = nowMillis,
    playbackDiagnostic = playbackDiagnostic,
)

private class DefaultPlaybackFeatureOwner(
    private val providerRepository: PlaybackProviderPort,
    private val playbackEngine: PlaybackEngine,
    private val playbackQueueStore: PlaybackQueueStore,
    private val settings: PlaybackSettingsPort,
    private val downloads: PlaybackDownloadPort,
    private val navigationOwner: PlaybackNavigationPort,
    private val scope: CoroutineScope,
    private val     openTrackDetail: (MusicTrack) -> Unit,
    private val nowMillis: () -> Long,
    private val playbackDiagnostic: (String) -> Unit,
) : PlaybackFeatureOwner {
    private val queueState = PlaybackQueueController()
    private val playbackRepository: ProviderPlaybackRepository = providerRepository
    private val providerHealth = (providerRepository as? PlaybackProviderHealthPort)?.providerHealth
    private val mutablePlaybackState = MutableStateFlow(PlaybackState())
    private val playbackFeedback = MutableStateFlow<String?>(null)
    override val playbackState: StateFlow<PlaybackState> = mutablePlaybackState.asStateFlow()

    private var playbackParts: List<PlaybackPart> = emptyList()
    private var currentPartIndex = -1
    private var playRequestSerial = 0L
    private var lastRecoveredPlaybackErrorKey: String? = null
    private val providerFailoverRetries = LinkedHashMap<String, Int>()
    private val excludedBackendKeysByTrack = LinkedHashMap<String, MutableSet<String>>()
    private val excludedCandidateIdsByTrack = LinkedHashMap<String, MutableSet<String>>()
    private val backendCooldownUntilMs = LinkedHashMap<String, Long>()
    private val lastPositionByTrackId = LinkedHashMap<String, Long>()
    private val readyTrackIds = mutableSetOf<String>()
    private var activeLineAttemptKey: String? = null
    private var activeBackendId: String? = null
    private var lineRecoveryPending: Boolean = false
    private var userPausedDuringRecovery: Boolean = false
    // K6.30：本地 toggleRepeat 发起 IPC 后、Service 发布新 playMode 前的短暂窗口，
    // 不把旧 engineState.playMode 反向覆盖回队列状态；超过 3s 或见匹配值即解除。
    private var pendingLocalRepeatMode: RepeatMode? = null
    private var pendingLocalRepeatModeAtMs: Long = 0L
    private val advanceGuard = UnavailableAdvanceGuard()
    private var lookaheadDebounceJob: Job? = null
    private var lastLookaheadTailEntryId: Long? = null
    private var lastLookaheadSentIds: Set<Long> = emptySet()
    private var lastLookaheadSentAtMs: Long = -10_000L
    private var lastObservedEngineQueueEntryId: Long? = null
    private var smartReplacementSelections: Map<String, SmartReplacementSelection> = emptyMap()
    private var lyricsAssociations: Map<String, String> = emptyMap()
    private var lyricsAlignmentOffsetsMs: Map<String, Long> = emptyMap()
    private var pendingManualReplacementSwitch: PlaybackOwnerPendingManualReplacement? = null
    private var suppressPlaybackRecoveryRequestSerial: Long? = null
    private var appendQueueFeatureTask: Deferred<Int>? = null
    // K6.27-C1：最近一次引擎状态中的后台预载失败队列项 ID，自动推进统一跳过。
    private var lastPreloadFailedEntryIds: Set<Long> = emptySet()
    /** K6.28-A2：仅确定全池无源（NO_SOURCE）的预载失败项才允许预跳过。 */
    private var lastPreloadSkippableEntryIds: Set<Long> = emptySet()
    // K6.27-C1：自然播完推进期间临时下发的解析预算（≤5s），起播调用后立即清空。
    private var pendingNaturalAdvanceResolveBudgetMs: Long? = null

    private val sleepTimerOwner = PlaybackSleepTimerController(
        playbackEngine = playbackEngine,
        scope = scope,
        currentTrackId = { queueState.currentTrack()?.id ?: playbackState.value.currentTrack?.id },
        nowMillis = nowMillis,
        onFeedback = {},
    )

    private val lyricsOwner = PlaybackLyricsController(
        providerRegistryRepository = providerRepository,
        providerSearchRepository = providerRepository,
        providerCatalogRepository = providerRepository,
        providerPlaybackRepository = playbackRepository,
        scope = scope,
        currentRequestSerial = { playRequestSerial },
        currentTrackId = { queueState.currentTrack()?.id ?: playbackState.value.currentTrack?.id },
        currentResolvedSource = { playbackState.value.resolvedSource },
        currentLyrics = { playbackState.value.lyrics },
        updateLyrics = { lyrics -> updatePlaybackState { it.copy(lyrics = lyrics) } },
        associationForTrackId = { trackId -> lyricsAssociations[trackId] },
        rememberAssociation = ::rememberLyricsAssociation,
        alignmentOffsetForTrackId = { trackId -> lyricsAlignmentOffsetsMs[trackId] ?: 0L },
        rememberAlignmentOffset = ::rememberLyricsAlignmentOffset,
    )

    private val startOwner = PlaybackStartCoordinator(
        queue = queueState,
        playbackEngine = playbackEngine,
        playbackRepository = playbackRepository,
        scope = scope,
        currentPlaybackState = { playbackState.value },
        publishPlaybackState = { state ->
            mutablePlaybackState.value = state.copy(
                lyricsAlignmentOffsetMs = lyricsOwner.associationState.value.alignmentOffsetMs,
            )
        },
        prepareTrack = { track -> track.withRememberedReplacement().preferDownloaded() },
        unavailablePlaybackPolicy = { currentSettings().unavailablePlaybackPolicy },
        smartReplacementProviderIds = ::selectedSmartReplacementProviderIds,
        smartReplacementMinScore = { currentSettings().smartReplacementMinScore.coerceIn(0.0, 1.0) },
        smartReplacementUseOriginalMetadata = { currentSettings().smartReplacementUseOriginalMetadata },
        smartReplacementUseOriginalLyrics = { currentSettings().smartReplacementUseOriginalLyrics },
        repeatMode = { queueState.repeatMode },
        nextRequestSerial = { ++playRequestSerial },
        currentRequestSerial = { playRequestSerial },
        playbackParts = { playbackParts },
        setPlaybackParts = { playbackParts = it },
        currentPartIndex = { currentPartIndex },
        setCurrentPartIndex = { currentPartIndex = it },
        prepareSleepTimer = sleepTimerOwner::prepareForTrack,
        resetLyricsForPlaybackRequest = lyricsOwner::resetForPlaybackRequest,
        maybeLoadLyrics = lyricsOwner::maybeLoad,
        persistQueue = ::persistPlaybackQueue,
        setLoading = {},
        setMessage = { playbackFeedback.value = it },
        failureMessage = { throwable -> playbackFailureMessage(throwable) },
        onRequestStarted = { serial, suppressRecovery ->
            suppressPlaybackRecoveryRequestSerial = serial.takeIf { suppressRecovery }
        },
        onManualSelectionStarted = { serial, playbackTrack, selection, rollbackTrack ->
            pendingManualReplacementSwitch = PlaybackOwnerPendingManualReplacement(
                requestSerial = serial,
                previousTrack = rollbackTrack,
                originalTrackId = playbackTrack.id,
                selection = selection,
            )
        },
        onStartFailure = startFailure@{ serial, playbackTrack, skippedUnavailableCount, manualSelection, throwable ->
            if (manualSelection != null && rollbackManualReplacement(serial)) return@startFailure
            if (lineRecoveryPending && serial == playRequestSerial) {
                // 换线解析阶段未拿到任何候选：统一走有界恢复/守卫出口，不中途卡死。
                lineRecoveryPending = false
                recoverAfterResolveFailure(playbackTrack.logicalPlaybackTrack(), throwable)
            } else if (suppressPlaybackRecoveryRequestSerial == serial) {
                showManualReplacementRestoreFailure(throwable.message)
            } else if (!skipUnavailableTrack(playbackTrack, skippedUnavailableCount, throwable)) {
                publishPlaybackError(playbackFailureMessage(throwable))
            }
        },
        prefetchQueue = ::prefetchFeatureQueueIfNeeded,
        playbackDiagnostic = playbackDiagnostic,
        userPauseRequested = {
            userPausedDuringRecovery ||
                (lineRecoveryPending && playbackEngine.state.value.status == PlayerStatus.Paused)
        },
    )

    private val queueOwner = PlaybackQueueCoordinator(
        queue = queueState,
        scope = scope,
        fallbackTrack = {
            playbackState.value.currentTrack ?: playbackEngine.state.value.currentTrack
        },
        playbackParts = { playbackParts },
        currentPartIndex = { currentPartIndex },
        startPlayback = { track, skippedUnavailableCount, requestedPartIndex ->
            startPlayback(track, skippedUnavailableCount, requestedPartIndex)
        },
        stopPlayback = playbackEngine::stop,
        persistQueue = ::persistPlaybackQueue,
        updateQueueState = ::updatePlaybackQueueState,
        appendFeatureQueue = ::appendFeatureQueue,
        setTrackChangeDirection = {},
        setMessage = {},
        feedbackState = playbackFeedback,
        playbackDiagnostic = playbackDiagnostic,
    )

    private val replacementOwner = PlaybackReplacementController(
        playbackRepository = playbackRepository,
        scope = scope,
        smartReplacementProviderIds = ::selectedSmartReplacementProviderIds,
        smartReplacementMinScore = { currentSettings().smartReplacementMinScore.coerceIn(0.0, 1.0) },
        currentTrack = { queueState.currentTrack() ?: playbackState.value.currentTrack },
        currentResolvedSource = { playbackState.value.resolvedSource },
        startManualReplacement = { track, selection, rollbackTrack ->
            startPlayback(
                track = track,
                manualSelection = selection,
                rollbackTrack = rollbackTrack,
            )
        },
        closePlayer = navigationOwner::closeFullPlayer,
        openTrackDetail = openTrackDetail,
        failureMessage = providerRepository::failureMessage,
    )

    private val lifecycleOwner = PlaybackLifecycleCoordinator(
        sleepTimer = sleepTimerOwner,
        fallbackPlaybackParts = { playbackParts },
        fallbackCurrentPartIndex = { currentPartIndex },
        autoAdvance = {
            if (!userPausedDuringRecovery) handleNaturalTrackEnded()
        },
    )

    override val transport: PlaybackTransportCoordinator = queueOwner
    override val startFailureSource: PlaybackStartFailureSource = startOwner
    override val navigation: PlaybackNavigationPort = navigationOwner
    override val sleepTimer: PlaybackSleepTimerPort = sleepTimerOwner
    override val lyrics: PlaybackLyricsPort = lyricsOwner
    override val replacement: ReplacementActionPort = replacementOwner

    init {
        scope.launch {
            val initialSettings = settings.awaitSettings()
            smartReplacementSelections = initialSettings.smartReplacementSelections
            lyricsAssociations = initialSettings.lyricsAssociations
            lyricsAlignmentOffsetsMs = initialSettings.lyricsAlignmentOffsetsMs
            runCatching { playbackQueueStore.load() }
                .onSuccess(::restorePlaybackQueue)
            lyricsOwner.refreshPersistentState(playbackState.value.currentTrack)
        }
        scope.launch {
            settings.state.collect { state ->
                smartReplacementSelections = state.smartReplacementSelections
                lyricsAssociations = state.lyricsAssociations
                lyricsAlignmentOffsetsMs = state.lyricsAlignmentOffsetsMs
                lyricsOwner.refreshPersistentState(playbackState.value.currentTrack)
            }
        }
        scope.launch {
            lyricsOwner.associationState.collect { state ->
                if (playbackState.value.lyricsAlignmentOffsetMs != state.alignmentOffsetMs) {
                    updatePlaybackState { current ->
                        current.copy(lyricsAlignmentOffsetMs = state.alignmentOffsetMs)
                    }
                }
            }
        }
        scope.launch {
            playbackEngine.state.collect(::onEngineState)
        }
        scope.launch {
            queueState.state
                .map { it.repeatMode }
                .distinctUntilChanged()
                .collect { mode ->
                    pendingLocalRepeatMode = mode
                    pendingLocalRepeatModeAtMs = nowMillis()
                    playbackEngine.setRepeatMode(mode)
                    maybePublishLookaheadWindow(force = true)
                }
        }
    }

    override fun updateTrackCopies(trackId: String, updatedTrack: MusicTrack) {
        queueState.mainQueue = queueState.mainQueue.map { if (it.id == trackId) updatedTrack else it }
        queueState.originalMainQueue = queueState.originalMainQueue.map { if (it.id == trackId) updatedTrack else it }
        queueState.upNextQueue = queueState.upNextQueue.map { if (it.id == trackId) updatedTrack else it }
        if (queueState.currentUpNextTrack?.id == trackId) queueState.currentUpNextTrack = updatedTrack
        if (playbackState.value.currentTrack?.id == trackId) {
            updatePlaybackState {
                it.copy(
                    currentTrack = updatedTrack.logicalPlaybackTrack(),
                    lyrics = updatedTrack.lyrics ?: it.lyrics,
                )
            }
        }
        updatePlaybackQueueState()
        persistPlaybackQueue()
    }

    private fun onEngineState(engineState: PlaybackState) {
        // K6.30：通知栏/锁屏/外设通过 IPC 改循环模式时，Service 发布的 playMode 是权威来源；
        // 仅在当前有活动曲目时同步回队列状态，保证 App 内循环按钮与 ExoPlayer 实际模式一致。
        val engineIsSingle = engineState.playMode == PlayMode.SingleLoop
        // playMode 只有 ListLoop/SingleLoop：OFF 与 QUEUE 均映射为 ListLoop，不能把 ListLoop 当成 QUEUE 覆盖 OFF。
        val pendingLocal = pendingLocalRepeatMode
        val pendingStillWaiting = pendingLocal != null &&
            ((pendingLocal == RepeatMode.SINGLE) != engineIsSingle) &&
            nowMillis() - pendingLocalRepeatModeAtMs <= 3_000L
        if (pendingLocal != null && !pendingStillWaiting) {
            pendingLocalRepeatMode = null
        }
        val syncedRepeatMode: RepeatMode? = when {
            engineIsSingle -> RepeatMode.SINGLE
            queueState.repeatMode == RepeatMode.SINGLE -> RepeatMode.QUEUE
            else -> null
        }
        if (engineState.currentTrack != null && !pendingStillWaiting &&
            syncedRepeatMode != null && queueState.repeatMode != syncedRepeatMode
        ) {
            queueState.repeatMode = syncedRepeatMode
            updatePlaybackQueueState()
        }
        // K6.27-C1：同步后台预载失败队列项集合，供自然播完与无源跳过统一过滤。
        lastPreloadFailedEntryIds = engineState.preloadFailedEntryIds
        lastPreloadSkippableEntryIds = engineState.preloadSkippableEntryIds
        // K6.24-E：迟到的旧线路错误回调（lineAttemptKey 与当前活动线路不一致）直接忽略，不覆盖状态也不换线。
        if (engineState.status == PlayerStatus.Error) {
            val reportedLine = engineState.errorLineAttemptKey
            val currentLine = activeLineAttemptKey
            if (reportedLine != null && currentLine != null && reportedLine != currentLine) return
        }
        val engineTrack = engineState.currentTrack
        val logicalEngineTrack = engineTrack?.logicalPlaybackTrack()
        logicalEngineTrack?.let { track ->
            if (engineState.positionMs > 0L && engineState.status != PlayerStatus.Idle) {
                lastPositionByTrackId[track.id] = engineState.positionMs
            }
            if (engineState.status == PlayerStatus.Playing || engineState.status == PlayerStatus.Paused) {
                readyTrackIds.add(track.id)
            }
            // K6.25-C：换线恢复期间观察到用户暂停状态，真实置位，阻止后续恢复自动 play()。
            if (engineState.status == PlayerStatus.Paused && lineRecoveryPending) {
                userPausedDuringRecovery = true
            }
            if (engineState.status == PlayerStatus.Playing) {
                lineRecoveryPending = false
                userPausedDuringRecovery = false
            }
            synchronizePlaybackTrack(track, engineState.playbackQueueEntryId)
        }
        // K6.26-A：只有真实 Playing（或对应队列项在 Playing 状态）才清零跨 serial 守卫计数。
        if (engineState.status == PlayerStatus.Playing &&
            (engineState.playbackQueueEntryId == null || engineState.playbackQueueEntryId == queueState.currentQueueEntryId())
        ) {
            advanceGuard.onTrackPlaying()
        }
        if (engineState.status != PlayerStatus.Error && engineState.activeLineAttemptKey != null) {
            activeLineAttemptKey = engineState.activeLineAttemptKey
            activeBackendId = engineState.activeBackendId
        }
        val currentQueueTrackId = queueState.currentTrack()?.id
        val endAction = lifecycleOwner.evaluate(
            engineState.copy(currentTrack = logicalEngineTrack),
            currentQueueTrackId,
            isRepeatSingle = queueState.repeatMode == RepeatMode.SINGLE,
            currentQueueEntryId = queueState.currentQueueEntryId(),
        )
        val entryAdvanced = engineState.playbackQueueEntryId != null &&
            engineState.playbackQueueEntryId != lastObservedEngineQueueEntryId
        lastObservedEngineQueueEntryId = engineState.playbackQueueEntryId
        if (entryAdvanced || engineState.status == PlayerStatus.Playing) {
            maybePublishLookaheadWindow(force = entryAdvanced && engineState.status == PlayerStatus.Playing)
        }
        if (engineState.status == PlayerStatus.Playing) lastRecoveredPlaybackErrorKey = null

        val previous = playbackState.value
        val resolvedSource = engineState.resolvedSource
            ?: engineTrack?.toLegacyResolvedPlaybackSource()
            ?: previous.resolvedSource?.takeIf { logicalEngineTrack?.id == previous.currentTrack?.id }
            mutablePlaybackState.value = engineState.copy(
            activeLineAttemptKey = engineState.activeLineAttemptKey ?: activeLineAttemptKey,
            activeBackendId = engineState.activeBackendId ?: activeBackendId,
            queue = queueState.displayQueue(),
            queueIndex = queueState.displayQueueIndex(),
            currentTrack = queueState.currentTrack() ?: logicalEngineTrack,
            resolvedSource = resolvedSource,
            playbackParts = engineState.playbackParts.ifEmpty { playbackParts },
            currentPartIndex = engineState.currentPartIndex.takeIf { it >= 0 } ?: currentPartIndex,
            lyrics = lyricsOwner.mergedLyrics(
                engineState = engineState.copy(currentTrack = logicalEngineTrack),
                currentQueueTrackId = currentQueueTrackId,
                previousPlaybackState = previous,
            ),
            lyricsAlignmentOffsetMs = lyricsOwner.associationState.value.alignmentOffsetMs,
        )
        lyricsOwner.maybeLoad(playbackState.value.currentTrack)
        if (engineState.playbackParts.isNotEmpty()) {
            playbackParts = engineState.playbackParts
            currentPartIndex = engineState.currentPartIndex
        }

        if (endAction != PlaybackEndAction.None) {
            if (endAction != PlaybackEndAction.AutoAdvance || !userPausedDuringRecovery) {
                lifecycleOwner.execute(endAction)
            }
        } else if (engineState.status == PlayerStatus.Error) {
            if (!rollbackManualReplacement(playRequestSerial)) {
                if (suppressPlaybackRecoveryRequestSerial == playRequestSerial) {
                    showManualReplacementRestoreFailure(engineState.errorMessage)
                } else {
                    recoverPlaybackEngineError(engineState.copy(currentTrack = logicalEngineTrack))
                }
            }
        }
        if (engineState.status == PlayerStatus.Playing || engineState.status == PlayerStatus.Paused) {
            if (suppressPlaybackRecoveryRequestSerial == playRequestSerial) {
                suppressPlaybackRecoveryRequestSerial = null
            }
            commitManualReplacementIfReady(engineState)
        }
    }

    private fun startPlayback(
        track: MusicTrack,
        skippedUnavailableCount: Int = 0,
        requestedPartIndex: Int? = null,
        manualSelection: SmartReplacementSelection? = null,
        rollbackTrack: MusicTrack? = null,
        suppressPlaybackRecovery: Boolean = false,
        isLineRecovery: Boolean = false,
        excludedBackendKeys: Set<String> = emptySet(),
        excludedCandidateTrackIds: Set<String> = emptySet(),
        startPositionMs: Long = 0L,
        resolveBudgetMs: Long? = null,
    ) {
        // K6.28-A4：手动/新曲起播先清理旧曲自动推进资格，避免迟到 Ended 触发连跳。
        lifecycleOwner.clearAutoAdvanceEligibility()
        val logicalId = track.logicalPlaybackTrack().id
        if (!isLineRecovery) {
            // 非恢复起播：终止旧恢复标志。只有用户主动点播/切歌才清零连跳守卫，自动推进绝不重置。
            providerFailoverRetries.remove(logicalId)
            excludedBackendKeysByTrack.remove(logicalId)
            excludedCandidateIdsByTrack.remove(logicalId)
            lineRecoveryPending = false
            userPausedDuringRecovery = false
            lastRecoveredPlaybackErrorKey = null
            activeLineAttemptKey = null
            activeBackendId = null
            if (isUserInitiatedStartReason(queueState.activePlaybackTransaction()?.reason)) {
                advanceGuard.onUserInitiatedStart()
            }
            // K6.26-A：同曲换线 20s 墙钟 episode 从该曲首次解析起算（含首轮解析与后续全部换线轮次）。
            advanceGuard.ensureSameTrackEpisode(logicalId, nowMillis())
            lastLookaheadTailEntryId = null
            lastLookaheadSentIds = emptySet()
        } else {
            lineRecoveryPending = true
        }
        // K6.27-C1：自然播完推进到非预载命中曲目时使用 ≤5s 解析预算，其他起播保持原语义。
        val effectiveResolveBudgetMs = resolveBudgetMs ?: pendingNaturalAdvanceResolveBudgetMs
        startOwner.start(
            track = track,
            skippedUnavailableCount = skippedUnavailableCount,
            requestedPartIndex = requestedPartIndex,
            manualSelection = manualSelection,
            rollbackTrack = rollbackTrack,
            suppressPlaybackRecovery = suppressPlaybackRecovery,
            isLineRecovery = isLineRecovery,
            excludedBackendKeys = excludedBackendKeys,
            excludedCandidateTrackIds = excludedCandidateTrackIds,
            startPositionMs = startPositionMs,
            resolveBudgetMs = effectiveResolveBudgetMs,
        )
        if (!isLineRecovery && playbackEngine.resolvesResourcesInternally && queueState.repeatMode != RepeatMode.SINGLE) {
            val windowEntries = queueState.displayQueueEntries().drop(1).take(8)
            lastLookaheadTailEntryId = windowEntries.lastOrNull()?.id
            lastLookaheadSentIds = windowEntries.mapNotNullTo(mutableSetOf()) { it.id }
            lastLookaheadSentAtMs = nowMillis()
        }
    }

    private fun isUserInitiatedStartReason(reason: PlaybackStartReason?): Boolean =
        reason == PlaybackStartReason.USER_SELECTION ||
            reason == PlaybackStartReason.PLAYLIST_REPLACE ||
            reason == PlaybackStartReason.SOURCE_SWITCH

    private fun currentSettings(): PlaybackFeatureSettings = settings.state.value

    private fun selectedSmartReplacementProviderIds(): Set<String> {
        val current = currentSettings()
        val enabled = current.enabledProviderIds
        // K6.5/K6.15：enabled 为空表示用户显式关闭了全部来源，自动替换不得回退默认集或忽略关闭。
        if (enabled.isEmpty()) return emptySet()
        return current.smartReplacementProviderIds.intersect(enabled).ifEmpty { enabled }
    }

    private fun MusicTrack.preferDownloaded(): MusicTrack {
        if (isSmartReplacement) return this
        val uri = downloads.downloadedUri(id) ?: return this
        return copy(
            sourceType = TrackSourceType.Downloaded,
            localUri = uri,
            providerId = providerId ?: id,
        )
    }

    private fun MusicTrack.withRememberedReplacement(): MusicTrack {
        val originalTrack = logicalPlaybackTrack()
        val selection = smartReplacementSelections[originalTrack.id] ?: return this
        if (selection.replacementSource !in selectedSmartReplacementProviderIds()) {
            return originalTrack
        }
        return originalTrack.withReplacementSelection(selection)
    }

    private fun rememberLyricsAssociation(sourceTrackId: String, lyricsTrackId: String?) {
        val nextAssociations = if (lyricsTrackId.isNullOrBlank()) {
            lyricsAssociations - sourceTrackId
        } else {
            lyricsAssociations + (sourceTrackId to lyricsTrackId)
        }
        lyricsAssociations = nextAssociations
        scope.launch { settings.storeLyricsAssociations(nextAssociations) }
    }

    private fun rememberLyricsAlignmentOffset(sourceTrackId: String, offsetMs: Long) {
        val clamped = offsetMs.coerceIn(-3_000L, 3_000L)
        val nextOffsets = if (clamped == 0L) {
            lyricsAlignmentOffsetsMs - sourceTrackId
        } else {
            lyricsAlignmentOffsetsMs + (sourceTrackId to clamped)
        }
        lyricsAlignmentOffsetsMs = nextOffsets
        scope.launch { settings.storeLyricsAlignmentOffsetsMs(nextOffsets) }
    }

    private fun commitManualReplacementIfReady(engineState: PlaybackState) {
        val pending = pendingManualReplacementSwitch ?: return
        if (pending.requestSerial != playRequestSerial) return
        val engineTrack = engineState.currentTrack ?: return
        val logicalTrackId = engineTrack.logicalPlaybackTrack().id
        val resolvedSource = engineState.resolvedSource ?: engineTrack.toLegacyResolvedPlaybackSource()
        if (
            logicalTrackId != pending.originalTrackId ||
            !resolvedSource.isReplacement ||
            resolvedSource.trackId != pending.selection.replacementId
        ) {
            return
        }
        smartReplacementSelections = smartReplacementSelections + (pending.originalTrackId to pending.selection)
        pendingManualReplacementSwitch = null
        val nextSelections = smartReplacementSelections
        scope.launch { settings.storeSmartReplacementSelections(nextSelections) }
    }

    private fun rollbackManualReplacement(requestSerial: Long): Boolean {
        val pending = pendingManualReplacementSwitch?.takeIf { it.requestSerial == requestSerial } ?: return false
        pendingManualReplacementSwitch = null
        val previousTrack = pending.previousTrack ?: return true
        startOwner.start(
            track = previousTrack,
            messageAfterStart = "手动换源失败，已恢复原播放源：${previousTrack.logicalPlaybackTrack().title}",
            suppressPlaybackRecovery = true,
        )
        return true
    }

    private fun showManualReplacementRestoreFailure(errorMessage: String?) {
        val detail = errorMessage?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        publishPlaybackError("手动换源失败，无法恢复原播放源$detail")
    }

    private fun prefetchFeatureQueueIfNeeded() {
        val feature = queueState.queueFeature ?: return
        if (queueState.currentIsUpNext || queueState.upNextQueue.isNotEmpty()) return
        if (queueState.mainQueueIndex < 0) return
        if (queueState.mainQueue.size - queueState.mainQueueIndex <= PLAYBACK_OWNER_DYNAMIC_QUEUE_PREFETCH_REMAINING) {
            scope.launch { appendFeatureQueue(feature) }
        }
    }

    private suspend fun appendFeatureQueue(feature: ProviderFeature): Int {
        if (queueState.queueFeature != feature) return 0
        val active = appendQueueFeatureTask?.takeIf { it.isActive }
        if (active != null) return active.await()
        val task = scope.async { appendFeatureQueueOnce(feature) }
        appendQueueFeatureTask = task
        return try {
            task.await()
        } finally {
            if (appendQueueFeatureTask == task) appendQueueFeatureTask = null
        }
    }

    private suspend fun appendFeatureQueueOnce(feature: ProviderFeature): Int {
        return try {
            val tracks = withTimeout(30_000) { providerRepository.loadMoreFeatureTracks(feature) }
            if (queueState.queueFeature != feature) return 0
            val seenIds = queueState.mainQueue.mapTo(mutableSetOf()) { it.id }
            val additions = tracks.filter { seenIds.add(it.id) }
            if (additions.isNotEmpty()) {
                queueState.mainQueue = queueState.mainQueue + additions
                updatePlaybackQueueState()
                persistPlaybackQueue()
            }
            additions.size
        } catch (_: TimeoutCancellationException) {
            playbackFeedback.value = "${feature.title} 加载超时，请重试"
            FEATURE_QUEUE_APPEND_FAILED
        } catch (throwable: Throwable) {
            playbackFeedback.value = providerRepository.failureMessage(
                throwable,
                "${feature.title} 加载后续歌曲失败",
                feature.providerId,
            )
            FEATURE_QUEUE_APPEND_FAILED
        }
    }

    private fun synchronizePlaybackTrack(track: MusicTrack, queueEntryId: Long?) {
        val logicalTrack = track.logicalPlaybackTrack()
        val entryChanged = queueEntryId?.let { entryId ->
            queueState.synchronizePlaybackEntry(entryId, logicalTrack)
        }
        if (entryChanged != null) {
            if (entryChanged) persistPlaybackQueue()
            return
        }

        // Compatibility path for engines/restored sessions that do not yet expose queue-entry identity.
        val current = queueState.currentTrack()
        var changed = current != logicalTrack
        if (current?.id != logicalTrack.id) {
            val upNextIndex = queueState.upNextQueue.indexOfFirst { it.id == logicalTrack.id }
            if (upNextIndex >= 0) {
                queueState.currentUpNextTrack = queueState.upNextQueue[upNextIndex]
                queueState.upNextQueue = queueState.upNextQueue.filterIndexed { index, _ -> index != upNextIndex }
                queueState.currentIsUpNext = true
            } else {
                val mainIndex = queueState.mainQueue.indexOfFirst { it.id == logicalTrack.id }
                if (mainIndex >= 0) {
                    queueState.mainQueueIndex = mainIndex
                    queueState.currentUpNextTrack = null
                    queueState.currentIsUpNext = false
                    changed = true
                }
            }
        }
        queueState.updateCurrentTrack(logicalTrack)
        if (changed) persistPlaybackQueue()
    }

    private fun updatePlaybackQueueState() {
        updatePlaybackState { current ->
            current.copy(
                queue = queueState.displayQueue(),
                queueIndex = queueState.displayQueueIndex(),
                currentTrack = queueState.currentTrack() ?: current.currentTrack?.logicalPlaybackTrack(),
                playbackParts = playbackParts,
                currentPartIndex = currentPartIndex,
            )
        }
    }

    private fun restorePlaybackQueue(snapshot: PlaybackQueueSnapshot) {
        if (!queueState.restore(snapshot)) return
        val restoredTrack = queueState.mainQueue.getOrNull(queueState.mainQueueIndex)
        val current = playbackState.value
        val preserveRestoredSession = restoredTrack != null && current.currentTrack?.id == restoredTrack.id
        if (preserveRestoredSession) {
            playbackParts = current.playbackParts
            currentPartIndex = current.currentPartIndex
        } else {
            playbackParts = emptyList()
            currentPartIndex = -1
        }
        updatePlaybackState {
            it.copy(
                currentTrack = restoredTrack,
                resolvedSource = null,
                queue = queueState.displayQueue(),
                queueIndex = queueState.displayQueueIndex(),
                playbackParts = playbackParts,
                currentPartIndex = currentPartIndex,
            )
        }
    }

    private fun persistPlaybackQueue() {
        val snapshot = queueState.snapshot()
        scope.launch { playbackQueueStore.save(snapshot) }
    }

    private fun recoverPlaybackEngineError(engineState: PlaybackState) {
        val failedTrack = engineState.currentTrack?.logicalPlaybackTrack() ?: queueState.currentTrack() ?: return
        val activeTrackId = queueState.currentTrack()?.id ?: playbackState.value.currentTrack?.id
        if (activeTrackId != null && activeTrackId != failedTrack.id) return
        if (userPausedDuringRecovery) {
            lineRecoveryPending = false
            updatePlaybackState { it.copy(status = PlayerStatus.Paused, errorMessage = null) }
            return
        }
        // K6.24-E / K6.26-A：失败线路与上游键跨轮累加进排除集合并冷却，绝不空集重选刚失败后端。
        val failedBackendKey = engineState.errorBackendId ?: activeBackendId
        val failedUpstreamKey = engineState.errorUpstreamKey
        if (failedBackendKey != null) {
            excludedBackendKeysByTrack.getOrPut(failedTrack.id) { linkedSetOf() }.add(failedBackendKey)
            advanceGuard.failedBackendKeysForTrack.add(failedBackendKey)
            backendCooldownUntilMs[failedBackendKey] = nowMillis() + BACKEND_FAILURE_COOLDOWN_MS
        }
        if (failedUpstreamKey != null) {
            excludedBackendKeysByTrack.getOrPut(failedTrack.id) { linkedSetOf() }.add(failedUpstreamKey)
            advanceGuard.failedBackendKeysForTrack.add(failedUpstreamKey)
        }
        val failedCandidateId = engineState.resolvedSource?.trackId?.takeIf { it != failedTrack.id }
        if (failedCandidateId != null) {
            excludedCandidateIdsByTrack.getOrPut(failedTrack.id) { linkedSetOf() }.add(failedCandidateId)
        }
        recordEnginePlaybackFailure(failedTrack, failedBackendKey)
        val errorMessage = engineState.errorMessage.orEmpty()
        val errorKind = engineState.errorKind ?: classifyPlaybackError(errorMessage)
        val attemptCount = providerFailoverRetries[failedTrack.id] ?: 0
        val failedEntryId = engineState.playbackQueueEntryId ?: queueState.currentQueueEntryId()
        val recoveryKey = "${playRequestSerial}:${failedTrack.id}:$attemptCount"
        if (lastRecoveredPlaybackErrorKey == recoveryKey) return
        lastRecoveredPlaybackErrorKey = recoveryKey
        val policy = currentSettings().unavailablePlaybackPolicy
        val resumePositionMs = currentResumePositionMs(failedTrack.id, engineState.positionMs)
        val decision = decideSameTrackSwitch(
            SameTrackSwitchDecisionInput(
                policy = policy,
                errorKind = errorKind,
                alreadyRetriedCount = attemptCount,
                maxRetries = MAX_PROVIDER_FAILOVER_RETRIES,
                isLocalOrDownloaded = failedTrack.sourceType != TrackSourceType.Provider || failedTrack.localUri != null,
                activeTrackId = activeTrackId,
                failedTrackId = failedTrack.id,
                isRepeatSingle = queueState.repeatMode == RepeatMode.SINGLE,
                isUserControlledPause = userPausedDuringRecovery,
                // K6.29-A1：复用队列事务的 AUTO_NEXT 起播原因，自动连播优先推进下一首而非在同曲空转。
                isAutoAdvance = queueState.activePlaybackTransaction()?.reason == PlaybackStartReason.AUTO_NEXT,
            ),
        )
        if (decision == SameTrackSwitchAction.RETRY_SAME_TRACK &&
            tryFailoverAfterEngineError(failedTrack, resumePositionMs)
        ) return
        if (queueState.repeatMode == RepeatMode.SINGLE) {
            handleTrackExhausted(failedTrack, failedEntryId, errorKind)
            return
        }
        // K6.26-A：决策为 RETRY_SAME_TRACK 但换线因墙钟预算耗尽/次数上限未执行时，视同换线失败继续走队列推进，
        // 不得停在 Error 不再推进下一首；其余非 ADVANCE_QUEUE 决策（如版权/试听、用户暂停）仍保持停留。
        if (decision != SameTrackSwitchAction.ADVANCE_QUEUE && decision != SameTrackSwitchAction.RETRY_SAME_TRACK) {
            return
        }
        if (!shouldRecoverPlaybackEngineError(failedTrack, errorKind)) return
        handleTrackExhausted(failedTrack, failedEntryId, errorKind)
    }

    /**
     * 换线解析阶段全部候选失败时的续处理：与引擎层错误统一进入有界守卫。
     */
    private fun recoverAfterResolveFailure(failedTrack: MusicTrack, throwable: Throwable) {
        val errorKind = throwable.toPlaybackErrorKind()
        if (userPausedDuringRecovery) {
            lineRecoveryPending = false
            updatePlaybackState { it.copy(status = PlayerStatus.Paused, errorMessage = null) }
            return
        }
        // K6.29-A1：用户主动关闭来源时绝不自动跨源重开或跳歌，仅发布明确关源提示并停在当前曲。
        if (isUserDisabledSourceFailure(throwable)) {
            lineRecoveryPending = false
            publishPlaybackError(playbackFailureMessage(throwable), errorKind)
            return
        }
        val attemptCount = providerFailoverRetries[failedTrack.id] ?: 0
        val resumePositionMs = currentResumePositionMs(failedTrack.id, 0L)
        val decision = decideSameTrackSwitch(
            SameTrackSwitchDecisionInput(
                policy = currentSettings().unavailablePlaybackPolicy,
                errorKind = errorKind,
                alreadyRetriedCount = attemptCount,
                maxRetries = MAX_PROVIDER_FAILOVER_RETRIES,
                isLocalOrDownloaded = failedTrack.sourceType != TrackSourceType.Provider || failedTrack.localUri != null,
                activeTrackId = queueState.currentTrack()?.id ?: playbackState.value.currentTrack?.id,
                failedTrackId = failedTrack.id,
                isRepeatSingle = queueState.repeatMode == RepeatMode.SINGLE,
                isUserControlledPause = userPausedDuringRecovery,
                isAutoAdvance = queueState.activePlaybackTransaction()?.reason == PlaybackStartReason.AUTO_NEXT,
            ),
        )
        if (decision == SameTrackSwitchAction.RETRY_SAME_TRACK &&
            tryFailoverAfterEngineError(failedTrack, resumePositionMs)
        ) return
        if (queueState.repeatMode == RepeatMode.SINGLE || shouldRecoverPlaybackEngineError(failedTrack, errorKind) ||
            decision == SameTrackSwitchAction.ADVANCE_QUEUE
        ) {
            handleTrackExhausted(failedTrack, queueState.currentQueueEntryId(), errorKind)
        } else {
            publishPlaybackError(playbackFailureMessage(throwable), errorKind)
        }
    }

    /**
     * K6.27-C1：自然播完统一推进出口。
     *
     * 当前曲自然播完视为播放成功（清零失败连跳守卫），由队列协调器按展示顺序选择下一项，
     * 跳过所有后台预载已判定失败的队列项；SINGLE 重播与多分段 parts 推进仍由协调器处理。
     */
    private fun handleNaturalTrackEnded() {
        if (userPausedDuringRecovery) return
        advanceGuard.onTrackPlaying()
        val failedIds = lastPreloadSkippableEntryIds
        pendingNaturalAdvanceResolveBudgetMs = NATURAL_ADVANCE_RESOLVE_TIMEOUT_MS
        val advanced = try {
            queueOwner.nextSkipping(failedIds)
        } finally {
            pendingNaturalAdvanceResolveBudgetMs = null
        }
        if (!advanced) {
            val currentTrack = queueState.currentTrack() ?: playbackState.value.currentTrack
            playbackFeedback.value = PLAYBACK_UNAVAILABLE_STOP_MESSAGE
            updatePlaybackState {
                it.copy(
                    status = PlayerStatus.Error,
                    currentTrack = currentTrack?.logicalPlaybackTrack() ?: it.currentTrack,
                    errorKind = PlaybackErrorKind.NO_SOURCE,
                    errorMessage = PLAYBACK_UNAVAILABLE_STOP_MESSAGE,
                    endedQueueEntryId = null,
                )
            }
            playbackDiagnostic("natural end advance stopped: no playable remaining candidate")
        } else if (failedIds.isNotEmpty()) {
            playbackDiagnostic("natural end advance skipped preload failures=${failedIds.size}")
        }
    }

    /** K6.27-C1：统一队列项的兜底去重键（记录与查询共用，避免同 track 多 occurrence 错位）。 */
    private fun fallbackKeyFor(entryId: Long?, trackId: String): String {
        val entries = queueState.mainQueueEntries()
        val occurrenceIndex = entryId
            ?.let { id -> entries.indexOfFirst { it.id == id } }
            ?.takeIf { it >= 0 }
            ?: entries.indexOfFirst { it.track.id == trackId }.coerceAtLeast(0)
        return UnavailableAdvanceGuard.fallbackKey(trackId, occurrenceIndex)
    }

    /**
     * K6.26-A：所有「同曲换线/重试预算耗尽」或「切到无源下一首」的唯一收敛出口。
     *
     * 跨 `playRequestSerial` 保留 `consecutiveFailedAdvances` 与 `visitedQueueEntryIds`；
     * 达到 5 次上限或候选均访问过即停止并发 Error，绝不绕回 `playMainIndex(0)`。
     * K6.27-C1：候选同时排除后台预载已判定失败的队列项，兜底去重键统一走 [fallbackKeyFor]。
     */
    private fun handleTrackExhausted(failedTrack: MusicTrack, failedEntryId: Long?, reasonKind: PlaybackErrorKind) {
        lineRecoveryPending = false
        lifecycleOwner.clearAutoAdvanceEligibility()
        if (userPausedDuringRecovery) {
            updatePlaybackState { it.copy(status = PlayerStatus.Paused, errorMessage = null) }
            return
        }
        val failedFallbackKey = fallbackKeyFor(failedEntryId, failedTrack.id)
        advanceGuard.markVisited(failedEntryId, failedFallbackKey)

        if (queueState.repeatMode == RepeatMode.SINGLE) {
            playbackFeedback.value = PLAYBACK_SINGLE_UNAVAILABLE_MESSAGE
            updatePlaybackState {
                it.copy(
                    status = PlayerStatus.Error,
                    currentTrack = failedTrack.logicalPlaybackTrack(),
                    playbackQueueEntryId = failedEntryId,
                    errorKind = if (reasonKind == PlaybackErrorKind.NO_SOURCE) PlaybackErrorKind.NO_SOURCE else reasonKind,
                    errorMessage = PLAYBACK_SINGLE_UNAVAILABLE_MESSAGE,
                    endedQueueEntryId = null,
                )
            }
            playbackDiagnostic("single repeat track exhausted; stopped without switching track")
            return
        }

        val maxSkipsReached = advanceGuard.consecutiveFailedAdvances >= MAX_AUTOMATIC_UNAVAILABLE_SKIPS
        val preloadFailedIds = lastPreloadSkippableEntryIds
        val remainingCandidates = if (maxSkipsReached) {
            emptyList()
        } else {
            queueState.displayQueueEntries().drop(1).filterNot { entry ->
                entry.id in preloadFailedIds ||
                    advanceGuard.isVisited(entry.id, fallbackKeyFor(entry.id, entry.track.id)) ||
                    !isAutoAdvanceVersionCompatible(failedTrack, entry.track)
            }
        }
        val nextCandidate = remainingCandidates.firstOrNull()
            ?: if (!maxSkipsReached && queueState.repeatMode == RepeatMode.QUEUE) {
                queueState.displayQueueEntries().firstOrNull { entry ->
                    entry.id != failedEntryId &&
                        entry.id !in preloadFailedIds &&
                        !advanceGuard.isVisited(entry.id, fallbackKeyFor(entry.id, entry.track.id)) &&
                        isAutoAdvanceVersionCompatible(failedTrack, entry.track)
                }
            } else {
                null
            }

        if (nextCandidate == null || nextCandidate.id == failedEntryId) {
            playbackFeedback.value = PLAYBACK_UNAVAILABLE_STOP_MESSAGE
            updatePlaybackState {
                it.copy(
                    status = PlayerStatus.Error,
                    currentTrack = failedTrack.logicalPlaybackTrack(),
                    playbackQueueEntryId = failedEntryId,
                    errorKind = PlaybackErrorKind.NO_SOURCE,
                    errorMessage = PLAYBACK_UNAVAILABLE_STOP_MESSAGE,
                    endedQueueEntryId = null,
                )
            }
            playbackDiagnostic(
                "advance guard stopped after ${advanceGuard.consecutiveFailedAdvances} consecutive failed advances",
            )
            return
        }

        advanceGuard.recordFailedAdvance(failedEntryId, failedFallbackKey)
        playbackFeedback.value = "当前歌曲暂时无法播放，已自动跳过（${advanceGuard.consecutiveFailedAdvances}/$MAX_AUTOMATIC_UNAVAILABLE_SKIPS）"
        playbackDiagnostic("guard skip #${advanceGuard.consecutiveFailedAdvances} to entry=${nextCandidate.id}")
        queueOwner.playQueueEntry(nextCandidate, PlaybackStartReason.AUTO_NEXT)
    }

    /**
     * K6.31 FIX-K631-1：失败自动推进的版本护栏。
     *
     * 搜索整页入队会把同名 Live/Cover/伴奏/DJ 行与原唱放在同一队列里。跨源替换有 isBindable /
     * SongVersionMatcher.conflicts 双向门禁，但队列内 `playQueueEntry(AUTO_NEXT)` 不经过该门禁，
     * 一旦原唱首点失败就会把「同名变体」当作下一首偷换上来。
     *
     * 规则：
     * - 规范化主标题不同（不同歌）→ 照常允许推进，保住 Skip / NO_SOURCE 跳下一首语义；
     * - 规范化主标题相同 → 版本集合（含平台标签兜底）必须双向一致，且不得顶入他人翻唱标注；
     * - 若因此无候选可推进，自然落入上方 [PlaybackErrorKind.NO_SOURCE] 停止分支，绝不强行凑数。
     */
    private fun isAutoAdvanceVersionCompatible(failedTrack: MusicTrack, candidate: MusicTrack): Boolean {
        val failedTitleKey = CatalogTextNormalizer.normalizeTitle(failedTrack.title)
        val candidateTitleKey = CatalogTextNormalizer.normalizeTitle(candidate.title)
        if (failedTitleKey.isBlank() || candidateTitleKey.isBlank() || failedTitleKey != candidateTitleKey) {
            return true
        }
        if (SongVersionMatcher.isCoverAnnotation(candidate.title, candidate.artists) &&
            !SongVersionMatcher.isCoverAnnotation(failedTrack.title, failedTrack.artists)
        ) {
            return false
        }
        // K6.31 复审：两侧统一使用同一套 kind 提取口径（标题/专辑为主，无标记时兜底平台标签），
        // 避免一侧看标签另一侧不看标签造成同曲判定不一致；宁可停在 NO_SOURCE 也不放行变体顶包。
        return !SongVersionMatcher.conflicts(candidateVersionKinds(failedTrack), candidateVersionKinds(candidate))
    }

    private fun maybePublishLookaheadWindow(force: Boolean = false) {
        if (!playbackEngine.resolvesResourcesInternally || queueState.repeatMode == RepeatMode.SINGLE) return
        if (lookaheadDebounceJob?.isActive == true && !force) return
        val windowEntries = lookaheadWindowEntries()
        val proposed = windowEntries
        val proposedIds = proposed.mapNotNullTo(mutableSetOf()) { it.id }
        val tailId = proposed.lastOrNull()?.id
        val unconsumedCount = windowEntries.count { it.id in lastLookaheadSentIds }
        if (!force && unconsumedCount >= 4) return
        if (!force && proposedIds.isEmpty()) return
        if (!force && tailId == lastLookaheadTailEntryId && proposedIds == lastLookaheadSentIds) return
        if (proposedIds.isEmpty()) return
        val waitMs = (LOOKAHEAD_DEBOUNCE_MS - (nowMillis() - lastLookaheadSentAtMs)).coerceAtLeast(0L)
        if (!force && waitMs > 0L) {
            lookaheadDebounceJob = scope.launch {
                delay(waitMs)
                dispatchLookaheadWindow()
            }
        } else {
            dispatchLookaheadWindow()
        }
    }

    private fun dispatchLookaheadWindow() {
        lookaheadDebounceJob = null
        if (!playbackEngine.resolvesResourcesInternally || queueState.repeatMode == RepeatMode.SINGLE) return
        val currentTrack = queueState.currentTrack() ?: return
        val windowEntries = lookaheadWindowEntries()
        val proposedIds = windowEntries.mapNotNullTo(mutableSetOf()) { it.id }
        if (proposedIds.isEmpty()) return
        val plan = startOwner.buildLookaheadPlan(
            generation = queueState.activePlaybackTransaction()?.id ?: 0L,
            currentTrack = currentTrack,
            currentEntryId = queueState.currentQueueEntryId(),
            afterEntries = windowEntries,
        )
        lastLookaheadTailEntryId = windowEntries.lastOrNull()?.id
        lastLookaheadSentIds = proposedIds
        lastLookaheadSentAtMs = nowMillis()
        playbackEngine.updateLookaheadPlan(plan)
    }

    /**
     * K6.31 G-FIX-2：预载窗口 = 当前曲之后的前向项；QUEUE 循环且当前位于主队列末位时，
     * 环绕纳入主队列首项，保证自然绕回目标在曲目结束前已进入预载（G14b v3a 夜曲→晴天
     * 12s 空窗的根因是绕回目标从未被预载、5s 冷解析超时后被守卫换到其他候选）。
     */
    private fun lookaheadWindowEntries(): List<PlaybackQueueEntry> =
        buildLookaheadWindowEntries(
            currentEntryId = queueState.currentQueueEntryId(),
            afterCurrent = queueState.displayQueueEntries().drop(1),
            wrapEntry = queueState.wrapAroundEntry() ?: earlyWrapEntryForWindow(),
        )

    /**
     * K6.31 G-FIX 修复轮 1：在倒数第 2 首（主队列 lastIndex - 1）播放时就把 QUEUE 循环
     * 绕回首项纳入预载窗口，给上游冷解析留出整首歌的跑道；仅在主队列顺序循环且无 upNext /
     * 乱序时生效，避免与 [PlaybackQueueController.wrapAroundEntry] 的末位绕回语义冲突。
     */
    private fun earlyWrapEntryForWindow(): PlaybackQueueEntry? {
        val qs = queueState.state.value
        if (qs.repeatMode != RepeatMode.QUEUE || qs.currentIsUpNext || qs.shuffleEnabled) return null
        if (qs.upNextQueue.isNotEmpty()) return null
        if (qs.mainQueue.size < 2 || qs.mainQueueIndex !in 1 until qs.mainQueue.lastIndex) return null
        val first = queueState.mainQueueEntries().firstOrNull() ?: return null
        if (first.id == queueState.currentQueueEntryId()) return null
        return first
    }

    private fun currentResumePositionMs(trackId: String, fallbackPositionMs: Long): Long {
        val stored = lastPositionByTrackId[trackId] ?: fallbackPositionMs
        return if (stored > 3_000L && trackId in readyTrackIds) stored else 0L
    }

    /**
     * 引擎层播放失败后对同一逻辑曲目做一次线路级重试（同曲换线），受 20s episode 墙钟总预算约束。
     */
    private fun tryFailoverAfterEngineError(track: MusicTrack, startPositionMs: Long): Boolean {
        if (currentSettings().unavailablePlaybackPolicy != UnavailablePlaybackPolicy.SmartReplace) return false
        if (track.sourceType != TrackSourceType.Provider || track.localUri != null) return false
        val alreadyTried = providerFailoverRetries[track.id] ?: 0
        if (alreadyTried >= MAX_PROVIDER_FAILOVER_RETRIES) return false
        val nowMs = nowMillis()
        val deadlineMs = advanceGuard.ensureSameTrackEpisode(track.id, nowMs)
        val remainingMs = deadlineMs - nowMs
        if (remainingMs < SAME_TRACK_MIN_REMAINING_MS) return false
        val resolveBudgetMs = minOf(SAME_TRACK_RESOLVE_BUDGET_CAP_MS, remainingMs).coerceAtLeast(1_000L)
        providerFailoverRetries[track.id] = alreadyTried + 1
        val activeCooldowns = backendCooldownUntilMs.filterValues { it > nowMs }.keys
        val excludedBackends = buildSet {
            addAll(excludedBackendKeysByTrack[track.id].orEmpty())
            addAll(advanceGuard.failedBackendKeysForTrack)
            addAll(activeCooldowns)
        }
        val excludedCandidates = excludedCandidateIdsByTrack[track.id].orEmpty()
        startPlayback(
            track = track.logicalPlaybackTrack(),
            isLineRecovery = true,
            excludedBackendKeys = excludedBackends,
            excludedCandidateTrackIds = excludedCandidates,
            startPositionMs = startPositionMs,
            resolveBudgetMs = resolveBudgetMs,
        )
        return true
    }

    /**
     * 仅在失败线路无法定位到具体 backendId 时才做 Provider 级健康冷却；
     * 命中具体聚合后端时只冷却该后端，避免把整个聚合源拉黑。
     */
    private fun recordEnginePlaybackFailure(track: MusicTrack, failedBackendKey: String?) {
        if (failedBackendKey != null) return
        val providerId = track.replacementSource?.takeIf { track.isSmartReplacement } ?: track.source
        if (providerId.isNotBlank()) providerHealth?.recordPlaybackFailure(providerId)
    }

    private fun shouldRecoverPlaybackEngineError(
        track: MusicTrack,
        errorKind: PlaybackErrorKind,
    ): Boolean {
        if (track.sourceType != TrackSourceType.Provider) return false
        if (currentSettings().unavailablePlaybackPolicy == UnavailablePlaybackPolicy.Skip) return true
        // K6.25-C / K6.29-A1：解析阶段 NO_SOURCE 与全局限流允许按队列推进一次，但不进入同曲换线循环。
        if (errorKind == PlaybackErrorKind.NO_SOURCE || errorKind == PlaybackErrorKind.RATE_LIMITED) return true
        return shouldRecoverEngineErrorByKind(currentSettings().unavailablePlaybackPolicy, errorKind)
    }

    private fun isUserDisabledSourceFailure(throwable: Throwable): Boolean =
        generateSequence(throwable) { it.cause }.any { error ->
            error is PlaybackSourceResolveException &&
                error.reasonKind == PlaybackSourceFailureKind.USER_DISABLED_SOURCE
        }

    override fun notifyUserPauseRequested() {
        userPausedDuringRecovery = true
        lineRecoveryPending = false
    }

    override fun notifyUserResumeRequested() {
        userPausedDuringRecovery = false
    }

    private fun skipUnavailableTrack(
        track: MusicTrack,
        @Suppress("UNUSED_PARAMETER") skippedUnavailableCount: Int,
        throwable: Throwable,
    ): Boolean {
        if (!shouldSkipUnavailable(throwable)) return false
        queueState.updateCurrentTrack(track.logicalPlaybackTrack().copy(isUnavailable = true))
        updatePlaybackQueueState()
        persistPlaybackQueue()
        handleTrackExhausted(track.logicalPlaybackTrack(), queueState.currentQueueEntryId(), throwable.toPlaybackErrorKind())
        return true
    }

    /** 结构化失败分类（NO_SOURCE/PARSING/超时/限流）判定，英文 media not found 仅作旧文案兜底。 */
    private fun shouldSkipUnavailable(throwable: Throwable): Boolean {
        val policy = currentSettings().unavailablePlaybackPolicy
        if (policy != UnavailablePlaybackPolicy.Skip && policy != UnavailablePlaybackPolicy.SmartReplace) return false
        // K6.29-A1：用户主动关源不得借 NO_SOURCE 自动跳过整条歌单。
        if (isUserDisabledSourceFailure(throwable)) return false
        val kind = throwable.toPlaybackErrorKind()
        return throwable is CrossProviderPlaybackFailure ||
            kind == PlaybackErrorKind.NO_SOURCE ||
            kind == PlaybackErrorKind.PARSING ||
            kind == PlaybackErrorKind.TIMEOUT ||
            kind == PlaybackErrorKind.RATE_LIMITED ||
            throwable.isMediaNotFound()
    }

    private fun playbackFailureMessage(throwable: Throwable): String =
        providerRepository.failureMessage(throwable, "播放失败")

    private fun publishPlaybackError(message: String, kind: PlaybackErrorKind? = null) {
        updatePlaybackState { it.copy(status = PlayerStatus.Error, errorMessage = message, errorKind = kind) }
    }

    private fun updatePlaybackState(transform: (PlaybackState) -> PlaybackState) {
        mutablePlaybackState.value = transform(mutablePlaybackState.value)
    }

    private fun Throwable.isMediaNotFound(): Boolean {
        val messages = mutableListOf<String>()
        var current: Throwable? = this
        while (current != null) {
            current.message?.let(messages::add)
            current = current.cause
        }
        return messages.joinToString(" ").isMediaNotFoundMessage()
    }

    private fun String.isMediaNotFoundMessage(): Boolean =
        contains("media not found", ignoreCase = true) || contains("MediaNotFound", ignoreCase = true)
}
