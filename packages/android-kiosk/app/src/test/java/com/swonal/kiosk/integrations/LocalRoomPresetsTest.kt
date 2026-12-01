package com.swonal.kiosk.integrations

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class LocalRoomPresetsTest {
    @Test
    fun `room settings persist independently and use existing authenticated HA transport`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val server = MockWebServer()
        server.start()
        try {
            // Test-only loopback transport. Production config still uses UrlSecurity.
            val original = SwonalJson.encodeToString(StoredHaConfig(haUrl = server.url("/").toString(), haTokenEnc = "test-ha-token"))
            db.setSetting(LocalHomeAssistantClient.SETTING_HA_CONFIG, original)
            val client = LocalHomeAssistantClient(db, PlaintextTestCipher, httpClientOverride = OkHttpClient())
            val config = RoomPresets.parse("Chaos = script.room_chaos", "scene.room_restore", "script.room_chaos")
            client.saveRoomPresets(config)
            assertEquals(config, client.loadRoomPresets())
            assertEquals(original, db.getSetting(LocalHomeAssistantClient.SETTING_HA_CONFIG))
            assertEquals(0, server.requestCount) // Saving or loading never starts an automation.

            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            assertTrue(client.activateRoomPreset("script.room_chaos"))
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("POST", request.method)
            assertEquals("/api/services/script/turn_on", request.path)
            assertEquals("Bearer test-ha-token", request.getHeader("Authorization"))
            assertEquals("{\"entity_id\":\"script.room_chaos\"}", request.body.readUtf8())

            for (code in listOf(401, 404, 500)) {
                server.enqueue(MockResponse().setResponseCode(code))
                assertFalse(client.activateRoomPreset("scene.room_restore"))
                assertEquals(config, client.loadRoomPresets())
            }
        } finally { server.shutdown(); db.close() }
    }

    @Test
    fun `unconfigured HA and damaged settings do not send room commands`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        try {
            val client = LocalHomeAssistantClient(db, PlaintextTestCipher)
            assertTrue(client.loadRoomPresets().presets.isEmpty())
            assertFalse(client.activateRoomPreset("script.room_chaos"))
            db.setSetting("ha_room_presets_json", "broken json")
            assertTrue(client.loadRoomPresets().presets.isEmpty())
            db.setSetting("ha_room_presets_json", """{"presets":[{"label":"Bad","entityId":"media_player.spotify"}]}""")
            assertTrue(client.loadRoomPresets().presets.isEmpty())
        } finally { db.close() }
    }
}
