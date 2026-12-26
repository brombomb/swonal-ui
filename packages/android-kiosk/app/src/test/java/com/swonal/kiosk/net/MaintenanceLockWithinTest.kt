package com.swonal.kiosk.net

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.swonal.kiosk.util.MaintenanceLockKeeper
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The daemon handoff's lock request ([AppUpdateManager.setDaemonMaintenanceLockWithin]) against a
 * real HTTP server: it ends within its budget, well before the daemon client's 10 s read timeout,
 * and at once when its caller is cancelled. Also the handoff's lock keeper ([AppUpdateManager.keeperLock])
 * when the handoff expires with a keeper request in flight.
 */
class MaintenanceLockWithinTest {
    private lateinit var server: MockWebServer

    // Not server.url(): a hosts file may name 127.0.0.1 something else, and the daemon URL must be loopback.
    private val daemonUrl get() = "http://127.0.0.1:${server.port}"

    @BeforeEach
    fun start() {
        AppUpdateManager.maintenanceLockChannel.resetForTest()
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    @AfterEach
    fun stop() {
        server.shutdown()
        AppUpdateManager.maintenanceLockChannel.resetForTest()
    }

    @Test
    fun `an acknowledged lock is true and an error answer false`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = 5_000L))
        assertFalse(AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = 5_000L))
        val request = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/motor/maintenance", request.path)
        assertEquals("""{"locked":true}""", request.body.readUtf8())
    }

    @Test
    fun `a daemon that never answers is given up on when the budget runs out, not at the read timeout`() = runBlocking {
        // The request is read, and nothing ever comes back.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val started = System.nanoTime()
        val acknowledged = AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = 700L)
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertFalse(acknowledged)
        assertEquals(1, server.requestCount, "the request was sent")
        // The daemon client's read timeout is 10 s; the budget was 0.7 s (slack for a slow host).
        assertTrue(tookMs < 5_000L, "ended within the budget, not the read timeout: $tookMs ms")
    }

    @Test
    fun `cancelling the caller closes the call at once`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        // The HTTP call itself is cancelled, not just the coroutine waiting for it.
        val httpCallCancelled = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) = httpCallCancelled.countDown()
            })
            .build()
        val call = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = 60_000L, client = client)
        }
        // Wait until the request is on the wire.
        server.takeRequest(5, TimeUnit.SECONDS)!!
        val started = System.nanoTime()
        call.cancelAndJoin()
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(call.isCancelled)
        assertTrue(tookMs < 5_000L, "the cancelled call ended at once, not at the read timeout: $tookMs ms")
        assertTrue(httpCallCancelled.await(5, TimeUnit.SECONDS), "the HTTP call was cancelled")
    }

    @Test
    fun `a spent budget sends nothing`() = runBlocking {
        assertFalse(AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = 0L))
        assertFalse(AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = -5L))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `a keeper request in flight when the handoff expires doesn't hold up the reboot lock`() = runBlocking {
        // The keeper's request is read, and nothing ever comes back.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val handoffInProgress = AtomicBoolean(true)
        // The keeper as the handoff runs it, with the daemon client (10 s read timeout).
        val keeper = launch(Dispatchers.IO) {
            MaintenanceLockKeeper.keep(
                active = { handoffInProgress.get() },
                lock = { AppUpdateManager.keeperLock(daemonUrl) },
                daemonConnected = null
            )
        }
        // Wait until its request is on the wire.
        server.takeRequest(5, TimeUnit.SECONDS)!!
        val store = object : PendingInstall.Store {
            @Volatile var value: String? = PendingInstall.encode(PendingInstall.Record("boot-a", 5_000L, "10/1000", restartDaemon = true))
            override fun read() = value
            override fun write(value: String): Boolean { this.value = value; return true }
            override fun clear(): Boolean { value = null; return true }
        }
        val steps = mutableListOf<String>()
        var keeperRunningAtMarker = false
        val started = System.nanoTime()
        val marked = PendingInstall.lockUntilRebootAfterHandoff(
            holdLocked = { steps += "held" },
            saveMarker = {
                keeperRunningAtMarker = keeper.isActive
                steps += "marker"
                PendingInstall.handOverToRebootLock(store) { true }
            },
            stopKeeper = {
                keeper.cancelAndJoin()
                steps += "keeper stopped"
            },
            finished = {
                handoffInProgress.set(false)
                steps += "finished"
            }
        )
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue(marked)
        assertEquals(listOf("held", "marker", "keeper stopped", "finished"), steps)
        assertTrue(keeperRunningAtMarker, "the marker was saved while the keeper's request was still in flight")
        assertTrue(PendingInstall.decode(store.value)!!.handedOver, "the pending install was handed over to the marker")
        assertFalse(handoffInProgress.get())
        // The daemon client's read timeout is 10 s: stopping the keeper must not wait for it (slack for a slow host).
        assertTrue(tookMs < 5_000L, "the keeper stopped at once, not at the read timeout: $tookMs ms")
        assertEquals(1, server.requestCount, "one keeper request, cancelled")
    }

    @Test
    fun `a cancelled or timed-out handoff acquisition is recorded on the lock channel and reconciled on unlock`() = runBlocking {
        // First request (handoff acquisition) times out; subsequent unlock + reconciliation both succeed.
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val mark = AppUpdateManager.maintenanceLockChannel.mark()
        assertFalse(AppUpdateManager.setDaemonMaintenanceLockWithin(daemonUrl, locked = true, budgetMs = 400L))
        assertTrue(AppUpdateManager.maintenanceLockChannel.acquisitionAbandonedSince(mark))
        assertTrue(AppUpdateManager.maintenanceLockChannel.abandonedAcquisitionUnreleased())

        assertTrue(AppUpdateManager.setDaemonMaintenanceLock(daemonUrl, locked = false))
        assertFalse(AppUpdateManager.maintenanceLockChannel.abandonedAcquisitionUnreleased())
        // 1 timed-out acquisition + 1 unlock + 1 reconciliation unlock.
        assertEquals(3, server.requestCount)
    }
}
