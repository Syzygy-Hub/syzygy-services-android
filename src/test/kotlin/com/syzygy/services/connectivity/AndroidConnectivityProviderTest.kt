package com.syzygy.services.connectivity

import com.syzygyhub.foundation.contracts.connectivity.ConnectivityState
import com.syzygyhub.foundation.contracts.connectivity.ConnectivityState.CONNECTED
import com.syzygyhub.foundation.contracts.connectivity.ConnectivityState.DISCONNECTED
import com.syzygyhub.foundation.contracts.connectivity.ConnectivityState.UNKNOWN
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeSource(
    var usable: Boolean = true,
    private val denied: Boolean = false,
    /** A callback that arrives while the first state is being read. */
    private val duringRead: Boolean? = null,
) : DefaultNetworkSource {
    var onChange: ((Boolean) -> Unit)? = null
    var unregistered = 0

    override fun register(onChange: (Boolean) -> Unit) {
        if (denied) throw SecurityException("no permission")
        this.onChange = onChange
    }

    override fun current(): Boolean {
        duringRead?.let { onChange?.invoke(it) }
        return usable
    }

    override fun unregister() {
        unregistered++
        check(unregistered == 1) { "already unregistered" }
    }

    fun change(usable: Boolean) = onChange!!.invoke(usable)
}

class AndroidConnectivityProviderTest {
    @Test
    fun `only a network with INTERNET and VALIDATED is usable`() {
        assertTrue(isUsable(hasInternet = true, isValidated = true))
        assertFalse(isUsable(hasInternet = true, isValidated = false))
        assertFalse(isUsable(hasInternet = false, isValidated = true))
        assertFalse(isUsable(hasInternet = false, isValidated = false))
    }

    @Test
    fun `the first state is read at once, and no network is disconnected`() {
        assertEquals(CONNECTED, AndroidConnectivityProvider(FakeSource(usable = true)).state.value)
        val offline = AndroidConnectivityProvider(FakeSource(usable = false))
        assertEquals(DISCONNECTED, offline.state.value)
        assertFalse(offline.isConnected)
    }

    @Test
    fun `a callback during the first read wins`() {
        val provider = AndroidConnectivityProvider(FakeSource(usable = true, duringRead = false))

        assertEquals(DISCONNECTED, provider.state.value)
    }

    @Test
    fun `a listener gets the current state and then only changes`() =
        runBlocking<Unit> {
            val source = FakeSource()
            val provider = AndroidConnectivityProvider(source)
            val seen = mutableListOf<ConnectivityState>()
            val job = launch(Dispatchers.Unconfined, CoroutineStart.UNDISPATCHED) { provider.state.collect(seen::add) }

            listOf(true, true, false, false, true).forEach(source::change)

            assertEquals(listOf(CONNECTED, DISCONNECTED, CONNECTED), seen)
            assertTrue(provider.isConnected)
            job.cancel()
        }

    @Test
    fun `a SecurityException leaves the state unknown`() {
        val provider = AndroidConnectivityProvider(FakeSource(denied = true))

        assertEquals(UNKNOWN, provider.state.value)
        assertFalse(provider.isConnected)
        provider.dispose()
        provider.dispose()
    }

    @Test
    fun `nothing is emitted after dispose, which may be called twice`() {
        val source = FakeSource()
        val provider = AndroidConnectivityProvider(source)

        provider.dispose()
        provider.dispose()
        source.change(false)

        assertEquals(CONNECTED, provider.state.value)
        assertEquals(1, source.unregistered)
    }
}
