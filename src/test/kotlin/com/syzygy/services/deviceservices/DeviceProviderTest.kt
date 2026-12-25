package com.syzygy.services.deviceservices

import com.syzygy.services.persistence.SharedPreferencesStorageProvider
import com.syzygy.services.support.FakeSharedPreferences
import com.syzygyhub.foundation.contracts.storage.SyzygyStorageError
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DeviceProviderTest {
    private val preferences = FakeSharedPreferences()

    private fun provider(version: () -> String? = { "2.3.1" }) = AndroidDeviceProvider({ preferences }, version)

    @Test
    fun `deviceId is generated once and persisted under its key`() {
        val id = provider().deviceId
        assertTrue(id.isNotEmpty())
        assertEquals(id, provider().deviceId)
        assertEquals(id, preferences.values["syzygy.device.uuid"])
    }

    @Test
    fun `deviceId throws when it cannot be saved`() {
        preferences.failCommits = true
        assertFailsWith<SyzygyStorageError> { provider().deviceId }
    }

    @Test
    fun `appVersion is the app's version or unknown`() {
        assertEquals("2.3.1", provider().appVersion)
        assertEquals("unknown", provider { null }.appVersion)
        assertEquals("unknown", provider { error("no package") }.appVersion)
    }

    @Test
    fun `platform is android`() {
        assertEquals("android", provider().platform)
    }

    @Test
    fun `clearing storage keeps the device ID`() =
        runTest {
            val id = provider().deviceId
            SharedPreferencesStorageProvider { preferences }.clear()
            assertEquals(id, provider().deviceId)
        }
}
