package com.syzygy.services.testing

import com.syzygy.services.crashreporting.CrashReporter
import com.syzygy.services.internal.RedactionPolicy
import java.util.concurrent.ConcurrentHashMap

/**
 * A single breadcrumb entry retained by [ConsoleCrashReporter].
 *
 * @property message A short description of the event.
 * @property metadata Optional key-value context.
 */
data class Breadcrumb(
    val message: String,
    val metadata: Map<String, String>?,
)

/**
 * [CrashReporter] that writes reports to standard output.
 *
 * Suitable for development builds and automated tests. Production targets
 * should replace this with an integration to a real crash-reporting SDK
 * (e.g. Firebase Crashlytics, Sentry).
 *
 * All user context and custom keys are stored in memory and included in
 * each report line.
 */
class ConsoleCrashReporter : CrashReporter {
    /** Current user identifier, set via [setUserContext]. */
    private var userId: String? = null

    /** Current user email, set via [setUserContext]. */
    private var userEmail: String? = null

    /** Custom key-value metadata attached to all subsequent reports. */
    private val customKeys = ConcurrentHashMap<String, String>()

    /** Circular buffer holding the last [MAX_BREADCRUMBS] breadcrumbs. */
    private val breadcrumbs = ArrayDeque<Breadcrumb>(MAX_BREADCRUMBS)

    /** Output sink — defaults to [println]. Override in tests to capture log lines. */
    internal var logger: (String) -> Unit = ::println

    companion object {
        /** Maximum number of breadcrumbs retained at any time. */
        const val MAX_BREADCRUMBS = 20
    }

    /**
     * Prints [error] and its [metadata] to standard output, including stored breadcrumbs.
     */
    override fun recordError(
        error: Throwable,
        metadata: Map<String, String>,
    ) {
        val cls = error::class.simpleName
        val msg = error.message?.let(RedactionPolicy::redactText)
        val crumbs = redactedBreadcrumbs()
        val redactedUser = userId?.let { RedactionPolicy.redact("userId", it) }
        logger(
            "[CrashReporter] NON_FATAL error=$cls message=$msg metadata=${RedactionPolicy.redactMap(metadata)} " +
                "user=$redactedUser keys=${RedactionPolicy.redactMap(customKeys)} breadcrumbs=$crumbs",
        )
    }

    /**
     * Prints [message] as a fatal crash report to standard output, including stored breadcrumbs.
     *
     * No process termination occurs.
     */
    override fun reportCrash(
        message: String,
        metadata: Map<String, String>,
    ) {
        val crumbs = redactedBreadcrumbs()
        val redactedUser = userId?.let { RedactionPolicy.redact("userId", it) }
        logger(
            "[CrashReporter] FATAL message=${RedactionPolicy.redactText(message)} " +
                "metadata=${RedactionPolicy.redactMap(metadata)} user=$redactedUser " +
                "keys=${RedactionPolicy.redactMap(customKeys)} breadcrumbs=$crumbs",
        )
    }

    /**
     * Stores [userId] and [email] and includes them in all subsequent reports.
     */
    override fun setUserContext(
        userId: String,
        email: String?,
    ) {
        this.userId = userId
        this.userEmail = email
    }

    /** Stores [key]/[value] and includes it in all subsequent reports. */
    override fun setCustomKey(
        key: String,
        value: String,
    ) {
        customKeys[key] = value
    }

    /** Returns a snapshot of the currently stored custom keys (for inspection in tests). */
    fun getCustomKeys(): Map<String, String> = customKeys.toMap()

    /** Returns the currently configured user ID. */
    fun getUserId(): String? = userId

    /** Returns the currently configured user email. */
    fun getUserEmail(): String? = userEmail

    /**
     * Adds [message] and optional [metadata] to the breadcrumb circular buffer.
     *
     * When the buffer is full ([MAX_BREADCRUMBS] entries) the oldest breadcrumb
     * is evicted before the new one is added.
     */
    override fun leaveBreadcrumb(
        message: String,
        metadata: Map<String, String>?,
    ) {
        synchronized(breadcrumbs) {
            if (breadcrumbs.size >= MAX_BREADCRUMBS) {
                breadcrumbs.removeFirst()
            }
            breadcrumbs.addLast(Breadcrumb(message, metadata))
        }
        logger(
            "[CrashReporter] BREADCRUMB message=${RedactionPolicy.redactText(message)} " +
                "metadata=${metadata?.let { RedactionPolicy.redactMap(it) }}",
        )
    }

    /** Removes all stored breadcrumbs. */
    override fun clearBreadcrumbs() {
        synchronized(breadcrumbs) {
            breadcrumbs.clear()
        }
    }

    private fun redactedBreadcrumbs(): List<Breadcrumb> =
        getBreadcrumbs().map { crumb ->
            Breadcrumb(
                RedactionPolicy.redactText(crumb.message),
                crumb.metadata?.let(RedactionPolicy::redactMap),
            )
        }

    /** Returns a snapshot of all stored breadcrumbs in chronological order (for inspection in tests). */
    fun getBreadcrumbs(): List<Breadcrumb> =
        synchronized(breadcrumbs) {
            breadcrumbs.toList()
        }
}
