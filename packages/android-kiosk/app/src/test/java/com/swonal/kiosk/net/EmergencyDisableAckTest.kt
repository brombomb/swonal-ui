package com.swonal.kiosk.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The emergency disengage reports success only once the daemon acknowledged it over HTTP. A
 * `disable_weight` queued on an open WebSocket proves nothing (the socket can be half-dead), so it
 * must neither count as success nor skip the retries: `disableWeightAndAwait()` gates the Stock
 * hand-off on this result.
 */
class EmergencyDisableAckTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private val disableHttpCalls = AtomicInteger()
    private val wsDisables = AtomicInteger()

    /** How many `/api/motor/disable` calls fail (503) before one answers 200; -1 = all fail. */
    @Volatile
    private var httpFailuresBeforeOk = -1

    /** How long the HTTP disengage takes to answer (waking a sleeping motor first). */
    @Volatile
    private var httpTakesMs = 0L

    /** While set, neither HTTP disengage route answers, except the second `/api/motor/disable` call. */
    @Volatile
    private var httpHangs = false

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.getHeader("Upgrade").equals("websocket", ignoreCase = true)) {
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            if (text.contains("\"disable_weight\"")) wsDisables.incrementAndGet()
                        }

                        override fun onOpen(webSocket: WebSocket, response: Response) = Unit
                    })
                }
                if (httpHangs) {
                    if (request.path == "/api/motor/disable" && disableHttpCalls.incrementAndGet() == 2) {
                        return MockResponse().setResponseCode(200).setBody("{}")
                    }
                    return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                }
                return when (request.path) {
                    "/api/motor/disable" -> {
                        val n = disableHttpCalls.incrementAndGet()
                        if (httpFailuresBeforeOk >= 0 && n > httpFailuresBeforeOk) {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"status":"ok","weight_enabled":false,"state":"IDLE_WEIGHT_OFF"}""")
                                .setHeadersDelay(httpTakesMs, TimeUnit.MILLISECONDS)
                        } else {
                            MockResponse().setResponseCode(503).setBody("""{"detail":"motor board link lost"}""")
                        }
                    }
                    // Mock endpoints are disabled on live hardware.
                    "/api/mock/ble-event" -> MockResponse().setResponseCode(403)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private fun connectedClient(): LocalDaemonFailSafeClient {
        // 127.0.0.1, not server.url(): the client only talks to a loopback daemon.
        val client = LocalDaemonFailSafeClient(daemonBaseUrlProvider = { "http://127.0.0.1:${server.port}" }, scope = scope)
        client.start()
        val deadline = System.currentTimeMillis() + 5_000
        while (!client.connected.value) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("local daemon socket never opened")
            Thread.sleep(10)
        }
        return client
    }

    private fun waitForWsDisables(expected: Int) {
        val deadline = System.currentTimeMillis() + 2_000
        while (wsDisables.get() < expected && System.currentTimeMillis() < deadline) Thread.sleep(10)
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("condition never met")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a disable only queued on the open socket is not reported as done, and every retry runs`() = runBlocking {
        val client = connectedClient()

        assertFalse(client.emergencyDisableWeight())
        assertEquals(3, disableHttpCalls.get(), "all three HTTP attempts, though the socket took each send")
        waitForWsDisables(3)
        assertEquals(3, wsDisables.get(), "the WS disable is repeated on every attempt")
        assertFalse(client.disableWeightAcknowledged())
    }

    @Test
    fun `the retries keep going until the daemon acknowledges over HTTP`() = runBlocking {
        val client = connectedClient()
        httpFailuresBeforeOk = 2

        assertTrue(client.emergencyDisableWeight())
        assertEquals(3, disableHttpCalls.get())
    }

    @Test
    fun `a second WEIGHT OFF goes out on both routes while the first still waits for its ack`() = runBlocking {
        val client = connectedClient()
        httpHangs = true

        val first = async(Dispatchers.IO) { client.emergencyDisableWeight() }
        waitFor { disableHttpCalls.get() >= 1 }
        val second = async(Dispatchers.IO) { client.emergencyDisableWeight() }

        // The one call that gets an answer is the second one made. Held back behind the first, the
        // second would not get it: the first's own retry would.
        assertTrue(second.await())
        assertTrue(first.isActive, "the second did not wait for the first to give up")
        waitFor { wsDisables.get() >= 2 }
        assertFalse(first.await())
    }

    @Test
    fun `an acknowledged disable returns after one HTTP call`() = runBlocking {
        val client = connectedClient()
        httpFailuresBeforeOk = 0

        assertTrue(client.emergencyDisableWeight())
        assertEquals(1, disableHttpCalls.get())
        waitForWsDisables(1)
        assertEquals(1, wsDisables.get(), "the WS disable still goes out first")
    }

    @Test
    fun `without a socket, a WEIGHT OFF waits for the wake of a motor this kiosk put to sleep`() = runBlocking {
        httpFailuresBeforeOk = 0
        httpTakesMs = 2_000L // longer than a WEIGHT OFF waits for an awake motor
        // Never started: no socket, so no frame says the motor sleeps.
        val client = LocalDaemonFailSafeClient(daemonBaseUrlProvider = { "http://127.0.0.1:${server.port}" }, scope = scope)
        var asleep = true
        client.motorPutToSleep = { asleep }
        assertTrue(client.emergencyDisableWeight())
        assertEquals(1, disableHttpCalls.get())
        // Awake, the short wait stands: a hung daemon is reported soon.
        asleep = false
        assertFalse(client.emergencyDisableWeight())
    }
}
