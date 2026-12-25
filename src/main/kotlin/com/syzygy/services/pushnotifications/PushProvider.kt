package com.syzygy.services.pushnotifications

import com.syzygy.services.internal.Json
import com.syzygy.services.internal.warn
import com.syzygyhub.foundation.contracts.logging.LoggerProtocol
import com.syzygyhub.foundation.contracts.storage.StorageKey
import com.syzygyhub.foundation.contracts.storage.StorageProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * A parsed push notification.
 *
 * @property title The notification title, or `null`.
 * @property body The notification text, or `null`.
 * @property data Custom data; non-string values are kept as their JSON text.
 * @property rawPayload The original JSON text when one was parsed.
 */
data class NotificationPayload(
    val title: String? = null,
    val body: String? = null,
    val data: Map<String, String> = emptyMap(),
    val rawPayload: String = "",
) {
    /** The first non-empty of `data.route`, `data.deeplink` and `data.url`. */
    val route: String?
        get() = listOf("route", "deeplink", "url").firstNotNullOfOrNull { data[it]?.takeIf(String::isNotEmpty) }

    /** Mutable builder; obtain it with [NotificationPayload.build]. */
    class Builder(
        var title: String? = null,
        var body: String? = null,
        var rawPayload: String = "",
    ) {
        private val dataMap = mutableMapOf<String, String>()

        fun data(
            key: String,
            value: String,
        ): Builder {
            dataMap[key] = value
            return this
        }

        fun dataAll(map: Map<String, String>): Builder {
            dataMap.putAll(map)
            return this
        }

        fun build(): NotificationPayload = NotificationPayload(title, body, dataMap.toMap(), rawPayload)
    }

    companion object {
        fun build(
            title: String? = null,
            body: String? = null,
            rawPayload: String = "",
            block: Builder.() -> Unit = {},
        ): NotificationPayload = Builder(title, body, rawPayload).apply(block).build()

        /**
         * Parses an APNs (`aps.alert`), FCM (`notification` and `data`) or flat map.
         * Malformed input gives an empty or partial payload, never an exception.
         */
        fun parse(raw: Map<String, Any?>): NotificationPayload =
            try {
                parseMap(raw)
            } catch (_: Exception) {
                NotificationPayload()
            } catch (_: StackOverflowError) {
                NotificationPayload()
            }

        /** Parses a JSON object; anything else gives an empty payload. */
        fun fromJson(json: String): NotificationPayload =
            parse(Json.parseObject(json) ?: emptyMap()).copy(rawPayload = json)

        private fun parseMap(raw: Map<String, Any?>): NotificationPayload {
            val aps = raw["aps"] as? Map<*, *>
            if (aps != null) {
                val alert = aps["alert"]
                val fields = alert as? Map<*, *>
                return NotificationPayload(
                    title = text(fields?.get("title")),
                    body = if (fields != null) text(fields["body"]) else alert as? String,
                    data = strings(raw.filterKeys { it != "aps" }),
                )
            }
            val notification = raw["notification"] as? Map<*, *>
            val data = raw["data"] as? Map<*, *>
            if (notification != null || data != null) {
                return NotificationPayload(
                    title = text(notification?.get("title")),
                    body = text(notification?.get("body")),
                    data = data?.let(::strings) ?: emptyMap(),
                )
            }
            return NotificationPayload(
                title = text(raw["title"]),
                body = text(raw["body"]),
                data = strings(raw.filterKeys { it != "title" && it != "body" }),
            )
        }

        private fun text(value: Any?): String? = value?.let(Json::textOf)

        private fun strings(map: Map<*, *>): Map<String, String> =
            map.entries.associate { (k, v) -> k.toString() to Json.textOf(v) }
    }
}

/** The app's connection to its push service (FCM or any other). */
interface PushAdapter {
    /** Asks for notification permission; `true` when granted. */
    suspend fun requestPermission(): Boolean

    /** The current device token, or `null` if none is available yet. */
    suspend fun fetchToken(): String? = null

    /** Called by [PushProvider.unregister] to drop the token at the push service. */
    fun unregister() {}
}

/** Returned when a listener is added; call [unsubscribe] to remove it. */
fun interface PushSubscription {
    fun unsubscribe()
}

/**
 * Vendor-independent push notifications. The app delivers tokens and messages
 * from its push service; see the README for the FCM hookup.
 */
interface PushProvider {
    /** The current device token, or `null`. */
    val deviceToken: String?

    /** Asks for permission through the adapter and registers its token when granted. */
    suspend fun requestPermission(): Boolean

    /** Records a new device token and tells the token listeners. */
    fun registerToken(token: String)

    /** Forgets the token; token listeners receive `null`. */
    fun unregister()

    fun addTokenListener(listener: (String?) -> Unit): PushSubscription

    fun addReceivedListener(listener: (NotificationPayload) -> Unit): PushSubscription

    /** A tap that happened before any tap listener existed is delivered to the first one. */
    fun addTapListener(listener: (NotificationPayload) -> Unit): PushSubscription

    /** Parses a received message and delivers it to the received listeners. */
    fun handleNotification(raw: Map<String, Any?>): NotificationPayload

    /** [handleNotification] for a JSON object string. */
    fun handleNotification(json: String): NotificationPayload

    /** Parses a tapped notification and delivers it to the tap listeners. */
    fun handleNotificationTap(raw: Map<String, Any?>): NotificationPayload

    /** [handleNotificationTap] for a JSON object string. */
    fun handleNotificationTap(json: String): NotificationPayload
}

/**
 * The [PushProvider] implementation.
 *
 * With [storage] the device token survives a restart: it is loaded in the
 * background (await [restore]), and [registerToken] or [unregister] called before
 * that win. Restoring does not call the token listeners.
 *
 * @param adapter The app's push service; without one [requestPermission] is `false`.
 * @param storage Persists the token when set.
 * @param logger Receives storage failures.
 */
class DefaultPushProvider(
    private val adapter: PushAdapter? = null,
    private val storage: StorageProvider? = null,
    private val logger: LoggerProtocol? = null,
) : PushProvider {
    private class Listeners<T> {
        private val entries = LinkedHashMap<Any, (T) -> Unit>()

        val isEmpty: Boolean get() = entries.isEmpty()

        fun add(
            key: Any,
            listener: (T) -> Unit,
        ) {
            entries[key] = listener
        }

        fun remove(key: Any) {
            entries.remove(key)
        }

        fun snapshot(): List<(T) -> Unit> = entries.values.toList()
    }

    private val lock = Any()
    private val tokenListeners = Listeners<String?>()
    private val receivedListeners = Listeners<NotificationPayload>()
    private val tapListeners = Listeners<NotificationPayload>()
    private var pendingTap: NotificationPayload? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Both guarded by lock.
    private var tokenChanged = false
    private var lastWrite: Job? = null

    @Volatile
    override var deviceToken: String? = null
        private set

    private val restoring: Job? =
        storage?.let { store ->
            scope.launch {
                try {
                    val stored = store.get(TOKEN_KEY)
                    synchronized(lock) { if (!tokenChanged) deviceToken = stored }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warn(logger, "Could not load the push token (${e.javaClass.simpleName})")
                }
            }
        }

    /** Waits until the stored token has been loaded. Safe to call repeatedly. */
    suspend fun restore() {
        restoring?.join()
    }

    /** Waits until every storage write requested so far has finished. */
    suspend fun awaitPendingWrites() {
        synchronized(lock) { lastWrite }?.join()
    }

    override suspend fun requestPermission(): Boolean {
        val push = adapter ?: return false
        if (!push.requestPermission()) return false
        push.fetchToken()?.let(::registerToken)
        return true
    }

    override fun registerToken(token: String) = setToken(token)

    override fun unregister() {
        adapter?.unregister()
        setToken(null)
    }

    private fun setToken(token: String?) {
        val listeners =
            synchronized(lock) {
                val unchanged = deviceToken == token
                tokenChanged = true
                deviceToken = token
                // Written even when unchanged: the stored token may not be loaded yet.
                persist(token)
                if (unchanged) return
                tokenListeners.snapshot()
            }
        listeners.forEach { deliver(it, token) }
    }

    // Called with lock held, so writes are queued in call order.
    private fun persist(token: String?) {
        val store = storage ?: return
        val previous = lastWrite
        lastWrite =
            scope.launch {
                previous?.join()
                try {
                    if (token != null) store.set(token, TOKEN_KEY) else store.remove(TOKEN_KEY)
                } catch (e: Exception) {
                    warn(logger, "Could not update the push token (${e.javaClass.simpleName})")
                }
            }
    }

    override fun addTokenListener(listener: (String?) -> Unit): PushSubscription = subscribe(tokenListeners, listener)

    override fun addReceivedListener(listener: (NotificationPayload) -> Unit): PushSubscription =
        subscribe(
            receivedListeners,
            listener
        )

    override fun addTapListener(listener: (NotificationPayload) -> Unit): PushSubscription {
        val subscription: PushSubscription
        val tap: NotificationPayload?
        synchronized(lock) {
            subscription = subscribe(tapListeners, listener)
            tap = pendingTap
            pendingTap = null
        }
        tap?.let { deliver(listener, it) }
        return subscription
    }

    override fun handleNotification(raw: Map<String, Any?>): NotificationPayload =
        received(
            NotificationPayload.parse(raw)
        )

    override fun handleNotification(json: String): NotificationPayload = received(NotificationPayload.fromJson(json))

    override fun handleNotificationTap(raw: Map<String, Any?>): NotificationPayload =
        tapped(
            NotificationPayload.parse(raw)
        )

    override fun handleNotificationTap(json: String): NotificationPayload = tapped(NotificationPayload.fromJson(json))

    private fun received(payload: NotificationPayload): NotificationPayload {
        synchronized(lock) { receivedListeners.snapshot() }.forEach { deliver(it, payload) }
        return payload
    }

    private fun tapped(payload: NotificationPayload): NotificationPayload {
        val listeners =
            synchronized(lock) {
                if (tapListeners.isEmpty) pendingTap = payload
                tapListeners.snapshot()
            }
        listeners.forEach { deliver(it, payload) }
        return payload
    }

    private fun <T> subscribe(
        listeners: Listeners<T>,
        listener: (T) -> Unit,
    ): PushSubscription {
        val key = Any()
        synchronized(lock) { listeners.add(key, listener) }
        return PushSubscription { synchronized(lock) { listeners.remove(key) } }
    }

    companion object {
        /** The storage identifier of the persisted device token. */
        const val TOKEN_STORAGE_IDENTIFIER = "com.syzygy.push.deviceToken"
        private val TOKEN_KEY = StorageKey.string(TOKEN_STORAGE_IDENTIFIER)
    }

    // One failing listener must not stop the others.
    private fun <T> deliver(
        listener: (T) -> Unit,
        value: T,
    ) {
        runCatching { listener(value) }
    }
}
