package com.swonal.kiosk.heartrate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HeartRateButtonContentTest {

    private fun idle(failed: Boolean = false) = HeartRateStatus(failed = failed)

    @Test
    fun `a reading shows BPM and zone, whatever Bluetooth is doing`() {
        val live = HeartRateLiveSnapshot(
            bpm = 188, zone = 5, zoneName = "Max", source = "wear_os", updatedAt = "", expiresInMs = 1,
            zones = HeartRateZones.fromMaxHr(190)
        )
        val content = HeartRateButtonContent.of(live, idle(failed = true))
        assertEquals("♥ 188\nZ5", content.text)
        assertEquals("Heart rate 188 BPM, zone 5 Max", content.description)
        assertTrue(!content.alert)
    }

    @Test
    fun `every state without a reading is told apart`() {
        val all = HeartRateConnection.values().map { HeartRateButtonContent.of(null, HeartRateStatus(connection = it)) } +
            HeartRateButtonContent.of(null, idle(failed = true))
        assertEquals(all.size, all.map { it.text }.toSet().size)
        assertEquals("♥\n--", HeartRateButtonContent.of(null, idle()).text)
        // Two lines of at most five characters fit the fixed width
        all.forEach { c -> assertTrue(c.text.split("\n").all { it.length <= 5 }, c.text) }
    }

    @Test
    fun `a failed or lost sensor is flagged and says why`() {
        val content = HeartRateButtonContent.of(null, HeartRateStatus(message = "Watch disconnected.", failed = true))
        assertTrue(content.alert)
        assertEquals("Heart rate: Watch disconnected.", content.description)
    }
}
