package com.swonal.kiosk.net

import com.swonal.kiosk.model.TelemetryFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A held step weight's acknowledgement on the direct daemon socket ([LocalDaemonFailSafeClient.pingAfter]): only a
 * frame after the pong of the ping that followed the send, not the first after it nor a `link_lost` one, shows the
 * motor has the weight; an error for the weight before that pong, or a socket that closed, spoils it.
 */
class LocalDaemonWeightAckTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val daemonSockets = LinkedBlockingQueue<WebSocket>()
    /** Pings each daemon connection got, by connection (0 = first): the test answers them itself. */
    private val pings = CopyOnWriteArrayList<Int>()
    private var tags = 0.0
    private val passedOn = CopyOnWriteArrayList<TelemetryFrame>()

    private fun enqueueDaemonConnection(index: Int) {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    daemonSockets.put(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (text.contains("\"ping\"")) pings += index
                }
            })
        )
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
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
        runCatching { server.shutdown() }
    }

    private fun connect(): Pair<LocalDaemonFailSafeClient, WebSocket> {
        // 127.0.0.1, not server.url(): the client only talks to a loopback daemon.
        val client = LocalDaemonFailSafeClient(daemonBaseUrlProvider = { "http://127.0.0.1:${server.port}" }, scope = scope)
        // Every frame the client passes on, in order: it does so only after the acknowledgement saw it.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { client.localTelemetry.collect { passedOn += it } }
        client.start()
        val daemon = daemonSockets.poll(5, TimeUnit.SECONDS)!!
        waitUntil("the connection") { client.currentSocket() != null }
        return client to daemon
    }

    /**
     * Sends a frame at [lb] and waits until the client has passed it on ([LocalDaemonFailSafeClient.localTelemetry]),
     * which it does after the acknowledgement took it in (each frame tagged, so it is told apart).
     */
    private fun LocalDaemonFailSafeClient.frame(daemon: WebSocket, lb: Double, linkLost: Boolean = false) {
        tags += 0.25
        val tag = tags
        daemon.send(
            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":$lb,"link_lost":$linkLost,"applied_resistance_lb":$tag}"""
        )
        waitUntil("frame $tag passed on") { passedOn.any { it.appliedResistanceLb == tag } }
    }

    /**
     * Connection [index]'s pings answered in order as they come in, as the daemon answers them, until [ack]'s is: the
     * heartbeat pings too, so one can land just before it.
     */
    private fun pongUntilArmed(daemon: WebSocket, index: Int, ack: LocalDaemonFailSafeClient.WeightAck) {
        var answered = 0
        waitUntil("the acknowledgement's pong") {
            while (answered < pings.count { it == index }) {
                daemon.send("""{"type":"pong"}""")
                answered += 1
            }
            ack.framesAfterPong >= 0
        }
    }

    /** Connection [index]'s pings so far answered, as the daemon answers them. */
    private fun pongAll(daemon: WebSocket, index: Int) = repeat(pings.count { it == index }) { daemon.send("""{"type":"pong"}""") }

    @Test
    fun `only a live frame after the pong, not the first after it, acknowledges a weight`() {
        enqueueDaemonConnection(0)
        val (client, daemon) = connect()
        val ack = client.pingAfter(client.currentSocket()!!) { it.targetWeightLb == 45.0 }
        assertNotNull(ack)
        waitUntil("the ping") { pings.isNotEmpty() }

        // Before the pong: the daemon may not have run the send yet.
        client.frame(daemon, 45.0)
        assertFalse(ack!!.confirmed, "acknowledged before the pong")

        // The pong, then the first frame after it: it can have been built before the daemon took the weight.
        pongUntilArmed(daemon, 0, ack)
        client.frame(daemon, 45.0)
        assertFalse(ack.confirmed, "acknowledged on the first frame after the pong")
        // A link_lost frame keeps the weight the daemon had asked for: not the motor's.
        client.frame(daemon, 45.0, linkLost = true)
        assertFalse(ack.confirmed, "acknowledged on a link_lost frame")
        // Another weight on the motor: not it.
        client.frame(daemon, 30.0)
        assertFalse(ack.confirmed, "acknowledged on a frame at another weight")

        client.frame(daemon, 45.0)
        assertTrue(ack.confirmed)
        client.stop()
    }

    @Test
    fun `an error for the weight before its pong spoils its acknowledgement`() {
        enqueueDaemonConnection(0)
        val (client, daemon) = connect()
        val ack = client.pingAfter(client.currentSocket()!!) { it.targetWeightLb == 45.0 }!!
        waitUntil("the ping") { pings.isNotEmpty() }
        daemon.send("""{"type":"error","code":"ENGAGED","command":"set_weight","message":"Refused"}""")
        pongUntilArmed(daemon, 0, ack)
        repeat(3) { client.frame(daemon, 45.0) }
        assertFalse(ack.confirmed, "acknowledged a weight the daemon answered with an error")
        client.stop()
    }

    @Test
    fun `an acknowledgement on a socket that closed is never given on the next one`() {
        enqueueDaemonConnection(0)
        enqueueDaemonConnection(1)
        val (client, daemon1) = connect()
        val first = client.currentSocket()!!
        val ack = client.pingAfter(first) { it.targetWeightLb == 45.0 }!!
        waitUntil("the ping") { pings.isNotEmpty() }

        // The daemon restarts before it answers: a new socket, whose pongs answer its own pings only.
        daemon1.close(1001, "restart")
        val daemon2 = daemonSockets.poll(10, TimeUnit.SECONDS)!!
        waitUntil("the new connection") { client.currentSocket().let { it != null && it !== first } }
        waitUntil("a ping on the new connection") { pings.contains(1) }
        pongAll(daemon2, 1)
        repeat(3) { client.frame(daemon2, 45.0) }
        assertFalse(ack.confirmed, "acknowledged on another socket")
        assertTrue(client.pingAfter(first) { true } == null, "a ping sent on a closed socket")
        client.stop()
    }

    @Test
    fun `link_lost and snapshot frames reading off never count toward the confirmation of a wake`() {
        enqueueDaemonConnection(0)
        val (client, daemon) = connect()
        repeat(3) { client.frame(daemon, 45.0, linkLost = true) }
        daemon.send("""{"type":"telemetry","weight_enabled":false,"snapshot":true,"applied_resistance_lb":900.0}""")
        waitUntil("the snapshot passed on") { passedOn.any { it.appliedResistanceLb == 900.0 } }
        assertEquals(0L, client.boardTelemetrySnapshot().frames)
        assertEquals(0L, client.boardTelemetrySnapshot().offRun)
        assertEquals(4L, client.telemetrySnapshot().offRun, "Restart and Shut Down count as before")

        repeat(3) { client.frame(daemon, 45.0) }
        assertEquals(3L, client.boardTelemetrySnapshot().offRun)

        // Reading on, such a frame still ends the off run: never dropped.
        daemon.send("""{"type":"telemetry","weight_enabled":true,"link_lost":true,"applied_resistance_lb":901.0}""")
        waitUntil("the frame reading on") { passedOn.any { it.appliedResistanceLb == 901.0 } }
        assertEquals(0L, client.boardTelemetrySnapshot().offRun)
        client.stop()
    }
}
