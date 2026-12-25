package com.syzygy.services.networking

import com.syzygy.services.auth.JWTAuthProvider
import com.syzygyhub.foundation.contracts.auth.AuthProvider
import com.syzygyhub.foundation.contracts.auth.AuthState
import com.syzygyhub.foundation.contracts.auth.AuthToken
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.contracts.network.NetworkResponse
import com.syzygyhub.foundation.errors.SyzygyError
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Adds `Authorization: Bearer <access token>` to requests for allowed hosts.
 *
 * The header is added only for `https` URLs whose host is in [allowedHosts]:
 * an exact name, or `*.example.com` for subdomains only. A caller's own
 * `Authorization` header is never overwritten. An expired token is refreshed
 * before sending, and a 401 is answered by one refresh and one resend.
 *
 * [base] performs the request. It must drop `Authorization` when it follows a
 * redirect to another host, as [OkHttpNetworkClient] does, and its interceptors
 * must not move a request to another host. [base] is not disposed by this class.
 */
class AuthenticatedNetworkClient(
    private val base: NetworkClientProtocol,
    private val auth: AuthProvider,
    allowedHosts: Collection<String>,
) : NetworkClientProtocol {
    private val allowed = allowedHosts.map { it.trim().lowercase() }.toSet()

    @Volatile
    private var disposed = false

    override fun dispose() {
        disposed = true
    }

    override suspend fun execute(request: NetworkRequest): NetworkResponse {
        if (disposed) throw disposedError()
        val url = request.url.toHttpUrlOrNull()
        val callerAuthorized = request.headers.keys.any { it.equals("Authorization", ignoreCase = true) }
        if (url == null || callerAuthorized || !isAllowed(url)) return send(request)

        (auth as? JWTAuthProvider)?.restore()
        var token = currentToken()
        var refreshTried = false
        val refreshing = token == null && auth.state.value is AuthState.Refreshing
        if (refreshing || token?.isExpired == true) {
            refreshTried = true
            token = refreshOrNull() ?: currentToken()
        }
        if (token == null) return send(request)

        // The parsed URL is sent, so the host that was checked is the host contacted.
        val target = request.copy(url = url.toString())
        try {
            return send(target.authorized(token))
        } catch (original: Exception) {
            if (original is CancellationException || !isUnauthorized(original)) throw original
            val changed = currentToken()?.takeIf { it.accessToken != token.accessToken }
            val next =
                changed ?: (if (refreshTried) null else refreshOrNull()) ?: throw original
            if (disposed) throw disposedError()
            return send(target.authorized(next))
        }
    }

    private suspend fun send(request: NetworkRequest): NetworkResponse {
        val response = base.execute(request)
        if (!response.isSuccess) throw httpError(response.statusCode, response.headers, response.data)
        return response
    }

    private fun currentToken(): AuthToken? =
        if (auth is JWTAuthProvider) auth.currentToken() else auth.state.value.token

    private suspend fun refreshOrNull(): AuthToken? =
        try {
            auth.refresh()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

    private fun isUnauthorized(error: Exception): Boolean =
        (error as? NetworkError)?.statusCode == 401 ||
            (error as? SyzygyError)?.code == SyzygyErrorCode.unauthenticated

    private fun isAllowed(url: HttpUrl): Boolean {
        if (!url.isHttps) return false
        val host = url.host.lowercase()
        return allowed.any { pattern ->
            if (pattern.startsWith("*.")) {
                pattern.length > 2 && host.endsWith(pattern.substring(1)) && host.length > pattern.length - 1
            } else {
                host == pattern
            }
        }
    }

    private fun NetworkRequest.authorized(token: AuthToken): NetworkRequest =
        copy(headers = headers + ("Authorization" to "Bearer ${token.accessToken}"))
}
