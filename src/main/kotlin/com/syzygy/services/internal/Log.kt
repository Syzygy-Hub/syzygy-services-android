package com.syzygy.services.internal

import android.util.Log
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol

/** Warns through [logger], or through Logcat when none was supplied. */
internal fun warn(
    logger: LoggerProtocol?,
    message: String,
) {
    if (logger != null) {
        logger.warning(message)
    } else {
        Log.w("SyzygyServices", message)
    }
}
