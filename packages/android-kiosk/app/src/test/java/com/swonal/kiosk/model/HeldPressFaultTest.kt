package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * tonal-dsx.180: while the daemon confirms the weight off after a refused handle press, it reports FAULT (the weight
 * possibly on) and marks that FAULT as only the press's (`held_press_confirming`); the press's own safety_event follows
 * either way (its hold's notice, or HELD_PRESS_NOT_CONFIRMED_OFF, a cutout). The kiosk shows no fault banner for that
 * mark, and shows every other FAULT as before.
 */
class HeldPressFaultTest {

    @Test
    fun `a refused press's provisional FAULT is not shown, every other FAULT is`() {
        assertFalse(TelemetryFrame(motorState = "FAULT", heldPressConfirming = true).faultShown)
        assertTrue(TelemetryFrame(motorState = "FAULT").faultShown)
        assertFalse(TelemetryFrame(motorState = "IDLE_WEIGHT_OFF").faultShown)
        assertFalse(TelemetryFrame().faultShown)
    }

    @Test
    fun `the daemon's field is read, and an older daemon without it shows FAULT as before`() {
        fun parse(json: String) = SwonalJson.decodeFromString(TelemetryFrame.serializer(), json)
        val marked = parse("""{"type":"telemetry","weight_enabled":true,"motor_state":"FAULT","held_press_confirming":true}""")
        assertEquals(true, marked.heldPressConfirming)
        assertFalse(marked.faultShown)
        assertTrue(parse("""{"type":"telemetry","motor_state":"FAULT"}""").faultShown)
    }

    @Test
    fun `the fault banner and Recover Motor follow faultShown, not the raw state`() {
        // Unit tests can't build the Activity (no Robolectric): guard its source.
        val activity = File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        assertFalse(activity.contains("motorState == \"FAULT\""), "MainActivity must read frame.faultShown for its fault banner")
        assertTrue(activity.contains("val inFault = frame.faultShown || frame.linkLost"), "the banner's button")
        assertTrue(activity.contains("val inFault = frame.faultShown\n"), "the banner")
        assertTrue(activity.contains("frame.faultShown -> 1"), "the hot path's banner mode")
    }
}
