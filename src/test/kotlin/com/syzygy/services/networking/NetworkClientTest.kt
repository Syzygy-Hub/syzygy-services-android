package com.syzygy.services.networking

import com.syzygy.services.support.SpyLogger
import com.syzygyhub.foundation.contracts.logging.LogLevel
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpNetworkClient

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpNetworkClient(maxRetries = 0)
    }

    @AfterTest
    fun tearDown() {
        client.close()
        server.shutdown()
    }

    private fun url(path: String = "/x") = server.url(path).toString()

    private fun hanging() = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

    private fun redirectTo(target: String) = MockResponse().setResponseCode(302).addHeader("Location", target)

    private val credentials =
        mapOf("Authorization" to "a", "X-Api-Key" to "k", "Cookie" to "c=1", "X-Auth-Token" to "t", "X-Trace" to "1")

    @Test
    fun `a redirect to another origin drops every sensitive header, also when it comes back`() =
        runBlocking<Unit> {
            val other = MockWebServer()
            other.start()
            try {
                server.enqueue(redirectTo(other.url("/there").toString()))
                other.enqueue(redirectTo(url("/back")))
                server.enqueue(MockResponse())

                client.get(url(), credentials)

                assertEquals("k", server.takeRequest().getHeader("X-Api-Key"))
                listOf(other.takeRequest(), server.takeRequest()).forEach { hop ->
                    listOf("Authorization", "X-Api-Key", "Cookie", "X-Auth-Token").forEach {
                        assertEquals(null, hop.getHeader(it), "$it on ${hop.path}")
                    }
                    assertEquals("1", hop.getHeader("X-Trace"))
                }
            } finally {
                other.shutdown()
            }
        }

    @Test
    fun `a redirect on the same origin keeps the headers`() =
        runBlocking<Unit> {
            server.enqueue(redirectTo("/there"))
            server.enqueue(MockResponse())

            client.get(url(), credentials)

            server.takeRequest()
            val hop = server.takeRequest()
            credentials.forEach { (name, value) -> assertEquals(value, hop.getHeader(name), name) }
        }

    @Test
    fun `successful GET returns the body and headers`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setBody("hello").addHeader("X-Test", "1"))
            val response = client.get(url())
            assertEquals(200, response.statusCode)
            assertEquals("hello", response.data.decodeToString())
            assertEquals("1", response.headers["X-Test"])
        }

    @Test
    fun `non-2xx always throws with status, headers and body`() =
        runBlocking<Unit> {
            val expected =
                mapOf(
                    302 to SyzygyErrorCode("redirect_302"),
                    401 to SyzygyErrorCode.unauthenticated,
                    403 to SyzygyErrorCode.forbidden,
                    404 to SyzygyErrorCode.notFound,
                    422 to SyzygyErrorCode("client_error_422"),
                    500 to SyzygyErrorCode("server_error_500"),
                )
            expected.forEach { (status, code) ->
                server.enqueue(MockResponse().setResponseCode(status).setBody("why").addHeader("X-Id", "9"))
                val error = assertFailsWith<NetworkError> { client.get(url("/x?token=secret")) }
                assertEquals(code, error.code)
                assertEquals(status, error.statusCode)
                assertEquals("HTTP $status", error.message)
                assertEquals("9", error.headers["X-Id"])
                assertContentEquals("why".toByteArray(), error.body)
            }
        }

    @Test
    fun `empty bodies succeed for HEAD, 204 and bodyless POST`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse())
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse())
            assertEquals(0, client.execute(NetworkRequest(url(), NetworkMethod.HEAD)).data.size)
            assertEquals(0, client.delete(url()).data.size)
            assertEquals(0, client.execute(NetworkRequest(url(), NetworkMethod.POST)).data.size)
            assertEquals("HEAD", server.takeRequest().method)
        }

    @Test
    fun `timeoutSeconds covers a stalled body`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setBody("x".repeat(100)).throttleBody(1, 1, TimeUnit.SECONDS))
            val error =
                withTimeout(5_000) {
                    assertFailsWith<NetworkError> {
                        client.execute(NetworkRequest(url(), NetworkMethod.GET, timeoutSeconds = 0.5))
                    }
                }
            assertEquals(SyzygyErrorCode.timeout, error.code)
        }

    @Test
    fun `a connection dropped mid-body throws instead of hanging`() =
        runBlocking<Unit> {
            server.enqueue(
                MockResponse().setBody("x".repeat(100_000)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
            )
            val error = withTimeout(5_000) { assertFailsWith<NetworkError> { client.get(url()) } }
            assertEquals(SyzygyErrorCode.networkUnavailable, error.code)
        }

    @Test
    fun `cancellation is rethrown and cancels the call`() =
        runBlocking<Unit> {
            server.enqueue(hanging())
            var thrown: Throwable? = null
            val retrying = OkHttpNetworkClient(maxRetries = 3)
            val job =
                launch(Dispatchers.Default) {
                    try {
                        retrying.get(url())
                    } catch (e: Throwable) {
                        thrown = e
                        throw e
                    }
                }
            server.takeRequest()
            withTimeout(2_000) { job.cancelAndJoin() }
            assertTrue(thrown is CancellationException, "was $thrown")
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `execute after dispose throws cancelled and dispose is idempotent`() =
        runBlocking<Unit> {
            client.dispose()
            client.dispose()
            val error = assertFailsWith<NetworkError> { client.get(url()) }
            assertEquals(SyzygyErrorCode.cancelled, error.code)
        }

    @Test
    fun `dispose cancels requests in flight`() =
        runBlocking<Unit> {
            server.enqueue(hanging())
            val result = async(Dispatchers.Default) { runCatching { client.get(url()) } }
            server.takeRequest()
            client.dispose()
            val error = withTimeout(2_000) { result.await() }.exceptionOrNull()
            assertEquals(SyzygyErrorCode.cancelled, (error as NetworkError).code)
        }

    @Test
    fun `an app supplied client is used and never shut down`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setBody("ok"))
            val app =
                OkHttpClient.Builder()
                    .addInterceptor { it.proceed(it.request().newBuilder().header("X-App", "yes").build()) }
                    .build()
            val wrapped = OkHttpNetworkClient(client = app)
            wrapped.get(url())
            wrapped.dispose()
            assertEquals("yes", server.takeRequest().getHeader("X-App"))
            assertFalse(app.dispatcher.executorService.isShutdown)
        }

    @Test
    fun `request interceptor can mutate headers`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse())
            val intercepted =
                OkHttpNetworkClient(
                    interceptors =
                        listOf(
                            object : RequestInterceptor {
                                override fun intercept(request: NetworkRequest) =
                                    request.copy(headers = request.headers + ("X-Custom" to "v"))
                            },
                        ),
                )
            intercepted.get(url())
            assertEquals("v", server.takeRequest().getHeader("X-Custom"))
        }

    @Test
    fun `POST and PATCH send method, body and content type`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse())
            server.enqueue(MockResponse())
            client.post(url(), "a=1".toByteArray(), mapOf("content-type" to "text/plain"))
            client.patch(url(), "{}".toByteArray())
            val post = server.takeRequest()
            assertEquals("text/plain", post.getHeader("Content-Type"))
            assertEquals("a=1", post.body.readUtf8())
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("application/json", patch.getHeader("Content-Type"))
        }

    @Test
    fun `invalid requests throw without echoing the value`() =
        runBlocking<Unit> {
            val badHeader = assertFailsWith<NetworkError> { client.get(url(), mapOf("X-Api-Key" to "s3cret\n")) }
            val badUrl = assertFailsWith<NetworkError> { client.get("not a url s3cret") }
            listOf(badHeader, badUrl).forEach { assertFalse("s3cret" in it.stackTraceToString()) }
        }

    @Test
    fun `logs redact secrets in headers and URLs and never include bodies`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setBody("response-body"))
            server.enqueue(MockResponse().setResponseCode(500).setBody("error-body"))
            val logger = SpyLogger()
            val logged = OkHttpNetworkClient(maxRetries = 0, logger = logger)
            val headers = mapOf("Authorization" to "Bearer s1", "X-API-Key" to "s2", "Cookie" to "s3", "Accept" to "text/x")
            logged.post(url("/x?access_token=s4&page=2"), "request-body".toByteArray(), headers)
            assertFailsWith<NetworkError> { logged.get(url("/x?email=s5")) }

            val output = logger.dump()
            listOf("s1", "s2", "s3", "s4", "s5", "request-body", "response-body", "error-body").forEach {
                assertFalse(it in output, "$it leaked: $output")
            }
            assertTrue("page=2" in output && "text/x" in output)
            assertTrue(logger.entries.any { it.level == LogLevel.ERROR })
        }

    @Test
    fun `10 concurrent execute calls all complete`() =
        runBlocking<Unit> {
            repeat(10) { server.enqueue(MockResponse().setBody("ok")) }
            val responses = (1..10).map { async(Dispatchers.Default) { client.get(url()) } }.awaitAll()
            assertTrue(responses.all { it.statusCode == 200 })
        }
}
