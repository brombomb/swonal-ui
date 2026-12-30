package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SafetyCutoutTextTest {

    @Test
    fun `the motor board turning the weight off is said in plain words`() {
        assertEquals(
            SafetyCutoutText("The motor turned the weight off", "It let go by itself. Let the cable in, then turn the weight on again."),
            SafetyCutoutText.of(SafetyEvent(reason = "MOTOR_BOARD_WEIGHT_OFF"))
        )
    }

    @Test
    fun `in Burnout it says why the motor let go`() {
        val why = "In Burnout, this happens when the handles nearly stop near the bottom of a rep. Let the cable in, then turn the weight on again."
        listOf("burnout", "eccentric+burnout").forEach { mode ->
            val event = SafetyEvent(reason = "MOTOR_BOARD_WEIGHT_OFF", profileMode = mode)
            assertEquals(SafetyCutoutText("The motor turned the weight off", why), SafetyCutoutText.of(event), mode)
        }
        assertEquals(
            "It let go by itself. Let the cable in, then turn the weight on again.",
            SafetyCutoutText.of(SafetyEvent(reason = "MOTOR_BOARD_WEIGHT_OFF", profileMode = "standard")).body
        )
    }

    @Test
    fun `every other cutout keeps its reason and text`() {
        assertEquals(
            SafetyCutoutText("SAFETY CUTOUT: BAR_TILT", "Resistance safely disabled (Bar Δ 12.3). Level cables before re-engaging."),
            SafetyCutoutText.of(SafetyEvent(reason = "BAR_TILT", delta = 12.34))
        )
        assertEquals(
            SafetyCutoutText("SAFETY CUTOUT: SAFETY_CUTOUT", "Resistance safely disabled. Level cables before re-engaging."),
            SafetyCutoutText.of(SafetyEvent())
        )
    }
}
