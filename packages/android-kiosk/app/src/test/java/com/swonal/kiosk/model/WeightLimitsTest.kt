package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class WeightLimitsTest {

    private val cap60 = WeightLimits(5.0, 60.0)

    @Test
    fun `reads the daemon's configured range from its health response`() {
        val health = SwonalJson.decodeFromString(DaemonHealth.serializer(),
            """{"status":"ok","mock_mode":false,"minimum_resistance_lb":5.0,"maximum_resistance_lb":60.0}"""
        )
        assertEquals(cap60, WeightLimits.fromDaemon(health))
    }

    @Test
    fun `falls back to 5-200 lb when the daemon does not report a range`() {
        // Daemons before this change, and the embedded server's offline reply
        val old = SwonalJson.decodeFromString(DaemonHealth.serializer(), """{"status":"ok","mock_mode":true}""")
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(old))
        val offline = SwonalJson.decodeFromString(DaemonHealth.serializer(), """{"status":"offline","mock_mode":false}""")
        assertEquals(WeightLimits(5.0, 200.0), WeightLimits.fromDaemon(offline))
    }

    @Test
    fun `never widens past 5-200 lb and ignores an empty or broken range`() {
        assertEquals(WeightLimits(5.0, 200.0), WeightLimits.fromDaemon(0.0, 500.0))
        assertEquals(WeightLimits(7.0, 200.0), WeightLimits.fromDaemon(7.0, null))
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(80.0, 60.0))
        assertEquals(WeightLimits.DEFAULT, WeightLimits.fromDaemon(Double.NaN, Double.POSITIVE_INFINITY))
    }

    @Test
    fun `labels the range in the active unit, kg ends kept inside the range`() {
        assertEquals("5–60 LB", cap60.rangeLabel("LB"))
        assertEquals("2.5–27 KG", cap60.rangeLabel("KG")) // 60 lb is 27.2 kg
        assertEquals("5–200 LB", WeightLimits.DEFAULT.rangeLabel("LB"))
        assertEquals("2.5 – 90.5 KG", WeightLimits.DEFAULT.rangeLabel("KG", " – "))
    }

    @Test
    fun `steppers and keypad stop at the daemon's cap`() {
        assertEquals(60.0, Units.stepWeightLb(58.0, 5.0, "LB", cap60), 0.001)
        assertEquals(60.0, Units.stepWeightLb(60.0, 1.0, "LB", cap60), 0.001)
        // A target above a newly learned cap steps back inside it, not further up
        assertEquals(60.0, Units.stepWeightLb(80.0, 5.0, "LB", cap60), 0.001)
        assertEquals(60.0, Units.stepWeightLb(58.0, 2.5, "KG", cap60), 0.001)
        assertEquals(60.0, Units.parseDisplayWeightToLb(150.0, "LB", cap60), 0.001)
        assertEquals(60.0, Units.parseDisplayWeightToLb(40.0, "KG", cap60), 0.001)
        // Without a range the old 5-200 lb behaviour is unchanged
        assertEquals(85.0, Units.stepWeightLb(80.0, 5.0, "LB"), 0.001)
    }

    @Test
    fun `set_weight never sends a total load above the daemon's cap`() {
        // Standard: the base is the load
        assertEquals(60.0, Units.clampWeightForDynamicMode(80.0, "standard", 0, cap60), 0.001)
        // Eccentric +25%: 50 x 1.25 = 62.5 > 60, so the base drops to 48 (48 x 1.25 = 60)
        val base = Units.clampWeightForDynamicMode(50.0, "eccentric", 25, cap60)
        assertEquals(48.0, base, 0.001)
        assertEquals(true, base * 1.25 <= 60.0)
        // Chains +100% at the cap
        assertEquals(30.0, Units.clampWeightForDynamicMode(45.0, "chains", 100, cap60), 0.001)
        // Inside the cap nothing changes
        assertEquals(40.0, Units.clampWeightForDynamicMode(40.0, "eccentric", 25, cap60), 0.001)
    }

    @Test
    fun `routine builder weight button wraps at the cap`() {
        assertEquals(60.0, cap60.nextRoutineWeightDisplay(55.0, "LB"), 0.001)
        assertEquals(5.0, cap60.nextRoutineWeightDisplay(60.0, "LB"), 0.001)
        // An older routine saved above the cap wraps too, instead of climbing further
        assertEquals(5.0, cap60.nextRoutineWeightDisplay(80.0, "LB"), 0.001)
        assertEquals(27.0, cap60.nextRoutineWeightDisplay(24.5, "KG"), 0.001)
        assertEquals(2.5, cap60.nextRoutineWeightDisplay(27.0, "KG"), 0.001)
        assertEquals(200.0, WeightLimits.DEFAULT.nextRoutineWeightDisplay(195.0, "LB"), 0.001)
    }
}
