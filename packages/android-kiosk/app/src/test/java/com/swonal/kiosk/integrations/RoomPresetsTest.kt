package com.swonal.kiosk.integrations

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RoomPresetsTest {
    @Test
    fun `only scene and script actions are accepted before any request`() = runBlocking {
        for (invalid in listOf("light.room", "media_player.spotify", "script.room/../restart", "script.room?x=1", "script.ROOM", "script.")) {
            var requests = 0
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { RoomPresets.activate(invalid) { _, _, _ -> requests++; true } }
            }
            assertEquals(0, requests)
        }
    }

    @Test
    fun `styles and restore use only the configured HA entity`() = runBlocking {
        for (entity in listOf("script.room_chaos", "scene.room_normal")) {
            var requests = 0
            assertTrue(RoomPresets.activate(entity) { domain, service, body ->
                requests++
                assertEquals(entity.substringBefore('.'), domain)
                assertEquals("turn_on", service)
                assertEquals(setOf("entity_id"), body.keys)
                assertEquals(entity, body["entity_id"]?.jsonPrimitive?.content)
                true
            })
            assertEquals(1, requests)
        }
        assertFalse(RoomPresets.activate("script.unavailable") { _, _, _ -> false })
    }

    @Test
    fun `configuration is bounded and keeps selection only while it exists`() {
        val text = "Smooth = script.room_smooth\nChaos = script.room_chaos"
        val config = RoomPresets.parse(text, "scene.room_restore", "script.room_chaos")
        assertEquals(2, config.presets.size)
        assertEquals("script.room_chaos", config.selectedEntityId)
        assertEquals("", RoomPresets.parse(text, "", "script.removed").selectedEntityId)
        assertTrue(RoomPresets.parse("", "").presets.isEmpty())
        for (invalid in listOf("No delimiter", " = script.room", "Room = light.room", "Room = script.room\nDuplicate = script.room", (1..9).joinToString("\n") { "Style $it = script.room_$it" })) {
            assertThrows(IllegalArgumentException::class.java) { RoomPresets.parse(invalid, "") }
        }
        assertThrows(IllegalArgumentException::class.java) { RoomPresets.parse(text, "switch.restore") }
        assertThrows(IllegalArgumentException::class.java) { RoomPresets.parse(text, "script.room_chaos") }
    }
}
