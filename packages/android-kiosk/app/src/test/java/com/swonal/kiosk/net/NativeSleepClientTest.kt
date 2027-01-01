package com.swonal.kiosk.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class NativeSleepClientTest {

    @Test
    fun `fetchDirectHealth parses supports_native_sleep and stays backward-compatible when omitted`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val baseUrl = "http://127.0.0.1:${server.port}"
            val client = LocalDaemonFailSafeClient({ baseUrl }, scope)

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"status":"ok","machine_model":"tonal2","supports_native_sleep":true}""")
            )
            val tonal2Health = client.fetchDirectHealth()
            assertEquals("tonal2", tonal2Health?.machineModel)
            assertEquals(true, tonal2Health?.supportsNativeSleep)

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"status":"ok","machine_model":"tonal1"}""")
            )
            val tonal1Health = client.fetchDirectHealth()
            assertEquals("tonal1", tonal1Health?.machineModel)
            assertNull(tonal1Health?.supportsNativeSleep)
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }

    @Test
    fun `requestNativeSleepDirect posts to api power sleep and returns true only on 2xx`() = runBlocking {
        val server = MockWebServer()
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val baseUrl = "http://127.0.0.1:${server.port}"
            val client = LocalDaemonFailSafeClient({ baseUrl }, scope)

            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"status":"ok"}"""))
            assertTrue(client.requestNativeSleepDirect())
            val req = server.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/api/power/sleep", req.path)

            server.enqueue(MockResponse().setResponseCode(501).setBody("""{"status":"error"}"""))
            assertFalse(client.requestNativeSleepDirect())

            server.enqueue(MockResponse().setResponseCode(503).setBody("""{"status":"error"}"""))
            assertFalse(client.requestNativeSleepDirect())
        } finally {
            scope.cancel()
            server.shutdown()
        }
    }
}
