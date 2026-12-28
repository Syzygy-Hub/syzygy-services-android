package com.syzygy.services.support

import com.syzygyhub.foundation.primitives.time.SyzygyDuration
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import com.syzygyhub.foundation.primitives.time.TimeProvider

/** A clock that only moves when a test moves it. */
class ManualClock(var millis: Long = 1_000_000) : TimeProvider {
    override fun now(): SyzygyTimestamp = SyzygyTimestamp(millis)

    override fun since(timestamp: SyzygyTimestamp): SyzygyDuration =
        SyzygyDuration(millis - timestamp.millisecondsSinceEpoch)
}
