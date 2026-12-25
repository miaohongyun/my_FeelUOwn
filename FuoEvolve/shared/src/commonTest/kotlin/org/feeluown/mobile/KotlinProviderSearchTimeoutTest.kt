package org.feeluown.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.feeluown.mobile.provider.core.InMemoryProviderCredentialStore
import org.feeluown.mobile.provider.core.network.ProviderHttpClient
import org.feeluown.mobile.provider.core.network.currentTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * K6.24-B 单源搜索超时测试。
 *
 * 任一源永久挂起不得拖垮整体并发搜索；外部取消立即上抛 CancellationException。
 * 采用真实时钟 + MockEngine（短超时窗口），避免 runTest 虚拟时钟与 Ktor 调度器交互误判。
 */
class KotlinProviderSearchTimeoutTest {

    private fun hangingRepository(timeoutMillis: Long): KotlinProviderRepository {
        val client = HttpClient(MockEngine { _ ->
            // 模拟永不返回的挂起源；被外层 withTimeoutOrNull 取消时正常抛 CancellationException。
            delay(30_000L)
            respond("{}", HttpStatusCode.OK)
        })
        return KotlinProviderRepository(
            http = ProviderHttpClient(httpClient = client),
            credentials = InMemoryProviderCredentialStore(),
            searchTimeoutMillis = timeoutMillis,
        )
    }

    @Test
    fun hangingSourcesDoNotBlockSearchAll() = runBlocking {
        val repo = hangingRepository(timeoutMillis = 250L)
        repo.updateEnabledProviders(setOf("netease", "qqmusic"))
        val started = currentTimeMillis()
        val result = repo.searchAll("晴天", null)
        val elapsed = currentTimeMillis() - started
        assertTrue(elapsed < 3_000L, "挂起源不得拖住 searchAll，实际耗时 ${elapsed}ms")
        assertEquals("search timed out", result.failure?.technicalMessage)
    }

    @Test
    fun externalCancellationPropagatesImmediately() = runBlocking {
        val repo = hangingRepository(timeoutMillis = 30_000L)
        repo.updateEnabledProviders(setOf("netease"))
        val job = async { repo.searchAll("晴天", null) }
        delay(50L)
        job.cancel()
        var cancelled = false
        try {
            job.await()
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled, "外部取消搜索协程必须立即抛出 CancellationException")
    }
}
