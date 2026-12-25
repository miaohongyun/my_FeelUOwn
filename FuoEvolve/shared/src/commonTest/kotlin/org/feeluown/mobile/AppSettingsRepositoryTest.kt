package org.feeluown.mobile

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppSettingsRepositoryTest {
    @Test
    fun legacySettingsMigrateOnceAndDiscardLoginDrafts() = runTest {
        val store = FakeSettingsSnapshotStore()
        var migrationCount = 0
        val legacy = AppSettings(
            localMusicMinDurationSeconds = 42,
            providerCookieInputs = mapOf("netease" to "secret"),
            providerHeaderInputs = mapOf("qqmusic" to ProviderHeaderInput(cookie = "secret")),
        )
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader {
                migrationCount += 1
                legacy
            },
            scope = backgroundScope,
        )

        val migrated = first.awaitSettings()

        assertEquals(42, migrated.localMusicMinDurationSeconds)
        assertTrue(migrated.providerCookieInputs.isEmpty())
        assertTrue(migrated.providerHeaderInputs.isEmpty())

        val second = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader {
                migrationCount += 1
                AppSettings(localMusicMinDurationSeconds = 99)
            },
            scope = backgroundScope,
        )

        assertEquals(42, second.awaitSettings().localMusicMinDurationSeconds)
        assertEquals(1, migrationCount)
    }

    @Test
    fun concurrentTransformsDoNotLoseUpdates() = runTest {
        val repository = PersistentAppSettingsRepository(
            store = FakeSettingsSnapshotStore(),
            legacyLoader = null,
            scope = backgroundScope,
        )
        repository.awaitSettings()

        List(20) {
            async {
                repository.update { settings ->
                    settings.copy(localMusicMinDurationSeconds = settings.localMusicMinDurationSeconds + 1)
                }
            }
        }.awaitAll()

        assertEquals(
            DEFAULT_LOCAL_MUSIC_MIN_DURATION_SECONDS + 20,
            repository.state.value.settings.localMusicMinDurationSeconds,
        )
    }

    @Test
    fun corruptedPayloadWithoutBackupUsesConservativeRecoveryAndDoesNotOverwrite() = runTest {
        val store = FakeSettingsSnapshotStore(SettingsSnapshotReadResult.Corrupted)
        val repository = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )

        val recovered = repository.awaitSettings()

        // 保守恢复：不启用任何音源、关闭脚本自动更新、标记用户控制。
        assertTrue(recovered.enabledProviderIds.isEmpty(), "无备份时不得自动启用任何音源")
        assertTrue(recovered.providerSelectionUserControlled)
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, recovered.userDisabledProviderIds)
        assertFalse(recovered.sourceAutoUpdateEnabled, "恢复失败时不得自动执行社区脚本更新")
        assertEquals(SettingsRecoveryOutcome.RESET_CONSERVATIVE, recovered.settingsRecoveryOutcome)
        assertEquals(CURRENT_SETTINGS_RECOVERY_VERSION, recovered.settingsRecoveryVersion)
        assertEquals(
            CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
            recovered.providerDefaultsMigrationVersion,
        )

        // 不覆盖唯一损坏快照，但原文必须已另存。
        assertTrue(store.corruptedPreserved, "损坏原文必须先另存")
        assertEquals(0, store.writeCount, "无备份时不得用默认值覆盖损坏快照")
        assertTrue(store.read() is SettingsSnapshotReadResult.Corrupted)
        assertTrue(repository.state.value.recoveryNotice?.contains("设置文件已损坏") == true)
        assertFalse("lxscript" in recovered.enabledProviderIds)

        // 用户显式修改后仍可正常落盘（此时损坏原文已在隔离键里）。
        repository.update { it.copy(themeMode = ThemeMode.Dark) }
        assertEquals(ThemeMode.Dark, repository.state.value.settings.themeMode)
        assertEquals(1, store.writeCount)
        assertTrue(repository.state.value.recoveryNotice != null, "恢复提示不应被普通更新抹掉")
    }

    @Test
    fun corruptedPayloadRecoversFromValidBackupAndKeepsEmptySelection() = runTest {
        val backupSettings = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
            providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION,
            themeMode = ThemeMode.Dark,
        )
        val store = FakeSettingsSnapshotStore(
            initial = SettingsSnapshotReadResult.Corrupted,
            initialBackup = SettingsSnapshotReadResult.Loaded(backupSettings.toPersistedSettings()),
        )
        val repository = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)

        val recovered = repository.awaitSettings()

        assertEquals(ThemeMode.Dark, recovered.themeMode, "应恢复备份里的设置")
        assertTrue(recovered.enabledProviderIds.isEmpty(), "恢复后用户空集合仍然保持为空")
        assertTrue(recovered.providerSelectionUserControlled)
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, recovered.userDisabledProviderIds, "禁用名单不得被清空")
        assertEquals(SettingsRecoveryOutcome.RESTORED_FROM_BACKUP, recovered.settingsRecoveryOutcome)
        assertEquals(CURRENT_SETTINGS_RECOVERY_VERSION, recovered.settingsRecoveryVersion)
        assertTrue(store.corruptedPreserved)
        assertEquals(1, store.writeCount, "恢复成功应写回带恢复记录的快照")
        assertEquals(SETTINGS_RECOVERY_NOTICE_BACKUP, repository.state.value.recoveryNotice)
    }

    @Test
    fun corruptedPayloadRecoversFromLegacySettingsWhenBackupMissing() = runTest {
        val store = FakeSettingsSnapshotStore(SettingsSnapshotReadResult.Corrupted)
        val legacy = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
            providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION,
        )
        val repository = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader { legacy },
            scope = backgroundScope,
        )

        val recovered = repository.awaitSettings()

        assertEquals(setOf("netease"), recovered.enabledProviderIds)
        assertEquals(setOf("qqmusic"), recovered.userDisabledProviderIds)
        assertEquals(SettingsRecoveryOutcome.RESTORED_FROM_LEGACY, recovered.settingsRecoveryOutcome)
        assertEquals(SETTINGS_RECOVERY_NOTICE_LEGACY, repository.state.value.recoveryNotice)
        // 恢复写回一次；旧设置迁移版本为 0 时还会补一次迁移写回（两者都记录恢复结果）。
        assertTrue(store.writeCount >= 1)
        val written = store.read() as SettingsSnapshotReadResult.Loaded
        assertEquals("RESTORED_FROM_LEGACY", written.snapshot.settingsRecoveryOutcome)
        assertEquals(CURRENT_SETTINGS_RECOVERY_VERSION, written.snapshot.settingsRecoveryVersion)
    }

    @Test
    fun corruptedBackupFallsBackToLegacySettings() = runTest {
        // 主快照和备份都损坏时，仍应尝试旧设置，而不是直接保守重置或写默认集。
        val store = FakeSettingsSnapshotStore(
            initial = SettingsSnapshotReadResult.Corrupted,
            initialBackup = SettingsSnapshotReadResult.Corrupted,
        )
        val legacy = AppSettings(
            enabledProviderIds = setOf("netease", "bilibili"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
            providerPresetMigrationVersion = PROVIDER_PRESET_MIGRATION_VERSION,
        )
        val repository = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = LegacyAppSettingsLoader { legacy },
            scope = backgroundScope,
        )

        val recovered = repository.awaitSettings()

        assertEquals(setOf("netease", "bilibili"), recovered.enabledProviderIds)
        assertEquals(setOf("qqmusic"), recovered.userDisabledProviderIds)
        assertEquals(SettingsRecoveryOutcome.RESTORED_FROM_LEGACY, recovered.settingsRecoveryOutcome)
        assertEquals(SETTINGS_RECOVERY_NOTICE_LEGACY, repository.state.value.recoveryNotice)
        assertTrue(store.corruptedPreserved, "损坏原文必须先另存")
        assertTrue(store.writeCount >= 1, "成功恢复后应写回可恢复快照")
    }

    @Test
    fun corruptedPayloadIgnoresLegacyLoaderWithoutLegacyData() = runTest {
        val store = FakeSettingsSnapshotStore(SettingsSnapshotReadResult.Corrupted)
        val repository = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = object : LegacyAppSettingsLoader {
                override suspend fun load(): AppSettings = AppSettings()
                override suspend fun hasLegacySettings(): Boolean = false
            },
            scope = backgroundScope,
        )

        val recovered = repository.awaitSettings()

        assertEquals(
            SettingsRecoveryOutcome.RESET_CONSERVATIVE,
            recovered.settingsRecoveryOutcome,
            "旧存储为空不能当作恢复成功",
        )
        assertTrue(recovered.enabledProviderIds.isEmpty())
        assertEquals(0, store.writeCount)
    }

    @Test
    fun recoveryFailureFallsBackToConservativeSettings() = runTest {
        val store = FakeSettingsSnapshotStore(
            initial = SettingsSnapshotReadResult.Corrupted,
            failRead = true,
        )
        val repository = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)

        val fallback = repository.awaitSettings()

        assertTrue(fallback.enabledProviderIds.isEmpty(), "恢复失败不得擅自启用音源")
        assertTrue(fallback.providerSelectionUserControlled)
        assertFalse(fallback.sourceAutoUpdateEnabled)
        assertEquals(SettingsRecoveryOutcome.RESET_CONSERVATIVE, fallback.settingsRecoveryOutcome)
        assertTrue(repository.state.value.recoveryNotice != null, "恢复失败必须提示用户")
        assertTrue(repository.state.value.errorMessage != null)
    }

    @Test
    fun upgradingLegacyDefaultSnapshotConvergesToK624PresetOnce() = runTest {
        // 历史默认集快照：v0（字段缺失），无法证明用户改过，K6.24 收敛到新中文默认集。
        val store = FakeSettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = LEGACY_DEFAULT_ENABLED_PROVIDER_IDS,
                    providerDefaultsMigrationVersion = 0,
                ),
            ),
        )
        val repo = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
        val settings = repo.awaitSettings()
        assertEquals(DEFAULT_ENABLED_PROVIDER_IDS, settings.enabledProviderIds,
            "历史默认集升级后应一次性收敛到 K6.24 中文默认集")
        assertFalse(settings.providerSelectionUserControlled, "历史默认集不得推断为用户显式控制")
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, settings.providerPresetMigrationVersion)

        // 迁移结果已回写；用户随后主动关闭主中文聚合源，重启后不应再被补回。
        repo.update { it.copy(enabledProviderIds = it.enabledProviderIds - PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID) }
        val reopened = PersistentAppSettingsRepository(store, legacyLoader = null, scope = backgroundScope)
        assertTrue(PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID !in reopened.awaitSettings().enabledProviderIds,
            "用户主动关闭后不得再被迁移补回")
    }

    @Test
    fun customSnapshotOnlyGetsPrimaryChineseAggregateOnce() = runTest {
        // K6.2.3.1 + K6.24：非空且不等于历史默认集的旧快照是用户自定义，
        // 只追加一次新的主中文聚合源，不塞入 jamendo 或其他已关闭的 CC 源。
        val store = FakeSettingsSnapshotStore(
            SettingsSnapshotReadResult.Loaded(
                PersistedSettingsV1(
                    enabledProviderIds = setOf("netease", "qqmusic"),
                    providerDefaultsMigrationVersion = 0,
                ),
            ),
        )
        val settings = PersistentAppSettingsRepository(
            store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(setOf("netease", "qqmusic", PRIMARY_CHINESE_AGGREGATE_PROVIDER_ID), settings.enabledProviderIds)
        assertTrue(settings.providerSelectionUserControlled)
        assertFalse("jamendo" in settings.enabledProviderIds)
        assertFalse("jamendo" in settings.userDisabledProviderIds)
        assertEquals(CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION, settings.providerDefaultsMigrationVersion)
        assertEquals(PROVIDER_PRESET_MIGRATION_VERSION, settings.providerPresetMigrationVersion)
    }

    @Test
    fun missingDynamicCoverSettingUsesDisabledDefault() = runTest {
        val repository = PersistentAppSettingsRepository(
            store = FakeSettingsSnapshotStore(
                SettingsSnapshotReadResult.Loaded(PersistedSettingsV1(onboardingCompleted = true)),
            ),
            legacyLoader = null,
            scope = backgroundScope,
        )

        val settings = repository.awaitSettings()

        assertTrue(settings.onboardingCompleted)
        assertFalse(settings.dynamicCoverColorEnabled)
        assertFalse(settings.statusBarLyricsEnabled)
        assertTrue(settings.pauseOnOtherAppPlayback)
        assertTrue(settings.smartReplacementSelections.isEmpty())
        assertTrue(settings.lyricsAlignmentOffsetsMs.isEmpty())
    }

    @Test
    fun statusBarLyricsSettingDefaultsOffAndRoundTrips() = runTest {
        val store = FakeSettingsSnapshotStore()
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )

        assertFalse(first.awaitSettings().statusBarLyricsEnabled)
        first.update { it.copy(statusBarLyricsEnabled = true) }

        val restored = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()
        assertTrue(restored.statusBarLyricsEnabled)
    }

    @Test
    fun desktopVideoDecodeModeDefaultsToCompatibilityAndRoundTrips() = runTest {
        val store = FakeSettingsSnapshotStore()
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )

        assertEquals(DesktopVideoDecodeMode.HardwareCompatible, first.awaitSettings().desktopVideoDecodeMode)
        first.update { it.copy(desktopVideoDecodeMode = DesktopVideoDecodeMode.HardwareDirect) }

        val restored = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(DesktopVideoDecodeMode.HardwareDirect, restored.desktopVideoDecodeMode)
    }

    @Test
    fun appUpdatePreferencesRoundTripAcrossSettingsStorage() = runTest {
        val store = FakeSettingsSnapshotStore()
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )
        first.awaitSettings()

        first.update {
            it.copy(
                appUpdateChannel = AppUpdateChannel.Canary,
                autoCheckAppUpdates = false,
            )
        }

        val restored = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(AppUpdateChannel.Canary, restored.appUpdateChannel)
        assertFalse(restored.autoCheckAppUpdates)
    }

    @Test
    fun playlistPlaybackStatsRoundTripWithProviderPlaylistKey() = runTest {
        val store = FakeSettingsSnapshotStore()
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )
        first.awaitSettings()
        val stat = PlaylistPlaybackStat(playCount = 3, lastPlayedAtMillis = 1234)

        first.update { settings ->
            settings.copy(
                playlistPlaybackStatsVersion = 1,
                playlistPlaybackStats = mapOf("netease::playlist:123" to stat),
            )
        }
        val restored = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(stat, restored.playlistPlaybackStats["netease::playlist:123"])
    }

    @Test
    fun smartReplacementSelectionRoundTripsAcrossSettingsStorage() = runTest {
        val store = FakeSettingsSnapshotStore()
        val selection = SmartReplacementSelection(
            replacementId = "qqmusic:456",
            replacementTitle = "候选歌曲",
            replacementArtists = "候选歌手",
            replacementAlbum = "候选专辑",
            replacementSource = "qqmusic",
            replacementProviderName = "QQ 音乐",
            replacementCoverUrl = "https://example.com/cover.jpg",
            replacementDurationMs = 192_000,
            replacementScore = 0.86,
        )
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )
        first.awaitSettings()
        first.update { it.copy(smartReplacementSelections = mapOf("netease:123" to selection)) }

        val restored = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals(selection, restored.smartReplacementSelections["netease:123"])
    }

    @Test
    fun lyricsAssociationsAndAlignmentOffsetsRoundTrip() = runTest {
        val store = FakeSettingsSnapshotStore()
        val first = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        )
        first.awaitSettings()
        first.update {
            it.copy(
                lyricsAssociations = mapOf("bilibili:BVdemo" to "netease:123"),
                lyricsAlignmentOffsetsMs = mapOf("bilibili:BVdemo" to 1_250L),
            )
        }

        val restored = PersistentAppSettingsRepository(
            store = store,
            legacyLoader = null,
            scope = backgroundScope,
        ).awaitSettings()

        assertEquals("netease:123", restored.lyricsAssociations["bilibili:BVdemo"])
        assertEquals(1_250L, restored.lyricsAlignmentOffsetsMs["bilibili:BVdemo"])
    }

    @Test
    fun incompatibleOrInvalidPlaylistPlaybackStatsAreDiscarded() {
        val legacy = AppSettings(
            playlistPlaybackStats = mapOf(
                "netease\u0000playlist:123" to PlaylistPlaybackStat(2, 1234),
            ),
        )
        val currentWithInvalidEntry = AppSettings(
            playlistPlaybackStatsVersion = 1,
            playlistPlaybackStats = mapOf(
                "netease\u0000playlist:123" to PlaylistPlaybackStat(2, 1234),
                "netease::playlist:456" to PlaylistPlaybackStat(3, 5678),
            ),
        )

        assertTrue(normalizedPlaylistPlaybackStats(legacy).isEmpty())
        assertEquals(
            setOf("netease::playlist:456"),
            normalizedPlaylistPlaybackStats(currentWithInvalidEntry).keys,
        )
    }

    private class FakeSettingsSnapshotStore(
        initial: SettingsSnapshotReadResult = SettingsSnapshotReadResult.Missing,
        private val initialBackup: SettingsSnapshotReadResult = SettingsSnapshotReadResult.Missing,
        private val failRead: Boolean = false,
    ) : SettingsSnapshotStore {
        private var result: SettingsSnapshotReadResult = initial
        private var backup: SettingsSnapshotReadResult = initialBackup
        var corruptedPreserved: Boolean = false
            private set
        var writeCount: Int = 0
            private set

        override suspend fun read(): SettingsSnapshotReadResult {
            if (failRead) error("simulated read failure")
            return result
        }

        override suspend fun readBackup(): SettingsSnapshotReadResult = backup

        override suspend fun preserveCorrupted(): Boolean {
            corruptedPreserved = true
            return true
        }

        override suspend fun write(snapshot: PersistedSettingsV1) {
            writeCount += 1
            result = SettingsSnapshotReadResult.Loaded(snapshot)
            backup = SettingsSnapshotReadResult.Loaded(snapshot)
        }
    }
}
