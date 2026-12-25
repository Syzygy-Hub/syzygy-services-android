package com.syzygy.services.networking

import com.syzygyhub.foundation.errors.SyzygyError
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.errors.SyzygyErrorSeverity

/**
 * A networking failure.
 *
 * For a non-2xx response [statusCode], [headers] and [body] describe it and
 * [message] is only `HTTP <status>`, so it is safe to log.
 */
class NetworkError(
    override val code: SyzygyErrorCode,
    override val message: String,
    override val severity: SyzygyErrorSeverity = SyzygyErrorSeverity.ERROR,
    override val underlyingError: Throwable? = null,
    val statusCode: Int? = null,
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
) : Exception(message, underlyingError),
    SyzygyError

/** Maps a non-2xx response to a [NetworkError]. */
internal fun httpError(
    statusCode: Int,
    headers: Map<String, String>,
    body: ByteArray,
): NetworkError {
    val code =
        when (statusCode) {
            401 -> SyzygyErrorCode.unauthenticated
            403 -> SyzygyErrorCode.forbidden
            in 300..399 -> SyzygyErrorCode("redirect_$statusCode")
            404 -> SyzygyErrorCode.notFound
            in 400..499 -> SyzygyErrorCode("client_error_$statusCode")
            in 500..599 -> SyzygyErrorCode("server_error_$statusCode")
            else -> SyzygyErrorCode.unknown
        }
    return NetworkError(code, "HTTP $statusCode", statusCode = statusCode, headers = headers, body = body)
}

internal fun disposedError() =
    NetworkError(
        SyzygyErrorCode.cancelled,
        "Client has been disposed",
        SyzygyErrorSeverity.INFO
    )
