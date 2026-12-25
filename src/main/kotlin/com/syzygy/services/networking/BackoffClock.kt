package com.syzygy.services.networking

/**
 * Abstraction for retry backoff timing, enabling deterministic testing.
 */
fun interface BackoffClock {
    /** Waits before retry number [attempt] (0 for the first retry). */
    suspend fun delay(attempt: Int)

    /** Waits for a delay the server asked for with `Retry-After`. */
    suspend fun delayMillis(milliseconds: Long) {
        kotlinx.coroutines.delay(milliseconds)
    }
}

/**
 * Exponential backoff with full jitter: `random(0, min(8000 ms, 500 ms * 2^attempt))`.
 */
class ExponentialBackoffClock(
    private val baseMs: Long = BACKOFF_BASE_MS,
) : BackoffClock {
    companion object {
        const val BACKOFF_BASE_MS: Long = 500L
        const val BACKOFF_MULTIPLIER: Double = 2.0
        const val BACKOFF_CAP_MS: Long = 8000L
        const val MAX_RETRY_ATTEMPTS: Int = 3
    }

    override suspend fun delay(attempt: Int) {
        val window = minOf(BACKOFF_CAP_MS.toDouble(), baseMs * Math.pow(BACKOFF_MULTIPLIER, attempt.toDouble()))
        kotlinx.coroutines.delay((Math.random() * window).toLong())
    }
}
