package org.feeluown.mobile

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.24-G 起播延迟测试（虚拟时间确定性验证）。
 *
 * 验证 K6.24-D 移除前置串行预搜后的行为：
 * 1. 原曲 200ms 解析成功时，完全不对其它源发起搜索，虚拟总耗时 < 600ms；
 * 2. 原曲不可播时，跨源候选搜索并发执行而非串行累加（5 个各耗时 300ms 的源并发返回）。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SmartReplaceLatencyTest {

    private fun track(provider: String, id: String, title: String = "晴天"): MusicTrack = MusicTrack(
        id = id,
        title = title,
        artists = "周杰伦",
        album = "叶惠美",
        source = provider,
        sourceType = TrackSourceType.Provider,
        durationMs = 269_000L,
        providerId = provider,
    )

    private fun payload(track: MusicTrack): PlaybackPayload = PlaybackPayload(
        url = "https://cdn.example.com/${track.id}.mp3",
        title = track.title,
        artists = track.artists,
        album = track.album,
        source = track.source,
    )

    @Test
    fun originalResolveNeverWaitsForSlowCrossSourceSearches() = runTest {
        val original = track("p0", "p0:1")
        val searchCalls = mutableListOf<String>()
        val failover = CrossProviderPlaybackFailover(
            health = ProviderHealthTracker(),
            resolve = { t ->
                if (t.id == original.id) {
                    delay(200L)
                    payload(t)
                } else null
            },
            search = { _, providerId ->
                searchCalls += providerId
                delay(10_000L)
                listOf(track(providerId, "$providerId:x"))
            },
            maxCandidates = 8,
        )
        val start = testScheduler.currentTime
        val deferred = async {
            failover.resolveWithCandidates(
                original = original,
                providerIds = (1..15).map { "p$it" },
                minScore = 0.5,
                allowProviderSearch = true,
            )
        }
        advanceUntilIdle()
        val elapsed = testScheduler.currentTime - start
        val result = deferred.await()
        assertEquals("p0", result.candidate.providerId)
        assertEquals(0, searchCalls.size, "原曲可播时不得为起播搜索其他来源")
        assertTrue(elapsed < 600L, "原曲起播虚拟耗时 $elapsed ms 必须 < 600ms，不得被慢源拖住")
    }

    @Test
    fun crossSourceCandidateDiscoveryRunsConcurrentlyNotSerially() = runTest {
        val original = track("p0", "p0:1")
        var maxConcurrentSearches = 0
        var runningSearches = 0
        val failover = CrossProviderPlaybackFailover(
            health = ProviderHealthTracker(),
            resolve = { t -> if (t.id == original.id) null else payload(t) },
            search = { _, providerId ->
                runningSearches++
                maxConcurrentSearches = maxOf(maxConcurrentSearches, runningSearches)
                delay(300L)
                runningSearches--
                listOf(track(providerId, "$providerId:cand", title = "晴天"))
            },
            maxCandidates = 8,
        )
        val start = testScheduler.currentTime
        val deferred = async {
            failover.resolveWithCandidates(
                original = original,
                providerIds = (1..5).map { "p$it" },
                minScore = 0.5,
                allowProviderSearch = true,
            )
        }
        advanceUntilIdle()
        val elapsed = testScheduler.currentTime - start
        val result = deferred.await()
        assertTrue(maxConcurrentSearches >= 5, "5 个候选源搜索必须并发在飞（最大并发=$maxConcurrentSearches）")
        assertTrue(elapsed < 900L, "并发候选发现虚拟耗时 $elapsed ms 应远小于串行累加 1500ms")
        assertEquals("PROVIDER_SEARCH", result.candidate.origin.name)
    }
}
