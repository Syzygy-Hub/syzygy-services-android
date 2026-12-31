package com.syzygy.services

import com.syzygy.services.auth.JWTAuthProvider
import com.syzygy.services.auth.TokenRefreshConfig
import com.syzygy.services.networking.AuthenticatedNetworkClient
import com.syzygy.services.networking.OkHttpNetworkClient
import com.syzygy.services.remoteconfig.NetworkRemoteConfigProvider
import com.syzygy.services.support.ManualClock
import com.syzygy.services.support.SpyLogger
import com.syzygy.services.testing.ConsoleAnalyticsProvider
import com.syzygy.services.testing.InMemoryStorageProvider
import com.syzygyhub.foundation.contracts.auth.AuthProvider
import com.syzygyhub.foundation.contracts.auth.AuthState
import com.syzygyhub.foundation.contracts.auth.AuthToken
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.contracts.network.NetworkResponse
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Answers every request with 200 and `{}`, keeping what it was sent. */
private class Recording : NetworkClientProtocol {
    val requests = mutableListOf<NetworkRequest>()

    override suspend fun execute(request: NetworkRequest): NetworkResponse {
        requests += request
        return NetworkResponse(200, "{}".toByteArray(), emptyMap())
    }

    override fun dispose() = Unit
}

class ClockTest {
    private val clock = ManualClock()
    private val request = NetworkRequest("https://api.example.com/me", NetworkMethod.GET)

    @Test
    fun `elapsed time in network logs comes from the clock`() =
        runBlocking<Unit> {
            val logger = SpyLogger()
            val slow =
                Interceptor { chain ->
                    clock.millis += 250
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("".toResponseBody(null))
                        .build()
                }
            val http = OkHttpClient.Builder().addInterceptor(slow).build()
            val client = OkHttpNetworkClient(clock, logger = logger, client = http)

            client.execute(request)

            assertTrue("elapsed_ms=250" in logger.dump(), logger.dump())
        }

    @Test
    fun `remote config age comes from the clock`() =
        runBlocking<Unit> {
            val transport = Recording()
            val config = NetworkRemoteConfigProvider(clock, transport, "https://h.com/c", cacheTtlSeconds = 60)

            config.fetch()
            assertEquals(SyzygyTimestamp(clock.millis), config.lastFetchTime)
            clock.millis += 59_000
            config.fetch()
            assertEquals(1, transport.requests.size)
            clock.millis += 1_000
            config.fetch()
            assertEquals(2, transport.requests.size)
        }

    @Test
    fun `screen events are stamped by the clock`() {
        val lines = mutableListOf<String>()

        ConsoleAnalyticsProvider(clock, debugLogging = true, output = lines::add).trackScreen("home")

        assertTrue(lines.single().endsWith("ts=${clock.millis}"), lines.single())
    }

    @Test
    fun `the authenticated client judges expiry by the given clock`() =
        runBlocking<Unit> {
            var refreshes = 0
            // Not a JWTAuthProvider, and its token is long past by the system clock.
            val token = AuthToken("a1", "r1", SyzygyTimestamp(clock.millis + 1_000))
            val auth =
                object : AuthProvider by JWTAuthProvider(InMemoryStorageProvider()) {
                    override val state = MutableStateFlow<AuthState>(AuthState.Authenticated(token))

                    override suspend fun refresh(): AuthToken {
                        refreshes++
                        return AuthToken("a2")
                    }
                }
            val transport = Recording()
            val api = AuthenticatedNetworkClient(transport, auth, listOf("api.example.com"), clock)

            api.execute(request)
            assertEquals("Bearer a1", transport.requests.last().headers["Authorization"])
            clock.millis += 2_000
            api.execute(request)
            assertEquals("Bearer a2", transport.requests.last().headers["Authorization"])
            assertEquals(1, refreshes)
        }

    @Test
    fun `the authenticated client uses the auth provider's clock`() =
        runBlocking<Unit> {
            val auth = JWTAuthProvider(clock, InMemoryStorageProvider(), TokenRefreshConfig("https://h.com/token"))
            auth.restore()
            auth.authenticate(AuthToken("a1", "r1", SyzygyTimestamp(clock.millis + 1_000)))
            val transport = Recording()

            AuthenticatedNetworkClient(transport, auth, listOf("api.example.com")).execute(request)

            assertEquals("Bearer a1", transport.requests.single().headers["Authorization"])
        }
}
