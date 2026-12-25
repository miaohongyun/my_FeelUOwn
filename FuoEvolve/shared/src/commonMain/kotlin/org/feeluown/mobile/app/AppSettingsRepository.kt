package org.feeluown.mobile

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun interface LegacyAppSettingsLoader {
    suspend fun load(): AppSettings

    /**
     * 旧版本存储里是否真的有设置数据（K6.2.3）。
     *
     * 损坏恢复时只有返回 `true` 才会把旧存储当作恢复来源：
     * 不能把「旧存储为空 → loader 返回默认 AppSettings」误当成「恢复成功」。
     * 默认 `true` 是为了兼容只关心 load 的调用方与测试替身；
     * 真实平台实现（Android / iOS）会按底层 key 是否存在覆盖它。
     */
    suspend fun hasLegacySettings(): Boolean = true
}

/** 启动加载结果：设置本体 + 本次是否需要向用户提示恢复状态。 */
private data class LoadedSettings(
    val settings: AppSettings,
    val recoveryNotice: String? = null,
)

class PersistentAppSettingsRepository(
    private val store: SettingsSnapshotStore,
    private val legacyLoader: LegacyAppSettingsLoader?,
    private val scope: CoroutineScope,
) : AppSettingsRepository {
    private val updateMutex = Mutex()
    private val ready = CompletableDeferred<AppSettings>()
    private val mutableState = MutableStateFlow(SettingsState())

    override val state: StateFlow<SettingsState> = mutableState.asStateFlow()

    init {
        AppLogger.i("AppSettings", "Settings initialization started")
        scope.launchSettingsInitialization()
    }

    override suspend fun awaitSettings(): AppSettings = ready.await()

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        updateInternal(preserveThemeTuning = true, transform = transform)
    }

    override suspend fun updateThemePaletteStyle(value: ThemePaletteStyle) {
        updateInternal(preserveThemeTuning = false) { current ->
            current.copy(themePaletteStyle = value)
        }
    }

    override suspend fun updateThemeColorSpec(value: ThemeColorSpec) {
        updateInternal(preserveThemeTuning = false) { current ->
            current.copy(themeColorSpec = value)
        }
    }

    private suspend fun updateInternal(
        preserveThemeTuning: Boolean,
        transform: (AppSettings) -> AppSettings,
    ) {
        ready.await()
        updateMutex.withLock {
            val current = mutableState.value.settings
            val transformed = transform(current)
            val updated = if (preserveThemeTuning) {
                transformed.copy(
                    themePaletteStyle = current.themePaletteStyle,
                    themeColorSpec = current.themeColorSpec,
                )
            } else {
                transformed
            }.withoutProviderCredentials()
            store.write(updated.toPersistedSettings())
            // 恢复提示保留到本次进程结束，避免用户还没看到就被一次普通更新抹掉。
            mutableState.value = SettingsState(
                isLoaded = true,
                settings = updated,
                recoveryNotice = mutableState.value.recoveryNotice,
            )
        }
    }

    private fun CoroutineScope.launchSettingsInitialization() = launch {
        runCatching { loadOrMigrate() }
            .onSuccess { loaded ->
                AppLogger.i(
                    "AppSettings",
                    "Settings initialization completed: " +
                        "onboardingCompleted=${loaded.settings.onboardingCompleted}",
                )
                mutableState.value = SettingsState(
                    isLoaded = true,
                    settings = loaded.settings,
                    recoveryNotice = loaded.recoveryNotice,
                )
                ready.complete(loaded.settings)
            }
            .onFailure { throwable ->
                AppLogger.e(
                    "AppSettings",
                    "Settings initialization failed; falling back to conservative settings",
                    throwable,
                )
                // K6.2.3：加载/恢复失败时不能用「默认集全开」兜底 ——
                // 那等于在未知状态下擅自启用音源。统一走保守设置并提示用户。
                val fallback = conservativeRecoverySettings()
                mutableState.value = SettingsState(
                    isLoaded = true,
                    settings = fallback,
                    errorMessage = throwable.toUserFacingMessage("设置读取失败，已使用默认设置"),
                    recoveryNotice = SETTINGS_RECOVERY_NOTICE_CONSERVATIVE,
                )
                ready.complete(fallback)
            }
    }

    private suspend fun loadOrMigrate(): LoadedSettings {
        AppLogger.d("AppSettings", "Reading persisted settings snapshot")
        val loaded = when (val result = store.read()) {
            is SettingsSnapshotReadResult.Loaded -> {
                AppLogger.i("AppSettings", "Persisted settings snapshot loaded")
                LoadedSettings(result.snapshot.toAppSettings().withoutProviderCredentials())
            }
            SettingsSnapshotReadResult.Corrupted -> recoverCorruptedSettings()
            SettingsSnapshotReadResult.Missing -> {
                AppLogger.i("AppSettings", "Persisted settings snapshot is missing; writing defaults")
                val legacy = legacyLoader?.load()?.withoutProviderCredentials()
                // 全新安装用最新默认（含 jamendo、版本最新），无需迁移；
                // 从旧存储迁移来的用户保留其版本，交给 applyProviderDefaultsMigration 补新增源。
                val migrated = legacy ?: AppSettings().copy(
                    providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
                    providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION,
                )
                store.write(migrated.toPersistedSettings())
                LoadedSettings(migrated)
            }
        }
        val afterDefaults = applyProviderDefaultsMigration(loaded.settings)
        return loaded.copy(settings = applyProviderPresetMigration(afterDefaults))
    }

    /**
     * K6.24 一次性默认源收敛迁移：把老用户的启用集合收敛到以中文有效来源为主的新默认形态。
     *
     * 用户显式全关空集保持空集；已显式控制的用户只追加一次新的主中文聚合源，
     * 不强制打开用户已关闭的其他源，也不把用户关闭的聚合源加回。
     */
    private suspend fun applyProviderPresetMigration(settings: AppSettings): AppSettings {
        val migrated = migrateProviderPreset(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = settings.providerPresetMigrationVersion,
            userControlled = settings.providerSelectionUserControlled,
            userDisabledProviderIds = settings.userDisabledProviderIds,
        )
        if (migrated.enabledProviderIds == settings.enabledProviderIds &&
            migrated.migrationVersion == settings.providerPresetMigrationVersion &&
            migrated.userDisabledProviderIds == settings.userDisabledProviderIds
        ) {
            return settings
        }
        AppLogger.i(
            "AppSettings",
            "Migrating provider preset to v${migrated.migrationVersion}: " +
                "added=${migrated.enabledProviderIds - settings.enabledProviderIds}",
        )
        val updated = settings.copy(
            enabledProviderIds = migrated.enabledProviderIds,
            providerPresetMigrationVersion = migrated.migrationVersion,
            userDisabledProviderIds = migrated.userDisabledProviderIds,
        ).withoutProviderCredentials()
        store.write(updated.toPersistedSettings())
        return updated
    }

    /**
     * 主快照损坏时的恢复流程（K6.2.3）。
     *
     * 顺序固定：先另存损坏原文 → 备份快照 → 旧版本存储 → 保守重置。
     * 只有前两步算恢复成功；无备份且无旧设置时**不会把默认集写回主快照**，
     * 而是返回保守设置（不启用任何音源）并提示用户。
     */
    private suspend fun recoverCorruptedSettings(): LoadedSettings {
        val preserved = runCatching { store.preserveCorrupted() }.getOrDefault(false)
        AppLogger.w("AppSettings", "Persisted settings snapshot is corrupted; preserved=$preserved")

        // 1) 备份快照优先：它是最接近最近一次正常使用的状态。
        val backup = runCatching { store.readBackup() }.getOrNull()
        if (backup is SettingsSnapshotReadResult.Loaded) {
            val recovered = backup.snapshot.toAppSettings()
                .withoutProviderCredentials()
                .copy(
                    settingsRecoveryOutcome = SettingsRecoveryOutcome.RESTORED_FROM_BACKUP,
                    settingsRecoveryVersion = CURRENT_SETTINGS_RECOVERY_VERSION,
                )
            AppLogger.i("AppSettings", "Recovered settings snapshot from backup")
            runCatching { store.write(recovered.toPersistedSettings()) }
            return LoadedSettings(recovered, SETTINGS_RECOVERY_NOTICE_BACKUP)
        }

        // 2) 旧版本存储：只有确实存在旧数据时才用，不能把「旧存储为空」当恢复成功。
        val legacy = legacyLoader?.let { loader ->
            runCatching {
                if (loader.hasLegacySettings()) loader.load().withoutProviderCredentials() else null
            }.getOrNull()
        }
        if (legacy != null) {
            val recovered = legacy.copy(
                settingsRecoveryOutcome = SettingsRecoveryOutcome.RESTORED_FROM_LEGACY,
                settingsRecoveryVersion = CURRENT_SETTINGS_RECOVERY_VERSION,
            )
            AppLogger.i("AppSettings", "Recovered settings snapshot from legacy storage")
            runCatching { store.write(recovered.toPersistedSettings()) }
            return LoadedSettings(recovered, SETTINGS_RECOVERY_NOTICE_LEGACY)
        }

        // 3) 无备份也无旧设置：保守重置。不写回主快照（损坏原文已另存），
        //    等用户显式修改设置时再随新快照落盘恢复结果。
        AppLogger.w("AppSettings", "No backup or legacy settings available; using conservative recovery")
        return LoadedSettings(
            settings = conservativeRecoverySettings(),
            recoveryNotice = SETTINGS_RECOVERY_NOTICE_CONSERVATIVE,
        )
    }

    /**
     * 一次性把本版本新增的默认音源补入老用户的 enabledProviderIds。
     *
     * 只补一次并回写版本号，因此升级后开箱即用、而用户之后仍可自由关闭该音源。
     * 新装用户的快照版本已是最新，这里是无操作。
     *
     * K6.2.3：迁移同时维护「用户明确禁用名单」——不补入已禁用来源，并清理与启用集合的冲突。
     */
    private suspend fun applyProviderDefaultsMigration(settings: AppSettings): AppSettings {
        val migrated = migrateProviderDefaults(
            enabledProviderIds = settings.enabledProviderIds,
            fromVersion = settings.providerDefaultsMigrationVersion,
            userControlled = settings.providerSelectionUserControlled,
            userDisabledProviderIds = settings.userDisabledProviderIds,
        )
        if (migrated.enabledProviderIds == settings.enabledProviderIds &&
            migrated.migrationVersion == settings.providerDefaultsMigrationVersion &&
            migrated.userDisabledProviderIds == settings.userDisabledProviderIds
        ) {
            return settings
        }
        AppLogger.i(
            "AppSettings",
            "Migrating provider defaults to v${migrated.migrationVersion}: " +
                "added=${migrated.enabledProviderIds - settings.enabledProviderIds}",
        )
        val updated = settings.copy(
            enabledProviderIds = migrated.enabledProviderIds,
            providerDefaultsMigrationVersion = migrated.migrationVersion,
            userDisabledProviderIds = migrated.userDisabledProviderIds,
        ).withoutProviderCredentials()
        store.write(updated.toPersistedSettings())
        return updated
    }
}

private fun AppSettings.withoutProviderCredentials(): AppSettings = copy(
    providerCookieInputs = emptyMap(),
    providerHeaderInputs = emptyMap(),
)

internal fun AppSettings.toPersistedSettings(): PersistedSettingsV1 = PersistedSettingsV1(
    onboardingCompleted = onboardingCompleted,
    homeSection = homeSection.name,
    mineSection = mineSection.name,
    playlistFilter = playlistFilter.name,
    localMusicViewMode = localMusicViewMode.name,
    excludedLocalMusicDirectoryIds = excludedLocalMusicDirectoryIds,
    includedLocalMusicDirectoryIds = includedLocalMusicDirectoryIds,
    localMusicMinDurationSeconds = localMusicMinDurationSeconds,
    searchScope = searchScope.name,
    selectedSearchProviderId = selectedSearchProviderId,
    selectedSettingsProviderId = selectedSettingsProviderId,
    providerLoginMode = providerLoginMode.name,
    enabledProviderIds = enabledProviderIds,
    providerOrderIds = providerOrderIds,
    searchProviderIds = searchProviderIds,
    recommendProviderIds = recommendProviderIds,
    exploreProviderIds = exploreProviderIds,
    mineProviderIds = mineProviderIds,
    playbackReportingProviderIds = playbackReportingProviderIds,
    audioCacheLimitMb = audioCacheLimitMb,
    imageCacheLimitMb = imageCacheLimitMb,
    downloadParallelism = downloadParallelism,
    losslessEnhanceEnabled = losslessEnhanceEnabled,
    losslessPrefetchEnabled = losslessPrefetchEnabled,
    losslessPrefetchWifiOnly = losslessPrefetchWifiOnly,
    losslessPlaybackWaitSeconds = losslessPlaybackWaitSeconds,
    jamendoClientId = jamendoClientId,
    subsonicEnabled = subsonicEnabled,
    subsonicServerUrl = subsonicServerUrl,
    subsonicUsername = subsonicUsername,
    subsonicPassword = subsonicPassword,
    wifiAudioQualityPolicy = wifiAudioQualityPolicy.name,
    cellularAudioQualityPolicy = cellularAudioQualityPolicy.name,
    unavailablePlaybackPolicy = unavailablePlaybackPolicy.name,
    smartReplacementProviderIds = smartReplacementProviderIds,
    smartReplacementMinScore = smartReplacementMinScore,
    smartReplacementSelections = smartReplacementSelections.mapValues { (_, selection) -> selection.toPersisted() },
    lyricsAssociations = lyricsAssociations,
    lyricsAlignmentOffsetsMs = lyricsAlignmentOffsetsMs,
    pauseOnOtherAppPlayback = pauseOnOtherAppPlayback,
    desktopVideoDecodeMode = desktopVideoDecodeMode.name,
    lyricFontSize = lyricFontSize.name,
    statusBarLyricsEnabled = statusBarLyricsEnabled,
    bydInstrumentLyricsEnabled = bydInstrumentLyricsEnabled,
    bluetoothLyricsEnabled = bluetoothLyricsEnabled,
    themeMode = themeMode.name,
    themeColorScheme = themeColorScheme.name,
    themePaletteStyle = themePaletteStyle.name,
    themeColorSpec = themeColorSpec.name,
    dynamicCoverColorEnabled = dynamicCoverColorEnabled,
    waveformAnimationDisabled = waveformAnimationDisabled,
    appUpdateChannel = appUpdateChannel.name,
    autoCheckAppUpdates = autoCheckAppUpdates,
    sourceAutoUpdateEnabled = sourceAutoUpdateEnabled,
    sourceUpdateIntervalHours = sourceUpdateIntervalHours,
    sourceMirrorPolicy = sourceMirrorPolicy,
    sourceCatalogVersion = sourceCatalogVersion,
    installedScriptVersions = installedScriptVersions.takeIf { it.isNotEmpty() },
    quarantinedScriptIds = quarantinedScriptIds.takeIf { it.isNotEmpty() },
    playlistPlaybackStatsVersion = playlistPlaybackStatsVersion,
    playlistPlaybackStats = playlistPlaybackStats.mapValues { (_, stat) ->
        PersistedPlaylistPlaybackStat(stat.playCount, stat.lastPlayedAtMillis)
    },
    providerDefaultsMigrationVersion = providerDefaultsMigrationVersion,
    providerPresetMigrationVersion = providerPresetMigrationVersion,
    providerSelectionUserControlled = providerSelectionUserControlled,
    // K6.2.3：始终写入（含空集）。空集表示「用户没有明确关闭任何来源」，
    // 与老快照的 null（没有这个信息、需要推断）区分开，避免每次启动重新推断。
    userDisabledProviderIds = userDisabledProviderIds,
    settingsRecoveryOutcome = settingsRecoveryOutcome?.name,
    settingsRecoveryVersion = settingsRecoveryVersion.takeIf { it > 0 },
)

internal fun PersistedSettingsV1.toAppSettings(): AppSettings {
    val defaults = AppSettings()
    // 取自另一模块的 val 属性不能智能转换，先落到局部变量。
    val savedEnabled: Set<String>? = enabledProviderIds
    val normalizedSaved: Set<String>? = savedEnabled?.filter { it.isNotBlank() }?.toSet()
    // 老快照没有意图字段时按历史默认集基线保守推断（K6.2.3）：
    // - 缺键：未设置，走默认集；
    // - 空集：按显式关光处理，禁用名单只记历史默认源（不含 v1 才加入的 jamendo）；
    // - 恰好等于某个历史默认集：按未显式控制处理，允许一次性迁移补 jamendo，不推断禁用；
    // - 其它非空：保留选择，只把历史默认集里缺的记为明确关闭，不把 jamendo 推断成禁用。
    val matchesHistoricalDefault = normalizedSaved != null &&
        normalizedSaved.isNotEmpty() &&
        normalizedSaved in LEGACY_DEFAULT_ENABLED_PROVIDER_SETS
    val inferredControlled: Boolean = when {
        savedEnabled == null -> false
        normalizedSaved.isNullOrEmpty() -> true
        matchesHistoricalDefault -> false
        // K6.2.3.1：非空且不等于历史默认集的集合，只能来自用户自定义。
        else -> true
    }
    val inferredDisabled: Set<String> = when {
        savedEnabled == null -> emptySet()
        normalizedSaved.isNullOrEmpty() -> LEGACY_DEFAULT_ENABLED_PROVIDER_IDS
        matchesHistoricalDefault -> emptySet()
        else -> LEGACY_DEFAULT_ENABLED_PROVIDER_IDS - normalizedSaved
    }
    val resolvedEnabled = enabledProviderIds ?: defaults.enabledProviderIds
    val resolvedDisabled = userDisabledProviderIds ?: inferredDisabled
    return AppSettings(
        onboardingCompleted = onboardingCompleted ?: defaults.onboardingCompleted,
        homeSection = homeSection.enumOr(defaults.homeSection),
        mineSection = mineSection.enumOr(defaults.mineSection),
        playlistFilter = playlistFilter.enumOr(defaults.playlistFilter),
        localMusicViewMode = localMusicViewMode.enumOr(defaults.localMusicViewMode),
        excludedLocalMusicDirectoryIds = excludedLocalMusicDirectoryIds ?: defaults.excludedLocalMusicDirectoryIds,
        includedLocalMusicDirectoryIds = includedLocalMusicDirectoryIds ?: defaults.includedLocalMusicDirectoryIds,
        localMusicMinDurationSeconds = localMusicMinDurationSeconds ?: defaults.localMusicMinDurationSeconds,
        searchScope = searchScope.enumOr(defaults.searchScope),
        selectedSearchProviderId = selectedSearchProviderId,
        selectedSettingsProviderId = selectedSettingsProviderId,
        providerLoginMode = providerLoginMode.enumOr(defaults.providerLoginMode),
        providerCookieInputs = emptyMap(),
        providerHeaderInputs = emptyMap(),
        enabledProviderIds = resolvedEnabled,
        providerOrderIds = providerOrderIds ?: defaults.providerOrderIds,
        searchProviderIds = searchProviderIds ?: defaults.searchProviderIds,
        recommendProviderIds = recommendProviderIds ?: defaults.recommendProviderIds,
        exploreProviderIds = exploreProviderIds ?: defaults.exploreProviderIds,
        mineProviderIds = mineProviderIds ?: defaults.mineProviderIds,
        playbackReportingProviderIds = playbackReportingProviderIds ?: defaults.playbackReportingProviderIds,
        audioCacheLimitMb = audioCacheLimitMb ?: defaults.audioCacheLimitMb,
        imageCacheLimitMb = imageCacheLimitMb ?: defaults.imageCacheLimitMb,
        downloadParallelism = downloadParallelism ?: defaults.downloadParallelism,
        losslessEnhanceEnabled = losslessEnhanceEnabled ?: defaults.losslessEnhanceEnabled,
        losslessPrefetchEnabled = losslessPrefetchEnabled ?: defaults.losslessPrefetchEnabled,
        losslessPrefetchWifiOnly = losslessPrefetchWifiOnly ?: defaults.losslessPrefetchWifiOnly,
        losslessPlaybackWaitSeconds = losslessPlaybackWaitSeconds
            ?: defaults.losslessPlaybackWaitSeconds,
        jamendoClientId = jamendoClientId?.takeIf { it.isNotBlank() } ?: defaults.jamendoClientId,
        subsonicEnabled = subsonicEnabled ?: defaults.subsonicEnabled,
        subsonicServerUrl = subsonicServerUrl ?: defaults.subsonicServerUrl,
        subsonicUsername = subsonicUsername ?: defaults.subsonicUsername,
        subsonicPassword = subsonicPassword ?: defaults.subsonicPassword,
        wifiAudioQualityPolicy = wifiAudioQualityPolicy.enumOr(defaults.wifiAudioQualityPolicy),
        cellularAudioQualityPolicy = cellularAudioQualityPolicy.enumOr(defaults.cellularAudioQualityPolicy),
        unavailablePlaybackPolicy = unavailablePlaybackPolicy.enumOr(defaults.unavailablePlaybackPolicy),
        smartReplacementProviderIds = smartReplacementProviderIds ?: defaults.smartReplacementProviderIds,
        smartReplacementMinScore = smartReplacementMinScore ?: defaults.smartReplacementMinScore,
        smartReplacementSelections = smartReplacementSelections
            ?.mapValues { (_, selection) -> selection.toDomain() }
            ?: defaults.smartReplacementSelections,
        lyricsAssociations = lyricsAssociations ?: defaults.lyricsAssociations,
        lyricsAlignmentOffsetsMs = lyricsAlignmentOffsetsMs ?: defaults.lyricsAlignmentOffsetsMs,
        pauseOnOtherAppPlayback = pauseOnOtherAppPlayback ?: defaults.pauseOnOtherAppPlayback,
        desktopVideoDecodeMode = desktopVideoDecodeMode.enumOr(defaults.desktopVideoDecodeMode),
        lyricFontSize = lyricFontSize.enumOr(defaults.lyricFontSize),
        statusBarLyricsEnabled = statusBarLyricsEnabled ?: defaults.statusBarLyricsEnabled,
        bydInstrumentLyricsEnabled = bydInstrumentLyricsEnabled ?: defaults.bydInstrumentLyricsEnabled,
        bluetoothLyricsEnabled = bluetoothLyricsEnabled ?: defaults.bluetoothLyricsEnabled,
        themeMode = themeMode.enumOr(defaults.themeMode),
        themeColorScheme = themeColorScheme.enumOr(defaults.themeColorScheme),
        themePaletteStyle = themePaletteStyle.enumOr(defaults.themePaletteStyle),
        themeColorSpec = themeColorSpec.enumOr(defaults.themeColorSpec),
        dynamicCoverColorEnabled = dynamicCoverColorEnabled ?: defaults.dynamicCoverColorEnabled,
        waveformAnimationDisabled = waveformAnimationDisabled ?: defaults.waveformAnimationDisabled,
        appUpdateChannel = appUpdateChannel.enumOr(defaults.appUpdateChannel),
        autoCheckAppUpdates = autoCheckAppUpdates ?: defaults.autoCheckAppUpdates,
        sourceAutoUpdateEnabled = sourceAutoUpdateEnabled ?: defaults.sourceAutoUpdateEnabled,
        sourceUpdateIntervalHours = (sourceUpdateIntervalHours ?: defaults.sourceUpdateIntervalHours)
            .coerceIn(MIN_SOURCE_UPDATE_INTERVAL_HOURS, MAX_SOURCE_UPDATE_INTERVAL_HOURS),
        sourceMirrorPolicy = sourceMirrorPolicy?.takeIf { it.isNotBlank() } ?: defaults.sourceMirrorPolicy,
        sourceCatalogVersion = sourceCatalogVersion,
        installedScriptVersions = installedScriptVersions ?: defaults.installedScriptVersions,
        quarantinedScriptIds = quarantinedScriptIds ?: defaults.quarantinedScriptIds,
        playlistPlaybackStatsVersion = playlistPlaybackStatsVersion ?: defaults.playlistPlaybackStatsVersion,
        playlistPlaybackStats = playlistPlaybackStats
            ?.mapValues { (_, stat) -> PlaylistPlaybackStat(stat.playCount, stat.lastPlayedAtMillis) }
            ?: defaults.playlistPlaybackStats,
        providerDefaultsMigrationVersion = providerDefaultsMigrationVersion
            ?: defaults.providerDefaultsMigrationVersion,
        providerPresetMigrationVersion = providerPresetMigrationVersion
            ?: defaults.providerPresetMigrationVersion,
        providerSelectionUserControlled = providerSelectionUserControlled ?: inferredControlled,
        userDisabledProviderIds = resolvedDisabled,
        settingsRecoveryOutcome = settingsRecoveryOutcome
            ?.let { name -> SettingsRecoveryOutcome.entries.firstOrNull { it.name == name } },
        settingsRecoveryVersion = settingsRecoveryVersion ?: 0,
    ).let(::sanitizeProviderSelection)
}

private fun SmartReplacementSelection.toPersisted() = PersistedSmartReplacementSelection(
    replacementId = replacementId,
    replacementTitle = replacementTitle,
    replacementArtists = replacementArtists,
    replacementAlbum = replacementAlbum,
    replacementSource = replacementSource,
    replacementProviderName = replacementProviderName,
    replacementCoverUrl = replacementCoverUrl,
    replacementDurationMs = replacementDurationMs,
    replacementScore = replacementScore,
)

private fun PersistedSmartReplacementSelection.toDomain() = SmartReplacementSelection(
    replacementId = replacementId,
    replacementTitle = replacementTitle,
    replacementArtists = replacementArtists,
    replacementAlbum = replacementAlbum,
    replacementSource = replacementSource,
    replacementProviderName = replacementProviderName,
    replacementCoverUrl = replacementCoverUrl,
    replacementDurationMs = replacementDurationMs,
    replacementScore = replacementScore,
)

private inline fun <reified T : Enum<T>> String?.enumOr(default: T): T =
    this?.let { value -> enumValues<T>().firstOrNull { it.name == value } } ?: default
