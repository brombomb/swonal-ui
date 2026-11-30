package com.swonal.kiosk.net

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class StockHandoffTimeoutTest {
    @Test
    fun `stock handoff accepts success after the emergency deadline`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setHeadersDelay(1, TimeUnit.SECONDS))
            val daemon = LocalDaemonFailSafeClient({ server.url("/").toString() }, this)

            assertTrue(daemon.switchToStockModeDirect())
            val request = server.takeRequest(2, TimeUnit.SECONDS)
            assertEquals("POST", request?.method)
            assertEquals("/api/mode/stock", request?.path)
        }
    }

    @Test
    fun `stock handoff still reports a daemon error`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500))
            val daemon = LocalDaemonFailSafeClient({ server.url("/").toString() }, this)

            assertFalse(daemon.switchToStockModeDirect())
        }
    }
}
