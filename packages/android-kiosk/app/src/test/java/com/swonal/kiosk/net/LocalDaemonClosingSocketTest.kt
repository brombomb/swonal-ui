package com.swonal.kiosk.net

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * A daemon that sends a frame and closes the socket at once, reading nothing (a restart, or a mock that drops the
 * link): the client must still pass that frame on. The close is an RST once the client's writes reach it, and a
 * second write by the client then fails and closes the socket before its reader takes the frame: so at open the
 * client writes no more than on main (a cleared button-engage hold goes out on the first frame instead).
 */
class LocalDaemonClosingSocketTest {

    /** Sockets the daemon accepted: a frame passed on once a second one opened may be that one's. */
    private val opens = AtomicInteger(0)
    private val daemon = object : NanoWSD("127.0.0.1", 0) {
        override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): WebSocket = object : WebSocket(handshake) {
            override fun onOpen() {
                opens.incrementAndGet()
                send("""{"type":"telemetry","weight_enabled":true,"rep_count":0}""")
                // Before its read loop, so nothing the client wrote is read: NanoWSD closes the socket at once.
                close(WebSocketFrame.CloseCode.GoingAway, "gone", false)
            }
            override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, initiatedByRemote: Boolean) = Unit
            override fun onMessage(message: WebSocketFrame?) = Unit
            override fun onPong(pong: WebSocketFrame?) = Unit
            override fun onException(exception: IOException?) = Unit
        }
    }.also { it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false) }

    @AfterEach
    fun tearDown() {
        daemon.stop()
    }

    @Test
    fun `a frame sent just before the daemon closes the socket is passed on`() {
        // Each trial lost the frame about half the time while a cleared hold went out at open.
        val lost = (1..20).count {
            opens.set(0)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val client = LocalDaemonFailSafeClient({ "http://127.0.0.1:${daemon.listeningPort}" }, scope, { true })
            try {
                client.start()
                val deadline = System.currentTimeMillis() + 3_000
                // The first socket's frame: before the client reconnects (about a second after the close).
                while (client.lastLocalTelemetry.value == null && opens.get() < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(5)
                }
                val passedOn = client.lastLocalTelemetry.value?.weightEnabled == true
                !passedOn || opens.get() > 1
            } finally {
                client.stop()
                scope.cancel()
            }
        }
        assertEquals(0, lost, "frames lost out of 20")
    }
}
