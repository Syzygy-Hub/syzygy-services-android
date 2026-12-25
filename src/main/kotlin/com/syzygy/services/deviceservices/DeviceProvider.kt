package com.syzygy.services.deviceservices

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.syzygy.services.persistence.commitOrThrow
import com.syzygy.services.persistence.lazyPreferences
import com.syzygyhub.foundation.primitives.id.SyzygyID

private const val DEVICE_ID_KEY = "syzygy.device.uuid"
private const val DEVICE_PREFERENCES = "com.syzygy.services.device"
private val deviceIdLock = Any()

/**
 * Contract for accessing device-level metadata.
 */
interface DeviceProvider {
    /**
     * A stable, unique identifier for this device installation.
     *
     * The ID persists across app launches and is generated once on first
     * access. It is **not** the Android `ANDROID_ID` — it is a random UUID
     * kept in its own SharedPreferences file.
     */
    val deviceId: String

    /** The platform identifier, `"android"`. */
    val platform: String

    /** The OS release version (e.g. `"14"`). */
    val osVersion: String

    /** The **app's** version name (e.g. `"2.3.1"`), or `"unknown"`. */
    val appVersion: String

    /** `true` when `Build.FINGERPRINT` contains `"generic"`. */
    val isEmulator: Boolean
}

/** [DeviceProvider] backed by the Android system APIs. */
class AndroidDeviceProvider internal constructor(
    private val preferences: () -> SharedPreferences,
    private val versionName: () -> String?,
) : DeviceProvider {
    constructor(context: Context) : this(
        lazyPreferences(context, DEVICE_PREFERENCES),
        versionNameOf(context),
    )

    /**
     * A random ID generated once and persisted.
     *
     * @throws com.syzygyhub.foundation.contracts.storage.SyzygyStorageError when it
     *   cannot be saved: a per-process ID would break server-side deduplication.
     */
    override val deviceId: String
        get() =
            synchronized(deviceIdLock) {
                val prefs = preferences()
                prefs.getString(DEVICE_ID_KEY, null) ?: SyzygyID.generate<DeviceProvider>().rawValue.also { id ->
                    prefs.commitOrThrow { putString(DEVICE_ID_KEY, id) }
                }
            }

    override val platform: String get() = "android"

    override val osVersion: String get() = Build.VERSION.RELEASE ?: "unknown"

    override val appVersion: String
        get() = runCatching { versionName() }.getOrNull() ?: "unknown"

    override val isEmulator: Boolean
        get() = Build.FINGERPRINT?.contains("generic", ignoreCase = true) == true
}

private fun versionNameOf(context: Context): () -> String? {
    val appContext = context.applicationContext ?: context
    return { appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName }
}
