package com.syzygy.services.persistence

import com.syzygy.services.support.FakeSharedPreferences
import com.syzygy.services.testing.InMemoryStorageProvider
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import com.syzygyhub.foundation.contracts.storage.SyzygyStorageError
import kotlinx.coroutines.test.runTest
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

private val NAME = StorageKey.string("name")
private val COUNT = StorageKey.int("count")

class StorageProviderTest {
    private val preferences = FakeSharedPreferences()
    private val key = aesKey()
    private val secure = SecureStorageProvider({ preferences }, { key })
    private val plain = SharedPreferencesStorageProvider { preferences }

    private suspend fun roundTrip(storage: StorageProvider) {
        assertNull(storage.get(NAME))
        assertEquals(7, storage.get(StorageKey.int("missing", 7)))
        storage.set("Ada", NAME)
        storage.set(3, COUNT)
        assertEquals("Ada", storage.get(NAME))
        assertEquals(3, storage.get(COUNT))
        storage.remove(NAME)
        assertNull(storage.get(NAME))
        storage.clear()
        assertNull(storage.get(COUNT))
    }

    @Test
    fun `all providers round trip, remove and clear`() =
        runTest {
            roundTrip(secure)
            roundTrip(plain)
            roundTrip(InMemoryStorageProvider())
        }

    @Test
    fun `clear removes only what the provider wrote`() =
        runTest {
            preferences.values["app.setting"] = "keep"
            preferences.values["syzygy.device.uuid"] = "device"
            plain.set("p", NAME)
            secure.set("s", NAME)

            plain.clear()
            assertEquals("s", secure.get(NAME))
            secure.clear()

            assertEquals(setOf("app.setting", "syzygy.device.uuid"), preferences.values.keys.toSet())
        }

    @Test
    fun `secure values are encrypted with a fresh IV each time`() =
        runTest {
            secure.set("top-secret", NAME)
            val first = preferences.values["syzygy.secure.name"] as String
            secure.set("top-secret", NAME)
            assertFalse("top-secret" in first)
            assertNotEquals(first, preferences.values["syzygy.secure.name"])
        }

    @Test
    fun `secure read with another key or a moved ciphertext throws`() =
        runTest {
            secure.set("value", NAME)
            assertFailsWith<SyzygyStorageError> { SecureStorageProvider({ preferences }, { aesKey() }).get(NAME) }

            preferences.values["syzygy.secure.other"] = preferences.values.getValue("syzygy.secure.name")
            assertFailsWith<SyzygyStorageError> { secure.get(StorageKey.string("other")) }
        }

    @Test
    fun `failed writes and deletes throw`() =
        runTest {
            preferences.failCommits = true
            assertFailsWith<SyzygyStorageError> { secure.set("v", NAME) }
            assertFailsWith<SyzygyStorageError> { secure.remove(NAME) }
            assertFailsWith<SyzygyStorageError> { plain.set("v", NAME) }
        }

    @Test
    fun `wrong stored type throws decoding error`() =
        runTest {
            val memory = InMemoryStorageProvider()
            memory.set("abc", NAME)
            assertFailsWith<SyzygyStorageError> { memory.get(StorageKey.int("name")) }
        }
}
