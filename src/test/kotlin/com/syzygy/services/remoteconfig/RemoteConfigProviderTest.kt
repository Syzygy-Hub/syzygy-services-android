package com.syzygy.services.remoteconfig

import com.syzygyhub.foundation.contracts.logging.LogEntry
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spy logger that accumulates all log entries for assertion. */
private class SpyLogger : LoggerProtocol {
    val entries = mutableListOf<LogEntry>()

    override fun log(entry: LogEntry) {
        entries.add(entry)
    }
}

class RemoteConfigProviderTest {
    @Test
    fun `default values returned when key absent`() {
        val provider = NetworkRemoteConfigProvider(defaults = emptyMap())
        assertEquals("", provider.getString("missing"))
        assertEquals(0, provider.getInt("missing"))
        assertEquals(false, provider.getBoolean("missing"))
        assertEquals(0.0, provider.getDouble("missing"))
    }

    @Test
    fun `setValue then getString returns value`() {
        val provider = NetworkRemoteConfigProvider()
        provider.setValue("greeting", "hello")
        assertEquals("hello", provider.getString("greeting"))
    }

    @Test
    fun `typed getters read JSON types without converting strings`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setBody("""{"n":5,"d":1.5,"b":true,"s":"5","t":"true","o":{"a":1},"l":[1],"w":4.0,"big":3000000000}"""),
            )
            val provider =
                NetworkRemoteConfigProvider(
                    com.syzygy.services.networking.OkHttpNetworkClient(),
                    server.url("/config").toString(),
                )
            provider.fetch()
            assertEquals(5, provider.getInt("n", -1))
            assertEquals(1.5, provider.getDouble("d"))
            assertEquals(5.0, provider.getDouble("n"))
            assertEquals(true, provider.getBoolean("b"))
            assertEquals(4, provider.getInt("w", -1))
            assertEquals(-1, provider.getInt("s", -1))
            assertEquals(-1, provider.getInt("d", -1))
            assertEquals(-1, provider.getInt("big", -1))
            assertEquals(false, provider.getBoolean("t"))
            assertEquals("def", provider.getString("n", "def"))
            listOf("o", "l").forEach {
                assertEquals(-1, provider.getInt(it, -1))
                assertEquals("def", provider.getString(it, "def"))
            }
            server.shutdown()
        }

    @Test
    fun `a successful fetch leaves exactly defaults plus the latest response`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            val response = okhttp3.mockwebserver.MockResponse()
            server.enqueue(response.clone().setBody("""{"a":1,"b":2,"c":3}"""))
            server.enqueue(response.clone().setBody("""{"b":20,"c":null}"""))
            val provider =
                NetworkRemoteConfigProvider(
                    com.syzygy.services.networking.OkHttpNetworkClient(),
                    server.url("/config").toString(),
                    defaults = mapOf("a" to -1, "c" to -3),
                    cacheTtlSeconds = 0,
                )
            provider.setValue("local", 9)
            provider.fetch()
            assertEquals(listOf(1, 2, 3, 0), listOf("a", "b", "c", "local").map { provider.getInt(it) })
            provider.fetch()
            assertEquals(listOf(-1, 20, -3), listOf("a", "b", "c").map { provider.getInt(it) })
            server.shutdown()
        }

    @Test
    fun `a failed or non-object fetch keeps values and lastFetchTime`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            val response = okhttp3.mockwebserver.MockResponse()
            server.enqueue(response.clone().setBody("""{"k":"v"}"""))
            server.enqueue(response.clone().setBody("""["k"]"""))
            server.enqueue(response.clone().setBody("<html>"))
            server.enqueue(response.clone().setResponseCode(500).setBody("""{"k":"bad"}"""))
            var now = 1_000L
            val provider =
                NetworkRemoteConfigProvider(
                    com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 0),
                    server.url("/config").toString(),
                    cacheTtlSeconds = 0,
                    clock = { now },
                )
            provider.fetch()
            repeat(3) {
                now += 5_000
                provider.fetch()
            }
            assertEquals(4, server.requestCount)
            assertEquals("v", provider.getString("k"))
            assertEquals(1_000L, provider.lastFetchTime?.millisecondsSinceEpoch)
            server.shutdown()
        }

    @Test
    fun `defaults map is used as initial values`() {
        val provider = NetworkRemoteConfigProvider(defaults = mapOf("env" to "staging"))
        assertEquals("staging", provider.getString("env"))
    }

    @Test
    fun `lastFetchTime is null before any fetch`() {
        val provider = NetworkRemoteConfigProvider()
        assertNull(provider.lastFetchTime)
    }

    @Test
    fun `fetch with no networkClient is a no-op`() =
        runTest {
            val provider = NetworkRemoteConfigProvider()
            provider.fetch() // should not throw
            assertNull(provider.lastFetchTime)
        }

    @Test
    fun `fetch with real server updates lastFetchTime`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"theme":"dark","max_retries":5}"""),
            )
            val client = com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 1)
            val provider =
                NetworkRemoteConfigProvider(
                    networkClient = client,
                    configUrl = server.url("/config").toString(),
                )
            provider.fetch()
            assertNotNull(provider.lastFetchTime)
            assertEquals("dark", provider.getString("theme"))
            assertEquals(5, provider.getInt("max_retries"))
            server.shutdown()
        }

    // ------------------------------------------------------------------
    // Cache TTL tests (ITEM 3)
    // ------------------------------------------------------------------

    @Test
    fun `cacheTtlSeconds defaults to 3600`() {
        val provider = NetworkRemoteConfigProvider()
        assertEquals(3600L, provider.cacheTtlSeconds)
    }

    @Test
    fun `fetch skips network call when cache is within TTL`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            // First response seeds the cache
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"color":"blue"}"""),
            )
            var fakeNow = System.currentTimeMillis()
            val client = com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 1)
            val provider =
                NetworkRemoteConfigProvider(
                    networkClient = client,
                    configUrl = server.url("/config").toString(),
                    cacheTtlSeconds = 60L,
                    clock = { fakeNow },
                )

            // First fetch — hits network
            provider.fetch()
            assertEquals(1, server.requestCount)
            assertEquals("blue", provider.getString("color"))

            // Advance time by 30 seconds (within TTL of 60s)
            fakeNow += 30_000

            // Second fetch — should use cache, not hit network
            provider.fetch()
            assertEquals(1, server.requestCount, "Should still be 1 request — cache is fresh")

            server.shutdown()
        }

    @Test
    fun `fetch hits network when cache is stale (beyond TTL)`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"color":"red"}"""),
            )
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"color":"green"}"""),
            )
            var fakeNow = System.currentTimeMillis()
            val client = com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 1)
            val provider =
                NetworkRemoteConfigProvider(
                    networkClient = client,
                    configUrl = server.url("/config").toString(),
                    cacheTtlSeconds = 60L,
                    clock = { fakeNow },
                )

            // First fetch
            provider.fetch()
            assertEquals("red", provider.getString("color"))
            assertEquals(1, server.requestCount)

            // Advance 90 seconds — beyond the 60s TTL
            fakeNow += 90_000

            // Second fetch — cache is stale, must hit network
            provider.fetch()
            assertEquals(2, server.requestCount, "Should have made a second network request")
            assertEquals("green", provider.getString("color"))

            server.shutdown()
        }

    // ------------------------------------------------------------------
    // MED-09: Logger spy tests
    // ------------------------------------------------------------------

    @Test
    fun `logger warning is emitted on fetch failure`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            // Return a non-success status to trigger the warning path
            server.enqueue(
                okhttp3.mockwebserver.MockResponse().setResponseCode(503).setBody("unavailable"),
            )
            val spy = SpyLogger()
            val client = com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 1)
            val provider =
                NetworkRemoteConfigProvider(
                    networkClient = client,
                    configUrl = server.url("/config").toString(),
                    logger = spy,
                )
            provider.fetch()
            assertTrue(
                spy.entries.any { it.message.contains("fetch failed") },
                "Logger should have recorded a warning on fetch failure",
            )
            server.shutdown()
        }

    @Test
    fun `no logger entries when fetch succeeds`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"key":"value"}"""),
            )
            val spy = SpyLogger()
            val client = com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 1)
            val provider =
                NetworkRemoteConfigProvider(
                    networkClient = client,
                    configUrl = server.url("/config").toString(),
                    logger = spy,
                )
            provider.fetch()
            assertTrue(
                spy.entries.none { it.message.contains("fetch failed") },
                "No warning should be logged on successful fetch",
            )
            server.shutdown()
        }

    @Test
    fun `fetch always hits network on first call when lastFetchTime is null`() =
        runTest {
            val server = okhttp3.mockwebserver.MockWebServer()
            server.start()
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"k":"v"}"""),
            )
            val client = com.syzygy.services.networking.OkHttpNetworkClient(maxRetries = 1)
            val provider =
                NetworkRemoteConfigProvider(
                    networkClient = client,
                    configUrl = server.url("/config").toString(),
                    cacheTtlSeconds = 3600L,
                )
            assertNull(provider.lastFetchTime)
            provider.fetch()
            assertNotNull(provider.lastFetchTime)
            assertEquals(1, server.requestCount)
            server.shutdown()
        }
}
