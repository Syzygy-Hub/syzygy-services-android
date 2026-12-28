package com.syzygy.services.testing

import android.content.Context
import android.content.pm.ApplicationInfo
import com.syzygy.services.internal.RedactionPolicy
import com.syzygyhub.foundation.contracts.analytics.AnalyticsEvent
import com.syzygyhub.foundation.contracts.analytics.AnalyticsProvider
import com.syzygyhub.foundation.contracts.analytics.AnalyticsValue
import com.syzygyhub.foundation.primitives.id.SyzygyID
import com.syzygyhub.foundation.primitives.time.SystemTimeProvider
import com.syzygyhub.foundation.primitives.time.TimeProvider
import java.util.concurrent.ConcurrentHashMap

/**
 * [AnalyticsProvider] for development: it prints events and sends nothing.
 *
 * @param debugLogging Nothing is printed unless this is `true`. Use the
 *   `Context` constructor to follow the app's debuggable flag.
 * @param output Where lines are written.
 */
class ConsoleAnalyticsProvider(
    private val debugLogging: Boolean = false,
    private val output: (String) -> Unit = ::println,
) : AnalyticsProvider {
    /** Prints only when the app is a debuggable build. */
    constructor(context: Context) : this(
        context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0,
    )

    /** Stamps [trackScreen] events with the time from [timeProvider]. */
    constructor(
        timeProvider: TimeProvider,
        debugLogging: Boolean = false,
        output: (String) -> Unit = ::println,
    ) : this(debugLogging, output) {
        this.timeProvider = timeProvider
    }

    private var timeProvider: TimeProvider = SystemTimeProvider()

    /** A random ID for the current session; [reset] starts a new one. */
    var sessionId: String = newSessionId()
        private set

    private val userProperties = ConcurrentHashMap<String, AnalyticsValue>()

    private var currentUserId: String? = null

    override fun track(event: AnalyticsEvent) {
        log {
            "[Analytics] event=${RedactionPolicy.redactText(event.name)} " +
                "props=${RedactionPolicy.redactValues(event.properties)} ts=${event.timestamp.millisecondsSinceEpoch}"
        }
    }

    override fun identify(
        userId: String,
        traits: Map<String, AnalyticsValue>,
    ) {
        currentUserId = userId
        userProperties.clear()
        userProperties.putAll(traits)
        log {
            "[Analytics] identify userId=${RedactionPolicy.redact("userId", userId)} " +
                "traits=${RedactionPolicy.redactValues(traits)}"
        }
    }

    override fun reset() {
        currentUserId = null
        userProperties.clear()
        sessionId = newSessionId()
        log { "[Analytics] reset" }
    }

    /** Tracks `screen.viewed` with `screen_name`. */
    fun trackScreen(
        screenName: String,
        properties: Map<String, AnalyticsValue> = emptyMap(),
    ) {
        val merged = properties + ("screen_name" to AnalyticsValue.of(screenName))
        track(AnalyticsEvent(name = "screen.viewed", properties = merged, timestamp = timeProvider.now()))
    }

    /** The traits set by [identify]. */
    fun getUserProperties(): Map<String, AnalyticsValue> = userProperties.toMap()

    /** The user ID set by [identify], or `null`. */
    fun getCurrentUserId(): String? = currentUserId

    private fun log(line: () -> String) {
        if (debugLogging) output(line())
    }

    private fun newSessionId(): String = SyzygyID.generate<ConsoleAnalyticsProvider>().rawValue
}
