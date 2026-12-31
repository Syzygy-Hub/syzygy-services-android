package com.syzygy.services.pushnotifications

import com.syzygy.services.testing.InMemoryStorageProvider
import com.syzygy.services.testing.StubPushAdapter
import com.syzygy.services.testing.StubPushProvider
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PushProviderTest {
    private val provider = DefaultPushProvider()

    @Test
    fun `parses APNs payloads`() {
        val payload =
            NotificationPayload.parse(
                mapOf("aps" to mapOf("alert" to mapOf("title" to "T", "body" to "B")), "route" to "/a", "n" to 1),
            )
        assertEquals("T", payload.title)
        assertEquals("B", payload.body)
        assertEquals("/a", payload.route)
        assertEquals(mapOf("route" to "/a", "n" to "1"), payload.data)
        assertEquals("plain", NotificationPayload.fromJson("""{"aps":{"alert":"plain"}}""").body)
    }

    @Test
    fun `parses FCM payloads`() {
        val payload =
            NotificationPayload.parse(
                mapOf(
                    "notification" to mapOf("title" to "T", "body" to "B"),
                    "data" to mapOf("deeplink" to "app://x"),
                ),
            )
        assertEquals("T", payload.title)
        assertEquals("B", payload.body)
        assertEquals("app://x", payload.route)
    }

    @Test
    fun `flat maps keep non-string values as JSON text`() {
        val json = """{"title":"Hi","flag":true,"list":[1,"a"],"obj":{"k":null},"url":"u","route":""}"""
        val payload = NotificationPayload.fromJson(json)
        assertEquals("Hi", payload.title)
        assertNull(payload.body)
        assertEquals("true", payload.data["flag"])
        assertEquals("""[1,"a"]""", payload.data["list"])
        assertEquals("""{"k":null}""", payload.data["obj"])
        assertEquals("u", payload.route)
        assertEquals(json, payload.rawPayload)
    }

    @Test
    fun `malformed input never crashes`() {
        listOf("", "nonsense", "[1,2]", "{\"a\":", "null", "[".repeat(100_000), "{\"aps\":5}").forEach {
            NotificationPayload.fromJson(it)
        }
        NotificationPayload.parse(mapOf("aps" to mapOf("alert" to 4), "data" to "x", "notification" to 3, null.toString() to null))
    }

    @Test
    fun `builder still works`() {
        val payload = NotificationPayload.build(title = "a") { data("url", "u") }
        assertEquals("u", payload.route)
    }

    @Test
    fun `permission registers the adapter token and unregister forgets it`() =
        runTest {
            val adapter = StubPushAdapter(token = "t1")
            val push = StubPushProvider(adapter)
            val tokens = mutableListOf<String?>()
            push.addTokenListener { tokens.add(it) }
            assertNull(push.deviceToken)

            assertTrue(push.requestPermission())
            push.registerToken("t1")
            assertEquals<String?>("t1", push.deviceToken)
            push.unregister()

            assertNull(push.deviceToken)
            assertEquals(listOf("t1", null), tokens)
            adapter.permissionGranted = false
            assertFalse(push.requestPermission())
            assertNull(push.deviceToken)
            assertFalse(provider.requestPermission())
        }

    @Test
    fun `the token is persisted, restored and removed`() =
        runBlocking<Unit> {
            val storage = InMemoryStorageProvider()
            val key = StorageKey.string("com.syzygy.push.deviceToken")
            val first = DefaultPushProvider(storage = storage)
            first.registerToken("t1")
            first.awaitPendingWrites()
            assertEquals("t1", storage.get(key))

            val second = DefaultPushProvider(storage = storage)
            second.restore()
            assertEquals("t1", second.deviceToken)
            second.unregister()
            second.awaitPendingWrites()
            assertNull(storage.get(key))
        }

    @Test
    fun `register and unregister before the restore finishes win`() =
        runBlocking<Unit> {
            val key = StorageKey.string("com.syzygy.push.deviceToken")
            val gate = CompletableDeferred<Unit>()

            // One store each: nothing orders the writes of two providers.
            suspend fun slow(backing: StorageProvider): StorageProvider {
                backing.set("old", key)
                return object : StorageProvider by backing {
                    override suspend fun <T : Any> get(key: StorageKey<T>): T? {
                        val value = backing.get(key)
                        gate.await()
                        return value
                    }
                }
            }
            val registeredStore = InMemoryStorageProvider()
            val unregisteredStore = InMemoryStorageProvider()
            val registered = DefaultPushProvider(storage = slow(registeredStore))
            registered.registerToken("new")
            val unregistered = DefaultPushProvider(storage = slow(unregisteredStore))
            unregistered.unregister()
            gate.complete(Unit)
            registered.restore()
            unregistered.restore()
            registered.awaitPendingWrites()
            unregistered.awaitPendingWrites()

            assertEquals("new", registered.deviceToken)
            assertEquals("new", registeredStore.get(key))
            assertNull(unregistered.deviceToken)
            assertNull(unregisteredStore.get(key))
        }

    @Test
    fun `received and tapped go to their own listeners until unsubscribed`() {
        val received = mutableListOf<String?>()
        val tapped = mutableListOf<String?>()
        provider.addReceivedListener { error("broken listener") }
        val subscription = provider.addReceivedListener { received.add(it.title) }
        provider.addTapListener { tapped.add(it.title) }

        provider.handleNotification(mapOf("title" to "r"))
        provider.handleNotificationTap("""{"title":"t"}""")
        subscription.unsubscribe()
        provider.handleNotification(mapOf("title" to "again"))

        assertEquals(listOf<String?>("r"), received)
        assertEquals(listOf<String?>("t"), tapped)
    }

    @Test
    fun `the latest early tap is delivered once to the first listener`() {
        provider.handleNotificationTap(mapOf("title" to "old"))
        provider.handleNotificationTap(mapOf("title" to "new"))
        val first = mutableListOf<String?>()
        val second = mutableListOf<String?>()
        provider.addTapListener { first.add(it.title) }
        provider.addTapListener { second.add(it.title) }
        assertEquals(listOf<String?>("new"), first)
        assertEquals(emptyList<String?>(), second)
    }
}
