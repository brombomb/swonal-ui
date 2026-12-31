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
        assertEquals("♥ 188 BPM · Z5", content.text)
        assertEquals("♥ 188", content.text.take(content.smallFrom), "the number stays large")
        assertEquals("Heart rate 188 BPM, zone 5 Max", content.description)
        assertTrue(!content.alert)
    }

    @Test
    fun `every state without a reading is told apart`() {
        val states = HeartRateConnection.values().map { HeartRateButtonContent.of(null, HeartRateStatus(connection = it)) } +
            HeartRateButtonContent.of(null, idle(failed = true))
        assertEquals(states.size, states.map { it.text }.toSet().size)
        assertEquals("♥ Connect", HeartRateButtonContent.of(null, idle()).text)
    }

    @Test
    fun `every state fits the fixed button, three-digit readings included`() {
        for ((compact, most) in listOf(false to HeartRateButtonContent.MAX_CHARS, true to HeartRateButtonContent.MAX_CHARS_COMPACT)) {
            val readings = listOf(66, 188, 250).map { bpm ->
                HeartRateButtonContent.of(
                    HeartRateLiveSnapshot(bpm = bpm, zone = 5, zoneName = "Max", updatedAt = ""), idle(), compact
                )
            }
            val states = HeartRateConnection.values()
                .map { HeartRateButtonContent.of(null, HeartRateStatus(connection = it), compact) } +
                HeartRateButtonContent.of(null, idle(failed = true), compact)
            assertEquals(states.size, states.map { it.text }.toSet().size, "told apart")
            (readings + states).forEach { c ->
                assertTrue(c.text.length <= most && '\n' !in c.text, c.text)
                assertTrue(c.smallFrom in 0 until c.text.length, c.text)
            }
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
