package com.syzygy.services.websocket

import com.syzygy.services.networking.TestBackoffClock
import com.syzygyhub.foundation.contracts.websocket.WebSocketConnectionState
import com.syzygyhub.foundation.contracts.websocket.WebSocketError
import com.syzygyhub.foundation.contracts.websocket.WebSocketMessage
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The server end of each socket, in the order they opened. Echoes frames. */
private class ServerSide : WebSocketListener() {
    val sockets = LinkedBlockingQueue<WebSocket>()
    val opened = AtomicInteger()

    override fun onOpen(
        webSocket: WebSocket,
        response: Response,
    ) {
        opened.incrementAndGet()
        sockets.add(webSocket)
    }

    override fun onMessage(
        webSocket: WebSocket,
        text: String,
    ) {
        webSocket.send(text)
    }

    override fun onMessage(
        webSocket: WebSocket,
        bytes: ByteString,
    ) {
        webSocket.send(bytes)
    }

    override fun onClosing(
        webSocket: WebSocket,
        code: Int,
        reason: String,
    ) {
        webSocket.close(code, reason)
    }

    fun next(): WebSocket = assertNotNull(sockets.poll(5, TimeUnit.SECONDS))
}

class WebSocketProviderTest {
    private lateinit var server: MockWebServer
    private val serverSide = ServerSide()
    private val clock = TestBackoffClock()
    private lateinit var socket: OkHttpWebSocketProvider

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
        socket = OkHttpWebSocketProvider(backoffClock = clock)
    }

    @AfterTest
    fun tearDown() {
        socket.dispose()
        runCatching { server.shutdown() }
    }

    private fun url(path: String = "/ws") = server.url(path).toString().replace("http://", "ws://")

    private fun accept(times: Int = 1) = repeat(times) { server.enqueue(MockResponse().withWebSocketUpgrade(serverSide)) }

    private fun refuse(times: Int = 1) = repeat(times) { server.enqueue(MockResponse().setResponseCode(503)) }

    private suspend fun awaitState(predicate: (WebSocketConnectionState) -> Boolean) =
        withTimeout(5_000) { socket.connectionState.first(predicate) }

    private suspend fun nextMessage() = withTimeout(5_000) { socket.messages.first() }

    @Test
    fun `connect completes when open and echoes text and binary`() =
        runBlocking<Unit> {
            accept()
            assertIs<WebSocketConnectionState.Disconnected>(socket.connectionState.value)
            socket.connect(url())
            assertIs<WebSocketConnectionState.Connected>(socket.connectionState.value)

            socket.sendText("hi")
            assertEquals(WebSocketMessage.Text("hi"), nextMessage())
            socket.sendBinary(byteArrayOf(1, -2, 3))
            val binary = assertIs<WebSocketMessage.Binary>(nextMessage())
            assertContentEquals(byteArrayOf(1, -2, 3), binary.data)
        }

    @Test
    fun `a failed handshake throws without retrying`() =
        runBlocking<Unit> {
            refuse()
            val error = assertFailsWith<WebSocketError> { socket.connect(url()) }
            assertEquals(SyzygyErrorCode.networkUnavailable, error.code)
            assertNotNull(assertIs<WebSocketConnectionState.Disconnected>(socket.connectionState.value).cause)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun `a handshake that never answers times out`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val quick = OkHttpWebSocketProvider(connectTimeoutSeconds = 1)
            withTimeout(5_000) { assertFailsWith<WebSocketError> { quick.connect(url()) } }
            quick.dispose()
        }

    @Test
    fun `send while not connected throws the Foundation error`() =
        runBlocking<Unit> {
            assertEquals(SyzygyErrorCode.networkUnavailable, assertFailsWith<WebSocketError> { socket.sendText("x") }.code)
            assertFailsWith<WebSocketError> { socket.sendBinary(ByteArray(1)) }
        }

    @Test
    fun `an unexpected drop reconnects and messages keep flowing`() =
        runBlocking<Unit> {
            accept(2)
            socket.connect(url())
            serverSide.next().close(1011, "restart")

            val second = serverSide.next()
            awaitState { it is WebSocketConnectionState.Connected }
            second.send("after")

            assertEquals(WebSocketMessage.Text("after"), nextMessage())
            assertEquals(listOf(0), clock.attempts)
        }

    @Test
    fun `gives up after three reconnects and the counter resets after a success`() =
        runBlocking<Unit> {
            accept()
            refuse(2)
            accept()
            refuse(3)
            socket.connect(url())

            serverSide.next().close(1011, null)
            val second = serverSide.next()
            awaitState { it is WebSocketConnectionState.Connected }
            second.close(1011, null)

            val state = awaitState { it is WebSocketConnectionState.Disconnected }
            assertNotNull((state as WebSocketConnectionState.Disconnected).cause)
            assertEquals(listOf(0, 1, 2, 0, 1, 2), clock.attempts)
            assertEquals(7, server.requestCount)
        }

    @Test
    fun `disconnect stays disconnected and the stream survives a later connect`() =
        runBlocking<Unit> {
            accept(2)
            // Wait for each echo itself: a fixed delay loses one that arrives late.
            val echoes = Channel<WebSocketMessage>(Channel.UNLIMITED)
            val received =
                async(Dispatchers.Default) { socket.messages.onEach { echoes.trySend(it) }.toList() }
            socket.connect(url())
            socket.sendText("one")
            withTimeout(5_000) { echoes.receive() }
            socket.disconnect()
            socket.disconnect()
            delay(200)

            assertEquals(WebSocketConnectionState.Disconnected(), socket.connectionState.value)
            assertEquals(1, server.requestCount)
            assertEquals(emptyList(), clock.attempts)
            assertFalse(received.isCompleted)

            socket.connect(url())
            socket.sendText("two")
            withTimeout(5_000) { echoes.receive() }
            socket.dispose()

            val messages = withTimeout(5_000) { received.await() }
            assertEquals(listOf<WebSocketMessage>(WebSocketMessage.Text("one"), WebSocketMessage.Text("two")), messages)
        }

    @Test
    fun `disconnect during a reconnect stops it`() =
        runBlocking<Unit> {
            accept()
            val slow =
                OkHttpWebSocketProvider(
                    backoffClock = { delay(60_000) },
                )
            slow.connect(url())
            serverSide.next().close(1011, null)
            withTimeout(5_000) { slow.connectionState.first { it == WebSocketConnectionState.Connecting } }
            slow.disconnect()
            delay(100)
            assertEquals(WebSocketConnectionState.Disconnected(), slow.connectionState.value)
            assertEquals(1, server.requestCount)
            slow.dispose()
        }

    @Test
    fun `connect while reconnecting opens a socket before returning`() =
        runBlocking<Unit> {
            accept(2)
            val waiting = OkHttpWebSocketProvider(backoffClock = { delay(60_000) })
            waiting.connect(url())
            serverSide.next().close(1011, null)
            withTimeout(5_000) { waiting.connectionState.first { it == WebSocketConnectionState.Connecting } }

            withTimeout(5_000) { waiting.connect(url()) }

            assertIs<WebSocketConnectionState.Connected>(waiting.connectionState.value)
            waiting.dispose()
        }

    @Test
    fun `events from a replaced socket are ignored`() =
        runBlocking<Unit> {
            accept(2)
            socket.connect(url("/a"))
            val old = serverSide.next()
            socket.connect(url("/b"))
            val current = serverSide.next()

            old.send("stale")
            old.close(1011, null)
            delay(200)
            current.send("fresh")

            assertEquals(WebSocketMessage.Text("fresh"), nextMessage())
            assertIs<WebSocketConnectionState.Connected>(socket.connectionState.value)
            assertEquals(2, server.requestCount)
        }

    @Test
    fun `concurrent connects share one socket`() =
        runBlocking<Unit> {
            accept(2)
            (1..10).map { async(Dispatchers.Default) { socket.connect(url()) } }.awaitAll()
            delay(200)
            assertEquals(1, server.requestCount)
            assertEquals(1, serverSide.opened.get())
        }

    @Test
    fun `disconnect while connecting fails connect with cancelled`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val pending = async(Dispatchers.Default) { runCatching { socket.connect(url()) } }
            server.takeRequest()
            socket.disconnect()
            val error = withTimeout(5_000) { pending.await() }.exceptionOrNull()
            assertEquals(SyzygyErrorCode.cancelled, assertIs<WebSocketError>(error).code)
            assertEquals(WebSocketConnectionState.Disconnected(), socket.connectionState.value)
        }

    @Test
    fun `cancelling connect abandons the socket`() =
        runBlocking<Unit> {
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val job = launch(Dispatchers.Default) { socket.connect(url()) }
            server.takeRequest()
            job.cancel()
            job.join()
            assertEquals(WebSocketConnectionState.Disconnected(), socket.connectionState.value)
        }

    @Test
    fun `handshake headers are sent and the provider is called per attempt`() =
        runBlocking<Unit> {
            accept(2)
            val calls = AtomicInteger()
            val withHeaders =
                OkHttpWebSocketProvider(
                    headers = mapOf("X-Static" to "s"),
                    headerProvider = { mapOf("Authorization" to "Bearer ${calls.incrementAndGet()}") },
                    backoffClock = clock,
                )
            withHeaders.connect(url())
            serverSide.next().close(1011, null)
            serverSide.next()

            val first = server.takeRequest()
            assertEquals("s", first.getHeader("X-Static"))
            assertEquals("Bearer 1", first.getHeader("Authorization"))
            assertEquals("Bearer 2", server.takeRequest().getHeader("Authorization"))
            withHeaders.dispose()
        }

    @Test
    fun `disconnect before any connect does nothing`() {
        socket.disconnect()
        socket.disconnect()
        assertEquals(WebSocketConnectionState.Disconnected(), socket.connectionState.value)
    }

    @Test
    fun `binary frames are not also delivered as text`() =
        runBlocking<Unit> {
            accept()
            socket.connect(url())
            socket.sendBinary(byteArrayOf(7))
            socket.sendText("next")
            assertIs<WebSocketMessage.Binary>(nextMessage())
            assertEquals(WebSocketMessage.Text("next"), nextMessage())
        }

    @Test
    fun `close and use dispose the provider`() =
        runBlocking<Unit> {
            accept()
            val used = OkHttpWebSocketProvider()
            used.use { it.connect(url()) }
            used.close()
            assertEquals(WebSocketConnectionState.Disconnected(), used.connectionState.value)
            assertFailsWith<WebSocketError> { used.connect(url()) }
            assertFailsWith<WebSocketError> { used.sendText("x") }
            assertFailsWith<WebSocketError> { used.sendBinary(byteArrayOf(1)) }
        }

    @Test
    fun `racing connect, disconnect and close leaves it disconnected`() =
        runBlocking<Unit> {
            accept(20)
            repeat(20) {
                val racing = OkHttpWebSocketProvider()
                val connecting = launch(Dispatchers.Default) { runCatching { racing.connect(url()) } }
                val closing =
                    (1..3).map {
                        launch(Dispatchers.Default) {
                            racing.disconnect()
                            racing.close()
                        }
                    }
                withTimeout(5_000) { (closing + connecting).forEach { it.join() } }
                assertIs<WebSocketConnectionState.Disconnected>(racing.connectionState.value)
            }
        }

    @Test
    fun `dispose is final, idempotent and leaves an app client open`() =
        runBlocking<Unit> {
            val app = OkHttpClient()
            val provider = OkHttpWebSocketProvider(client = app)
            provider.dispose()
            provider.dispose()
            assertFailsWith<WebSocketError> { provider.connect(url()) }
            assertFailsWith<WebSocketError> { provider.sendText("x") }
            assertNull(withTimeout(1_000) { provider.messages.toList() }.firstOrNull())
            assertFalse(app.dispatcher.executorService.isShutdown)
        }
}
