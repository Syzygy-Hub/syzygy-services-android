package com.syzygy.services.auth

import com.syzygyhub.foundation.errors.SyzygyError
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.errors.SyzygyErrorSeverity

/** Errors thrown by [JWTAuthProvider.refresh]. */
sealed class AuthError(
    override val message: String,
    final override val code: SyzygyErrorCode,
    cause: Throwable? = null,
) : Exception(message, cause),
    SyzygyError {
    final override val severity: SyzygyErrorSeverity
        get() = if (code == SyzygyErrorCode.cancelled) SyzygyErrorSeverity.INFO else SyzygyErrorSeverity.ERROR

    final override val underlyingError: Throwable?
        get() = cause

    /** There is no refresh token or no [TokenRefreshConfig]. Nothing changed. */
    class RefreshNotConfigured :
        AuthError("Token refresh is not configured", SyzygyErrorCode("refresh_not_configured"))

    /** The endpoint answered 400 or 401. The stored token was deleted. */
    class RefreshRejected(val statusCode: Int) :
        AuthError("Token refresh rejected: HTTP $statusCode", SyzygyErrorCode.unauthenticated)

    /** A transport failure or another non-2xx response. The token was kept. */
    class RefreshFailed(cause: Throwable) :
        AuthError(
            "Token refresh failed",
            (cause as? SyzygyError)?.code ?: SyzygyErrorCode.networkUnavailable,
            cause,
        )

    /** A 2xx response without a readable access token. The token was kept. */
    class RefreshResponseInvalid :
        AuthError("Token refresh response did not contain an access token", SyzygyErrorCode.decodingFailed)

    /** [JWTAuthProvider.signOut] was called while the refresh was running. */
    class RefreshCancelled : AuthError("Token refresh cancelled by sign out", SyzygyErrorCode.cancelled)
}
