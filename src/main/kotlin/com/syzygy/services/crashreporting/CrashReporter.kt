package com.syzygy.services.crashreporting

/**
 * Contract for crash and non-fatal error reporting.
 */
interface CrashReporter {
    /**
     * Records a non-fatal [error] with optional [metadata].
     *
     * Implementations should transmit the error to the configured crash
     * reporting backend without interrupting the running process.
     *
     * @param error The [Throwable] to record.
     * @param metadata Additional key-value context attached to the report.
     */
    fun recordError(
        error: Throwable,
        metadata: Map<String, String> = emptyMap(),
    )

    /**
     * Reports a fatal crash described by [message] with optional [metadata].
     *
     * Implementations **must not** actually terminate the process — the name
     * "fatal" refers to the severity classification sent to the backend, not
     * the process lifecycle.
     *
     * @param message A human-readable description of the crash.
     * @param metadata Additional key-value context attached to the report.
     */
    fun reportCrash(
        message: String,
        metadata: Map<String, String> = emptyMap(),
    )

    /**
     * Associates subsequent reports with the given [userId] and [email].
     *
     * @param userId A stable user identifier.
     * @param email The user's email address (optional).
     */
    fun setUserContext(
        userId: String,
        email: String? = null,
    )

    /**
     * Attaches a custom [value] to all subsequent reports under [key].
     *
     * Custom keys provide additional context beyond what [setUserContext]
     * captures (e.g. `"build_flavor"`, `"experiment_group"`).
     */
    fun setCustomKey(
        key: String,
        value: String,
    )

    /**
     * Leaves a breadcrumb with [message] and optional [metadata].
     *
     * Breadcrumbs are lightweight trail markers that implementations include
     * in crash reports to show the sequence of events leading up to the crash.
     * Implementations may cap the number of retained breadcrumbs.
     *
     * @param message A short human-readable description of the event.
     * @param metadata Optional key-value context for this breadcrumb.
     */
    fun leaveBreadcrumb(
        message: String,
        metadata: Map<String, String>? = null,
    )

    /**
     * Removes all stored breadcrumbs.
     */
    fun clearBreadcrumbs()
}
