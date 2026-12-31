package com.syzygy.services.auth

import com.syzygy.services.support.ManualClock
import com.syzygy.services.support.SpyLogger
import com.syzygy.services.testing.InMemoryStorageProvider
import com.syzygyhub.foundation.contracts.auth.AuthState
import com.syzygyhub.foundation.contracts.auth.AuthToken
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.contracts.network.NetworkResponse
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val ACCESS = StorageKey.string("auth.access_token")
private val REFRESH = StorageKey.string("auth.refresh_token")
private val EXPIRES = StorageKey.long("auth.expires_at")

private fun past() = SyzygyTimestamp(System.currentTimeMillis() - 60_000)

private fun future() = SyzygyTimestamp(System.currentTimeMillis() + 3_600_000)

private fun jwt(payload: String): String {
    val encoder = Base64.getUrlEncoder().withoutPadding()
    return "${encoder.encodeToString("{}".toByteArray())}.${encoder.encodeToString(payload.toByteArray())}.sig"
}

class AuthProviderTest {
    private lateinit var server: MockWebServer
    private val storage = InMemoryStorageProvider()

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.shutdown()
    }

    private fun config(
        encoding: TokenRefreshEncoding = TokenRefreshEncoding.FORM,
        clientId: String? = null,
        extra: Map<String, String> = emptyMap(),
    ) = TokenRefreshConfig(server.url("/token").toString(), clientId, extra, encoding)

    private fun provider(
        store: StorageProvider = storage,
        config: TokenRefreshConfig? = config(),
    ) = JWTAuthProvider(store, config)

    private fun body(json: String) = MockResponse().setBody(json)

    private suspend fun signedIn(
        expiresAt: SyzygyTimestamp? = future(),
        config: TokenRefreshConfig = config(),
    ): JWTAuthProvider =
        provider(config = config).also {
            it.restore()
            it.authenticate(AuthToken("a1", "r1", expiresAt))
            it.awaitPendingWrites()
        }

    @Test
    fun `refresh posts a form and keeps the old refresh token`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2","expires_in":"3600"}"""))
            val auth = signedIn()

            val token = auth.refresh()

            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("application/x-www-form-urlencoded", request.getHeader("Content-Type"))
            assertEquals("grant_type=refresh_token&refresh_token=r1", request.body.readUtf8())
            assertEquals("a2", token.accessToken)
            assertEquals("r1", token.refreshToken)
            assertNotNull(token.expiresAt)
            auth.awaitPendingWrites()
            assertEquals("a2", storage.get(ACCESS))
            assertEquals("r1", storage.get(REFRESH))
            assertEquals(token.expiresAt?.millisecondsSinceEpoch, storage.get(EXPIRES))
            assertIs<AuthState.Authenticated>(auth.state.value)
        }

    @Test
    fun `form body carries client id and extras and escapes values`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2","refresh_token":"r2","expires_in":60}"""))
            val auth = signedIn(config = config(clientId = "app", extra = mapOf("scope" to "a b&c", "grant_type" to "x")))

            assertEquals("r2", auth.refresh().refreshToken)

            assertEquals(
                "grant_type=refresh_token&refresh_token=r1&client_id=app&scope=a+b%26c",
                server.takeRequest().body.readUtf8(),
            )
        }

    @Test
    fun `json encoding sends the same fields`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2"}"""))
            val auth = signedIn(config = config(TokenRefreshEncoding.JSON, clientId = "app"))

            auth.refresh()

            val request = server.takeRequest()
            assertEquals("application/json", request.getHeader("Content-Type"))
            val sent = org.json.JSONObject(request.body.readUtf8())
            assertEquals(setOf("grant_type", "refresh_token", "client_id"), sent.keys().asSequence().toSet())
            assertEquals("r1", sent.getString("refresh_token"))
        }

    @Test
    fun `refresh rejected with 400 or 401 deletes the token`() =
        runBlocking<Unit> {
            listOf(400, 401).forEach { status ->
                server.enqueue(MockResponse().setResponseCode(status))
                val auth = signedIn()

                val error = assertFailsWith<AuthError.RefreshRejected> { auth.refresh() }

                assertEquals(status, error.statusCode)
                assertIs<AuthState.Unauthenticated>(auth.state.value)
                auth.awaitPendingWrites()
                assertNull(storage.get(ACCESS))
                assertNull(storage.get(REFRESH))
                assertNull(storage.get(EXPIRES))
            }
        }

    @Test
    fun `server errors and other statuses keep the token`() =
        runBlocking<Unit> {
            listOf(302, 403, 408, 429, 500, 503).forEach { status ->
                server.enqueue(MockResponse().setResponseCode(status).setBody("""{"access_token":"no"}"""))
                val auth = signedIn()

                assertFailsWith<AuthError.RefreshFailed> { auth.refresh() }

                assertEquals("a1", assertIs<AuthState.Authenticated>(auth.state.value).authToken.accessToken)
                assertEquals("a1", storage.get(ACCESS))
            }
            assertEquals(6, server.requestCount)
        }

    @Test
    fun `refresh never follows a redirect, even with the app's own client`() =
        runBlocking<Unit> {
            val other = MockWebServer()
            other.start()
            val following = com.syzygy.services.networking.OkHttpNetworkClient(client = okhttp3.OkHttpClient())
            listOf(null, following).forEach { refreshClient ->
                listOf(302, 307, 308).forEach { status ->
                    server.enqueue(
                        MockResponse().setResponseCode(status).addHeader("Location", other.url("/steal").toString()),
                    )
                    val auth = JWTAuthProvider(storage, config(), refreshClient)
                    auth.restore()
                    auth.authenticate(AuthToken("a1", "r1", future()))

                    val error = assertFailsWith<AuthError.RefreshFailed> { auth.refresh() }

                    assertEquals("redirect_$status", error.code.rawValue)
                    assertIs<AuthState.Authenticated>(auth.state.value)
                    auth.awaitPendingWrites()
                    assertEquals("r1", storage.get(REFRESH))
                }
            }
            assertEquals(0, other.requestCount)
            other.shutdown()
        }

    @Test
    fun `offline with an expired token leaves it expired and stored`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            val auth = signedIn(expiresAt = past())

            val error = assertFailsWith<AuthError.RefreshFailed> { auth.refresh() }

            assertEquals(SyzygyErrorCode.networkUnavailable, error.code)
            assertIs<AuthState.Expired>(auth.state.value)
            assertEquals("r1", storage.get(REFRESH))
        }

    @Test
    fun `an unreadable 2xx body keeps the token`() =
        runBlocking<Unit> {
            listOf("<html>", """{"token":"x"}""", "", "[]").forEach {
                server.enqueue(body(it))
                val auth = signedIn()
                assertFailsWith<AuthError.RefreshResponseInvalid> { auth.refresh() }
                assertIs<AuthState.Authenticated>(auth.state.value)
                assertEquals("a1", storage.get(ACCESS))
            }
        }

    @Test
    fun `concurrent refreshes share one request`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2"}""").setBodyDelay(200, TimeUnit.MILLISECONDS))
            val auth = signedIn()

            val first = async(Dispatchers.Default) { auth.refresh() }
            val second = async(Dispatchers.Default) { auth.refresh() }

            assertEquals(first.await(), second.await())
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `cancelling one caller does not cancel the shared refresh`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2"}""").setBodyDelay(200, TimeUnit.MILLISECONDS))
            val auth = signedIn()

            val cancelled = launch(Dispatchers.Default) { auth.refresh() }
            server.takeRequest()
            cancelled.cancel()

            assertEquals("a2", auth.refresh().accessToken)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `sign out during refresh discards the result`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2"}""").setBodyDelay(200, TimeUnit.MILLISECONDS))
            val auth = signedIn()

            val refresh = async(Dispatchers.Default) { runCatching { auth.refresh() } }
            server.takeRequest()
            auth.signOut()

            val error = assertIs<AuthError.RefreshCancelled>(refresh.await().exceptionOrNull())
            assertEquals(SyzygyErrorCode.cancelled, error.code)
            assertIs<AuthState.Unauthenticated>(auth.state.value)
            auth.awaitPendingWrites()
            assertNull(storage.get(ACCESS))
        }

    @Test
    fun `authenticate during refresh keeps the newer token`() =
        runBlocking<Unit> {
            // A body delay does nothing on a reply without a body.
            server.enqueue(MockResponse().setResponseCode(401).setHeadersDelay(200, TimeUnit.MILLISECONDS))
            val auth = signedIn()

            val refresh = async(Dispatchers.Default) { auth.refresh() }
            server.takeRequest()
            auth.authenticate(AuthToken("new", "r9", future()))

            assertEquals("new", refresh.await().accessToken)
            assertIs<AuthState.Authenticated>(auth.state.value)
            auth.awaitPendingWrites()
            assertEquals("new", storage.get(ACCESS))
        }

    @Test
    fun `refresh without refresh token or config changes nothing`() =
        runBlocking<Unit> {
            val noToken = provider()
            assertFailsWith<AuthError.RefreshNotConfigured> { noToken.refresh() }

            val noRefreshToken = provider()
            noRefreshToken.restore()
            noRefreshToken.authenticate(AuthToken("a1", null, future()))
            assertFailsWith<AuthError.RefreshNotConfigured> { noRefreshToken.refresh() }
            assertIs<AuthState.Authenticated>(noRefreshToken.state.value)

            val noConfig = provider(config = null)
            noConfig.restore()
            noConfig.authenticate(AuthToken("a1", "r1", future()))
            assertFailsWith<AuthError.RefreshNotConfigured> { noConfig.refresh() }
            noConfig.awaitPendingWrites()
            assertEquals("a1", storage.get(ACCESS))
            assertFalse(noConfig.refreshToken())
            assertEquals(0, server.requestCount)
        }

    @Test
    fun `stored token is restored including refresh token and expiry`() =
        runBlocking<Unit> {
            val expiry = future()
            signedIn(expiresAt = expiry)

            val restored = provider()
            restored.restore()
            restored.restore()

            assertEquals(AuthState.Authenticated(AuthToken("a1", "r1", expiry)), restored.state.value)
        }

    @Test
    fun `an expired stored token restores as Expired and refresh waits for restore`() =
        runBlocking<Unit> {
            signedIn(expiresAt = past())
            server.enqueue(body("""{"access_token":"a2"}"""))

            val expired = provider()
            expired.restore()
            assertIs<AuthState.Expired>(expired.state.value)

            // refresh() straight after construction.
            assertEquals("a2", provider().refresh().accessToken)
        }

    @Test
    fun `authenticate and signOut before restore finishes win`() =
        runBlocking<Unit> {
            val gate = CompletableDeferred<Unit>()
            val backing = InMemoryStorageProvider()
            backing.set("stored", ACCESS)
            val slow =
                object : StorageProvider by backing {
                    override suspend fun <T : Any> get(key: StorageKey<T>): T? {
                        val value = backing.get(key)
                        gate.await()
                        return value
                    }
                }
            val signedOut = provider(slow)
            signedOut.signOut()
            val authenticated = provider(slow)
            authenticated.authenticate(AuthToken("fresh"))
            assertEquals("fresh", authenticated.state.value.token?.accessToken)

            gate.complete(Unit)
            signedOut.restore()
            authenticated.restore()

            assertIs<AuthState.Unauthenticated>(signedOut.state.value)
            assertEquals("fresh", authenticated.state.value.token?.accessToken)
        }

    @Test
    fun `writes happen in call order and clear stale fields`() =
        runBlocking<Unit> {
            val backing = InMemoryStorageProvider()
            val slow =
                object : StorageProvider by backing {
                    override suspend fun <T : Any> set(
                        value: T,
                        key: StorageKey<T>,
                    ) {
                        delay(20)
                        backing.set(value, key)
                    }
                }
            val auth = provider(slow)
            auth.authenticate(AuthToken("a1", "r1", future()))
            auth.signOut()
            auth.authenticate(AuthToken("a2"))

            withTimeout(5_000) { auth.awaitPendingWrites() }

            assertEquals("a2", backing.get(ACCESS))
            assertNull(backing.get(REFRESH))
            assertNull(backing.get(EXPIRES))
        }

    @Test
    fun `a failed write is logged and the state stays`() =
        runBlocking<Unit> {
            val failing =
                object : StorageProvider by InMemoryStorageProvider() {
                    override suspend fun <T : Any> set(
                        value: T,
                        key: StorageKey<T>,
                    ): Unit = error("disk full a1")
                }
            val logger = SpyLogger()
            val auth = JWTAuthProvider(failing, logger = logger)

            auth.authenticate(AuthToken("a1"))
            auth.awaitPendingWrites()

            assertIs<AuthState.Authenticated>(auth.state.value)
            assertTrue("Could not update the stored token" in logger.dump())
            assertFalse("a1" in logger.dump())
        }

    @Test
    fun `decodeJwtExpiry reads base64url payloads with or without padding`() {
        val token = jwt("""{"exp":2000000000,"n":"??>"}""")
        assertEquals(2_000_000_000L, decodeJwtExpiry(token))
        val parts = token.split(".")
        val padded = parts[1] + "=".repeat((4 - parts[1].length % 4) % 4)
        assertEquals(2_000_000_000L, decodeJwtExpiry("${parts[0]}.$padded.sig"))
        assertNull(decodeJwtExpiry("not-a-jwt"))
        assertNull(decodeJwtExpiry(jwt("""{"sub":"x"}""")))
    }

    @Test
    fun `expiry comes from the JWT when expires_in is absent`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"${jwt("""{"exp":2000000000}""")}"}"""))
            assertEquals(SyzygyTimestamp(2_000_000_000_000), signedIn().refresh().expiresAt)
        }

    @Test
    fun `biometrics use the injected authenticator`() =
        runBlocking<Unit> {
            val none = provider()
            assertFalse(none.canUseBiometric())
            assertFalse(none.authenticateWithBiometric("why"))

            val reasons = mutableListOf<String>()
            val working =
                object : BiometricAuthenticator {
                    override fun isAvailable() = true

                    override suspend fun authenticate(reason: String) = reasons.add(reason)
                }
            val auth = JWTAuthProvider(storage, biometricAuthenticator = working)
            assertTrue(auth.canUseBiometric())
            assertTrue(auth.authenticateWithBiometric("Unlock"))
            assertEquals(listOf("Unlock"), reasons)

            val broken =
                object : BiometricAuthenticator {
                    override fun isAvailable(): Boolean = error("boom")

                    override suspend fun authenticate(reason: String): Boolean = error("boom")
                }
            val failing = JWTAuthProvider(storage, biometricAuthenticator = broken)
            assertFalse(failing.canUseBiometric())
            assertFalse(failing.authenticateWithBiometric("why"))
        }

    /** Holds every write and delete until [gate] opens; [started] completes when one is waiting. */
    private class GatedStorage(
        private val backing: InMemoryStorageProvider = InMemoryStorageProvider(),
    ) : StorageProvider by backing {
        @Volatile
        var gate = CompletableDeferred(Unit)

        @Volatile
        var started = CompletableDeferred<Unit>()

        fun hold() {
            gate = CompletableDeferred()
            started = CompletableDeferred()
        }

        override suspend fun <T : Any> set(
            value: T,
            key: StorageKey<T>,
        ) {
            started.complete(Unit)
            gate.await()
            backing.set(value, key)
        }

        override suspend fun <T : Any> remove(key: StorageKey<T>) {
            started.complete(Unit)
            gate.await()
            backing.remove(key)
        }
    }

    private suspend fun gatedAuth(store: GatedStorage): JWTAuthProvider =
        provider(store).also {
            it.restore()
            it.authenticate(AuthToken("a1", "r1", future()))
            it.awaitPendingWrites()
            store.hold()
        }

    @Test
    fun `refresh returns only after the new token is stored`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2","refresh_token":"r2"}"""))
            val store = GatedStorage()
            val auth = gatedAuth(store)

            val refresh = async(Dispatchers.Default) { auth.refresh() }
            withTimeout(5_000) { store.started.await() }
            // A caller arriving during the write shares the same refresh.
            val late = async(Dispatchers.Default) { auth.refresh() }
            delay(100)
            assertFalse(refresh.isCompleted)
            assertFalse(late.isCompleted)

            store.gate.complete(Unit)

            assertEquals("a2", withTimeout(5_000) { refresh.await() }.accessToken)
            assertEquals("a2", late.await().accessToken)
            assertEquals("a2", store.get(ACCESS))
            assertEquals("r2", store.get(REFRESH))
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `a rejected refresh throws only after the token is removed`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setResponseCode(401))
            val store = GatedStorage()
            val auth = gatedAuth(store)

            val refresh = async(Dispatchers.Default) { runCatching { auth.refresh() } }
            withTimeout(5_000) { store.started.await() }
            delay(100)
            assertFalse(refresh.isCompleted)

            store.gate.complete(Unit)

            assertIs<AuthError.RefreshRejected>(withTimeout(5_000) { refresh.await() }.exceptionOrNull())
            assertNull(store.get(ACCESS))
            assertNull(store.get(REFRESH))
            assertNull(store.get(EXPIRES))
        }

    @Test
    fun `a sign in while a rejected token is removed returns the new token, to joined callers too`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setResponseCode(401))
            val store = GatedStorage()
            val auth = gatedAuth(store)

            val first = async(Dispatchers.Default) { auth.refresh() }
            withTimeout(5_000) { store.started.await() }
            // The old token is already gone here, yet this joins the running refresh.
            val second = async(Dispatchers.Default) { auth.refresh() }
            delay(100)
            assertFalse(second.isCompleted)
            auth.authenticate(AuthToken("b1", "rb", future()))
            store.gate.complete(Unit)

            assertEquals("b1", withTimeout(5_000) { first.await() }.accessToken)
            assertEquals("b1", second.await().accessToken)
            auth.awaitPendingWrites()
            assertEquals("b1", store.get(ACCESS))
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `a second refresh while a rejected token is removed is rejected as well`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setResponseCode(401))
            val store = GatedStorage()
            val auth = gatedAuth(store)

            val first = async(Dispatchers.Default) { runCatching { auth.refresh() } }
            withTimeout(5_000) { store.started.await() }
            val second = async(Dispatchers.Default) { runCatching { auth.refresh() } }
            delay(100)
            store.gate.complete(Unit)

            assertIs<AuthError.RefreshRejected>(withTimeout(5_000) { first.await() }.exceptionOrNull())
            assertIs<AuthError.RefreshRejected>(second.await().exceptionOrNull())
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `sign out then sign in during a refresh returns the newer token`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2"}""").setBodyDelay(200, TimeUnit.MILLISECONDS))
            val auth = signedIn()

            val refresh = async(Dispatchers.Default) { auth.refresh() }
            server.takeRequest()
            auth.signOut()
            auth.authenticate(AuthToken("b1", "rb", future()))

            assertEquals("b1", withTimeout(5_000) { refresh.await() }.accessToken)
            auth.awaitPendingWrites()
            assertEquals("b1", storage.get(ACCESS))
        }

    @Test
    fun `sign out during the write still wins`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2"}"""))
            val store = GatedStorage()
            val auth = gatedAuth(store)

            val refresh = async(Dispatchers.Default) { runCatching { auth.refresh() } }
            withTimeout(5_000) { store.started.await() }
            auth.signOut()
            store.gate.complete(Unit)

            assertIs<AuthError.RefreshCancelled>(withTimeout(5_000) { refresh.await() }.exceptionOrNull())
            auth.awaitPendingWrites()
            assertIs<AuthState.Unauthenticated>(auth.state.value)
            assertNull(store.get(ACCESS))
            assertNull(store.get(REFRESH))
        }

    @Test
    fun `a failed write after refresh is logged without values and the token is returned`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"secret-a2"}"""))
            val failing =
                object : StorageProvider by InMemoryStorageProvider() {
                    override suspend fun <T : Any> set(
                        value: T,
                        key: StorageKey<T>,
                    ): Unit = error("disk full $value")
                }
            val logger = SpyLogger()
            val auth = JWTAuthProvider(failing, config(), logger = logger)
            auth.restore()
            auth.authenticate(AuthToken("a1", "r1", future()))

            assertEquals("secret-a2", auth.refresh().accessToken)

            assertTrue("Could not update the stored token" in logger.dump())
            assertFalse("secret-a2" in logger.dump())
        }

    @Test
    fun `expiry is computed and checked with the given clock`() =
        runBlocking<Unit> {
            server.enqueue(body("""{"access_token":"a2","expires_in":60}"""))
            val clock = ManualClock()
            val auth = JWTAuthProvider(clock, storage, config())
            auth.restore()
            // Long past by the system clock, still ahead of this one.
            auth.authenticate(AuthToken("a1", "r1", SyzygyTimestamp(clock.millis + 1_000)))
            auth.awaitPendingWrites()

            val restored = JWTAuthProvider(clock, storage, config())
            restored.restore()
            assertIs<AuthState.Authenticated>(restored.state.value)
            assertEquals(SyzygyTimestamp(clock.millis + 60_000), auth.refresh().expiresAt)

            clock.millis += 120_000
            val later = JWTAuthProvider(clock, storage, config())
            later.restore()
            assertIs<AuthState.Expired>(later.state.value)
        }

    @Test
    fun `the refresh token is sent over https, or http to this device, only`() =
        runBlocking<Unit> {
            val sent = mutableListOf<String>()
            val client =
                object : NetworkClientProtocol {
                    override suspend fun execute(request: NetworkRequest): NetworkResponse {
                        sent += request.url
                        return NetworkResponse(200, """{"access_token":"a2"}""".toByteArray(), emptyMap())
                    }

                    override fun dispose() = Unit
                }

            suspend fun refresh(endpoint: String): AuthToken {
                val auth = JWTAuthProvider(InMemoryStorageProvider(), TokenRefreshConfig(endpoint), client)
                auth.authenticate(AuthToken("a1", "r1"))
                return auth.refresh()
            }

            val refused = listOf("http://api.example.com/t", "http://10.0.2.2/t", "http://localhost.evil.test/t")
            refused.forEach { endpoint ->
                val error = assertFailsWith<AuthError.RefreshFailed> { refresh(endpoint) }
                assertEquals("insecure_url", error.code.rawValue)
            }
            assertTrue(sent.isEmpty())

            val allowed = listOf("https://api.example.com/t", "http://localhost:8080/t", "http://127.0.0.1/t")
            allowed.forEach { assertEquals("a2", refresh(it).accessToken) }
            assertEquals(allowed, sent)
        }
}
