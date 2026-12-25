package com.syzygy.services.networking

import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RetryIntegrationTest {
    private lateinit var server: MockWebServer
    private val clock = TestBackoffClock()

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun client(maxRetries: Int = 3) = OkHttpNetworkClient(maxRetries = maxRetries, backoffClock = clock)

    private fun status(code: Int) = MockResponse().setResponseCode(code)

    private fun serve(
        response: MockResponse,
        times: Int = 8,
    ) = repeat(times) { server.enqueue(response.clone()) }

    private suspend fun attempts(
        method: NetworkMethod,
        headers: Map<String, String> = emptyMap(),
        maxRetries: Int = 3,
    ): Int {
        val before = server.requestCount
        val request = NetworkRequest(server.url("/x").toString(), method, headers)
        assertFailsWith<NetworkError> { client(maxRetries).execute(request) }
        return server.requestCount - before
    }

    @Test
    fun `GET 503 is attempted four times with growing delays`() =
        runBlocking<Unit> {
            serve(status(503))
            assertEquals(4, attempts(NetworkMethod.GET))
            assertEquals(listOf(0, 1, 2), clock.attempts)
        }

    @Test
    fun `idempotent methods are retried, POST and PATCH are not`() =
        runBlocking<Unit> {
            serve(status(503), 20)
            assertEquals(2, attempts(NetworkMethod.HEAD, maxRetries = 1))
            assertEquals(2, attempts(NetworkMethod.PUT, maxRetries = 1))
            assertEquals(2, attempts(NetworkMethod.DELETE, maxRetries = 1))
            assertEquals(1, attempts(NetworkMethod.POST))
            assertEquals(1, attempts(NetworkMethod.PATCH))
        }

    @Test
    fun `an Idempotency-Key makes POST retryable`() =
        runBlocking<Unit> {
            serve(status(503))
            assertEquals(2, attempts(NetworkMethod.POST, mapOf("idempotency-key" to "k"), maxRetries = 1))
        }

    @Test
    fun `maxRetries zero means exactly one attempt`() =
        runBlocking<Unit> {
            serve(status(503))
            assertEquals(1, attempts(NetworkMethod.GET, maxRetries = 0))
        }

    @Test
    fun `only the listed statuses are retried`() =
        runBlocking<Unit> {
            listOf(408, 429, 500, 502, 503, 504).forEach { code ->
                serve(status(code), 2)
                assertEquals(2, attempts(NetworkMethod.GET, maxRetries = 1), "$code")
            }
            listOf(400, 401, 403, 404, 422, 501, 505).forEach { code ->
                serve(status(code), 1)
                assertEquals(1, attempts(NetworkMethod.GET), "$code")
            }
        }

    @Test
    fun `501 is sent once and has code server_error_501`() =
        runBlocking<Unit> {
            serve(status(501), 1)
            val error = assertFailsWith<NetworkError> { client().get(server.url("/x").toString()) }
            assertEquals("server_error_501", error.code.rawValue)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `OkHttp's own resends are off on 408 and Retry-After 0`() =
        runBlocking<Unit> {
            server.enqueue(status(408))
            server.enqueue(status(503).addHeader("Retry-After", "0"))
            assertEquals(1, attempts(NetworkMethod.POST))
            assertEquals(1, attempts(NetworkMethod.POST))
            server.enqueue(status(408))
            server.enqueue(MockResponse())
            assertEquals(1, attempts(NetworkMethod.GET, maxRetries = 0))
        }

    @Test
    fun `numeric Retry-After replaces the backoff and is capped`() =
        runBlocking<Unit> {
            server.enqueue(status(429).addHeader("Retry-After", "2"))
            server.enqueue(status(503).addHeader("Retry-After", "0"))
            server.enqueue(status(503).addHeader("Retry-After", "120"))
            server.enqueue(MockResponse())
            client().get(server.url("/x").toString())
            assertEquals(listOf(2_000L, 0L, 8_000L), clock.serverDelays)
            assertEquals(emptyList(), clock.recordedDelays)
        }

    @Test
    fun `transport errors are retried and the request can then succeed`() =
        runBlocking<Unit> {
            serve(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START), 2)
            server.enqueue(MockResponse().setBody("ok"))
            val response = client().get(server.url("/x").toString())
            assertEquals("ok", response.data.decodeToString())
            assertEquals(2, clock.recordedDelays.size)
        }

    @Test
    fun `a transport error on POST is not repeated`() =
        runBlocking<Unit> {
            serve(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            assertEquals(1, attempts(NetworkMethod.POST))
        }

    @Test
    fun `exhausted transport retries throw network_unavailable`() =
        runBlocking<Unit> {
            serve(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val error = assertFailsWith<NetworkError> { client(1).get(server.url("/x").toString()) }
            assertEquals(SyzygyErrorCode.networkUnavailable, error.code)
        }

    @Test
    fun `backoff delays stay inside the jitter window`() =
        runBlocking<Unit> {
            listOf(0 to 500L, 1 to 1_000L, 2 to 2_000L, 10 to 8_000L).forEach { (attempt, window) ->
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                kotlinx.coroutines.test.runTest {
                    val start = testScheduler.currentTime
                    ExponentialBackoffClock().delay(attempt)
                    val waited = testScheduler.currentTime - start
                    assert(waited in 0..window) { "attempt $attempt waited $waited" }
                }
            }
        }
}
