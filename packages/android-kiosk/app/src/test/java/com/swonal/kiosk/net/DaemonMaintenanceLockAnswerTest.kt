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
import org.junit.jupiter.api.Assertions.assertNotNull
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
        // Each request's read timeout (10 s in the app), shortened.
        AppUpdateManager.maintenanceLockReadTimeoutMs = 1_000L
        AppUpdateManager.maintenanceLockChannel.resetForTest()
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        AppUpdateManager.maintenanceLockReadTimeoutMs = 10_000L
        AppUpdateManager.maintenanceLockCallTimeoutMs = 15_000L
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

        /** Whether the [index]th connection was closed by the kiosk (its read hit the end). */
        fun closedByKiosk(index: Int, withinMs: Long = 3_000L): Boolean {
            val socket = sockets[index]
            socket.soTimeout = withinMs.toInt()
            return try {
                socket.getInputStream().read() < 0
            } catch (_: java.net.SocketTimeoutException) {
                false
            } catch (_: SocketException) {
                true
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
        // Acquisitions, all at once (the Restart attempt, the lock keeper, the updater).
        val answers = List(4) {
            async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true) }
        }.awaitAll()
        assertEquals(List(4) { LockAnswer.ACKNOWLEDGED }, answers)
        assertEquals(4, server.requestCount)
        assertEquals(1, maxInFlight.get())
    }

    @Test
    fun `a silent connection holds the channel only until its read timeout, then a healthy daemon answers`() = runBlocking {
        HungDaemon().use { silent ->
            // An old (or overridden) daemon URL that accepts and never answers.
            val mark = AppUpdateManager.maintenanceLockChannel.mark()
            assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(silent.url, locked = true))
            // The kiosk closed it on the timeout, and records it as possibly landing later.
            silent.awaitRequests(1)
            assertTrue(silent.closedByKiosk(0))
            assertTrue(AppUpdateManager.maintenanceLockChannel.acquisitionAbandonedSince(mark))
            // The next request (the current daemon, for Shut Down or an update) isn't stranded. The
            // daemon answering then reconciles once (the abandoned request may land late).
            server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
            server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
            assertEquals(LockAnswer.ACKNOWLEDGED, AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true))
        }
    }

    @Test
    fun `a request waiting behind a silent one goes out once that one times out`() = runBlocking {
        HungDaemon().use { silent ->
            server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
            server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
            val stuck = async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(silent.url, locked = true) }
            silent.awaitRequests(1)
            val started = System.nanoTime()
            val next = AppUpdateManager.requestDaemonMaintenanceLock(daemonUrl(), locked = true)
            val waitedMs = (System.nanoTime() - started) / 1_000_000L
            assertEquals(LockAnswer.ACKNOWLEDGED, next)
            assertEquals(LockAnswer.NO_ANSWER, stuck.await())
            assertTrue(waitedMs < 3_000L, "waited $waitedMs ms")
        }
    }

    @Test
    fun `a Restart taking the channel closes the connection on the wire, so no stale reply byte is read`() = runBlocking {
        HungDaemon().use { daemon ->
            val stale = async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true) }
            daemon.awaitRequests(1)
            val owner = AppUpdateManager.takeMaintenanceLockChannel()
            try {
                assertTrue(daemon.closedByKiosk(0), "the old connection is closed")
                assertEquals(LockAnswer.NO_ANSWER, stale.await())
                // Too late: the kiosk no longer reads it.
                runCatching { daemon.answer(0, ok) }
                // The owner's own, fresh request goes out on a new connection (then the
                // reconciliation, as the closed one was abandoned).
                server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
                server.enqueue(MockResponse().setBody("""{"maintenance_locked":true}"""))
                assertEquals(LockAnswer.ACKNOWLEDGED, owner.request(daemonUrl(), locked = true))
            } finally {
                owner.release()
            }
        }
    }

    @Test
    fun `a status line is an acknowledgement only when complete`() = runBlocking {
        HungDaemon().use { daemon ->
            val answer = async(kotlinx.coroutines.Dispatchers.IO) { AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true) }
            daemon.awaitRequests(1)
            // "HTTP/1.1 2" and a stall: something answered, but nothing was acknowledged.
            daemon.answer(0, "HTTP/1.1 2")
            assertEquals(LockAnswer.ERROR, answer.await())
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
        // No silent retries, but drop any that did happen too.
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
                // The marker write: over long before the stalled reply's read timeout.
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

    @Test
    fun `a reply trickling in a byte at a time gives up at the total deadline, as an error`() = runBlocking {
        // Each byte comes well within the read timeout (1 s here), so only a total deadline ends it.
        AppUpdateManager.maintenanceLockCallTimeoutMs = 2_000L
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { listener ->
            val trickler = thread(isDaemon = true) {
                try {
                    listener.accept().use { socket ->
                        val request = StringBuilder()
                        val input = socket.getInputStream()
                        while (!request.endsWith("}")) {
                            val b = input.read()
                            if (b < 0) break
                            request.append(b.toChar())
                        }
                        val out = socket.getOutputStream()
                        val head = "HTTP/1.1 200 OK\r\nX-Pad: "
                        var i = 0
                        while (true) {
                            out.write((if (i < head.length) head[i] else 'a').code)
                            out.flush()
                            i++
                            Thread.sleep(200L)
                        }
                    }
                } catch (_: Exception) {
                    // The kiosk closed the connection, or the listener closed: test over.
                }
            }
            val startedNs = System.nanoTime()
            val answer = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                AppUpdateManager.requestDaemonMaintenanceLock("http://127.0.0.1:${listener.localPort}", locked = true)
            }
            val tookMs = (System.nanoTime() - startedNs) / 1_000_000L
            assertNotNull(answer, "the total deadline ends a trickling reply (gave up waiting after $tookMs ms)")
            // Bytes came back, so it's an answer (it refuses a Restart), not a dead daemon.
            assertEquals(LockAnswer.ERROR, answer)
            assertTrue(tookMs < 5_000L, "the 2 s total deadline ends a trickling reply (took $tookMs ms)")
            listener.close()
            trickler.join(2_000L)
        }
    }

    @Test
    fun `a total deadline with nothing back is no answer, and the request is abandoned`() = runBlocking {
        // The total deadline (1 s) comes before the read timeout (5 s) here.
        AppUpdateManager.maintenanceLockReadTimeoutMs = 5_000L
        AppUpdateManager.maintenanceLockCallTimeoutMs = 1_000L
        HungDaemon().use { daemon ->
            val mark = AppUpdateManager.maintenanceLockChannel.mark()
            val startedNs = System.nanoTime()
            val answer = AppUpdateManager.requestDaemonMaintenanceLock(daemon.url, locked = true)
            val tookMs = (System.nanoTime() - startedNs) / 1_000_000L
            assertEquals(LockAnswer.NO_ANSWER, answer)
            assertTrue(tookMs < 3_000L, "a silent daemon gives up at the 1 s total deadline, not the 5 s read timeout (took $tookMs ms)")
            assertTrue(AppUpdateManager.maintenanceLockChannel.acquisitionAbandonedSince(mark), "it may still land")
        }
    }
}
