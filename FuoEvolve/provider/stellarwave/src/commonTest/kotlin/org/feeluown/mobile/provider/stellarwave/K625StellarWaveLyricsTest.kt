package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * K6.25-D 包 D 必写单测：主聚合歌词跨平台兜底实现。
 *
 * 覆盖 MockEngine 返回网易 LRC、缓存命中不发重复请求、接口失败/无歌词返回 null 不抛异常。
 */
class K625StellarWaveLyricsTest {

    private class Counter(initial: Int) {
        @kotlin.concurrent.Volatile
        var value: Int = initial
            private set

        fun incrementAndGet(): Int {
            value += 1
            return value
        }

        fun get(): Int = value
    }

    private fun track(id: String) = MusicTrack(
        id = id,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = StellarWaveProvider.ID,
        sourceType = TrackSourceType.Provider,
        durationMs = 269_000L,
    )

    private fun providerWith(calls: Counter, body: String, status: HttpStatusCode = HttpStatusCode.OK): StellarWaveProvider {
        val engine = MockEngine { request ->
            calls.incrementAndGet()
            respond(body, status, headersOf("Content-Type", "application/json"))
        }
        val http = ProviderHttpClient(HttpClient(engine))
        val dependencies = ProviderRuntimeDependencies(http, InMemoryProviderCredentialStore())
        return StellarWaveProvider(InMemoryProviderCredentialStore(), dependencies)
    }

    @Test
    fun `网易歌词接口返回 LRC 并命中缓存不重复搜索`() {
        val calls = Counter(0)
        val provider = providerWith(calls, """{"lrc":{"lyric":"[00:00.00]晴天\n[00:01.00]故事的小黄花\n"}}""")
        val track = track("${StellarWaveProvider.ID}:wy:347230")
        val first = runBlocking { provider.lyrics(track) }
        assertEquals("[00:00.00]晴天\n[00:01.00]故事的小黄花", first?.trim())
        assertEquals(1, calls.get())
        val second = runBlocking { provider.lyrics(track) }
        assertEquals(first, second)
        assertEquals(1, calls.get(), "缓存命中时不得发重复歌词请求与搜索补全")
    }

    @Test
    fun `QQ 歌词接口返回 LRC 字符串且不触发关键词补搜`() {
        val calls = Counter(0)
        val provider = providerWith(calls, """{"code":0,"lyric":"[00:00.00]晴天\n[00:05.00]为你翘课的那一天\n"}""")
        val track = track("${StellarWaveProvider.ID}:tx:0039MnYb0qxYhV")
        val result = runBlocking { provider.lyrics(track) }
        assertEquals("[00:00.00]晴天\n[00:05.00]为你翘课的那一天", result?.trim())
        assertEquals(1, calls.get(), "自带 QQ songmid 应直接请求 QQ 歌词，不做 4 平台补搜")
    }

    @Test
    fun `无歌词或接口错误返回 null 不抛异常`() {
        val empty = providerWith(Counter(0), """{"lrc":{"lyric":""}}""")
        assertNull(runBlocking { empty.lyrics(track("${StellarWaveProvider.ID}:wy:347230")) })

        val error = providerWith(Counter(0), """{"error":"not found"}""", HttpStatusCode.NotFound)
        val result = runCatching { runBlocking { error.lyrics(track("${StellarWaveProvider.ID}:wy:347230")) } }
        assertTrue(result.isSuccess, "歌词接口失败必须吞错返回 null，不得抛异常")
        assertNull(result.getOrNull())
    }
}
