package com.syzygy.services

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.syzygy.services.auth.AndroidBiometricAuthenticator
import com.syzygy.services.auth.JWTAuthProvider
import com.syzygy.services.deviceservices.AndroidDeviceProvider
import com.syzygy.services.persistence.SecureStorageProvider
import com.syzygy.services.pushnotifications.NotificationPayload
import com.syzygyhub.foundation.contracts.auth.AuthState
import com.syzygyhub.foundation.contracts.auth.AuthToken
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.SyzygyStorageError
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyStore

private const val NAME = "com.syzygy.services.instrumented"
private val KEY = StorageKey.string("k")

/** Runs on a device: the real Android Keystore and system APIs. */
@RunWith(AndroidJUnit4::class)
class DeviceStorageTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun raw() = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    @Test
    fun keystoreRoundTripIsEncryptedAndSurvivesANewInstance(): Unit =
        runBlocking {
            SecureStorageProvider(context, NAME).clear()
            SecureStorageProvider(context, NAME).set("top-secret", KEY)
            val first = raw().getString("syzygy.secure.k", null)!!
            assertFalse(first.contains("top-secret"))
            assertEquals("top-secret", SecureStorageProvider(context, NAME).get(KEY))
            SecureStorageProvider(context, NAME).set("top-secret", KEY)
            assertNotEquals(first, raw().getString("syzygy.secure.k", null))

            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertNull("key material must not be readable", keyStore.getKey(NAME, null).encoded)

            SecureStorageProvider(context, NAME).clear()
            assertNull(SecureStorageProvider(context, NAME).get(KEY))
        }

    @Test
    fun aLostKeyMakesTheReadThrow(): Unit =
        runBlocking {
            val storage = SecureStorageProvider(context, NAME)
            storage.set("value", KEY)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(NAME)
            val error = runCatching { storage.get(KEY) }.exceptionOrNull()
            assertTrue("$error", error is SyzygyStorageError)
            storage.clear()
        }

    @Test
    fun theDefaultAuthProviderPersistsTheWholeToken(): Unit =
        runBlocking {
            val token = AuthToken("a1", "r1", SyzygyTimestamp(System.currentTimeMillis() + 3_600_000))
            val auth = JWTAuthProvider(context)
            auth.restore()
            auth.authenticate(token)
            auth.awaitPendingWrites()

            val restored = JWTAuthProvider(context)
            restored.restore()
            assertEquals(AuthState.Authenticated(token), restored.state.value)
            restored.signOut()
            restored.awaitPendingWrites()
        }

    @Test
    fun deviceAndBiometricApisAnswer() {
        val device = AndroidDeviceProvider(context)
        assertEquals(device.deviceId, AndroidDeviceProvider(context).deviceId)
        assertTrue(device.appVersion.isNotEmpty())
        assertTrue(device.osVersion.isNotEmpty())
        // A fresh emulator has nothing enrolled; this must answer without throwing.
        AndroidBiometricAuthenticator(context).isAvailable()
        assertEquals("""[1]""", NotificationPayload.parse(mapOf("l" to listOf(1))).data["l"])
    }
}
