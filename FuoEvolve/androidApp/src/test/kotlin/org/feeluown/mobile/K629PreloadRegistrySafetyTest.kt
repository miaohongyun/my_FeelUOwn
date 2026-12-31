package org.feeluown.mobile

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * K6.29-A5：预载注册表并发清理安全、URL 过期语义与命令队列合并去重。
 */
class K629PreloadRegistrySafetyTest {

    private fun request(entryId: Long) = PlaybackRequest(
        track = MusicTrack(
            id = "track-$entryId",
            title = "曲目$entryId",
            artists = "歌手",
            album = "专辑",
            source = "netease",
            sourceType = TrackSourceType.Provider,
        ),
        queueEntryId = entryId,
    )

    @Test
    fun `readyEntryIds多过期项交错清理百次无并发修改异常`() {
        var now = 1_000_000L
        val registry = PlaybackPreloadRegistry<String>(clock = { now })
        registry.registerWindow(1L, (1L..12L).map(::request))
        (1L..12L).forEach { id ->
            assertTrue(registry.onReady(1L, 1L, request(id), "prepared-$id"))
        }
        now += PlaybackPreloadRegistry.PRELOAD_TTL_MS + 1L
        // 交错位置部分过期：只让偶数 ID 重新登记为新鲜，其余保留过期。
        (2L..12L step 2).forEach { id ->
            assertTrue(registry.onReady(1L, 1L, request(id), "refreshed-$id"))
        }
        repeat(100) {
            assertEquals(
                (2L..12L step 2).toSet(),
                registry.readyEntryIds(),
                "连续清理不得抛 ConcurrentModificationException 且返回准确 ID 集",
            )
        }
    }

    @Test
    fun `ts与timestamp参数不判过期而expires与exp判过期`() {
        val now = 1_700_000_000_000L
        val nowSec = now / 1_000L
        assertFalse(isPreloadUrlExpired("https://cdn.test/a.mp3?ts=$nowSec", now))
        assertFalse(isPreloadUrlExpired("https://cdn.test/a.mp3?timestamp=$nowSec", now))
        assertFalse(isPreloadUrlExpired("https://cdn.test/a.mp3?TS=$nowSec", now))
        assertTrue(isPreloadUrlExpired("https://cdn.test/a.mp3?expires=$nowSec", now))
        assertTrue(isPreloadUrlExpired("https://cdn.test/a.mp3?exp=$nowSec", now))
        assertTrue(isPreloadUrlExpired("https://cdn.test/a.mp3?deadline=$nowSec", now))
        assertFalse(isPreloadUrlExpired("https://cdn.test/a.mp3?expires=${nowSec + 300}", now))
    }

    @Test
    fun `URL已过期的预载项不进入readyEntryIds且peekUsable为false`() {
        val now = 1_700_000_000_000L
        val registry = PlaybackPreloadRegistry<String>(
            clock = { now },
            urlExpired = { url -> isPreloadUrlExpired(url, now) },
        )
        val expired = "https://cdn.test/old.mp3?expires=${now / 1_000L}"
        val fresh = "https://cdn.test/new.mp3?expires=${now / 1_000L + 600}"
        registry.registerWindow(1L, listOf(request(1), request(2)))
        assertTrue(registry.onReady(1L, 1L, request(1), expired))
        assertTrue(registry.onReady(1L, 1L, request(2), fresh))
        assertFalse(registry.peekUsable(request(1), { _, _ -> true }))
        assertTrue(registry.peekUsable(request(2), { _, _ -> true }))
        assertEquals(setOf(2L), registry.readyEntryIds())
    }

    @Test
    fun `ExpiredUrlRefreshGate同generation只放行一次不同generation独立`() {
        val gate = ExpiredUrlRefreshGate()
        assertTrue(gate.shouldRefresh(1L, PlaybackErrorKind.ADDRESS_EXPIRED, 403))
        assertFalse(gate.shouldRefresh(1L, PlaybackErrorKind.ADDRESS_EXPIRED, 403))
        assertFalse(gate.shouldRefresh(1L, PlaybackErrorKind.NETWORK, 500))
        assertTrue(gate.shouldRefresh(2L, PlaybackErrorKind.ADDRESS_EXPIRED, 0))
        assertFalse(gate.shouldRefresh(2L, PlaybackErrorKind.ADDRESS_EXPIRED, 0))
        gate.pruneForActiveGeneration(2L)
        assertTrue(gate.shouldRefresh(3L, PlaybackErrorKind.ADDRESS_EXPIRED, 0))
    }

    @Test
    fun `连续5条PLAY只留最后1条且新PLAY清掉旧PAUSE`() {
        val queue = PlaybackControlCommandQueue
        var pending = emptyList<Pair<String, String>>()
        repeat(5) { idx -> pending = queue.merge(pending, "ACTION_PLAY", "plan-$idx", "ACTION_PLAY", "ACTION_PAUSE", "ACTION_STOP", "ACTION_RESUME") }
        assertEquals(listOf("ACTION_PLAY" to "plan-4"), pending)

        pending = queue.merge(emptyList(), "ACTION_PLAY", "plan-1", "ACTION_PLAY", "ACTION_PAUSE", "ACTION_STOP", "ACTION_RESUME")
        pending = queue.merge(pending, "ACTION_PAUSE", "", "ACTION_PLAY", "ACTION_PAUSE", "ACTION_STOP", "ACTION_RESUME")
        assertEquals(2, pending.size)
        pending = queue.merge(pending, "ACTION_PLAY", "plan-2", "ACTION_PLAY", "ACTION_PAUSE", "ACTION_STOP", "ACTION_RESUME")
        assertEquals(listOf("ACTION_PLAY" to "plan-2"), pending)
    }

    @Test
    fun `待发送命令队列长度不超过8且同类窗口更新合并`() {
        val queue = PlaybackControlCommandQueue
        var pending = emptyList<Pair<String, String>>()
        repeat(12) { idx ->
            pending = queue.merge(
                pending,
                "ACTION_UPDATE_LOOKAHEAD",
                "window-$idx",
                "ACTION_PLAY",
                "ACTION_PAUSE",
                "ACTION_STOP",
                "ACTION_RESUME",
            )
        }
        assertEquals(listOf("ACTION_UPDATE_LOOKAHEAD" to "window-11"), pending)
        repeat(10) { idx ->
            pending = queue.merge(pending, "ACTION_CUSTOM_$idx", "v-$idx", "ACTION_PLAY", "ACTION_PAUSE", "ACTION_STOP", "ACTION_RESUME")
        }
        assertTrue(pending.size <= PlaybackControlCommandQueue.MAX_PENDING_COMMANDS)
    }

    /**
     * K6.29-A3 并发压测：模拟主线程与预载 IO 线程并发 onReady / onPreloadFailed / peekUsable /
     * readyEntryIds / failedEntryIds，全量经注册表内部锁保护，不得抛 ConcurrentModificationException
     * 或出现撕裂快照（所有返回 ID 都必须来自已注册窗口）。
     */
    @Test
    fun `多线程并发onReady_peekUsable_readyEntryIds压测无异常且快照不越界`() {
        val now = 5_000_000L
        val registry = PlaybackPreloadRegistry<String>(
            clock = { now },
            urlExpired = { url -> url.contains("expired") },
        )
        val ids = (1L..16L).toList()
        val idSet = ids.toSet()
        registry.registerWindow(99L, ids.map(::request))
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val threads = (0 until 4).map { t ->
            Thread {
                try {
                    repeat(300) { i ->
                        val id = ids[(i + t) % ids.size]
                        val req = request(id)
                        when ((i + t) % 5) {
                            0 -> registry.onReady(99L, 99L, req, "p-$t-$i")
                            1 -> registry.peekUsable(req) { _, _ -> true }
                            2 -> assertTrue(registry.readyEntryIds().all { it in idSet })
                            3 -> {
                                assertTrue(registry.failedEntryIds().all { it in idSet })
                                assertTrue(registry.skippablePreloadFailedEntryIds().all { it in idSet })
                            }
                            else -> registry.onPreloadFailed(99L, 99L, req, PlaybackErrorKind.TIMEOUT)
                        }
                    }
                } catch (error: Throwable) {
                    errors.add(error)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000L) }
        assertTrue(errors.isEmpty(), "并发访问注册表不得抛异常：$errors")
        // 压测结束后注册表仍可正常出快照（且过期 URL 项不会混入 readyEntryIds）
        assertTrue(registry.readyEntryIds().all { it in idSet })
        assertTrue(registry.failedEntryIds().all { it in idSet })
    }

    /**
     * K6.29-A1 映射闭环（下半段）：
     * PlaybackSourceResolveException(NO_SOURCE) → toPlaybackErrorKind()=NO_SOURCE →
     * NextTrackRecoveryPolicy 判为可自动推进（SkipToNext），而非原地报错卡住。
     * 上半段「AggregateFailureKind.EmptyResult → NO_SOURCE 异常」见 provider:stellarwave
     * 的 K629FailureMappingClosureTest。
     */
    @Test
    fun `NO_SOURCE结构化异常被NextTrackRecoveryPolicy判为可自动推进`() {
        val exception = PlaybackSourceResolveException(
            PlaybackSourceFailureKind.NO_SOURCE,
            message = "没有可播放的来源",
        )
        assertEquals(PlaybackErrorKind.NO_SOURCE, exception.toPlaybackErrorKind())
        val policy = NextTrackRecoveryPolicy()
        assertEquals(PlaybackErrorKind.NO_SOURCE, policy.classifyResolveFailure(exception))
        val decision = policy.decideAtEndOfTrack(
            isRepeatSingle = false,
            hasMoreTracks = true,
            failureKind = PlaybackErrorKind.NO_SOURCE,
        )
        assertTrue(decision is NextTrackEndDecision.SkipToNext, "全池无源必须判为自动推进，实际 $decision")
        assertEquals("这首歌暂时没有可播放的来源", policy.userFacingResolveError(exception))
    }
}
