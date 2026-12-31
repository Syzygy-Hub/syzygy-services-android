package com.syzygy.services.connectivity

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.syzygyhub.foundation.contracts.connectivity.ConnectivityProvider
import com.syzygyhub.foundation.contracts.connectivity.ConnectivityState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The system calls behind [AndroidConnectivityProvider]. Each value says whether the default network is usable. */
internal interface DefaultNetworkSource {
    /** Calls [onChange] for every later change of the default network. */
    fun register(onChange: (Boolean) -> Unit)

    /** The default network now; `false` when there is none. */
    fun current(): Boolean

    fun unregister()
}

/** Usable means the network has both the INTERNET and VALIDATED capabilities. */
internal fun isUsable(
    hasInternet: Boolean,
    isValidated: Boolean,
): Boolean = hasInternet && isValidated

private class SystemNetworkSource(
    context: Context,
) : DefaultNetworkSource {
    private val appContext = context.applicationContext ?: context
    private val manager by lazy { appContext.getSystemService(ConnectivityManager::class.java) }
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun register(onChange: (Boolean) -> Unit) {
        val added =
            object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) = onChange(usable(networkCapabilities))

                // Sent for the default network only when nothing replaces it.
                override fun onLost(network: Network) = onChange(false)
            }
        manager.registerDefaultNetworkCallback(added)
        callback = added
    }

    // Without a network the callback stays silent, so the first state is read here.
    override fun current(): Boolean = manager.activeNetwork?.let(manager::getNetworkCapabilities)?.let(::usable) == true

    override fun unregister() {
        callback?.let(manager::unregisterNetworkCallback)
        callback = null
    }

    private fun usable(capabilities: NetworkCapabilities): Boolean =
        isUsable(
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        )
}

/**
 * [ConnectivityProvider] that follows the device's default network.
 *
 * [state] is [ConnectivityState.CONNECTED] when that network has both the INTERNET
 * and VALIDATED capabilities, otherwise [ConnectivityState.DISCONNECTED]; with no
 * network it is disconnected. It stays [ConnectivityState.UNKNOWN] when the system
 * refuses access with a [SecurityException]. The library manifest declares
 * `ACCESS_NETWORK_STATE`.
 *
 * Call [dispose] to remove the system callback; [state] no longer changes after that.
 */
class AndroidConnectivityProvider internal constructor(
    private val source: DefaultNetworkSource,
) : ConnectivityProvider {
    constructor(context: Context) : this(SystemNetworkSource(context))

    private val lock = Any()
    private val mutableState = MutableStateFlow(ConnectivityState.UNKNOWN)

    // Both guarded by lock.
    private var reported = false
    private var disposed = false

    override val state: StateFlow<ConnectivityState> = mutableState.asStateFlow()

    override val isConnected: Boolean get() = mutableState.value == ConnectivityState.CONNECTED

    init {
        try {
            source.register { usable ->
                synchronized(lock) {
                    reported = true
                    publish(usable)
                }
            }
            val initial = source.current()
            // A callback that already arrived is newer than this reading.
            synchronized(lock) { if (!reported) publish(initial) }
        } catch (_: SecurityException) {
            // Left as it is: unknown.
        }
    }

    override fun dispose() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
        }
        // The system throws when the callback was never registered or is already gone.
        runCatching { source.unregister() }
    }

    // Called with lock held. StateFlow tells its collectors only about changes.
    private fun publish(usable: Boolean) {
        if (disposed) return
        mutableState.value = if (usable) ConnectivityState.CONNECTED else ConnectivityState.DISCONNECTED
    }
}
