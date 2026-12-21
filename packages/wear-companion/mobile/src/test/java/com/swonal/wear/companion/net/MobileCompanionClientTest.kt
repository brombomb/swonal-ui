package com.swonal.wear.companion.net

import com.swonal.wear.shared.KioskConnectionStatus
import com.swonal.wear.shared.WearConnectionConfig
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class MobileCompanionClientTest {

    @Test
    fun `setWeight and setAccessory return false when disconnected or invalid`() {
        val client = MobileCompanionClient()
        try {
            assertFalse(client.setWeight(85.0, "standard", 0))
            assertFalse(client.setWeight(Double.NaN, "standard", 0))
            assertFalse(client.setAccessory("INVALID_ACC"))
            assertFalse(client.setAccessory("BAR"))
            assertFalse(client.switchUser(""))
        } finally {
            client.close()
        }
    }

    @Test
    fun `VALID_PROFILES lists the six combined modes and no other combination`() {
        val combined = listOf(
            "eccentric+spotter", "eccentric+burnout", "chains+spotter", "chains+burnout",
            "smart_flex+spotter", "smart_flex+burnout",
        )
        for (mode in combined) assertTrue(mode in MobileCompanionClient.VALID_PROFILES, mode)
        for (mode in listOf("standard+spotter", "spotter+burnout", "chains+eccentric", "bell_eccentric+spotter")) {
            assertFalse(mode in MobileCompanionClient.VALID_PROFILES, mode)
        }
    }

    @Test
    fun `MobileDiscoveredKiosk formats IPv4 and bracketed IPv6 URLs safely`() {
        assertEquals(
            "http://192.168.1.50:53013",
            MobileDiscoveredKiosk("Swonal-Tonal", "192.168.1.50", 53013).baseUrl
        )
        assertEquals(
            "http://[fe80::1]:53013",
            MobileDiscoveredKiosk("Swonal-Tonal", "fe80::1%wlan0", 53013).baseUrl
        )
    }

    @Test
    fun `surfaces daemon refusal for combined profile without silently switching mode`() {
        val server = MockWebServer()
        val sentPayload = AtomicReference<String>()
        val serverWs = AtomicReference<WebSocket>()
        val openLatch = CountDownLatch(1)
        val cmdLatch = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/api/state" -> MockResponse().setResponseCode(200).setBody(
                    """{"daemonConnected":true,"sessionState":{}}"""
                )
                "/ws" -> MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverWs.set(webSocket)
                        webSocket.send(
                            """{"type":"telemetry","weight_enabled":false,"target_weight_lb":50.0,"applied_resistance_lb":0.0,"rep_count":0,"profile_mode":"chains+spotter","modifier_pct":40,"accessory":"HANDLES"}"""
                        )
                        openLatch.countDown()
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        sentPayload.set(text)
                        webSocket.send("""{"type":"error","message":"Unsupported resistance profile: chains+spotter"}""")
                        cmdLatch.countDown()
                    }
                })
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        val client = MobileCompanionClient()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            client.connect(WearConnectionConfig(baseUrl = baseUrl))
            assertTrue(openLatch.await(5, TimeUnit.SECONDS))

            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline &&
                (client.liveState.value.connectionStatus != KioskConnectionStatus.CONNECTED ||
                    client.liveState.value.profileMode != "chains+spotter")
            ) {
                Thread.sleep(20)
            }
            assertEquals("chains+spotter", client.liveState.value.profileMode)

            assertTrue(client.setWeight(55.0, client.liveState.value.profileMode, 40))
            assertTrue(cmdLatch.await(3, TimeUnit.SECONDS))
            assertTrue(sentPayload.get().contains("\"profile\":\"chains+spotter\""))

            val errDeadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < errDeadline && client.lastRemoteError.value == null) {
                Thread.sleep(20)
            }
            val err = client.lastRemoteError.value
            assertEquals("Unsupported resistance profile: chains+spotter", err?.message)
            assertEquals("chains+spotter", client.liveState.value.profileMode)

            // Errors attributed to another client must not overwrite or surface as our own refusal.
            serverWs.get()!!.send(
                """{"type":"error","code":"ENGAGED","command":"set_weight","origin":"other-client","message":"Other client"}"""
            )
            Thread.sleep(100)
            assertEquals(err?.id, client.lastRemoteError.value?.id)

            client.clearRemoteError()
            assertNull(client.lastRemoteError.value)
        } finally {
            client.close()
            server.shutdown()
        }
    }
}
