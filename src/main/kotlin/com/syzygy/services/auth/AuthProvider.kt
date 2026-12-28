package com.syzygy.services.auth

import android.content.Context
import com.syzygy.services.internal.Json
import com.syzygy.services.internal.warn
import com.syzygy.services.networking.AuthenticatedNetworkClient
import com.syzygy.services.networking.NetworkError
import com.syzygy.services.networking.OkHttpNetworkClient
import com.syzygy.services.networking.httpError
import com.syzygy.services.persistence.SecureStorageProvider
import com.syzygyhub.foundation.contracts.auth.AuthProvider
import com.syzygyhub.foundation.contracts.auth.AuthState
import com.syzygyhub.foundation.contracts.auth.AuthToken
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.contracts.network.NetworkResponse
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import com.syzygyhub.foundation.primitives.time.SystemTimeProvider
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import com.syzygyhub.foundation.primitives.time.TimeProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.URLEncoder
import java.util.Base64

private val ACCESS_TOKEN_KEY = StorageKey.string("auth.access_token")
private val REFRESH_TOKEN_KEY = StorageKey.string("auth.refresh_token")
private val EXPIRES_AT_KEY = StorageKey.long("auth.expires_at")

/**
 * Reads the `exp` claim (Unix seconds) of a JWT without verifying the signature.
 * Returns `null` when the token is malformed or the claim is absent.
 */
internal fun decodeJwtExpiry(jwt: String): Long? =
    runCatching {
        val payload = jwt.split(".")[1].trimEnd('=')
        val json = String(Base64.getUrlDecoder().decode(payload), Charsets.UTF_8)
        (Json.parseObject(json)?.get("exp") as? Number)?.toLong()
    }.getOrNull()

/**
 * JWT [AuthProvider] with persisted tokens and OAuth 2.0 token refresh.
 *
 * The stored token is loaded in the background as soon as the provider is
 * created; await [restore] to know when [state] reflects it. [authenticate] and
 * [signOut] update [state] immediately and write to storage in call order; await
 * [awaitPendingWrites] when the write must have finished.
 *
 * @param storage Where the token is kept. Use [SecureStorageProvider] (the default
 *   of the `Context` constructor).
 * @param refreshConfig Token endpoint; without it [refresh] throws.
 * @param refreshClient A plain client used only for refresh. Never pass an
 *   [AuthenticatedNetworkClient]. Redirects are never followed for an
 *   [OkHttpNetworkClient]; another implementation must not follow them either.
 * @param biometricAuthenticator Used by the biometric methods; `null` means unavailable.
 *   It is a yes/no check inside the app, not protection for the stored token; see
 *   [BiometricAuthenticator].
 * @param timeProvider Token expiry is computed and checked against it.
 */
class JWTAuthProvider(
    private val timeProvider: TimeProvider,
    private val storage: StorageProvider,
    private val refreshConfig: TokenRefreshConfig? = null,
    refreshClient: NetworkClientProtocol? = null,
    private val biometricAuthenticator: BiometricAuthenticator? = null,
    private val logger: LoggerProtocol? = null,
) : AuthProvider {
    /** Uses the system clock. */
    constructor(
        storage: StorageProvider,
        refreshConfig: TokenRefreshConfig? = null,
        refreshClient: NetworkClientProtocol? = null,
        biometricAuthenticator: BiometricAuthenticator? = null,
        logger: LoggerProtocol? = null,
    ) : this(SystemTimeProvider(), storage, refreshConfig, refreshClient, biometricAuthenticator, logger)

    /** Stores the token with [SecureStorageProvider] and uses the system biometric prompt. */
    constructor(
        context: Context,
        refreshConfig: TokenRefreshConfig? = null,
        refreshClient: NetworkClientProtocol? = null,
        biometricAuthenticator: BiometricAuthenticator? = AndroidBiometricAuthenticator(context),
        logger: LoggerProtocol? = null,
    ) : this(SecureStorageProvider(context), refreshConfig, refreshClient, biometricAuthenticator, logger)

    /** Like the `Context` constructor, with a [timeProvider]. */
    constructor(
        timeProvider: TimeProvider,
        context: Context,
        refreshConfig: TokenRefreshConfig? = null,
        refreshClient: NetworkClientProtocol? = null,
        biometricAuthenticator: BiometricAuthenticator? = AndroidBiometricAuthenticator(context),
        logger: LoggerProtocol? = null,
    ) : this(
        timeProvider,
        SecureStorageProvider(context),
        refreshConfig,
        refreshClient,
        biometricAuthenticator,
        logger,
    )

    private class Flight(
        val generation: Long,
        val result: Deferred<AuthToken>,
    )

    init {
        require(refreshClient !is AuthenticatedNetworkClient) { "refreshClient must not be an authenticated client" }
    }

    private val client: NetworkClientProtocol by lazy { refreshClient ?: OkHttpNetworkClient(maxRetries = 0) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val _state = MutableStateFlow<AuthState>(AuthState.Unauthenticated)

    override val state: StateFlow<AuthState> = _state.asStateFlow()

    // All guarded by lock. generation counts authenticate() and signOut() calls.
    private var token: AuthToken? = null
    private var generation = 0L
    private var signedOutAt = 0L
    private var flight: Flight? = null
    private var lastWrite: Job? = null

    private val restoring: Deferred<Unit> = scope.async { load() }

    /** Waits until the stored token has been loaded. Safe to call repeatedly. */
    suspend fun restore() = restoring.await()

    /** Waits until every storage write requested so far has finished. */
    suspend fun awaitPendingWrites() {
        synchronized(lock) { lastWrite }?.join()
    }

    internal fun currentToken(): AuthToken? = synchronized(lock) { token }

    internal fun isExpired(value: AuthToken): Boolean = value.expiresAt?.let { it < timeProvider.now() } ?: false

    override fun authenticate(token: AuthToken) {
        synchronized(lock) {
            generation++
            apply(token, AuthState.Authenticated(token))
            persist(token)
        }
    }

    override fun signOut() {
        synchronized(lock) {
            generation++
            signedOutAt = generation
            apply(null, AuthState.Unauthenticated)
            delete()
        }
    }

    /**
     * Exchanges the refresh token for a new access token. Concurrent calls share
     * one request. If [authenticate] is called meanwhile, the newer token is
     * kept and returned. It returns only after the new token has been written to
     * storage, and a rejected refresh throws only after the stored token has been
     * removed. A failed write is logged and the token is still returned.
     *
     * @throws AuthError
     */
    override suspend fun refresh(): AuthToken {
        restore()
        val current =
            synchronized(lock) {
                val refreshToken = token?.refreshToken
                val config = refreshConfig
                if (refreshToken == null || config == null) throw AuthError.RefreshNotConfigured()
                flight?.takeIf { it.generation == generation } ?: run {
                    val startedAt = generation
                    val result =
                        scope.async(start = CoroutineStart.LAZY) { perform(config, refreshToken, startedAt) }
                    Flight(startedAt, result).also {
                        flight = it
                        _state.value = AuthState.Refreshing
                    }
                }
            }
        // Started here so it runs even if this caller is cancelled before awaiting.
        current.result.start()
        return current.result.await()
    }

    override fun canUseBiometric(): Boolean =
        runCatching {
            biometricAuthenticator?.isAvailable() == true
        }.getOrDefault(false)

    override suspend fun authenticateWithBiometric(reason: String): Boolean =
        try {
            biometricAuthenticator?.authenticate(reason) == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    override suspend fun refreshToken(): Boolean =
        try {
            refresh()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }

    private fun apply(
        newToken: AuthToken?,
        newState: AuthState,
    ) {
        token = newToken
        _state.value = newState
    }

    private suspend fun perform(
        config: TokenRefreshConfig,
        refreshToken: String,
        startedAt: Long,
    ): AuthToken {
        var refreshed: AuthToken? = null
        var failure: Exception? = null
        try {
            val response = sendRefresh(refreshRequest(config, refreshToken))
            if (!response.isSuccess) throw httpError(response.statusCode, response.headers, response.data)
            refreshed = parseToken(response.data.decodeToString(), refreshToken)
        } catch (e: CancellationException) {
            failure = AuthError.RefreshFailed(e)
        } catch (e: Exception) {
            failure = e
        }

        try {
            val (write, rejected) =
                synchronized(lock) { settle(refreshed, failure, startedAt) }
            // Joined outside the lock, so authenticate() and signOut() are not held up.
            write?.join()
            if (rejected != null) throw AuthError.RefreshRejected(rejected)
            return synchronized(lock) {
                // A sign-out during the write wins; its delete is queued behind it.
                if (signedOutAt > startedAt) throw AuthError.RefreshCancelled()
                token ?: throw AuthError.RefreshCancelled()
            }
        } finally {
            // Cleared only now, so callers arriving during the write share this refresh.
            synchronized(lock) { if (flight?.generation == startedAt) flight = null }
        }
    }

    private class Settled(
        val write: Job?,
        val rejectedStatus: Int? = null,
    ) {
        operator fun component1() = write

        operator fun component2() = rejectedStatus
    }

    // Called with lock held. Applies the answer and queues the storage change to wait for.
    private fun settle(
        refreshed: AuthToken?,
        failure: Exception?,
        startedAt: Long,
    ): Settled {
        if (signedOutAt > startedAt) throw AuthError.RefreshCancelled()
        val current = token ?: throw AuthError.RefreshCancelled()
        if (generation != startedAt) return Settled(lastWrite)

        if (refreshed != null) {
            apply(refreshed, AuthState.Authenticated(refreshed))
            persist(refreshed)
            return Settled(lastWrite)
        }
        val status = (failure as? NetworkError)?.statusCode
        if (status == 400 || status == 401) {
            apply(null, AuthState.Unauthenticated)
            delete()
            return Settled(lastWrite, status)
        }
        _state.value = if (isExpired(current)) AuthState.Expired(current) else AuthState.Authenticated(current)
        throw failure?.let { AuthError.RefreshFailed(it) } ?: AuthError.RefreshResponseInvalid()
    }

    // A redirect could carry the refresh token to another host.
    private suspend fun sendRefresh(request: NetworkRequest): NetworkResponse {
        val plain = client
        return if (plain is OkHttpNetworkClient) plain.executeWithoutRedirects(request) else plain.execute(request)
    }

    private fun refreshRequest(
        config: TokenRefreshConfig,
        refreshToken: String,
    ): NetworkRequest {
        val fields = linkedMapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken)
        config.clientId?.let { fields["client_id"] = it }
        config.extraParameters.forEach { (k, v) -> if (k != "grant_type" && k != "refresh_token") fields[k] = v }
        val (contentType, body) =
            when (config.encoding) {
                TokenRefreshEncoding.FORM ->
                    "application/x-www-form-urlencoded" to
                        fields.entries.joinToString("&") { (k, v) -> "${encode(k)}=${encode(v)}" }
                TokenRefreshEncoding.JSON -> "application/json" to Json.encodeObject(fields)
            }
        return NetworkRequest(
            url = config.endpoint,
            method = NetworkMethod.POST,
            headers = mapOf("Content-Type" to contentType, "Accept" to "application/json"),
            body = body.toByteArray(Charsets.UTF_8),
        )
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /** Returns `null` when the body has no readable access token. */
    private fun parseToken(
        body: String,
        oldRefreshToken: String,
    ): AuthToken? {
        val json = Json.parseObject(body) ?: return null
        val access = (json["access_token"] as? String)?.takeIf { it.isNotEmpty() } ?: return null
        val expiresIn =
            when (val raw = json["expires_in"]) {
                is Number -> raw.toDouble()
                is String -> raw.trim().toDoubleOrNull()
                else -> null
            }?.takeIf { it.isFinite() }
        val expiresAt =
            expiresIn?.let { SyzygyTimestamp(timeProvider.now().millisecondsSinceEpoch + (it * 1000).toLong()) }
                ?: decodeJwtExpiry(access)?.let { SyzygyTimestamp(it * 1000) }
        val refresh = (json["refresh_token"] as? String)?.takeIf { it.isNotEmpty() } ?: oldRefreshToken
        return AuthToken(access, refresh, expiresAt)
    }

    private suspend fun load() {
        try {
            val access = storage.get(ACCESS_TOKEN_KEY) ?: return
            val refresh = storage.get(REFRESH_TOKEN_KEY)
            val expiresAt = storage.get(EXPIRES_AT_KEY)?.let { SyzygyTimestamp(it) }
            val stored = AuthToken(access, refresh, expiresAt)
            synchronized(lock) {
                if (generation == 0L) {
                    val expired = isExpired(stored)
                    apply(stored, if (expired) AuthState.Expired(stored) else AuthState.Authenticated(stored))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            warn(logger, "Could not load the stored token (${e.javaClass.simpleName})")
        }
    }

    // Called with lock held, so writes are queued in call order.
    private fun enqueue(write: suspend () -> Unit) {
        val previous = lastWrite
        lastWrite =
            scope.launch {
                previous?.join()
                try {
                    write()
                } catch (e: Exception) {
                    warn(logger, "Could not update the stored token (${e.javaClass.simpleName})")
                }
            }
    }

    // The access token is written last and removed first: without it nothing is restored.
    private fun persist(value: AuthToken) =
        enqueue {
            val refresh = value.refreshToken
            if (refresh != null) storage.set(refresh, REFRESH_TOKEN_KEY) else storage.remove(REFRESH_TOKEN_KEY)
            val expiresAt = value.expiresAt
            if (expiresAt != null) {
                storage.set(expiresAt.millisecondsSinceEpoch, EXPIRES_AT_KEY)
            } else {
                storage.remove(EXPIRES_AT_KEY)
            }
            storage.set(value.accessToken, ACCESS_TOKEN_KEY)
        }

    private fun delete() {
        enqueue { storage.remove(ACCESS_TOKEN_KEY) }
        enqueue { storage.remove(REFRESH_TOKEN_KEY) }
        enqueue { storage.remove(EXPIRES_AT_KEY) }
    }
}
