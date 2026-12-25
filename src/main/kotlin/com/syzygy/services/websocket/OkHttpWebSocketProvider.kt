package com.syzygy.services.websocket

import com.syzygy.services.networking.BackoffClock
import com.syzygy.services.networking.ExponentialBackoffClock
import com.syzygyhub.foundation.contracts.websocket.WebSocketConnectionState
import com.syzygyhub.foundation.contracts.websocket.WebSocketError
import com.syzygyhub.foundation.contracts.websocket.WebSocketMessage
import com.syzygyhub.foundation.contracts.websocket.WebSocketProvider
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.errors.SyzygyErrorSeverity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OkHttp-backed Foundation [WebSocketProvider].
 *
 * [connect] returns once the socket is open and throws if the handshake fails.
 * After an unexpected drop (anything but [disconnect]) it reconnects up to
 * [maxReconnectAttempts] times with backoff; the count resets after each
 * successful open. [messages] completes only on [dispose].
 *
 * @param client The app's own [OkHttpClient]; never shut down by this class.
 * @param headers Handshake headers.
 * @param headerProvider Called before every attempt; its headers override [headers].
 * @param pingIntervalSeconds Protocol heartbeat; 0 turns it off.
 */
class OkHttpWebSocketProvider(
    client: OkHttpClient? = null,
    private val headers: Map<String, String> = emptyMap(),
    private val headerProvider: (suspend () -> Map<String, String>)? = null,
    pingIntervalSeconds: Long = 30,
    private val maxReconnectAttempts: Int = 3,
    private val backoffClock: BackoffClock = ExponentialBackoffClock(),
    private val connectTimeoutSeconds: Long = 30,
) : WebSocketProvider,
    AutoCloseable {
    /** One [connect] call's connection, including its reconnects. */
    private class Session(val url: String) {
        val opened = CompletableDeferred<Unit>()
        var job: Job? = null
        var attempt: Attempt? = null
        var waiters = 0
    }

    /** One socket. */
    private class Attempt {
        val opened = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Throwable>()
        var socket: WebSocket? = null
        var isOpen = false
    }

    private val ownsClient = client == null

    private val okHttpClient: OkHttpClient =
        (client?.newBuilder() ?: OkHttpClient.Builder())
            .pingInterval(maxOf(0L, pingIntervalSeconds), TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val incoming = Channel<WebSocketMessage>(Channel.UNLIMITED)
    private val mutableState = MutableStateFlow<WebSocketConnectionState>(WebSocketConnectionState.Disconnected())

    // Guarded by lock. Events from any session or socket that is not current are ignored.
    private var session: Session? = null
    private var disposed = false

    override val connectionState: StateFlow<WebSocketConnectionState> = mutableState.asStateFlow()

    override val messages: Flow<WebSocketMessage> = incoming.receiveAsFlow()

    override suspend fun connect(url: String) {
        val current =
            synchronized(lock) {
                if (disposed) throw WebSocketError("WebSocket has been disposed")
                // Join a connection that is open or opening; a reconnecting one is replaced.
                session?.takeIf { it.url == url && (!it.opened.isCompleted || it.attempt?.isOpen == true) } ?: run {
                    end(session, cancelled("Replaced by a newer connect()"))
                    Session(url).also { created ->
                        session = created
                        mutableState.value = WebSocketConnectionState.Connecting
                        created.job = scope.launch(start = CoroutineStart.LAZY) { run(created) }
                    }
                }.also { it.waiters++ }
            }
        current.job?.start()
        try {
            current.opened.await()
        } catch (e: CancellationException) {
            synchronized(lock) {
                if (--current.waiters == 0 && !current.opened.isCompleted && session === current) {
                    session = null
                    end(current, cancelled("connect() was cancelled"))
                    mutableState.value = WebSocketConnectionState.Disconnected()
                }
            }
            throw e
        }
    }

    override suspend fun sendText(message: String) = send { it.send(message) }

    override suspend fun sendBinary(data: ByteArray) = send { it.send(data.toByteString()) }

    private fun send(frame: (WebSocket) -> Boolean) {
        val socket = synchronized(lock) { session?.attempt?.takeIf { it.isOpen }?.socket }
        if (socket == null || !frame(socket)) throw WebSocketError("WebSocket is not connected")
    }

    override fun disconnect() {
        synchronized(lock) {
            val current = session
            session = null
            end(current, cancelled("disconnect() was called"))
            mutableState.value = WebSocketConnectionState.Disconnected()
        }
    }

    override fun dispose() {
        synchronized(lock) {
            if (disposed) return
            disposed = true
        }
        disconnect()
        incoming.close()
        if (ownsClient) {
            okHttpClient.dispatcher.executorService.shutdown()
            okHttpClient.connectionPool.evictAll()
        }
    }

    /** Same as [dispose]. */
    override fun close() = dispose()

    private fun cancelled(message: String) =
        WebSocketError(
            message,
            code = SyzygyErrorCode.cancelled,
            severity = SyzygyErrorSeverity.INFO
        )

    // Called with lock held.
    private fun end(
        ending: Session?,
        reason: WebSocketError,
    ) {
        if (ending == null) return
        ending.job?.cancel()
        ending.attempt?.let { attempt ->
            val socket = attempt.socket
            if (attempt.isOpen) socket?.close(1000, "Client disconnect") else socket?.cancel()
            attempt.isOpen = false
        }
        ending.attempt = null
        ending.opened.completeExceptionally(reason)
    }

    private suspend fun run(current: Session) {
        var attempt = open(current) ?: return
        var failure = awaitOpen(attempt)
        if (failure != null) {
            finish(current, failure)
            return
        }
        current.opened.complete(Unit)

        while (true) {
            var cause = attempt.closed.await()
            var tries = 0
            while (true) {
                if (!setState(current, WebSocketConnectionState.Connecting)) return
                if (tries >= maxReconnectAttempts) {
                    finish(current, cause)
                    return
                }
                backoffClock.delay(tries)
                tries++
                attempt = open(current) ?: return
                failure = awaitOpen(attempt)
                if (failure == null) break
                cause = failure
            }
        }
    }

    private fun setState(
        current: Session,
        state: WebSocketConnectionState,
    ): Boolean =
        synchronized(lock) {
            if (session !== current) return false
            mutableState.value = state
            true
        }

    private fun finish(
        current: Session,
        cause: Throwable,
    ) {
        synchronized(lock) {
            if (session !== current) return
            session = null
            mutableState.value = WebSocketConnectionState.Disconnected(cause)
        }
        current.opened.completeExceptionally(WebSocketError("Could not connect the WebSocket", cause))
    }

    /** Starts a new socket, or returns `null` when [current] is no longer wanted. */
    private suspend fun open(current: Session): Attempt? {
        val attempt = Attempt()
        val request =
            try {
                val all = headers + (headerProvider?.invoke() ?: emptyMap())
                Request.Builder()
                    .url(current.url)
                    .apply { all.forEach { (k, v) -> header(k, v) } }
                    .build()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The message is dropped: it can quote a header value.
                attempt.opened.completeExceptionally(
                    IOException("Invalid handshake request (${e.javaClass.simpleName})")
                )
                null
            }
        synchronized(lock) {
            if (session !== current) return null
            current.attempt = attempt
            if (request != null) attempt.socket = okHttpClient.newWebSocket(request, Listener(current, attempt))
        }
        return attempt
    }

    /** Waits for the handshake; returns the failure, or `null` when open. */
    private suspend fun awaitOpen(attempt: Attempt): Throwable? =
        try {
            val opened = withTimeoutOrNull(connectTimeoutSeconds * 1000) { attempt.opened.await() }
            if (opened == null) {
                attempt.socket?.cancel()
                IOException("WebSocket handshake timed out")
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

    private inner class Listener(
        private val owner: Session,
        private val attempt: Attempt,
    ) : WebSocketListener() {
        private fun isCurrent() = session === owner && owner.attempt === attempt

        override fun onOpen(
            webSocket: WebSocket,
            response: Response,
        ) {
            synchronized(lock) {
                if (!isCurrent()) {
                    webSocket.cancel()
                    return
                }
                attempt.isOpen = true
                mutableState.value = WebSocketConnectionState.Connected
            }
            attempt.opened.complete(Unit)
        }

        override fun onMessage(
            webSocket: WebSocket,
            text: String,
        ) = deliver(WebSocketMessage.Text(text))

        override fun onMessage(
            webSocket: WebSocket,
            bytes: ByteString,
        ) = deliver(WebSocketMessage.Binary(bytes.toByteArray()))

        private fun deliver(message: WebSocketMessage) {
            synchronized(lock) {
                if (isCurrent()) incoming.trySend(message)
            }
        }

        override fun onClosing(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) {
            webSocket.close(1000, null)
            dropped(IOException("WebSocket closed by the server ($code)"))
        }

        override fun onClosed(
            webSocket: WebSocket,
            code: Int,
            reason: String,
        ) = dropped(IOException("WebSocket closed ($code)"))

        override fun onFailure(
            webSocket: WebSocket,
            t: Throwable,
            response: Response?,
        ) = dropped(t)

        private fun dropped(cause: Throwable) {
            synchronized(lock) { attempt.isOpen = false }
            attempt.opened.completeExceptionally(cause)
            attempt.closed.complete(cause)
        }
    }
}
