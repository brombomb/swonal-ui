package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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
    fun `falls back to a Tonal 1's 5-100 lb per cable when the daemon does not report a range`() {
        // Daemons before this change, and the embedded server's offline reply
        val old = SwonalJson.decodeFromString(DaemonHealth.serializer(), """{"status":"ok","mock_mode":true}""")
        assertEquals(WeightLimits.MACHINE_DEFAULT, WeightLimits.fromDaemon(old))
        val offline = SwonalJson.decodeFromString(DaemonHealth.serializer(), """{"status":"offline","mock_mode":false}""")
        assertEquals(WeightLimits(5.0, 100.0), WeightLimits.fromDaemon(offline))
        assertEquals(WeightLimits(5.0, 100.0), WeightLimits.MACHINE_DEFAULT)
        // What stored weights can hold is unchanged: 5-200 lb
        assertEquals(WeightLimits(5.0, 200.0), WeightLimits.DEFAULT)
    }

    @Test
    fun `never widens past 5-100 lb without the model's limit and ignores an empty or broken range`() {
        assertEquals(WeightLimits(5.0, 100.0), WeightLimits.fromDaemon(0.0, 500.0))
        assertEquals(WeightLimits(7.0, 100.0), WeightLimits.fromDaemon(7.0, null))
        assertEquals(WeightLimits.MACHINE_DEFAULT, WeightLimits.fromDaemon(80.0, 60.0))
        assertEquals(WeightLimits.MACHINE_DEFAULT, WeightLimits.fromDaemon(Double.NaN, Double.POSITIVE_INFINITY))
    }

    @Test
    fun `labels the range in the active unit, kg ends as the dial shows them`() {
        assertEquals("5–60 LB", cap60.rangeLabel("LB"))
        assertEquals("5–200 LB", WeightLimits.DEFAULT.rangeLabel("LB"))
        assertEquals("2.5 – 90.5 KG", WeightLimits.DEFAULT.rangeLabel("KG", " – "))
        assertEquals("5–100 LB", WeightLimits.MACHINE_DEFAULT.rangeLabel("LB"))
        assertEquals("2.5–45.5 KG", WeightLimits.MACHINE_DEFAULT.rangeLabel("KG"))
        // The label's top is what the dial shows at the cap (Units.lbToKg, nearest 0.5 kg), and
        // typing that kg value on the keypad lands on the cap
        for ((capLb, kgLabel) in listOf(60.0 to "2.5–27 KG", 65.0 to "2.5–29.5 KG", 100.0 to "2.5–45.5 KG", 200.0 to "2.5–90.5 KG")) {
            val limits = WeightLimits(5.0, capLb)
            assertEquals(kgLabel, limits.rangeLabel("KG"))
            assertEquals(Units.formatDialWeightString(capLb, "KG", exact = false), Units.formatCompactWeight(limits.maxDisplay("KG"), "LB"))
            val typed = Units.parseDisplayWeightToLb(limits.maxDisplay("KG"), "KG", limits)
            assertTrue(typed <= capLb && typed >= capLb - 0.5, "cap $capLb: typed ${limits.maxDisplay("KG")} kg gave $typed lb")
        }
    }

    @Test
    fun `keeps a one-value range, which a first light-weight motor test might use`() {
        val only5 = WeightLimits.fromDaemon(5.0, 5.0)
        assertEquals(WeightLimits(5.0, 5.0), only5)
        assertEquals("5 LB", only5.rangeLabel("LB"))
        assertEquals("2.5 KG", only5.rangeLabel("KG"))
        // Steppers and keypad can't leave it
        assertEquals(5.0, Units.stepWeightLb(5.0, 5.0, "LB", only5), 0.001)
        assertEquals(5.0, Units.stepWeightLb(5.0, -1.0, "LB", only5), 0.001)
        assertEquals(5.0, Units.parseDisplayWeightToLb(45.0, "LB", only5), 0.001)
        // Keypad presets (20 and up) are all above it
        assertTrue(20.0 > only5.maxDisplay("LB"))
        // Dial: 5 of 5 is a full ring
        assertEquals(1.0, (5.0 / only5.maxLb).coerceIn(0.025, 1.0), 0.001)
        // A one-value range above the machine's limit is empty once capped, so it falls back
        assertEquals(WeightLimits.MACHINE_DEFAULT, WeightLimits.fromDaemon(250.0, 250.0))
        assertEquals(WeightLimits.MACHINE_DEFAULT, WeightLimits.fromDaemon(110.0, 110.0))
    }

    @Test
    fun `companion set_weight outside the range is refused with the range`() {
        assertNull(cap60.remoteWeightError(60.0))
        assertNull(cap60.remoteWeightError(5.0))
        assertEquals("Invalid weight_lb: 65 (allowed 5–60 LB)", cap60.remoteWeightError(65.0))
        assertEquals("Invalid weight_lb: 2.5 (allowed 5–60 LB)", cap60.remoteWeightError(2.5))
        // A web client's weight is taken within what a template can hold (the embedded server's check), and
        // lowered to the motor's range as it loads
        assertNull(WeightLimits.DEFAULT.remoteWeightError(150.0))
        assertEquals("Invalid weight_lb: 250 (allowed 5–200 LB)", WeightLimits.DEFAULT.remoteWeightError(250.0))
        assertEquals("Invalid weight_lb: 150 (allowed 5–100 LB)", WeightLimits.MACHINE_DEFAULT.remoteWeightError(150.0))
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
        // Without a range the old 5-200 lb behaviour is unchanged; a Tonal 1's range stops at 100
        assertEquals(85.0, Units.stepWeightLb(80.0, 5.0, "LB"), 0.001)
        assertEquals(100.0, Units.stepWeightLb(100.0, 5.0, "LB", WeightLimits.MACHINE_DEFAULT), 0.001)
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
    fun `dynamic-mode clamp never goes below the daemon's minimum`() {
        // 7-12 lb, eccentric +60%: 12 / 1.6 = 7.5 is the top base, still above the minimum
        val narrow = WeightLimits(7.0, 12.0)
        assertEquals(7.5, Units.clampWeightForDynamicMode(10.0, "eccentric", 60, narrow), 0.001)
        // 7-10 lb, chains +100%: no base fits (7 x 2 = 14 > 10). Without the floor it was 5.0, under
        // the minimum; now it's the minimum, which the daemon refuses with its own message
        assertEquals(7.0, Units.clampWeightForDynamicMode(10.0, "chains", 100, WeightLimits(7.0, 10.0)), 0.001)
        // One-value range with a dynamic mode: the minimum
        assertEquals(5.0, Units.clampWeightForDynamicMode(5.0, "eccentric", 25, WeightLimits(5.0, 5.0)), 0.001)
        // Minimum off the 0.5 grid that still fits: 7.2 x 1.5 = 10.8 <= 11, floor(11 / 1.5) = 7.0
        // would be under it
        assertEquals(7.2, Units.clampWeightForDynamicMode(10.0, "chains", 50, WeightLimits(7.2, 11.0)), 0.001)
    }
    @Test
    fun `the model's limit from the daemon caps the range, never above 125 per cable`() {
        fun health(json: String) = WeightLimits.fromDaemon(SwonalJson.decodeFromString(DaemonHealth.serializer(), json))
        // A Tonal 2's daemon
        assertEquals(
            WeightLimits(5.0, 125.0),
            health("""{"status":"ok","minimum_resistance_lb":5,"maximum_resistance_lb":125,"machine_model":"tonal2","model_max_per_cable_lb":125}""")
        )
        // A Tonal 1's daemon
        assertEquals(
            WeightLimits(5.0, 100.0),
            health("""{"status":"ok","minimum_resistance_lb":5,"maximum_resistance_lb":100,"machine_model":"tonal1","model_max_per_cable_lb":100}""")
        )
        // A daemon older than per-model limits still says 200: a Tonal 1's 100
        assertEquals(WeightLimits(5.0, 100.0), health("""{"status":"ok","minimum_resistance_lb":5,"maximum_resistance_lb":200}"""))
        // A lower configured cap still wins
        assertEquals(WeightLimits(5.0, 60.0), WeightLimits.fromDaemon(5.0, 60.0, 125.0))
        // A model limit above any Tonal's is held at 125
        assertEquals(WeightLimits(5.0, 125.0), WeightLimits.fromDaemon(5.0, 300.0, 300.0))
        // A broken model limit is a Tonal 1's
        assertEquals(WeightLimits(5.0, 100.0), WeightLimits.fromDaemon(5.0, 200.0, Double.NaN))
        assertEquals(WeightLimits(5.0, 100.0), WeightLimits.fromDaemon(5.0, 200.0, -1.0))
    }

    @Test
    fun `eccentric at 60 percent and 100 lb sends 62_5 on a Tonal 1 and 78 on a Tonal 2`() {
        val tonal1 = WeightLimits.MACHINE_DEFAULT
        assertEquals(62.5, Units.clampWeightForDynamicMode(100.0, "eccentric", 60, tonal1), 0.001)
        assertEquals(78.0, Units.clampWeightForDynamicMode(100.0, "eccentric", 60, WeightLimits(5.0, 125.0)), 0.001)
        // A V1 report: 185 lb asked at +60 % went out as 125 with a 200 lb cap; now 62.5
        assertEquals(125.0, Units.clampWeightForDynamicMode(185.0, "eccentric", 60, WeightLimits.DEFAULT), 0.001)
        assertEquals(62.5, Units.clampWeightForDynamicMode(185.0, "eccentric", 60, tonal1), 0.001)
    }

    @Test
    fun `says why a load went out lighter`() {
        val tonal1 = WeightLimits.MACHINE_DEFAULT
        assertEquals(
            "185 LB is over the 100 LB per cable limit. Set to 100 LB.",
            tonal1.loweredLoadMessage(185.0, 100.0, "standard", 0, "LB")
        )
        assertEquals(
            "Eccentric adds 60%, so the weight is 62.5 LB to keep the peak within 100 LB per cable.",
            tonal1.loweredLoadMessage(100.0, 62.5, "eccentric", 60, "LB")
        )
        // Over the limit and the mode both: the mode's message, which says the limit too
        assertEquals(
            "Eccentric adds 60%, so the weight is 62.5 LB to keep the peak within 100 LB per cable.",
            tonal1.loweredLoadMessage(185.0, 62.5, "eccentric", 60, "LB")
        )
        assertEquals(
            "Chains adds 100%, so the weight is 62.5 LB to keep the peak within 125 LB per cable.",
            WeightLimits(5.0, 125.0).loweredLoadMessage(80.0, 62.5, "chains", 100, "LB")
        )
        // In kg
        assertEquals(
            "68 KG is over the 45.5 KG per cable limit. Set to 45.5 KG.",
            tonal1.loweredLoadMessage(150.0, 100.0, "standard", 0, "KG")
        )
        // Nothing lowered: nothing said (as asked, the dial's half pounds, or raised to the minimum)
        assertNull(tonal1.loweredLoadMessage(80.0, 80.0, "eccentric", 25, "LB"))
        assertNull(tonal1.loweredLoadMessage(50.2, 50.0, "standard", 0, "LB"))
        assertNull(tonal1.loweredLoadMessage(2.0, 5.0, "standard", 0, "LB"))
        assertNull(tonal1.loweredLoadMessage(Double.NaN, 5.0, "standard", 0, "LB"))
        // Lowered, but not so the lifter could see it: 45.5 KG stored as 100.5 lb goes out at 100 lb, also 45.5 KG
        assertNull(tonal1.loweredLoadMessage(100.5, 100.0, "standard", 0, "KG"))
    }
}
