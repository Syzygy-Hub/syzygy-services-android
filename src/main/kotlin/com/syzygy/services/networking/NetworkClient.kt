package com.syzygy.services.networking

import com.syzygy.services.internal.RedactionPolicy
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.contracts.network.NetworkResponse
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.primitives.time.SystemTimeProvider
import com.syzygyhub.foundation.primitives.time.TimeProvider
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Intercepts outbound [NetworkRequest]s before execution, allowing mutation of
 * headers, URLs, or bodies.
 */
interface RequestInterceptor {
    /**
     * Called just before [request] is sent. Return the (possibly mutated)
     * request that should actually be executed.
     */
    fun intercept(request: NetworkRequest): NetworkRequest
}

/**
 * Socket timeouts for the client [OkHttpNetworkClient] creates itself. They are
 * not applied to a client the app passes in. The whole exchange is additionally
 * limited by [NetworkRequest.timeoutSeconds].
 */
data class TimeoutConfiguration(
    val connectSeconds: Long = 30,
    val readSeconds: Long = 30,
    val writeSeconds: Long = 30,
)

private const val DEFAULT_TIMEOUT_SECONDS = 30.0
private val RETRYABLE_METHODS = setOf(NetworkMethod.GET, NetworkMethod.HEAD, NetworkMethod.PUT, NetworkMethod.DELETE)
private val RETRYABLE_STATUSES = setOf(408, 429, 500, 502, 503, 504)

// OkHttp resends by itself on 408 and on "503 Retry-After: 0". Both are turned off
// by giving Retry-After a value it does not recognise, so that only this client counts
// attempts. Connection recovery stays on for the fallback between a host's addresses;
// POST and PATCH bodies are one-shot, so a request that was sent is not sent again.
private val noHiddenRetry =
    Interceptor { chain ->
        val response = chain.proceed(chain.request())
        val retryAfter = response.header("Retry-After")?.trim()
        val replacement =
            when {
                response.code == 408 && retryAfter == null -> "none"
                (response.code == 408 || response.code == 503) && retryAfter?.toLongOrNull() == 0L -> "0.0"
                else -> null
            }
        if (replacement == null) response else response.newBuilder().header("Retry-After", replacement).build()
    }

// Set once per call, after the app's interceptors, so it holds the address the request is sent to.
private class Origin(
    val url: HttpUrl,
    // Only these are dropped: cookies from the client's jar and proxy credentials are added later.
    val sensitiveHeaders: List<String>,
) {
    // Stays true: a redirect back to the first origin does not get the headers again.
    @Volatile
    var left = false
}

private val rememberOrigin =
    Interceptor { chain ->
        val request = chain.request()
        val origin = Origin(request.url, request.headers.names().filter(RedactionPolicy::isSensitive))
        chain.proceed(request.newBuilder().tag(Origin::class.java, origin).build())
    }

// OkHttp follows redirects itself and drops only Authorization; this drops every sensitive header.
private val dropOnOtherOrigin =
    Interceptor { chain ->
        val request = chain.request()
        val origin = request.tag(Origin::class.java)
        if (origin != null && !request.url.sameOrigin(origin.url)) origin.left = true
        if (origin?.left != true) return@Interceptor chain.proceed(request)
        val safe = request.newBuilder()
        origin.sensitiveHeaders.forEach { safe.removeHeader(it) }
        chain.proceed(safe.build())
    }

private fun HttpUrl.sameOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

private class OneShotBody(
    private val body: RequestBody,
) : RequestBody() {
    override fun contentType(): MediaType? = body.contentType()

    override fun contentLength(): Long = body.contentLength()

    override fun writeTo(sink: BufferedSink) = body.writeTo(sink)

    override fun isOneShot(): Boolean = true
}

private fun isRetryable(request: NetworkRequest): Boolean =
    request.method in RETRYABLE_METHODS ||
        request.headers.keys.any { it.equals("Idempotency-Key", ignoreCase = true) }

/**
 * OkHttp-backed implementation of [NetworkClientProtocol].
 *
 * A request is attempted up to `maxRetries + 1` times, only when it is GET, HEAD,
 * PUT, DELETE or carries an `Idempotency-Key` header, and only after a transport
 * failure, a timeout or status 408, 429, 500, 502, 503 or 504. Any final non-2xx
 * response throws a [NetworkError].
 *
 * On a redirect to another origin (scheme, host or port), every header with a
 * sensitive name (the redaction list: `Authorization`, `Cookie`, `X-Api-Key` and
 * so on) is dropped. Cookies from the client's own cookie jar are still sent.
 *
 * @param timeouts Socket timeouts, used only when [client] is `null`.
 * @param interceptors [RequestInterceptor]s applied in order.
 * @param maxRetries Retries after the first attempt; 0 means exactly one attempt.
 * @param client The app's own [OkHttpClient] (for certificate pinning, proxies and
 *   so on). It is never shut down by this class.
 */
class OkHttpNetworkClient(
    timeouts: TimeoutConfiguration = TimeoutConfiguration(),
    private val interceptors: List<RequestInterceptor> = emptyList(),
    private val maxRetries: Int = 3,
    private val logger: LoggerProtocol? = null,
    private val backoffClock: BackoffClock = ExponentialBackoffClock(),
    client: OkHttpClient? = null,
) : NetworkClientProtocol,
    AutoCloseable {
    /** Measures the elapsed time in log entries with [timeProvider]. Retry waits still use [backoffClock]. */
    constructor(
        timeProvider: TimeProvider,
        timeouts: TimeoutConfiguration = TimeoutConfiguration(),
        interceptors: List<RequestInterceptor> = emptyList(),
        maxRetries: Int = 3,
        logger: LoggerProtocol? = null,
        backoffClock: BackoffClock = ExponentialBackoffClock(),
        client: OkHttpClient? = null,
    ) : this(timeouts, interceptors, maxRetries, logger, backoffClock, client) {
        this.timeProvider = timeProvider
    }

    private var timeProvider: TimeProvider = SystemTimeProvider()
    private val ownsClient = client == null

    private val okHttpClient: OkHttpClient =
        (
            client?.newBuilder() ?: OkHttpClient.Builder()
                .connectTimeout(timeouts.connectSeconds, TimeUnit.SECONDS)
                .readTimeout(timeouts.readSeconds, TimeUnit.SECONDS)
                .writeTimeout(timeouts.writeSeconds, TimeUnit.SECONDS)
        )
            .addNetworkInterceptor(noHiddenRetry)
            .addInterceptor(rememberOrigin)
            .addNetworkInterceptor(dropOnOtherOrigin)
            .build()

    private val calls: MutableSet<Call> = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

    @Volatile
    private var closed = false

    /** Cancels requests in flight and makes further [execute] calls throw. */
    override fun close() {
        closed = true
        calls.forEach { it.cancel() }
        if (ownsClient) {
            okHttpClient.dispatcher.executorService.shutdown()
            okHttpClient.connectionPool.evictAll()
        }
    }

    /** Same as [close]. */
    override fun dispose() = close()

    /**
     * Executes [request] after passing it through all interceptors.
     *
     * @throws NetworkError on a non-2xx response, a transport failure or timeout,
     *   or with code `cancelled` once disposed.
     */
    override suspend fun execute(request: NetworkRequest): NetworkResponse = execute(request, okHttpClient)

    /** [execute] with redirects off, whatever the app's client allows. Used for token refresh. */
    internal suspend fun executeWithoutRedirects(request: NetworkRequest): NetworkResponse =
        execute(request, okHttpClient.newBuilder().followRedirects(false).followSslRedirects(false).build())

    private suspend fun execute(
        request: NetworkRequest,
        baseClient: OkHttpClient,
    ): NetworkResponse {
        if (closed) throw disposedError()
        val intercepted = interceptors.fold(request) { acc, interceptor -> interceptor.intercept(acc) }
        val safeUrl = RedactionPolicy.redactUrl(intercepted.url)
        val okRequest = buildRequest(intercepted)

        logger?.debug(
            "NetworkClient request: ${intercepted.method.value} $safeUrl",
            buildMap {
                put("method", intercepted.method.value)
                put("url", safeUrl)
                put("body_size", (intercepted.body?.size ?: 0).toString())
                RedactionPolicy.redactMap(intercepted.headers).forEach { (k, v) -> put("header.$k", v) }
            },
        )

        val attempts = if (isRetryable(intercepted)) maxOf(0, maxRetries) + 1 else 1
        val seconds = intercepted.timeoutSeconds.takeIf { it > 0 } ?: DEFAULT_TIMEOUT_SECONDS
        val callClient =
            baseClient
                .newBuilder()
                .callTimeout(maxOf(1L, (seconds * 1000).toLong()), TimeUnit.MILLISECONDS)
                .build()
        val startedAt = timeProvider.now()

        var attempt = 0
        while (true) {
            var retryAfterMs: Long? = null
            val error: NetworkError =
                try {
                    val response = executeOnce(callClient, okRequest)
                    logger?.debug(
                        "NetworkClient response: ${response.statusCode} $safeUrl",
                        mapOf(
                            "status_code" to response.statusCode.toString(),
                            "elapsed_ms" to timeProvider.since(startedAt).milliseconds.toString(),
                            "body_size" to response.data.size.toString(),
                        ),
                    )
                    if (response.isSuccess) return response
                    retryAfterMs = retryAfterMillis(response.headers)
                    httpError(response.statusCode, response.headers, response.data)
                } catch (e: IOException) {
                    if (closed) throw disposedError()
                    transportError(e)
                }

            if (closed) throw disposedError()
            val status = error.statusCode
            val mayRetry = status == null || status in RETRYABLE_STATUSES
            if (!mayRetry || attempt + 1 >= attempts) {
                logger?.error(
                    "NetworkClient error: ${error.code.rawValue} $safeUrl",
                    forLog(error),
                    mapOf("attempts" to (attempt + 1).toString(), "url" to safeUrl),
                )
                throw error
            }
            logger?.warning(
                "NetworkClient retrying after ${error.message} (attempt ${attempt + 1}/$attempts)",
                mapOf("url" to safeUrl, "attempt" to (attempt + 1).toString()),
            )
            val wait = retryAfterMs
            if (wait != null) backoffClock.delayMillis(wait) else backoffClock.delay(attempt)
            attempt++
            if (closed) throw disposedError()
        }
    }

    // A cause can quote a URL in its message or stack trace; then only redacted text is logged.
    private fun forLog(error: NetworkError): NetworkError {
        val cause = error.underlyingError ?: return error
        val safe = RedactionPolicy.redactTrace(cause)
        if (safe == cause.stackTraceToString()) return error
        return NetworkError(error.code, error.message, error.severity, RuntimeException(safe))
    }

    /** Convenience wrapper for GET requests. */
    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): NetworkResponse = execute(NetworkRequest(url, NetworkMethod.GET, headers))

    /** Convenience wrapper for POST requests. */
    suspend fun post(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): NetworkResponse = execute(NetworkRequest(url, NetworkMethod.POST, headers, body))

    /** Convenience wrapper for PUT requests. */
    suspend fun put(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): NetworkResponse = execute(NetworkRequest(url, NetworkMethod.PUT, headers, body))

    /** Convenience wrapper for DELETE requests. */
    suspend fun delete(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): NetworkResponse = execute(NetworkRequest(url, NetworkMethod.DELETE, headers))

    /** Convenience wrapper for PATCH requests. */
    suspend fun patch(
        url: String,
        body: ByteArray,
        headers: Map<String, String> = emptyMap(),
    ): NetworkResponse = execute(NetworkRequest(url, NetworkMethod.PATCH, headers, body))

    private fun buildRequest(request: NetworkRequest): Request =
        try {
            val contentType =
                request.headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
            val needsBody =
                request.method == NetworkMethod.POST ||
                    request.method == NetworkMethod.PUT ||
                    request.method == NetworkMethod.PATCH
            val bytes = request.body ?: if (needsBody) ByteArray(0) else null
            val body = bytes?.toRequestBody((contentType ?: "application/json").toMediaTypeOrNull())
            Request.Builder()
                .url(request.url)
                .method(request.method.value, if (isRetryable(request)) body else body?.let(::OneShotBody))
                .apply { request.headers.forEach { (k, v) -> addHeader(k, v) } }
                .build()
        } catch (_: IllegalArgumentException) {
            // The cause is dropped: OkHttp quotes the URL or header value in it.
            throw NetworkError(SyzygyErrorCode.unknown, "Invalid request")
        }

    private fun retryAfterMillis(headers: Map<String, String>): Long? {
        val value = headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value
        val seconds = value?.trim()?.toDoubleOrNull()?.takeIf { it >= 0 } ?: return null
        return minOf(ExponentialBackoffClock.BACKOFF_CAP_MS.toDouble(), seconds * 1000).toLong()
    }

    private fun transportError(cause: IOException): NetworkError {
        val code =
            if (cause is InterruptedIOException) SyzygyErrorCode.timeout else SyzygyErrorCode.networkUnavailable
        val what = if (cause is InterruptedIOException) "timed out" else "failed"
        return NetworkError(code, "Request $what (${cause.javaClass.simpleName})", underlyingError = cause)
    }

    private suspend fun executeOnce(
        client: OkHttpClient,
        request: Request,
    ): NetworkResponse =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            calls.add(call)
            cont.invokeOnCancellation {
                calls.remove(call)
                call.cancel()
            }
            if (closed) call.cancel()

            call.enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        calls.remove(call)
                        cont.resumeWithException(e)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        // Reading the body can fail; it must still resume the caller.
                        val result =
                            runCatching {
                                response.use { resp ->
                                    NetworkResponse(
                                        statusCode = resp.code,
                                        data = resp.body?.bytes() ?: ByteArray(0),
                                        headers = resp.headers.toMap(),
                                    )
                                }
                            }
                        calls.remove(call)
                        result.fold({ cont.resume(it) }, { cont.resumeWithException(it) })
                    }
                },
            )
        }
}
