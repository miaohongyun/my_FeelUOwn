package org.feeluown.mobile.provider.stellarwave

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.MusicTrack
import org.feeluown.mobile.TrackSourceType
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.ProviderRuntimeDependencies
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.currentTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.26-D 包 D 必写单测：主聚合渐进上屏追赶窗口与歌词缓存命中跳过补搜。
 *
 * - 优先平台（QQ/酷狗）首回后最多等 800ms 追赶窗口即返回，不被慢平台拖满 3.2s；
 * - 曲目已自带歌词时直接返回，绝不发起任何网络请求（含补搜）。
 */
class K626StellarWaveProgressiveAndLyricsTest {

    private fun track(id: String, lyrics: String? = null) = MusicTrack(
        id = id,
        title = "晴天",
        artists = "周杰伦",
        album = "叶惠美",
        source = StellarWaveProvider.ID,
        sourceType = TrackSourceType.Provider,
        durationMs = 269_000L,
        lyrics = lyrics,
    )

    @Test
    fun `优先平台首回后追赶窗口到点即返回不被慢平台拖满`() = runBlocking {
        // QQ 60ms 返回，其它平台模拟 2_500ms 慢响应；追赶窗口 800ms 到点即返回。
        val engine = MockEngine { request ->
            val url = request.url.toString()
            when {
                "c.y.qq.com" in url -> {
                    delay(60L)
                    respond(
                        """{"code":0,"data":{"song":{"list":[{"songmid":"0039MnYb0qxYhV","songname":"晴天","singer":[{"name":"周杰伦"}],"albumname":"叶惠美","interval":269}]}}}""",
                        HttpStatusCode.OK,
                        headersOf("Content-Type", "application/json"),
                    )
                }
                else -> {
                    delay(2_500L)
                    respond("{}", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
                }
            }
        }
        val http = ProviderHttpClient(HttpClient(engine))
        val provider = StellarWaveProvider(
            InMemoryProviderCredentialStore(),
            ProviderRuntimeDependencies(http, InMemoryProviderCredentialStore()),
        )
        val started = currentTimeMillis()
        val results = provider.search("晴天 周杰伦")
        val elapsed = currentTimeMillis() - started
        assertTrue(results.tracks.isNotEmpty(), "优先平台已返回非空结果，首屏必须有曲目")
        assertTrue(elapsed < 2_000L, "追赶窗口 800ms 到点即返回，不应被 2_500ms 慢平台拖满，实际 ${elapsed}ms")
        assertEquals("晴天", results.tracks.first().title)
    }

    @Test
    fun `曲目已自带歌词时直接返回不发起任何补搜或歌词请求`() = runBlocking {
        var calls = 0
        val engine = MockEngine {
            calls += 1
            respond("{}", HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
        }
        val http = ProviderHttpClient(HttpClient(engine))
        val provider = StellarWaveProvider(
            InMemoryProviderCredentialStore(),
            ProviderRuntimeDependencies(http, InMemoryProviderCredentialStore()),
        )
        val attached = "[00:00.00]晴天\n[00:01.00]故事的小黄花\n"
        val result = provider.lyrics(track("${StellarWaveProvider.ID}:wy:347230", lyrics = attached))
        assertEquals(attached.trim(), result?.trim())
        assertEquals(0, calls, "自带歌词必须直接返回，不得触发任何补搜或歌词请求")
    }
}
