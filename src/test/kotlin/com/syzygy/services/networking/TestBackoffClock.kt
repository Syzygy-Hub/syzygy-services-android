package com.syzygy.services.networking

/** Records requested delays without sleeping. */
class TestBackoffClock(
    val recordedDelays: MutableList<Long> = mutableListOf(),
    val attempts: MutableList<Int> = mutableListOf(),
    val serverDelays: MutableList<Long> = mutableListOf(),
) : BackoffClock {
    override suspend fun delay(attempt: Int) {
        attempts.add(attempt)
        recordedDelays.add((Math.pow(2.0, attempt.toDouble()) * 500L).toLong())
    }

    override suspend fun delayMillis(milliseconds: Long) {
        serverDelays.add(milliseconds)
    }
}
