package org.feeluown.mobile

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedCatalogSearchAdapterTest {
    private val flacVerified = QualityEvidence(
        codec = "FLAC",
        container = "FLAC",
        sampleRateHz = 44_100,
        bitDepth = 24,
        masterProvenance = "author_original_master",
        verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
    ).classified()

    private val mp3High = QualityEvidence(
        codec = "MP3",
        container = "MPEG_AUDIO",
        bitrateKbps = 320,
        verificationMethod = QualityVerificationMethod.CONTAINER_HEADER,
    ).classified()

    private fun license(): TrackLicense = TrackLicense(
        licenseType = "CC0",
        playLicense = true,
        licenseSource = "test-fixture",
        licenseVerifiedAt = "2026-12-21T10:00:00+08:00",
    )

    private fun providerTrack(
        id: String,
        title: String,
        artists: String,
        album: String = "叶惠美",
        providerId: String = "provider-a",
        durationMs: Long? = 269_000L,
    ): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = providerId,
        sourceType = TrackSourceType.Provider,
        providerId = providerId,
        providerName = providerId,
        durationMs = durationMs,
        license = license(),
    )

    private fun localTrack(id: String, title: String, artists: String, album: String): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = artists,
        album = album,
        source = "local",
        sourceType = TrackSourceType.LocalMediaStore,
        localUri = "file:///music/$id.mp3",
        durationMs = 269_000L,
    )

    private fun capabilities(): SourceCapabilityRegistry = SourceCapabilityRegistry(
        listOf(
            SourceCapabilityDeclaration(
                providerId = "provider-a",
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                canProvideHighQuality = true,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            SourceCapabilityDeclaration(
                providerId = "provider-b",
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = true,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            SourceCapabilityDeclaration(
                providerId = "preview-only",
                canSearch = true,
                canProvideMetadata = true,
                canResolvePlayback = true,
                canProvideFullTrack = false,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
        ),
    )

    private fun service(
        providerResults: Map<String, List<MusicTrack>>,
        providerIds: List<String> = listOf("provider-a", "provider-b"),
        localTracks: List<MusicTrack> = emptyList(),
        enabledProviderIds: Set<String>? = null,
        failingProviders: Set<String> = emptySet(),
        qualities: Map<String, QualityEvidence> = emptyMap(),
        searchScope: SearchScope = SearchScope.All,
        selectedProviderId: String? = null,
        searchedProviders: MutableList<String>? = null,
    ): UnifiedCatalogSearchService = UnifiedCatalogSearchService(
        providerRepository = object : ProviderSearchRepository {
            override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> =
                providerResults[providerId].orEmpty()

            override suspend fun searchAll(keyword: String, providerId: String?): ProviderSearchResults {
                providerId?.let { searchedProviders?.add(it) }
                if (providerId in failingProviders) throw IllegalStateException("模拟来源失败：$providerId")
                return ProviderSearchResults(tracks = providerResults[providerId].orEmpty())
            }
        },
        localRepository = object : LocalMusicRepository {
            override val mediaChangeEvents: Flow<Unit> = emptyFlow()
            override suspend fun updateScanSettings(settings: LocalMusicScanSettings) = Unit
            override suspend fun directories(): List<LocalMusicDirectory> = emptyList()
            override suspend fun tracks(): List<MusicTrack> = localTracks
            override suspend fun refreshDatabase(): List<MusicTrack> = localTracks
            override suspend fun search(keyword: String): List<MusicTrack> = localTracks
        },
        capabilities = capabilities(),
        providerIdsForSearch = { providerIds },
        enabledProviderIds = { enabledProviderIds },
        scopeProvider = { searchScope },
        selectedProviderId = { selectedProviderId },
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        qualityResolver = { track -> qualities[track.id] ?: QualityEvidence() },
    )

    @Test
    fun mergesSameRecordingAcrossProvidersAndPrefersVerifiedQuality() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "晴天", "周杰伦", providerId = "provider-b")),
            ),
            qualities = mapOf("a1" to flacVerified, "b1" to mp3High),
        ).execute("晴天")

        val merged = assertNotNull(state.result)
        assertEquals(1, merged.tracks.size)
        val track = merged.tracks.first()
        assertEquals(2, track.sources.size)
        assertEquals("provider-a", track.bestPlayableSource?.providerId)
        assertEquals(QualityTier.LOSSLESS_VERIFIED, track.bestQuality?.qualityTier)
        val card = state.view.cards.single()
        assertTrue(card.playable)
        assertEquals("可播放", card.statusText)
        assertNull(card.providerDetails)
        assertFalse(card.isLocal)
        assertTrue(card.availableQualities.contains("无损（已核验）"))
    }

    @Test
    fun coverVersionIsNotMergedWithOriginal() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(
                    providerTrack("b1", "晴天（翻唱版）", "翻唱歌手", album = "翻唱合辑", providerId = "provider-b"),
                ),
            ),
        ).execute("晴天")
        val merged = assertNotNull(state.result)
        assertEquals(2, merged.tracks.size)
        assertTrue(merged.tracks.any { it.version.kinds.contains(SongVersionKind.COVER) })
    }

    @Test
    fun previewSourceIsNotShownAsFullTrack() = runTest {
        val state = service(
            providerResults = mapOf("preview-only" to listOf(providerTrack("p1", "晴天", "周杰伦", providerId = "preview-only"))),
            providerIds = listOf("preview-only"),
        ).execute("晴天")
        val card = state.view.cards.single()
        assertFalse(card.playable)
        assertEquals("仅试听，不是完整歌曲", card.statusText)
    }

    @Test
    fun unregisteredProviderIsConservativelyNotPlayable() = runTest {
        val state = service(
            providerResults = mapOf("unknown-provider" to listOf(providerTrack("u1", "晴天", "周杰伦", providerId = "unknown-provider"))),
            providerIds = listOf("unknown-provider"),
        ).execute("晴天")
        val card = state.view.cards.single()
        assertFalse(card.playable)
        assertEquals("暂时没有可用播放来源", card.statusText)
        // K6.20：不可播放且无显式外链时，仍提供用户主动点击的官方平台搜索兜底。
        assertTrue(card.officialFallbackUrl.orEmpty().startsWith("https://music.163.com/#/search/m/?s="))
    }

    @Test
    fun disabledProviderIsExcludedFromUnifiedResults() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "七里香", "周杰伦", providerId = "provider-b")),
            ),
            enabledProviderIds = setOf("provider-a"),
        ).execute("周杰伦")
        val merged = assertNotNull(state.result)
        assertEquals(1, merged.tracks.size)
        assertEquals("provider-a", merged.tracks.first().sources.single().providerId)
    }

    @Test
    fun localTrackMergesWithOnlineAndNeverAutoSwitches() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to emptyList(),
            ),
            localTracks = listOf(localTrack("local:1", "晴天", "周杰伦", "叶惠美")),
            qualities = mapOf("a1" to flacVerified, "local:1" to mp3High),
        ).execute("晴天")
        val merged = assertNotNull(state.result)
        assertEquals(1, merged.tracks.size)
        assertEquals(2, merged.tracks.first().sources.size)
        val card = state.view.cards.single()
        assertTrue(card.isLocal)
        assertTrue(card.playable)
        assertEquals("可播放（本地）", card.statusText)
        val match = state.localOnlineMatches.firstOrNull()
        assertNotNull(match)
        assertEquals("local:1", match.localTrackId)
        assertFalse(match.defaultSwitchToOnline)
    }

    @Test
    fun providerFailureIsIsolatedAndReported() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "七里香", "周杰伦", providerId = "provider-b")),
            ),
            failingProviders = setOf("provider-b"),
        ).execute("周杰伦")
        assertEquals(listOf("provider-b"), state.failedProviders)
        assertTrue(state.view.cards.isNotEmpty())
        assertTrue(state.view.message?.contains("部分来源暂时不可用") == true)
    }

    @Test
    fun emptyQueryReturnsPrompt() = runTest {
        val state = service(providerResults = emptyMap()).execute("   ")
        assertTrue(state.view.cards.isEmpty())
        assertEquals("请输入关键词", state.view.message)
    }

    @Test
    fun providerDetailsAreOnlyExposedWhenRequested() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to emptyList(),
            ),
        ).execute("晴天", showProviderDetails = true)
        val card = state.view.cards.single()
        assertTrue(card.showProviderDetails)
        assertTrue(card.providerDetails?.contains("provider-a:a1") == true)
    }

    @Test
    fun unifiedCardResolvesToRealPlayableSourceTrack() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "晴天", "周杰伦", providerId = "provider-b")),
            ),
            qualities = mapOf("a1" to flacVerified),
        ).execute("晴天")
        val card = state.view.cards.single()
        assertEquals("a1", state.playableTrackFor(card)?.id)
        val version = assertNotNull(card.versions.firstOrNull { it.playable })
        assertEquals("a1", state.trackForVersion(version)?.id)
    }

    @Test
    fun productionCapabilityRegistryOnlyRegistersDefaultProviders() {
        val registry = createProductionSourceCapabilityRegistry()
        assertTrue(DEFAULT_ENABLED_PROVIDER_IDS.all { registry.registered(it) != null })
        assertFalse(registry.registered("nianxin-preview")!!.canProvideFullTrack)
        assertFalse(registry.registered("apple-music-preview")!!.canProvideFullTrack)
        assertNull(registry.registered("fish-music-openverse"))
        assertTrue(registry.resolve("unknown-provider").canResolvePlayback.not())
    }

    @Test
    fun localScopeOnlySearchesLocalLibrary() = runTest {
        val searched = mutableListOf<String>()
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "晴天", "周杰伦", providerId = "provider-b")),
            ),
            localTracks = listOf(localTrack("local:1", "晴天", "周杰伦", "叶惠美")),
            searchScope = SearchScope.Local,
            searchedProviders = searched,
        ).execute("晴天")
        assertTrue(searched.isEmpty())
        val merged = assertNotNull(state.result)
        assertEquals(listOf("local"), merged.tracks.single().sources.map { it.providerId })
        assertTrue(state.view.cards.single().isLocal)
    }

    @Test
    fun providerScopeOnlySearchesSelectedProvider() = runTest {
        val searched = mutableListOf<String>()
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "七里香", "周杰伦", providerId = "provider-b")),
            ),
            localTracks = listOf(localTrack("local:1", "晴天", "周杰伦", "叶惠美")),
            searchScope = SearchScope.Provider,
            selectedProviderId = "provider-b",
            searchedProviders = searched,
        ).execute("周杰伦")
        assertEquals(listOf("provider-b"), searched)
        val merged = assertNotNull(state.result)
        assertEquals("provider-b", merged.tracks.single().sources.single().providerId)
    }

    @Test
    fun disabledProviderIsNotEvenSearched() = runTest {
        val searched = mutableListOf<String>()
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
                "provider-b" to listOf(providerTrack("b1", "晴天", "周杰伦", providerId = "provider-b")),
            ),
            enabledProviderIds = setOf("provider-a"),
            searchedProviders = searched,
        ).execute("晴天")
        assertEquals(listOf("provider-a"), searched)
        assertEquals("provider-a", assertNotNull(state.result).tracks.single().sources.single().providerId)
    }

    @Test
    fun allProvidersDisabledOnlySearchesLocalLibrary() = runTest {
        val searched = mutableListOf<String>()
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(providerTrack("a1", "晴天", "周杰伦")),
            ),
            localTracks = listOf(localTrack("local:1", "晴天", "周杰伦", "叶惠美")),
            enabledProviderIds = emptySet(),
            searchedProviders = searched,
        ).execute("晴天")
        assertTrue(searched.isEmpty())
        assertTrue(assertNotNull(state.result).tracks.all { track -> track.sources.all { it.providerId == "local" } })
    }

    @Test
    fun unifiedPlayableQueueIncludesOnlyPlayableCardsInDisplayOrder() = runTest {
        val state = service(
            providerResults = mapOf(
                "provider-a" to listOf(
                    providerTrack("a1", "晴天", "周杰伦"),
                    providerTrack("a2", "七里香", "周杰伦"),
                ),
                "provider-b" to emptyList(),
            ),
            localTracks = listOf(localTrack("local:1", "稻香", "周杰伦", "魔杰座")),
        ).execute("周杰伦")
        val cards = state.view.cards
        val localCard = assertNotNull(cards.firstOrNull { it.isLocal })
        // 本地曲目 rights 为 NOT_APPLICABLE，仍必须能解析到真实本地文件，且不能切到在线来源。
        assertEquals("local:1", state.playableTrackFor(localCard)?.id)
        val playableCards = cards.filter { it.playable }
        assertTrue(playableCards.size >= 2)
        assertEquals(
            playableCards.mapNotNull { state.playableTrackFor(it)?.id },
            state.playableTracks.map { it.id },
        )
        playableCards.forEachIndexed { index, card ->
            assertEquals(index, state.playableQueueIndexFor(card))
        }
        val unplayable = cards.firstOrNull { !it.playable }
        if (unplayable != null) {
            assertNull(state.playableQueueIndexFor(unplayable))
        }
    }

    @Test
    fun clearCancelsPendingSearchAndDoesNotShowStaleResult() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val searchScope = this
        val pending = UnifiedCatalogSearchService(
            providerRepository = object : ProviderSearchRepository {
                override suspend fun search(keyword: String, providerId: String?): List<MusicTrack> = emptyList()
                override suspend fun searchAll(keyword: String, providerId: String?): ProviderSearchResults {
                    gate.await()
                    return ProviderSearchResults(tracks = listOf(providerTrack("stale1", "晴天", "周杰伦")))
                }
            },
            localRepository = object : LocalMusicRepository {
                override val mediaChangeEvents: Flow<Unit> = emptyFlow()
                override suspend fun updateScanSettings(settings: LocalMusicScanSettings) = Unit
                override suspend fun directories(): List<LocalMusicDirectory> = emptyList()
                override suspend fun tracks(): List<MusicTrack> = emptyList()
                override suspend fun refreshDatabase(): List<MusicTrack> = emptyList()
                override suspend fun search(keyword: String): List<MusicTrack> = emptyList()
            },
            capabilities = capabilities(),
            providerIdsForSearch = { listOf("provider-a") },
            scope = searchScope,
        )
        pending.search("晴天")
        pending.clear()
        gate.complete(Unit)
        advanceUntilIdle()
        val state = pending.state.value
        assertNull(state.result)
        assertTrue(state.view.cards.isEmpty())
        assertTrue(state.playableTracks.isEmpty())
    }

    @Test
    fun externalOnlyCandidateIsNotTreatedAsInAppPlayback() {
        val candidate = CatalogTrackAdapter.fromMusicTrack(
            track = providerTrack("ext1", "晴天", "周杰伦", providerId = "external"),
            capability = SourceCapabilityDeclaration(
                providerId = "external",
                canSearch = true,
                canResolvePlayback = false,
                canProvideFullTrack = false,
                healthStatus = SourceHealthStatus.HEALTHY,
            ),
            officialExternalUrl = "https://music.163.com/song?id=1",
        )
        assertTrue(candidate.isExternalOnly)
        val merged = CatalogSearchMerger.merge("晴天", listOf(candidate)).tracks.single()
        assertFalse(merged.hasAuthorizedPlayback)
        val card = CatalogPresentationMapper.toCards(listOf(merged)).single()
        assertFalse(card.playable)
        assertTrue(card.externalOnly)
        assertEquals("仅可查看官方来源", card.statusText)
    }
}
