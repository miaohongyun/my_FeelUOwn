package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

private const val PLAYBACK_OWNER_DYNAMIC_QUEUE_PREFETCH_REMAINING = 2

/** K6.24-E：首次原线路失败后最多再尝试 4 条不同后端/跨源候选线路。 */
private const val MAX_PROVIDER_FAILOVER_RETRIES = 4
private const val BACKEND_FAILURE_COOLDOWN_MS = 60_000L
/** K6.25-C：单次自动连跳「无源」曲目上限，防止死循环或一次点播跳光整条队列。 */
private const val MAX_AUTOMATIC_UNAVAILABLE_SKIPS = 5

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
    private var smartReplacementSelections: Map<String, SmartReplacementSelection> = emptyMap()
    private var lyricsAssociations: Map<String, String> = emptyMap()
    private var lyricsAlignmentOffsetsMs: Map<String, Long> = emptyMap()
    private var pendingManualReplacementSwitch: PlaybackOwnerPendingManualReplacement? = null
    private var suppressPlaybackRecoveryRequestSerial: Long? = null
    private var appendQueueFeatureTask: Deferred<Int>? = null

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
            if (lineRecoveryPending && serial == playRequestSerial && throwable is CrossProviderPlaybackFailure) {
                // 换线解析阶段未拿到任何候选：继续消耗换线预算或按策略推进队列，不中途卡死。
                lineRecoveryPending = false
                if (!recoverAfterResolveFailure(playbackTrack.logicalPlaybackTrack(), throwable)) {
                    publishPlaybackError("这首歌暂时没有可播放的来源")
                }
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
        autoAdvance = queueOwner::next,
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
        if (engineState.status != PlayerStatus.Error && engineState.activeLineAttemptKey != null) {
            activeLineAttemptKey = engineState.activeLineAttemptKey
            activeBackendId = engineState.activeBackendId
        }
        val currentQueueTrackId = queueState.currentTrack()?.id
        val endAction = lifecycleOwner.evaluate(
            engineState.copy(currentTrack = logicalEngineTrack),
            currentQueueTrackId,
        )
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
            lifecycleOwner.execute(endAction)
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
    ) {
        val logicalId = track.logicalPlaybackTrack().id
        if (!isLineRecovery) {
            // 用户手动切歌/点击新歌：清零换线预算与排除集合，终止进行中的恢复标志，防旧请求抢歌。
            providerFailoverRetries.remove(logicalId)
            excludedBackendKeysByTrack.remove(logicalId)
            excludedCandidateIdsByTrack.remove(logicalId)
            lineRecoveryPending = false
            userPausedDuringRecovery = false
            lastRecoveredPlaybackErrorKey = null
            activeLineAttemptKey = null
            activeBackendId = null
        } else {
            lineRecoveryPending = true
        }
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
        )
    }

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
        // K6.24-E：记录本次失败线路标识并做后端级冷却，不再因单条后端失败拉黑整个聚合 Provider。
        val failedBackendKey = engineState.errorBackendId ?: activeBackendId
        val failedCandidateId = engineState.resolvedSource?.trackId?.takeIf { it != failedTrack.id }
        if (failedBackendKey != null) {
            excludedBackendKeysByTrack.getOrPut(failedTrack.id) { linkedSetOf() }.add(failedBackendKey)
            backendCooldownUntilMs[failedBackendKey] = nowMillis() + BACKEND_FAILURE_COOLDOWN_MS
        }
        if (failedCandidateId != null) {
            excludedCandidateIdsByTrack.getOrPut(failedTrack.id) { linkedSetOf() }.add(failedCandidateId)
        }
        recordEnginePlaybackFailure(failedTrack, failedBackendKey)
        val errorMessage = engineState.errorMessage.orEmpty()
        val errorKind = engineState.errorKind ?: classifyPlaybackError(errorMessage)
        val attemptCount = providerFailoverRetries[failedTrack.id] ?: 0
        val recoveryKey = "$playRequestSerial:${failedTrack.id}:$attemptCount"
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
                activeTrackId = queueState.currentTrack()?.id ?: playbackState.value.currentTrack?.id,
                failedTrackId = failedTrack.id,
                isRepeatSingle = queueState.repeatMode == RepeatMode.SINGLE,
                isUserControlledPause = userPausedDuringRecovery,
            ),
        )
        if (decision == SameTrackSwitchAction.RETRY_SAME_TRACK &&
            tryFailoverAfterEngineError(failedTrack, resumePositionMs)
        ) return
        if (decision != SameTrackSwitchAction.ADVANCE_QUEUE) return
        if (!shouldRecoverPlaybackEngineError(failedTrack, errorKind)) return
        advanceToNextAfterExhaustion(failedTrack)
    }

    /**
     * K6.25-C：换线解析阶段全部候选失败时的续处理。
     *
     * 用真实错误分类替代硬编码 `HTTP_ERROR`：解析阶段 `NO_SOURCE`/`PARSING` 不进入
     * 4 轮同曲重解析循环，只按策略一次按队列推进，避免无意义重跑后端池。
     */
    private fun recoverAfterResolveFailure(failedTrack: MusicTrack, throwable: Throwable): Boolean {
        val errorKind = classifyPlaybackError(throwable.message)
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
            ),
        )
        if (decision == SameTrackSwitchAction.RETRY_SAME_TRACK &&
            tryFailoverAfterEngineError(failedTrack, resumePositionMs)
        ) return true
        if (decision != SameTrackSwitchAction.ADVANCE_QUEUE) return false
        if (!shouldRecoverPlaybackEngineError(failedTrack, errorKind)) return false
        advanceToNextAfterExhaustion(failedTrack)
        return true
    }

    private fun advanceToNextAfterExhaustion(failedTrack: MusicTrack) {
        val playableCount = queueState.upNextQueue.size + queueState.mainQueue.size
        if (playableCount <= 1 || queueState.repeatMode == RepeatMode.SINGLE) return
        playbackFeedback.value = "当前歌曲多个线路暂不可用，已切换下一首"
        queueState.updateCurrentTrack(failedTrack.copy(isUnavailable = true))
        updatePlaybackQueueState()
        persistPlaybackQueue()
        if (queueState.currentIsUpNext) {
            queueState.currentUpNextTrack = null
            queueState.currentIsUpNext = false
            persistPlaybackQueue()
        }
        if (queueState.upNextQueue.isNotEmpty()) {
            queueOwner.playUpNextIndex(0)
            return
        }
        val nextIndex = queueState.mainQueueIndex + 1
        if (nextIndex < queueState.mainQueue.size) {
            queueOwner.playMainIndex(nextIndex)
        } else if (queueState.repeatMode == RepeatMode.QUEUE) {
            queueOwner.playMainIndex(0)
        }
    }

    private fun currentResumePositionMs(trackId: String, fallbackPositionMs: Long): Long {
        val stored = lastPositionByTrackId[trackId] ?: fallbackPositionMs
        return if (stored > 3_000L && trackId in readyTrackIds) stored else 0L
    }

    /**
     * 引擎层播放失败后对同一逻辑曲目做一次线路级重试（同曲换线）。
     *
     * 失败线路已进入本次请求的排除集合与后端级 60s 冷却，解析层据此跳过；
     * 重试次数以 [MAX_PROVIDER_FAILOVER_RETRIES] 封顶且不使用 suppressRecovery，
     * 保证后续线路失败仍可继续演进直到成功或穷尽。
     */
    private fun tryFailoverAfterEngineError(track: MusicTrack, startPositionMs: Long): Boolean {
        if (currentSettings().unavailablePlaybackPolicy != UnavailablePlaybackPolicy.SmartReplace) return false
        if (track.sourceType != TrackSourceType.Provider || track.localUri != null) return false
        val alreadyTried = providerFailoverRetries[track.id] ?: 0
        if (alreadyTried >= MAX_PROVIDER_FAILOVER_RETRIES) return false
        providerFailoverRetries[track.id] = alreadyTried + 1
        val activeCooldowns = backendCooldownUntilMs.filterValues { it > nowMillis() }.keys
        val excludedBackends = excludedBackendKeysByTrack[track.id].orEmpty() + activeCooldowns
        val excludedCandidates = excludedCandidateIdsByTrack[track.id].orEmpty()
        startPlayback(
            track = track.logicalPlaybackTrack(),
            isLineRecovery = true,
            excludedBackendKeys = excludedBackends,
            excludedCandidateTrackIds = excludedCandidates,
            startPositionMs = startPositionMs,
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
        // K6.25-C：解析阶段 NO_SOURCE 允许按队列推进一次，但不进入同曲换线循环。
        if (errorKind == PlaybackErrorKind.NO_SOURCE) return true
        return shouldRecoverEngineErrorByKind(currentSettings().unavailablePlaybackPolicy, errorKind)
    }

    override fun notifyUserPauseRequested() {
        if (lineRecoveryPending) userPausedDuringRecovery = true
    }

    override fun notifyUserResumeRequested() {
        userPausedDuringRecovery = false
    }

    private fun skipUnavailableTrack(
        track: MusicTrack,
        skippedUnavailableCount: Int,
        throwable: Throwable,
    ): Boolean {
        if (!shouldSkipUnavailable(throwable)) return false
        if (queueState.repeatMode == RepeatMode.SINGLE) return false
        queueState.updateCurrentTrack(track.logicalPlaybackTrack().copy(isUnavailable = true))
        updatePlaybackQueueState()
        persistPlaybackQueue()
        val playableCount = queueState.upNextQueue.size + queueState.mainQueue.size
        if (playableCount <= 1 || skippedUnavailableCount >= playableCount ||
            skippedUnavailableCount >= MAX_AUTOMATIC_UNAVAILABLE_SKIPS
        ) return false
        if (queueState.upNextQueue.isNotEmpty()) {
            queueOwner.playUpNextIndex(0)
        } else {
            val nextIndex = queueState.mainQueueIndex + 1
            if (nextIndex < queueState.mainQueue.size) {
                queueOwner.playMainIndex(nextIndex, skippedUnavailableCount + 1)
            } else if (queueState.repeatMode == RepeatMode.QUEUE) {
                queueOwner.playMainIndex(0, skippedUnavailableCount + 1)
            } else {
                return false
            }
        }
        return true
    }

    /** K6.25-C：结构化失败分类（NO_SOURCE/PARSING/超时）判定，英文 media not found 仅作旧文案兜底。 */
    private fun shouldSkipUnavailable(throwable: Throwable): Boolean {
        val policy = currentSettings().unavailablePlaybackPolicy
        if (policy != UnavailablePlaybackPolicy.Skip && policy != UnavailablePlaybackPolicy.SmartReplace) return false
        val kind = classifyPlaybackError(throwable.message)
        return throwable is CrossProviderPlaybackFailure ||
            kind == PlaybackErrorKind.NO_SOURCE ||
            kind == PlaybackErrorKind.PARSING ||
            kind == PlaybackErrorKind.TIMEOUT ||
            throwable.isMediaNotFound()
    }

    private fun playbackFailureMessage(throwable: Throwable): String =
        providerRepository.failureMessage(throwable, "播放失败")

    private fun publishPlaybackError(message: String) {
        updatePlaybackState { it.copy(status = PlayerStatus.Error, errorMessage = message) }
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
