package com.swonal.kiosk.net

import com.swonal.kiosk.util.PowerActionLockPolicy
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Restart treats only "no answer" from the daemon's maintenance-lock endpoint as the daemon being down. */
class DaemonMaintenanceLockAnswerTest {

    private lateinit var server: MockWebServer

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun daemonUrl() = "http://127.0.0.1:${server.port}"

    @Test
    fun `a 2xx answer is acknowledged and still counts as locked`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
        assertEquals(LockAnswer.ACKNOWLEDGED, AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true))
        val req = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("POST", req.method)
        assertEquals("/api/motor/maintenance", req.path)
        assertEquals("""{"locked":true}""", req.body.readUtf8())

        server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
        assertTrue(AppUpdateManager.setDaemonMaintenanceLock(daemonUrl(), locked = true))
    }

    @Test
    fun `only one maintenance-lock request is on the wire at a time, from any caller`() = runBlocking {
        val inFlight = java.util.concurrent.atomic.AtomicInteger(0)
        val maxInFlight = java.util.concurrent.atomic.AtomicInteger(0)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                val now = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(now) { a, b -> maxOf(a, b) }
                Thread.sleep(200)
                inFlight.decrementAndGet()
                return MockResponse().setBody("""{"maintenance_locked":true}""")
            }
        }
        // Acquisitions and a release, all at once (the Restart attempt, the lock keeper, a release).
        val answers = listOf(true, true, true, false).map { locked ->
            async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked) }
        }.awaitAll()
        assertEquals(List(4) { LockAnswer.ACKNOWLEDGED }, answers)
        assertEquals(4, server.requestCount)
        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun `the one request on the wire survives local timeouts and a caller that gives up`() = runBlocking {
        // A hung daemon: accepts, reads the request, never answers. Each request ends only at the
        // client's 10 s read timeout, when its socket closes; the next must not connect before that,
        // even though the first one's caller has given up meanwhile. (Two timeouts: about 20 s.)
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { listener ->
            val acceptedAtMs = java.util.Collections.synchronizedList(ArrayList<Long>())
            val acceptor = thread(isDaemon = true) {
                repeat(2) {
                    val socket = try {
                        listener.accept()
                    } catch (e: SocketException) {
                        return@thread
                    }
                    acceptedAtMs += System.nanoTime() / 1_000_000L
                    thread(isDaemon = true) {
                        socket.use { s ->
                            val buffer = ByteArray(1024)
                            runCatching { while (s.getInputStream().read(buffer) >= 0) Unit }
                        }
                    }
                }
            }
            val url = "http://127.0.0.1:${listener.localPort}"
            val first = async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(url, locked = true) }
            while (acceptedAtMs.isEmpty()) kotlinx.coroutines.delay(10L)
            val second = async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(url, locked = true) }
            kotlinx.coroutines.delay(200L)
            first.cancel()
            kotlinx.coroutines.delay(2_000L)
            assertEquals(1, acceptedAtMs.size, "a second request connected while the first one's socket was open")
            assertEquals(LockAnswer.NO_ANSWER, second.await())
            acceptor.join(2_000L)
            assertEquals(2, acceptedAtMs.size)
            // The second connected only once the first timed out locally (10 s read timeout).
            assertTrue(acceptedAtMs[1] - acceptedAtMs[0] >= 9_000L, "gap ${acceptedAtMs[1] - acceptedAtMs[0]} ms")
        }
    }

    @Test
    fun `an error status is an answer, not a dead daemon`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        assertEquals(LockAnswer.ERROR, AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true))

        server.enqueue(MockResponse().setResponseCode(503))
        assertFalse(AppUpdateManager.setDaemonMaintenanceLock(daemonUrl(), locked = true))
    }

    @Test
    fun `a malformed answer is an answer, not a dead daemon`() = runBlocking {
        server.enqueue(MockResponse().setStatus("not http"))
        assertEquals(LockAnswer.ERROR, AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true))
    }

    @Test
    fun `a connection dropped before any response is no answer`() = runBlocking {
        // OkHttp retries a dropped fresh connection, so every attempt must drop.
        repeat(5) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true))
    }

    @Test
    fun `a reply cut short after its first bytes is an answer, not a dead daemon`() = runBlocking {
        // Half a response, then the connection closes: something is listening, so it's an error.
        // A raw socket, since MockWebServer always finishes the status line it sends.
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { listener ->
            val acceptor = thread(isDaemon = true) {
                try {
                    while (true) {
                        listener.accept().use { socket ->
                            // Read the whole request first, so closing sends FIN, not a reset that
                            // could discard the reply bytes before the client reads them.
                            val request = StringBuilder()
                            val input = socket.getInputStream()
                            while (!request.endsWith("}")) {
                                val b = input.read()
                                if (b < 0) break
                                request.append(b.toChar())
                            }
                            socket.getOutputStream().apply {
                                write("HTTP/1.1 500 Internal".toByteArray())
                                flush()
                            }
                        }
                    }
                } catch (_: SocketException) {
                    // Listener closed: test over.
                }
            }
            val answer = AppUpdateManager.requestDaemonMaintenanceLock("http://127.0.0.1:${listener.localPort}", locked = true)
            assertEquals(LockAnswer.ERROR, answer)
            listener.close()
            acceptor.join(1_000L)
        }
    }

    @Test
    fun `a daemon that writes one byte during preparation and then stalls doesn't get the restart`() = runBlocking {
        // A real local socket: the server reads the request, sends one byte, then stalls.
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { listener ->
            val accepted = mutableListOf<java.net.Socket>()
            val acceptor = thread(isDaemon = true) {
                try {
                    while (true) {
                        val socket = listener.accept()
                        synchronized(accepted) { accepted += socket }
                        val request = StringBuilder()
                        val input = socket.getInputStream()
                        while (!request.endsWith("}")) {
                            val b = input.read()
                            if (b < 0) break
                            request.append(b.toChar())
                        }
                        socket.getOutputStream().apply {
                            write('H'.code)
                            flush()
                        }
                    }
                } catch (_: SocketException) {
                    // Listener closed: test over.
                }
            }
            val url = "http://127.0.0.1:${listener.localPort}"
            val next = PowerActionLockPolicy.prepareCommand(
                listening = true,
                requestLock = { AppUpdateManager.requestDaemonMaintenanceLock(url, locked = true) },
                weightReportedOn = { false },
                ownershipUncertain = { false },
                // The marker write: over long before the stalled reply's 10 s read timeout.
                prepare = { kotlinx.coroutines.delay(100L); true }
            )
            assertNotEquals(PowerActionLockPolicy.BeforeCommand.GO, next)
            assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE, next)
            listener.close()
            synchronized(accepted) { accepted.forEach { runCatching { it.close() } } }
            acceptor.join(1_000L)
        }
    }

    @Test
    fun `a refused connection is no answer`() = runBlocking {
        val url = daemonUrl()
        server.shutdown()
        assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(url, locked = true))
        assertFalse(AppUpdateManager.setDaemonMaintenanceLock(url, locked = true))
    }
}
