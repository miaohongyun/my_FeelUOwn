package org.feeluown.mobile

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SettingsPersistenceTest {
    @Test
    fun readsHistoricalSettingsJsonWithoutDependingOnFeatureEnums() = runTest {
        val raw = """{
            "onboardingCompleted":true,
            "homeSection":"Music",
            "providerLoginMode":"Headers",
            "providerCookieInputs":{"netease":"secret"},
            "providerHeaderInputs":{"qqmusic":{"cookie":"secret"}},
            "wifiAudioQualityPolicy":"Highest",
            "themeMode":"Dark",
            "statusBarLyricsEnabled":true
        }""".trimIndent()
        val dataStore = FakePreferencesDataStore(
            mutablePreferencesOf(DataStoreSettingsSnapshotStore.SETTINGS_JSON_KEY to raw),
        )
        val store = DataStoreSettingsSnapshotStore(dataStore)

        val result = assertIs<SettingsSnapshotReadResult.Loaded>(store.read())

        assertEquals(true, result.snapshot.onboardingCompleted)
        assertEquals("Music", result.snapshot.homeSection)
        assertEquals("Headers", result.snapshot.providerLoginMode)
        assertEquals("Highest", result.snapshot.wifiAudioQualityPolicy)
        assertEquals("Dark", result.snapshot.themeMode)
        assertEquals(true, result.snapshot.statusBarLyricsEnabled)
        assertEquals(null, result.snapshot.lyricsAlignmentOffsetsMs)
    }

    @Test
    fun corruptedPayloadIsReportedSeparatelyFromMissingPayload() = runTest {
        val corrupted = DataStoreSettingsSnapshotStore(
            FakePreferencesDataStore(
                mutablePreferencesOf(DataStoreSettingsSnapshotStore.SETTINGS_JSON_KEY to "not-json"),
            ),
        )
        val missing = DataStoreSettingsSnapshotStore(FakePreferencesDataStore())

        assertIs<SettingsSnapshotReadResult.Corrupted>(corrupted.read())
        assertIs<SettingsSnapshotReadResult.Missing>(missing.read())
    }

    @Test
    fun snapshotRoundTripsThroughDataStore() = runTest {
        val dataStore = FakePreferencesDataStore()
        val store = DataStoreSettingsSnapshotStore(dataStore)
        val expected = PersistedSettingsV1(
            homeSection = "Recommend",
            smartReplacementSelections = mapOf(
                "netease:1" to PersistedSmartReplacementSelection(
                    replacementId = "qqmusic:2",
                    replacementTitle = "song",
                    replacementArtists = "artist",
                    replacementSource = "qqmusic",
                    replacementScore = 0.9,
                ),
            ),
            lyricsAssociations = mapOf("bilibili:BVdemo" to "netease:1"),
            lyricsAlignmentOffsetsMs = mapOf("bilibili:BVdemo" to -750L),
            playlistPlaybackStats = mapOf(
                "netease::playlist:1" to PersistedPlaylistPlaybackStat(2, 1234),
            ),
        )

        store.write(expected)

        val restored = assertIs<SettingsSnapshotReadResult.Loaded>(store.read()).snapshot
        assertEquals(expected, restored)
    }

    @Test
    fun writeMirrorsBackupSnapshotForRecovery() = runTest {
        val store = DataStoreSettingsSnapshotStore(FakePreferencesDataStore())
        val snapshot = PersistedSettingsV1(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("netease"),
        )

        store.write(snapshot)

        val backup = assertIs<SettingsSnapshotReadResult.Loaded>(store.readBackup())
        assertEquals(snapshot, backup.snapshot, "每次写入都应同步最近一次合法快照作为备份")
    }

    @Test
    fun corruptedMainSnapshotStillHasValidBackup() = runTest {
        val dataStore = FakePreferencesDataStore()
        val store = DataStoreSettingsSnapshotStore(dataStore)
        val snapshot = PersistedSettingsV1(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            providerDefaultsMigrationVersion = 1,
        )
        store.write(snapshot)
        // 模拟主键内容损坏，备份键保持原样。
        dataStore.updateData { preferences ->
            preferences.toMutablePreferences().apply {
                this[DataStoreSettingsSnapshotStore.SETTINGS_JSON_KEY] = "not-json"
            }
        }

        assertIs<SettingsSnapshotReadResult.Corrupted>(store.read())
        val backup = assertIs<SettingsSnapshotReadResult.Loaded>(store.readBackup())
        assertEquals(snapshot, backup.snapshot, "主快照损坏时备份必须仍可读")
    }

    @Test
    fun preserveCorruptedCopiesRawWithoutOverwritingMain() = runTest {
        val dataStore = FakePreferencesDataStore(
            mutablePreferencesOf(DataStoreSettingsSnapshotStore.SETTINGS_JSON_KEY to "broken-json"),
        )
        val store = DataStoreSettingsSnapshotStore(dataStore)

        assertTrue(store.preserveCorrupted())

        val preferences = dataStore.data.first()
        assertEquals(
            "broken-json",
            preferences[DataStoreSettingsSnapshotStore.SETTINGS_JSON_KEY],
            "保留原文不得改动主快照",
        )
        assertEquals(
            "broken-json",
            preferences[DataStoreSettingsSnapshotStore.SETTINGS_CORRUPTED_JSON_KEY],
            "损坏原文必须另存到隔离键",
        )
    }

    private class FakePreferencesDataStore(
        initial: Preferences = emptyPreferences(),
    ) : DataStore<Preferences> {
        private val mutex = Mutex()
        private val mutableData = MutableStateFlow(initial)

        override val data: Flow<Preferences> = mutableData

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock {
                transform(mutableData.value).also { mutableData.value = it }
            }
    }
}
