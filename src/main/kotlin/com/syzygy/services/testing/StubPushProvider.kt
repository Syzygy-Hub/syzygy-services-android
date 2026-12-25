package com.syzygy.services.testing

import com.syzygy.services.pushnotifications.DefaultPushProvider
import com.syzygy.services.pushnotifications.PushAdapter
import com.syzygy.services.pushnotifications.PushProvider

/** A [PushAdapter] that returns fixed answers. */
class StubPushAdapter(
    var permissionGranted: Boolean = true,
    var token: String? = "stub-token",
) : PushAdapter {
    override suspend fun requestPermission(): Boolean = permissionGranted

    override suspend fun fetchToken(): String? = token
}

/** A [PushProvider] with no platform service behind it. */
class StubPushProvider(
    adapter: PushAdapter = StubPushAdapter(),
) : PushProvider by DefaultPushProvider(adapter)
