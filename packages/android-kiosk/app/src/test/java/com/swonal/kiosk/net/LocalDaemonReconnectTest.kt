package com.swonal.kiosk.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reconnecting to the local daemon. A local frame only shows the motor's state once the current
 * connection's first frame has been reconciled (the HANDLES restore check), so nothing from a dropped
 * socket, or a reopened one before its first frame, can admit an engage. And a handshake that fails
 * before newWebSocket() returns never leaves the client holding a dead socket.
 */
class LocalDaemonReconnectTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val daemonSockets = LinkedBlockingQueue<WebSocket>()

    private fun enqueueDaemonConnection() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    daemonSockets.put(webSocket)
                }
            })
        )
    }

    private fun frame(accessory: String) =
        """{"type":"telemetry","weight_enabled":false,"accessory":"$accessory"}"""

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        // Sockets closing in the background can outlast MockWebServer's short shutdown wait.
        runCatching { server.shutdown() }
    }

    @Test
    fun `a reconnect is not reconciled until its first frame has run the restore check`() {
        enqueueDaemonConnection()
        enqueueDaemonConnection()
        // 127.0.0.1, not server.url(): the client only talks to a loopback daemon.
        val client = LocalDaemonFailSafeClient(daemonBaseUrlProvider = { "http://127.0.0.1:${server.port}" }, scope = scope)
        val firstFrames = LinkedBlockingQueue<String>()
        val releaseCallback = CountDownLatch(1)
        val inCallback = CountDownLatch(1)
        val holdNextFirstFrame = AtomicBoolean(false)
        client.onTelemetryAccessory = { frame, first, _ ->
            if (first) {
                if (holdNextFirstFrame.get()) {
                    inCallback.countDown()
                    releaseCallback.await(5, TimeUnit.SECONDS)
                }
                firstFrames.put(frame.accessory)
            }
        }
        client.start()

        // First connection: open, but no frame yet, so not reconciled.
        val daemon1 = daemonSockets.poll(5, TimeUnit.SECONDS)!!
        waitUntil("first connection") { client.currentSocket() != null }
        assertFalse(client.hasReconciledCurrentConnection())
        assertTrue(client.isConnectionAwaitingFirstFrame())
        daemon1.send(frame("BAR"))
        waitUntil("first frame reconciled") { client.hasReconciledCurrentConnection() }
        assertFalse(client.isConnectionAwaitingFirstFrame())
        val daemon1Client = client.currentSocket()!!
        assertTrue(client.isReconciled(daemon1Client))
        assertEquals("BAR", firstFrames.poll(1, TimeUnit.SECONDS))

        // The daemon restarts: the old connection drops, so its frames stop counting at once.
        holdNextFirstFrame.set(true)
        daemon1.close(1001, "restart")
        waitUntil("old connection closed") { client.currentSocket() == null }
        assertFalse(client.hasReconciledCurrentConnection())
        // No local connection: nothing to wait for on this link (the server link has its own check).
        assertFalse(client.isConnectionAwaitingFirstFrame())

        // The new connection opens before its first frame: still not reconciled.
        val daemon2 = daemonSockets.poll(10, TimeUnit.SECONDS)!!
        waitUntil("second connection") { client.currentSocket() != null }
        assertFalse(client.hasReconciledCurrentConnection())
        // Open before its first frame: admission is held, even if the server's frames look fresh,
        // and the new socket isn't reconciled even though the old one was (an engage that picks it
        // after the admission check is refused).
        assertTrue(client.isConnectionAwaitingFirstFrame())
        assertTrue(client.isReconciled(daemon1Client))
        assertFalse(client.isReconciled(client.currentSocket()!!))

        // Its first frame (the HANDLES boot default) is being reconciled: still not until it's done.
        daemon2.send(frame("HANDLES"))
        assertTrue(inCallback.await(5, TimeUnit.SECONDS))
        assertFalse(client.hasReconciledCurrentConnection())
        assertTrue(client.isConnectionAwaitingFirstFrame())
        assertFalse(client.isReconciled(client.currentSocket()!!))
        releaseCallback.countDown()
        waitUntil("second frame reconciled") { client.hasReconciledCurrentConnection() }
        assertFalse(client.isConnectionAwaitingFirstFrame())
        assertEquals("HANDLES", firstFrames.poll(1, TimeUnit.SECONDS))

        client.stop()
        assertFalse(client.hasReconciledCurrentConnection())
        daemon2.close(1000, "done")
    }

    /**
     * Runs each OkHttp call on its own thread but returns only once the call has finished or
     * [waitMs] has passed. A call that fails fast (a refused loopback connect) therefore delivers
     * its callback before `newWebSocket` returns: the ordering that, on a busy device, left the
     * kiosk holding a dead socket after the daemon crash-loop test.
     */
    private class CallbackFirstExecutor(private val waitMs: Long = 300) : AbstractExecutorService() {
        @Volatile private var shutdown = false
        override fun execute(command: Runnable) {
            val done = CountDownLatch(1)
            Thread {
                try { command.run() } finally { done.countDown() }
            }.apply { isDaemon = true; start() }
            done.await(waitMs, TimeUnit.MILLISECONDS)
        }
        override fun shutdown() { shutdown = true }
        override fun shutdownNow(): MutableList<Runnable> { shutdown = true; return mutableListOf() }
        override fun isShutdown() = shutdown
        override fun isTerminated() = shutdown
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private fun waitFor(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }

    @Test
    fun `reconnects when a failed handshake reports before newWebSocket returns`() {
        // A port with nothing listening: every connect is refused at once, like a daemon that is down.
        val port = ServerSocket(0).use { it.localPort }
        val client = OkHttpClient.Builder()
            .dispatcher(Dispatcher(CallbackFirstExecutor()))
            .connectTimeout(500, TimeUnit.MILLISECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()
        val daemon = LocalDaemonFailSafeClient({ "http://127.0.0.1:$port" }, scope, client = client)
        val restarted = MockWebServer()
        try {
            daemon.start()
            Thread.sleep(1200) // at least two refused attempts while the daemon is "down"

            // The daemon comes back on the same port.
            restarted.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {}
            }))
            restarted.start(port)

            assertTrue(
                waitFor(8000) { daemon.connected.value },
                "kiosk never reopened the daemon WebSocket after a fast handshake failure"
            )
        } finally {
            daemon.stop()
            runCatching { restarted.shutdown() }
        }
    }
}
