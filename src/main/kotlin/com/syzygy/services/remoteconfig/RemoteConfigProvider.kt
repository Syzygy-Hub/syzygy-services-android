package com.syzygy.services.remoteconfig

import com.syzygy.services.internal.Json
import com.syzygy.services.internal.RedactionPolicy
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol
import com.syzygyhub.foundation.contracts.network.NetworkClientProtocol
import com.syzygyhub.foundation.contracts.network.NetworkMethod
import com.syzygyhub.foundation.contracts.network.NetworkRequest
import com.syzygyhub.foundation.errors.SyzygyError
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import com.syzygyhub.foundation.primitives.time.TimeProvider
import kotlinx.coroutines.CancellationException

/**
 * Contract for fetching and reading remote configuration values.
 */
interface RemoteConfigProvider {
    /**
     * The timestamp of the most recent successful fetch, or `null` if
     * no fetch has been performed yet.
     */
    val lastFetchTime: SyzygyTimestamp?

    /**
     * Fetches the latest configuration from the remote source.
     *
     * Implementations must not throw — failures are handled internally and
     * the provider falls back to default values.
     */
    suspend fun fetch()

    /** The string at [key], or [default] when absent or not a JSON string. */
    fun getString(
        key: String,
        default: String = "",
    ): String

    /** The whole number at [key], or [default]. Strings are not converted. */
    fun getInt(
        key: String,
        default: Int = 0,
    ): Int

    /** The boolean at [key], or [default]. Strings and numbers are not converted. */
    fun getBoolean(
        key: String,
        default: Boolean = false,
    ): Boolean

    /** The number at [key], or [default]. Strings are not converted. */
    fun getDouble(
        key: String,
        default: Double = 0.0,
    ): Double
}

/**
 * [RemoteConfigProvider] that fetches configuration from a remote JSON
 * endpoint via [networkClient] and falls back to [defaults] on any failure.
 *
 * The endpoint returns a JSON object (e.g. `{"feature_flag":true,"timeout_seconds":30}`).
 * Typed getters read the JSON type as it is; nested objects and arrays are ignored
 * by them.
 *
 * ### Cache TTL
 * [cacheTtlSeconds] controls how long a successful fetch result is considered
 * fresh.  When [fetch] is called and [lastFetchTime] is within [cacheTtlSeconds]
 * seconds of the current time, the in-memory cache is returned immediately and
 * no network request is made.  When the cache is empty (first call) or older
 * than [cacheTtlSeconds], the remote endpoint is contacted.
 *
 * @param networkClient The client used to perform the fetch request.
 * @param configUrl The URL of the remote configuration endpoint.
 * @param defaults Default values returned when a key is absent or the fetch
 *   has not yet succeeded.
 * @param cacheTtlSeconds How many seconds a successful fetch result is
 *   considered fresh before the next [fetch] call hits the network again.
 *   Defaults to 3600 (one hour).
 * @param clock Injectable time source used to determine cache freshness.
 *   Defaults to [System.currentTimeMillis]. Override in tests to control time.
 * @param logger Optional logger for fetch failures and recoveries. When provided,
 *   a warn-level entry is emitted on fetch failure and an info-level entry on recovery.
 */
class NetworkRemoteConfigProvider(
    private val networkClient: NetworkClientProtocol? = null,
    private val configUrl: String = "",
    private val defaults: Map<String, Any> = emptyMap(),
    val cacheTtlSeconds: Long = 3600L,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logger: LoggerProtocol? = null,
) : RemoteConfigProvider {
    /** Takes the time used for cache age and [lastFetchTime] from [timeProvider]. */
    constructor(
        timeProvider: TimeProvider,
        networkClient: NetworkClientProtocol? = null,
        configUrl: String = "",
        defaults: Map<String, Any> = emptyMap(),
        cacheTtlSeconds: Long = 3600L,
        logger: LoggerProtocol? = null,
    ) : this(
        networkClient,
        configUrl,
        defaults,
        cacheTtlSeconds,
        { timeProvider.now().millisecondsSinceEpoch },
        logger,
    )

    // Replaced as a whole, so readers never see half of a fetch.
    @Volatile
    private var store: Map<String, Any> = defaults.toMap()

    /** Timestamp of the most recent successful remote fetch. */
    override var lastFetchTime: SyzygyTimestamp? = null
        private set

    /**
     * Fetches the remote configuration unless the cache is still within [cacheTtlSeconds].
     *
     * - When [lastFetchTime] is `null` (no previous fetch) the network is always contacted.
     * - When the time elapsed since [lastFetchTime] is less than [cacheTtlSeconds] seconds
     *   the cached values are used and no network call is made.
     * - On a successful network response [lastFetchTime] is updated.
     * - On failure the existing (default) values are retained and [lastFetchTime] is
     *   not updated.
     */
    override suspend fun fetch() {
        if (networkClient == null || configUrl.isBlank()) return

        // Return cached result if within TTL
        val lastFetch = lastFetchTime
        if (lastFetch != null) {
            val elapsedSeconds = (clock() - lastFetch.millisecondsSinceEpoch) / 1000L
            if (elapsedSeconds < cacheTtlSeconds) return
        }

        val safeUrl = RedactionPolicy.redactUrl(configUrl)
        try {
            val response = networkClient.execute(NetworkRequest(url = configUrl, method = NetworkMethod.GET))
            val values = if (response.isSuccess) Json.parseObject(response.data.decodeToString()) else null
            if (values == null) {
                logger?.warning(
                    "RemoteConfigProvider: fetch failed — HTTP ${response.statusCode} without a JSON object",
                    mapOf("status_code" to response.statusCode.toString(), "url" to safeUrl),
                )
                return
            }
            // Exactly the defaults plus this response; JSON null leaves the default.
            val fetched = buildMap { values.forEach { (k, v) -> if (v != null) put(k, v) } }
            synchronized(this) { store = defaults + fetched }
            val first = lastFetchTime == null
            lastFetchTime = SyzygyTimestamp(clock())
            if (first) logger?.info("RemoteConfigProvider: config loaded from $safeUrl")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val reason = RedactionPolicy.redactText((e as? SyzygyError)?.message ?: e.javaClass.simpleName)
            logger?.warning(
                "RemoteConfigProvider: fetch failed — $reason",
                mapOf("url" to safeUrl, "reason" to reason),
            )
        }
    }

    override fun getString(
        key: String,
        default: String,
    ): String = store[key] as? String ?: default

    override fun getInt(
        key: String,
        default: Int,
    ): Int {
        val number = (store[key] as? Number)?.toDouble() ?: return default
        val whole = number % 1.0 == 0.0 && number >= Int.MIN_VALUE && number <= Int.MAX_VALUE
        return if (whole) number.toInt() else default
    }

    override fun getBoolean(
        key: String,
        default: Boolean,
    ): Boolean = store[key] as? Boolean ?: default

    override fun getDouble(
        key: String,
        default: Double,
    ): Double = (store[key] as? Number)?.toDouble() ?: default

    /**
     * Sets a value directly — useful for tests or in-process overrides. The next
     * successful fetch discards it.
     */
    fun setValue(
        key: String,
        value: Any,
    ) {
        synchronized(this) { store = store + (key to value) }
    }
}
