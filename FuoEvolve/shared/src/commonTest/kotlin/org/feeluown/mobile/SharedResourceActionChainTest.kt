package org.feeluown.mobile

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.2.3.1 分享链接真实调用链测试。
 *
 * 这里走的是 createSharedResourceActionPort 创建的真实 Controller：
 * parseSharedResource → resolveAccess → consent/permission → ProviderDetailOwners.open。
 * 详情页 Owner 用可记录的测试替身，覆盖「是否真的调到目标详情页」；
 * 不覆盖 Compose 绘制、Activity 接收 Intent、网络加载和真机播放。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedResourceActionChainTest {

    private fun shareText(providerId: String): String = ShareResourceRef(
        type = ShareResourceType.Song,
        providerId = providerId,
        providerName = providerId,
        identifier = "123",
        title = "测试歌曲",
    ).toSharePayload().fuoUri

    private class Harness(
        initialSettings: AppSettings,
        scope: CoroutineScope,
        private val failTrackOpen: Boolean = false,
    ) {
        val settingsRepository = InMemoryAppSettingsRepository(initialSettings)
        val registry = FakeProviderRegistry(listOf("netease", "qqmusic", "ytmusic"))
        val catalog = FakeProviderCatalog(registry.availableIds)
        val details = RecordingProviderDetailOwners(failTrackOpen)
        val search = FakeSearchController()
        var configurationChanges = 0
            private set

        val port: SharedResourceActionPort = createSharedResourceActionPort(
            providerRegistry = registry,
            providerCatalog = catalog,
            providerDetails = details.owners,
            searchController = search,
            settingsRepository = settingsRepository,
            scope = scope,
            onProviderConfigurationChanged = { configurationChanges += 1 },
        )
    }

    private class FakeProviderRegistry(
        val availableIds: List<String>,
    ) : ProviderRegistryRepository {
        val enabledUpdates = mutableListOf<Set<String>>()

        override suspend fun initialize() = Unit

        override suspend fun availableProviders(): List<ProviderInfo> =
            availableIds.map { ProviderInfo(it, it) }

        override suspend fun updateEnabledProviders(providerIds: Set<String>) {
            enabledUpdates += providerIds
        }

        override suspend fun providers(): List<ProviderInfo> = availableProviders()
    }

    private class FakeProviderCatalog(
        providerIds: List<String>,
    ) : ProviderCatalogFeatureController {
        override val uiState: StateFlow<ProviderCatalogUiState> = MutableStateFlow(
            ProviderCatalogUiState(
                availableProviders = providerIds.map { ProviderInfo(it, it) },
            ),
        )
        var refreshCount = 0
            private set

        override fun refresh() {
            refreshCount += 1
        }

        override fun setProviderEnabled(providerId: String, enabled: Boolean) = Unit
        override fun moveProvider(providerId: String, offset: Int) = Unit
        override fun setDisplayProviderEnabled(
            section: ProviderDisplaySection,
            providerId: String,
            enabled: Boolean,
        ) = Unit
    }

    private class FakeSearchController : SearchFeatureController {
        override val uiState: StateFlow<SearchUiState> = MutableStateFlow(SearchUiState())
        val searches = mutableListOf<Pair<String, String?>>()

        override fun dispatch(action: SearchAction) = Unit
        override fun clearResults() = Unit
        override fun applyPreferences(
            searchScope: SearchScope,
            selectedSearchProviderId: String?,
        ) = Unit
        override fun normalizeProviderSelection(providerIds: Set<String>) = Unit
        override fun searchRecognitionResult(title: String, artists: List<String>) = Unit
        override fun searchText(text: String, providerId: String?) {
            searches += text to providerId
        }
    }

    private class RecordingProviderDetailOwners(
        private val failTrackOpen: Boolean,
    ) {
        val openedTracks = mutableListOf<MusicTrack>()
        val openedPlaylists = mutableListOf<ProviderPlaylist>()
        val openedMediaItems = mutableListOf<ProviderMediaItem>()

        val owners = ProviderDetailOwners(
            feature = object : ProviderFeatureDetailController {
                override val uiState = MutableStateFlow(ProviderFeatureDetailUiState())
                override fun open(feature: ProviderFeature) = Unit
                override fun activate(feature: ProviderFeature) = Unit
                override fun close() = Unit
                override fun refresh() = Unit
                override fun loadMore() = Unit
                override fun prefetchIfNeeded(visibleIndex: Int) = Unit
                override fun play(index: Int) = Unit
                override fun playAll() = Unit
            },
            playlist = object : ProviderPlaylistDetailController {
                override val uiState = MutableStateFlow(ProviderPlaylistDetailUiState())
                override fun open(playlist: ProviderPlaylist, category: ProviderFeatureCategory?) {
                    openedPlaylists += playlist
                }
                override fun activate(playlist: ProviderPlaylist, category: ProviderFeatureCategory?) = Unit
                override fun close() = Unit
                override fun refresh() = Unit
                override fun loadMore() = Unit
                override fun prefetchIfNeeded(visibleIndex: Int) = Unit
                override fun play(index: Int) = Unit
                override fun playAll() = Unit
                override fun canRemove(track: MusicTrack): Boolean = false
                override fun remove(track: MusicTrack) = Unit
                override fun canDelete(): Boolean = false
                override fun delete() = Unit
                override fun canToggleFavorite(): Boolean = false
                override fun toggleFavorite() = Unit
            },
            track = object : ProviderTrackDetailController {
                override val uiState = MutableStateFlow(ProviderTrackDetailUiState())
                override fun open(track: MusicTrack) {
                    if (failTrackOpen) error("simulated track open failure")
                    openedTracks += track
                }
                override fun activate(track: MusicTrack) = Unit
                override fun close() = Unit
                override fun refresh() = Unit
                override fun play() = Unit
                override fun playSimilar(index: Int) = Unit
                override fun openVideo() = Unit
            },
            mediaItem = object : ProviderMediaItemDetailController {
                override val uiState = MutableStateFlow(ProviderMediaItemDetailUiState())
                override fun open(item: ProviderMediaItem) {
                    openedMediaItems += item
                }
                override fun activate(item: ProviderMediaItem) = Unit
                override fun close() = Unit
                override fun refresh() = Unit
                override fun prefetchTracksIfNeeded(visibleIndex: Int) = Unit
                override fun prefetchAlbumsIfNeeded(visibleIndex: Int) = Unit
                override fun play(index: Int) = Unit
                override fun playAll() = Unit
                override fun canToggleFavorite(): Boolean = false
                override fun toggleFavorite() = Unit
            },
            video = object : ProviderVideoDetailController {
                override val uiState = MutableStateFlow(ProviderVideoDetailUiState())
                override fun open(video: ProviderVideo) = Unit
                override fun activate(video: ProviderVideo) = Unit
                override fun close() = Unit
                override fun refresh() = Unit
                override fun toggleFullscreen() = Unit
            },
        )
    }

    @Test
    fun enabledProviderOpensTrackDetailThroughRealController() = runTest {
        val initial = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        val harness = Harness(initial, this)

        harness.port.open(shareText("netease"))
        advanceUntilIdle()

        assertEquals(1, harness.details.openedTracks.size)
        assertEquals("netease:123", harness.details.openedTracks.single().id)
        assertNull(harness.port.providerPrompt.value)
        assertEquals(initial.enabledProviderIds, harness.settingsRepository.awaitSettings().enabledProviderIds)
        assertTrue(harness.registry.enabledUpdates.isEmpty(), "已启用来源不得重复写启用集合")
    }

    @Test
    fun neverDisabledProviderKeepsExistingAutoEnableChain() = runTest {
        val initial = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = emptySet(),
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        val harness = Harness(initial, this)

        harness.port.open(shareText("ytmusic"))
        advanceUntilIdle()

        assertEquals(1, harness.details.openedTracks.size)
        assertEquals(1, harness.registry.enabledUpdates.size)
        assertTrue("ytmusic" in harness.registry.enabledUpdates.single())
        assertTrue("ytmusic" in harness.settingsRepository.awaitSettings().enabledProviderIds)
        assertEquals(1, harness.configurationChanges)
    }

    @Test
    fun userDisabledProviderRequiresConsentThenOpensOnceWithoutPersisting() = runTest {
        val initial = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        val harness = Harness(initial, this)

        harness.port.open(shareText("qqmusic"))
        advanceUntilIdle()

        assertNotNull(harness.port.providerPrompt.value, "用户关闭的来源必须先弹确认")
        assertEquals("qqmusic", harness.port.providerPrompt.value?.providerId)
        assertTrue(harness.details.openedTracks.isEmpty(), "确认前不得打开详情页")
        assertTrue(harness.registry.enabledUpdates.isEmpty(), "确认前不得改运行期启用集合")
        assertEquals(initial.enabledProviderIds, harness.settingsRepository.awaitSettings().enabledProviderIds)

        harness.port.confirmTemporaryUse()

        assertEquals(1, harness.details.openedTracks.size)
        assertEquals("qqmusic:123", harness.details.openedTracks.single().id)
        assertNull(harness.port.providerPrompt.value)
        assertTrue(harness.registry.enabledUpdates.isEmpty(), "临时使用不得写运行期启用集合")
        assertEquals(initial.enabledProviderIds, harness.settingsRepository.awaitSettings().enabledProviderIds)
        assertTrue("qqmusic" in harness.settingsRepository.awaitSettings().userDisabledProviderIds)

        // 重复确认不得造成重复打开。
        harness.port.confirmTemporaryUse()
        assertEquals(1, harness.details.openedTracks.size)

        // App 重启后仍保持用户原来的启用选择。
        val restarted = harness.settingsRepository.awaitSettings()
            .toPersistedSettings()
            .toAppSettings()
        assertFalse("qqmusic" in restarted.enabledProviderIds)
        assertTrue("qqmusic" in restarted.userDisabledProviderIds)
    }

    @Test
    fun decliningSharePromptDoesNotOpenOrChangeSettings() = runTest {
        val initial = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        val harness = Harness(initial, this)

        harness.port.open(shareText("qqmusic"))
        advanceUntilIdle()
        assertNotNull(harness.port.providerPrompt.value)

        harness.port.declineProviderPrompt()

        assertTrue(harness.details.openedTracks.isEmpty())
        assertNull(harness.port.providerPrompt.value)
        assertTrue(harness.registry.enabledUpdates.isEmpty())
        assertEquals(initial.enabledProviderIds, harness.settingsRepository.awaitSettings().enabledProviderIds)
        assertEquals(initial.userDisabledProviderIds, harness.settingsRepository.awaitSettings().userDisabledProviderIds)
        assertTrue(harness.port.feedback.value?.contains("保持关闭") == true)

        // 拒绝后再次确认也不能打开（pending 已消费）。
        harness.port.confirmTemporaryUse()
        assertTrue(harness.details.openedTracks.isEmpty())
    }

    @Test
    fun allProvidersDisabledRequiresConsentForAnySourceAndDoesNotRestoreDefaults() = runTest {
        val initial = AppSettings(
            enabledProviderIds = emptySet(),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = DEFAULT_ENABLED_PROVIDER_IDS,
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        val harness = Harness(initial, this)

        harness.port.open(shareText("netease"))
        advanceUntilIdle()

        assertNotNull(harness.port.providerPrompt.value)
        assertTrue(harness.details.openedTracks.isEmpty())

        harness.port.confirmTemporaryUse()

        assertEquals(1, harness.details.openedTracks.size)
        assertTrue(harness.settingsRepository.awaitSettings().enabledProviderIds.isEmpty())
        assertTrue(harness.registry.enabledUpdates.isEmpty())
        assertFalse(harness.port.feedback.value?.contains("未更改音源设置") == false)
    }

    @Test
    fun temporaryOpenFailureReportsFailureInsteadOfFakeSuccess() = runTest {
        val initial = AppSettings(
            enabledProviderIds = setOf("netease"),
            providerSelectionUserControlled = true,
            userDisabledProviderIds = setOf("qqmusic"),
            providerDefaultsMigrationVersion = CURRENT_PROVIDER_DEFAULTS_MIGRATION_VERSION,
        )
        val harness = Harness(initial, this, failTrackOpen = true)

        harness.port.open(shareText("qqmusic"))
        advanceUntilIdle()
        harness.port.confirmTemporaryUse()

        assertTrue(harness.details.openedTracks.isEmpty())
        assertTrue(
            harness.port.feedback.value?.contains("simulated track open failure") == true,
            "失败时必须显示真实失败原因：${harness.port.feedback.value}",
        )
        assertFalse(
            harness.port.feedback.value?.contains("未更改音源设置") == true,
            "失败时不得伪造成功反馈",
        )
        assertEquals(initial.enabledProviderIds, harness.settingsRepository.awaitSettings().enabledProviderIds)
        assertTrue(harness.registry.enabledUpdates.isEmpty())
    }
}
