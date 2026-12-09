package com.swonal.kiosk.net

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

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
    fun `a refused connection is no answer`() = runBlocking {
        val url = daemonUrl()
        server.shutdown()
        assertEquals(LockAnswer.NO_ANSWER, AppUpdateManager.requestDaemonMaintenanceLock(url, locked = true))
        assertFalse(AppUpdateManager.setDaemonMaintenanceLock(url, locked = true))
    }
}
