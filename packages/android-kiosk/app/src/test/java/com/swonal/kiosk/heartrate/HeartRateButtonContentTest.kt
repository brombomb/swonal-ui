package com.swonal.kiosk.heartrate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class HeartRateButtonContentTest {

    private fun idle(failed: Boolean = false) = HeartRateStatus(failed = failed)

    @Test
    fun `a reading shows BPM and zone, whatever Bluetooth is doing`() {
        val live = HeartRateLiveSnapshot(
            bpm = 188, zone = 5, zoneName = "Max", source = "wear_os", updatedAt = "", expiresInMs = 1,
            zones = HeartRateZones.fromMaxHr(190)
        )
        val content = HeartRateButtonContent.of(live, idle(failed = true))
        assertEquals("188\n♥Z5", content.text)
        assertEquals("Heart rate 188 BPM, zone 5 Max", content.description)
        assertTrue(!content.alert)
    }

    @Test
    fun `every state without a reading is told apart`() {
        val states = HeartRateConnection.values().map { HeartRateButtonContent.of(null, HeartRateStatus(connection = it)) } +
            HeartRateButtonContent.of(null, idle(failed = true))
        assertEquals(states.size, states.map { it.text }.toSet().size)
        assertEquals("♥\n--", HeartRateButtonContent.of(null, idle()).text)
    }

    @Test
    fun `no state can wrap, three-digit readings included`() {
        val readings = listOf(66, 188, 250).map { bpm ->
            HeartRateButtonContent.of(
                HeartRateLiveSnapshot(bpm = bpm, zone = 5, zoneName = "Max", updatedAt = ""), idle()
            )
        }
        val states = HeartRateConnection.values().map { HeartRateButtonContent.of(null, HeartRateStatus(connection = it)) }
        (readings + states + HeartRateButtonContent.of(null, idle(failed = true))).forEach { c ->
            val lines = c.text.split("\n")
            assertEquals(2, lines.size, c.text)
            assertTrue(lines.all { line -> line.length <= 4 && line.none { it.isWhitespace() } }, c.text)
        }
    }

    @Test
    fun `only a failure flags the monitor, never a plain disconnect`() {
        val monitor = File("src/main/java/com/swonal/kiosk/heartrate/BleHeartRateMonitor.kt").readText()
        assertTrue("fun disconnect() = release(IDLE_HEART_RATE_MESSAGE, failed = false)" in monitor)
        assertTrue("private fun fail(message: String) = release(message, failed = true)" in monitor)
        assertTrue("disconnect(\"" !in monitor, "an error path uses disconnect() instead of fail()")
    }

    @Test
    fun `a failed or lost sensor is flagged and says why`() {
        val content = HeartRateButtonContent.of(null, HeartRateStatus(message = "Watch disconnected.", failed = true))
        assertTrue(content.alert)
        assertEquals("Heart rate: Watch disconnected.", content.description)
    }
}
