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
        AppUpdateManager.resetMaintenanceLockRequestsForTest()
        // Callers stop waiting after this (10 s in the app); requests stay on the wire regardless.
        AppUpdateManager.maintenanceLockAnswerTimeoutMs = 1_000L
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        AppUpdateManager.resetMaintenanceLockRequestsForTest()
        AppUpdateManager.maintenanceLockAnswerTimeoutMs = 10_000L
        runCatching { server.shutdown() }
    }

    /**
     * A daemon on a raw socket that reads each request and answers only when told to
     * ([answer]); [requests] lists the bodies it received, in order.
     */
    private class HungDaemon : AutoCloseable {
        val listener = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${listener.localPort}"
        val requests: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
        private val sockets: MutableList<java.net.Socket> = java.util.Collections.synchronizedList(ArrayList())
        private val acceptor = thread(isDaemon = true) {
            try {
                while (true) {
                    val socket = listener.accept()
                    val request = StringBuilder()
                    val input = socket.getInputStream()
                    while (!request.endsWith("}")) {
                        val b = input.read()
                        if (b < 0) break
                        request.append(b.toChar())
                    }
                    sockets += socket
                    requests += request.substring(request.indexOf('{'))
                }
            } catch (_: SocketException) {
                // Listener closed: test over.
            }
        }

        /** Writes [bytes] to the [index]th connection. */
        fun answer(index: Int, bytes: String) {
            sockets[index].getOutputStream().apply {
                write(bytes.toByteArray())
                flush()
            }
        }

        fun drop(index: Int) = sockets[index].close()

        fun awaitRequests(count: Int, withinMs: Long = 3_000L) {
            val until = System.nanoTime() + withinMs * 1_000_000L
            while (requests.size < count && System.nanoTime() < until) Thread.sleep(10L)
        }

        override fun close() {
            listener.close()
            synchronized(sockets) { sockets.forEach { runCatching { it.close() } } }
            acceptor.join(1_000L)
        }
    }

    private val ok = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"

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
        assertEquals(1, maxInFlight.get())
        // Acquisitions at the same time share one request; the release goes on its own.
        assertTrue(server.requestCount in 2..4, "${server.requestCount} requests")
    }

    @Test
    fun `consecutive local timeouts leave exactly one acquisition outstanding at the daemon`() = runBlocking {
        HungDaemon().use { daemon ->
            // The Restart attempt and the lock keeper keep asking; every caller gives up after 1 s.
            repeat(4) {
                assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true))
            }
            // A caller that is cancelled doesn't free the slot either.
            val cancelled = async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true) }
            kotlinx.coroutines.delay(100L)
            cancelled.cancel()
            assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true))
            daemon.awaitRequests(1)
            kotlinx.coroutines.delay(300L)
            assertEquals(listOf("""{"locked":true}"""), daemon.requests.toList())
            // Once the daemon drops that connection (it restarted, say), the next request goes out.
            daemon.drop(0)
            kotlinx.coroutines.delay(300L)
            assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true))
            daemon.awaitRequests(2)
            assertEquals(2, daemon.requests.size)
        }
    }

    @Test
    fun `a lock granted after the kiosk gave up is released at once, and nothing overtakes it`() = runBlocking {
        HungDaemon().use { daemon ->
            assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true))
            // The attempt is over: release. The acquisition is still on the wire, so the release
            // waits behind it rather than overtaking it at the daemon.
            assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = false))
            daemon.awaitRequests(1)
            kotlinx.coroutines.delay(300L)
            assertEquals(1, daemon.requests.size)
            // The daemon finally grants the lock: the release goes out at once, with nobody waiting.
            daemon.answer(0, ok)
            daemon.awaitRequests(2)
            assertEquals(listOf("""{"locked":true}""", """{"locked":false}"""), daemon.requests.toList())
            daemon.answer(1, ok)
            kotlinx.coroutines.delay(300L)
            assertEquals(2, daemon.requests.size)
        }
    }

    @Test
    fun `a reply byte after the caller stopped waiting is still recorded`() = runBlocking {
        HungDaemon().use { daemon ->
            assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true))
            val mark = AppUpdateManager.maintenanceLockReplies.mark()
            daemon.answer(0, "H")
            val until = System.nanoTime() + 3_000_000_000L
            while (AppUpdateManager.maintenanceLockReplies.replySince(mark) == null && System.nanoTime() < until) {
                kotlinx.coroutines.delay(10L)
            }
            assertNotEquals(null, AppUpdateManager.maintenanceLockReplies.replySince(mark))
            // A caller that now waits on it (and gives up) takes the byte as an answer.
            assertEquals(LockAnswer.ERROR, AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true))
            assertEquals(1, daemon.requests.size)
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
        // No silent retries any more, but drop any that did happen too.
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
                // The marker write: over long before the caller stops waiting on the stalled reply.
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
