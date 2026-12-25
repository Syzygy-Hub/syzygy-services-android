package com.syzygy.services.networking

import com.syzygy.services.auth.JWTAuthProvider
import com.syzygy.services.auth.TokenRefreshConfig
import com.syzygy.services.testing.InMemoryStorageProvider
import com.syzygyhub.foundation.contracts.auth.AuthToken
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.contracts.network.NetworkResponse
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private class RecordingClient(
    private vararg val statuses: Int,
) : NetworkClientProtocol {
    val requests = mutableListOf<NetworkRequest>()
    var disposed = false
    var beforeResponse: (Int) -> Unit = {}

    override suspend fun execute(request: NetworkRequest): NetworkResponse {
        val index = requests.size
        requests.add(request)
        beforeResponse(index)
        return NetworkResponse(statuses.getOrElse(index) { 200 }, ByteArray(0), emptyMap())
    }

    override fun dispose() {
        disposed = true
    }

    fun authorization(index: Int): String? = requests[index].headers["Authorization"]
}

class AuthenticatedNetworkClientTest {
    private lateinit var tokenServer: MockWebServer
    private lateinit var auth: JWTAuthProvider

    @BeforeTest
    fun setUp() {
        tokenServer = MockWebServer()
        tokenServer.start()
        auth = JWTAuthProvider(InMemoryStorageProvider(), TokenRefreshConfig(tokenServer.url("/token").toString()))
        runBlocking { auth.restore() }
        auth.authenticate(AuthToken("a1", "r1"))
    }

    @AfterTest
    fun tearDown() {
        tokenServer.shutdown()
    }

    private fun enqueueRefresh() = tokenServer.enqueue(MockResponse().setBody("""{"access_token":"a2"}"""))

    private fun request(
        url: String,
        headers: Map<String, String> = emptyMap(),
        method: NetworkMethod = NetworkMethod.GET,
    ) = NetworkRequest(url, method, headers)

    private suspend fun sentAuthorization(
        url: String,
        vararg allowed: String,
    ): String? {
        val base = RecordingClient()
        AuthenticatedNetworkClient(base, auth, allowed.toList()).execute(request(url))
        return base.authorization(0)
    }

    @Test
    fun `header only for https allowed hosts`() =
        runBlocking<Unit> {
            assertEquals("Bearer a1", sentAuthorization("https://api.example.com/x", "api.example.com"))
            assertEquals("Bearer a1", sentAuthorization("https://API.Example.com/x", "api.example.com"))
            assertEquals("Bearer a1", sentAuthorization("https://a.b.example.com/x", "*.example.com"))
            assertNull(sentAuthorization("https://evil.test/x", "api.example.com"))
            assertNull(sentAuthorization("http://api.example.com/x", "api.example.com"))
            assertNull(sentAuthorization("https://example.com/x", "*.example.com"))
            assertNull(sentAuthorization("https://badexample.com/x", "*.example.com"))
            assertNull(sentAuthorization("https://api.example.com@evil.test/x", "api.example.com"))
            assertNull(sentAuthorization("https://evil.test\\@api.example.com/x", "api.example.com"))
        }

    @Test
    fun `a caller's Authorization header is kept and its 401 not retried`() =
        runBlocking<Unit> {
            val base = RecordingClient(401)
            val client = AuthenticatedNetworkClient(base, auth, listOf("api.example.com"))
            val headers = mapOf("authorization" to "Basic x")
            assertFailsWith<NetworkError> { client.execute(request("https://api.example.com/x", headers)) }
            assertEquals(headers, base.requests.single().headers)
            assertEquals(0, tokenServer.requestCount)
        }

    @Test
    fun `401 refreshes once, resends any method and throws the second 401`() =
        runBlocking<Unit> {
            enqueueRefresh()
            val base = RecordingClient(401, 401)
            val client = AuthenticatedNetworkClient(base, auth, listOf("api.example.com"))

            val error =
                assertFailsWith<NetworkError> {
                    client.execute(request("https://api.example.com/x", method = NetworkMethod.POST))
                }

            assertEquals(401, error.statusCode)
            assertEquals(listOf("Bearer a1", "Bearer a2"), listOf(base.authorization(0), base.authorization(1)))
            assertEquals(2, base.requests.size)
            assertEquals(1, tokenServer.requestCount)
        }

    @Test
    fun `401 uses an already changed token without refreshing`() =
        runBlocking<Unit> {
            val base = RecordingClient(401)
            base.beforeResponse = { if (it == 0) auth.authenticate(AuthToken("a9", "r1")) }
            AuthenticatedNetworkClient(base, auth, listOf("api.example.com"))
                .execute(request("https://api.example.com/x"))
            assertEquals("Bearer a9", base.authorization(1))
            assertEquals(0, tokenServer.requestCount)
        }

    @Test
    fun `a failed refresh throws the original 401`() =
        runBlocking<Unit> {
            tokenServer.enqueue(MockResponse().setResponseCode(503))
            val base = RecordingClient(401)
            val client = AuthenticatedNetworkClient(base, auth, listOf("api.example.com"))
            val error = assertFailsWith<NetworkError> { client.execute(request("https://api.example.com/x")) }
            assertEquals(SyzygyErrorCode.unauthenticated, error.code)
            assertEquals(1, base.requests.size)
        }

    @Test
    fun `an expired token is refreshed before sending`() =
        runBlocking<Unit> {
            auth.authenticate(AuthToken("old", "r1", SyzygyTimestamp(1)))
            enqueueRefresh()
            assertEquals("Bearer a2", sentAuthorization("https://api.example.com/x", "api.example.com"))
        }

    @Test
    fun `the header does not follow a redirect to another host`() =
        runBlocking<Unit> {
            val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
            val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
            val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
            val api = MockWebServer()
            val other = MockWebServer()
            listOf(api, other).forEach {
                it.useHttps(serverTls.sslSocketFactory(), false)
                it.start()
            }
            api.enqueue(MockResponse().setResponseCode(307).addHeader("Location", other.url("/y").toString()))
            other.enqueue(MockResponse())
            val app =
                OkHttpClient.Builder()
                    .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
                    .build()
            val client = AuthenticatedNetworkClient(OkHttpNetworkClient(client = app), auth, listOf("localhost"))

            client.execute(request(api.url("/x").toString()))

            assertEquals("Bearer a1", api.takeRequest().getHeader("Authorization"))
            assertNull(other.takeRequest().getHeader("Authorization"))
            api.shutdown()
            other.shutdown()
        }

    @Test
    fun `dispose throws cancelled and leaves the base client open`() =
        runBlocking<Unit> {
            val base = RecordingClient()
            val client = AuthenticatedNetworkClient(base, auth, listOf("api.example.com"))
            client.dispose()
            val error = assertFailsWith<NetworkError> { client.execute(request("https://api.example.com/x")) }
            assertEquals(SyzygyErrorCode.cancelled, error.code)
            assertEquals(false, base.disposed)
        }

    @Test
    fun `an authenticated client is rejected as refresh client`() {
        val client = AuthenticatedNetworkClient(RecordingClient(), auth, emptyList())
        assertFailsWith<IllegalArgumentException> {
            JWTAuthProvider(InMemoryStorageProvider(), refreshClient = client)
        }
    }
}
