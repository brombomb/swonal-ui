package com.swonal.kiosk.model

import com.swonal.kiosk.ui.dialogs.KeypadPresets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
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
    fun `fitsMax compares in unrounded lb, so a rounded kg top never lets a heavier weight through`() {
        val cap99 = WeightLimits(5.0, 99.0)
        assertFalse(cap99.fitsMax(45.0, "KG"))
        assertTrue(cap99.fitsMax(44.5, "KG"))
        assertTrue(cap99.fitsMax(99.0, "LB"))
        assertFalse(cap99.fitsMax(99.1, "LB"))
        // The top itself fits, in either unit
        assertTrue(WeightLimits(5.0, 75.0).fitsMax(75.0, "LB"))
        assertTrue(WeightLimits(5.0, 45.0 * Units.KG_TO_LB).fitsMax(45.0, "KG"))
        // A doubled range (a Smart Bar's total: 198 lb reads 90 KG, but 90 kg is 198.4 lb)
        assertFalse(WeightLimits(10.0, 198.0).fitsMax(90.0, "KG"))
        assertTrue(WeightLimits(10.0, 198.0).fitsMax(89.5, "KG"))
    }

    @Test
    fun `SAFETY no quick or typed weight is ever sent over the cap, whatever the rounding`() {
        for (tenths in 50..1250) {
            val limits = WeightLimits(5.0, tenths / 10.0)
            for (unit in listOf("LB", "KG")) {
                for (model in listOf("tonal1", "tonal2")) {
                    KeypadPresets.weights(unit, model).filter { limits.fitsMax(it.toDouble(), unit) }.forEach {
                        val lb = if (unit == "KG") it * Units.KG_TO_LB else it.toDouble()
                        assertTrue(lb <= limits.maxLb + 1e-9, "$it $unit offered under ${limits.maxLb} lb")
                    }
                    // A Smart Bar move's: half of a total goes to each cable, never over the cap or more than picked
                    KeypadPresets.weights(unit, model, barTotal = true)
                        .filter { BarWeight.shownLimits(limits, true).fitsMax(it.toDouble(), unit) }
                        .forEach {
                            val total = if (unit == "KG") it * Units.KG_TO_LB else it.toDouble()
                            val perArm = BarWeight.perArmFromShown(it.toDouble(), unit, true, limits)
                            assertTrue(perArm <= limits.maxLb + 1e-9, "$it $unit total sends $perArm under ${limits.maxLb} lb")
                            assertTrue(perArm * 2 <= total + 1e-9 || perArm == limits.minLb, "$it $unit total sends $perArm per arm")
                        }
                }
                // Every half step the keypad takes, well past the top: what goes to the motor, extra load included
                for (halves in 1..300) {
                    val typedLb = Units.parseDisplayWeightToLb(halves / 2.0, unit, limits)
                    for (mode in listOf("standard", "eccentric", "chains")) {
                        val base = Units.clampWeightForDynamicMode(typedLb, mode, 25, limits)
                        val pct = Units.capModifierPct(base, mode, 25, limits)
                        val peak = Units.motorPeakLb(base, mode, pct)
                        if (base > limits.maxLb || peak > limits.maxLb) {
                            fail<Unit>("${halves / 2.0} $unit in $mode sent $base lb (peak $peak) under ${limits.maxLb} lb")
                        }
                    }
                }
            }
        }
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
    fun `set_weight keeps the base and trims the mode's extra so the peak stays within the cap`() {
        // Standard: the base is the load, within the range
        assertEquals(60.0, Units.clampWeightForDynamicMode(80.0, "standard", 0, cap60), 0.001)
        // A mode never lowers the base (Tonal's own rule): its extra is trimmed instead
        assertEquals(50.0, Units.clampWeightForDynamicMode(50.0, "eccentric", 25, cap60), 0.001)
        // Eccentric +25% at 50 lb = 62.5 > 60: trimmed to 20% (50 x 1.2 = 60)
        assertEquals(20, Units.capModifierPct(50.0, "eccentric", 25, cap60))
        // Chains +100% at 45: 45 x (1 + p) <= 60 -> 33%
        assertEquals(33, Units.capModifierPct(45.0, "chains", 100, cap60))
        // Inside the cap nothing changes
        assertEquals(25, Units.capModifierPct(40.0, "eccentric", 25, cap60))
        // At the cap: no extra fits
        assertEquals(0, Units.capModifierPct(60.0, "eccentric", 25, cap60))
        // A mode without a modifier keeps its 0
        assertEquals(0, Units.capModifierPct(60.0, "standard", 40, cap60))
        // Above a mode's own maximum the effective % is the starting point (Eccentric: 60)
        assertEquals(60, Units.capModifierPct(30.0, "eccentric", 90, cap60))
    }

    @Test
    fun `a fractional owner top sends its 0_1 lb step down, so the daemon's rounding never peaks over it`() {
        // 60.26 lb: 60.3 would round over it; 60.06: 60.1 would
        assertEquals(60.2, Units.clampWeightForDynamicMode(70.0, "standard", 0, WeightLimits(5.0, 60.26)), 1e-9)
        assertEquals(60.0, Units.clampWeightForDynamicMode(70.0, "standard", 0, WeightLimits(5.0, 60.06)), 1e-9)
        assertTrue(Units.motorPeakLb(60.2, "standard", 0) <= 60.26)
        assertEquals(0, Units.capModifierPct(60.2, "eccentric", 25, WeightLimits(5.0, 60.26)))
        // Whole and one-decimal tops are sent as they are (Kevin's 60, a 60.3 owner top, 100, 125)
        for (top in listOf(60.0, 60.3, 100.0, 125.0)) {
            assertEquals(top, Units.clampWeightForDynamicMode(200.0, "standard", 0, WeightLimits(5.0, top)), 1e-9)
        }
        // Below the top nothing changes
        assertEquals(50.5, Units.clampWeightForDynamicMode(50.5, "standard", 0, WeightLimits(5.0, 60.26)), 1e-9)
        // A top just under a step (an older daemon's 60.29999999): the step below, never over the top itself
        assertEquals(60.2, Units.clampWeightForDynamicMode(70.0, "standard", 0, WeightLimits(5.0, 60.29999999)), 1e-9)
        // Worked out again, a capped base stays where it is (a step's stored command, a deliverable resend)
        for (top in listOf(60.11, 60.26, 60.66, 60.71, 60.0, 60.3)) {
            val limits = WeightLimits(5.0, top)
            val once = Units.clampWeightForDynamicMode(70.0, "standard", 0, limits)
            assertEquals(once, Units.clampWeightForDynamicMode(once, "standard", 0, limits), 1e-9, "top $top")
        }
    }

    @Test
    fun `the trimmed percent never peaks over the cap in the motor's 0_1 lb steps`() {
        // Whole-% totals just under the cap can still round over it in tenths: never sent
        for (maxLb in listOf(60.0, 100.0, 125.0, 60.3)) {
            val limits = WeightLimits(5.0, maxLb)
            for (mode in listOf("eccentric", "chains", "smart_flex", "chains+burnout")) {
                var lb = 5.0
                while (lb <= maxLb) {
                    val pct = Units.capModifierPct(lb, mode, 100, limits)
                    assertTrue(lb * (1.0 + pct / 100.0) <= maxLb, "$mode $lb at $pct over $maxLb")
                    assertTrue(Units.motorPeakLb(lb, mode, pct) <= maxLb, "$mode $lb at $pct peaks over $maxLb")
                    // ...and it is the most that fits
                    val max = Units.effectiveModifierPct(mode, 100)
                    if (pct < max) {
                        val next = pct + 1
                        assertTrue(
                            lb * (1.0 + next / 100.0) > maxLb || Units.motorPeakLb(lb, mode, next) > maxLb,
                            "$mode $lb: ${pct + 1}% would also fit"
                        )
                    }
                    lb += 0.5
                }
            }
        }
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
    fun `eccentric at 60 percent keeps the base and trims the extra, as Tonal's app does`() {
        val tonal1 = WeightLimits.MACHINE_DEFAULT
        val tonal2 = WeightLimits(5.0, 125.0)
        // 100 at +60% on a Tonal 1: base 100, no extra fits
        assertEquals(100.0, Units.clampWeightForDynamicMode(100.0, "eccentric", 60, tonal1), 0.001)
        assertEquals(0, Units.capModifierPct(100.0, "eccentric", 60, tonal1))
        // 80 at +60%: 80, trimmed to 25%
        assertEquals(25, Units.capModifierPct(80.0, "eccentric", 60, tonal1))
        // 70 at +60%: 42% (70 x 1.42 = 99.4)
        assertEquals(42, Units.capModifierPct(70.0, "eccentric", 60, tonal1))
        // A Tonal 2: 100 at +60% -> 25%
        assertEquals(25, Units.capModifierPct(100.0, "eccentric", 60, tonal2))
        // A V1 report: 185 lb asked at +60% went out as a 125 lb base with a 200 lb cap; now 100 with no extra
        assertEquals(100.0, Units.clampWeightForDynamicMode(185.0, "eccentric", 60, tonal1), 0.001)
        assertEquals(0, Units.capModifierPct(100.0, "eccentric", 60, tonal1))
    }

    @Test
    fun `says why a load went out lighter`() {
        val tonal1 = WeightLimits.MACHINE_DEFAULT
        assertEquals(
            "185 LB is over the 100 LB per cable limit. Set to 100 LB.",
            tonal1.loweredLoadMessage(185.0, 100.0, "standard", 0, 0, "LB")
        )
        assertEquals(
            "Eccentric trimmed to 25% to keep the peak within 100 LB per cable.",
            tonal1.loweredLoadMessage(80.0, 80.0, "eccentric", 60, 25, "LB")
        )
        // Over the limit and the mode both: both said
        assertEquals(
            "185 LB is over the 100 LB per cable limit. Set to 100 LB. " +
                "Eccentric trimmed to 0% to keep the peak within 100 LB per cable.",
            tonal1.loweredLoadMessage(185.0, 100.0, "eccentric", 60, 0, "LB")
        )
        // The lifter's own dial change: only the trim
        assertEquals(
            "Eccentric trimmed to 0% to keep the peak within 100 LB per cable.",
            tonal1.loweredLoadMessage(185.0, 100.0, "eccentric", 60, 0, "LB", includeBase = false)
        )
        assertEquals(
            "Chains trimmed to 56% to keep the peak within 125 LB per cable.",
            WeightLimits(5.0, 125.0).loweredLoadMessage(80.0, 80.0, "chains", 100, 56, "LB")
        )
        // In kg
        assertEquals(
            "68 KG is over the 45.5 KG per cable limit. Set to 45.5 KG.",
            tonal1.loweredLoadMessage(150.0, 100.0, "standard", 0, 0, "KG")
        )
        // A load lowered under an older, smaller top (owed before a Tonal 2's /health came in): 120 isn't over 125, so
        // the current range alone says nothing ...
        assertNull(WeightLimits(5.0, 125.0).loweredLoadMessage(120.0, 100.0, "standard", 0, 0, "LB"))
        // ... and the top it was sized under explains it (what the kiosk says when it is delivered)
        assertEquals(
            "120 LB is over the 100 LB per cable limit. Set to 100 LB.",
            WeightLimits(5.0, 125.0).explainingLowering(100.0).loweredLoadMessage(120.0, 100.0, "standard", 0, 0, "LB")
        )
        assertEquals(
            "Eccentric trimmed to 25% to keep the peak within 100 LB per cable.",
            WeightLimits(5.0, 125.0).explainingLowering(100.0).loweredLoadMessage(80.0, 80.0, "eccentric", 60, 25, "LB")
        )
        // A range that fell since: the current one explains it
        assertEquals(WeightLimits(5.0, 60.0), WeightLimits(5.0, 60.0).explainingLowering(100.0))
        // A trim this range doesn't explain (picked under a smaller one) isn't said against it
        assertNull(WeightLimits(5.0, 200.0).loweredLoadMessage(125.0, 125.0, "eccentric", 25, 20, "LB"))
        // A % above the mode's own maximum isn't a trim: Eccentric's 90 is 60, sent as 60
        assertNull(tonal1.loweredLoadMessage(30.0, 30.0, "eccentric", 90, 60, "LB"))
        // Nothing lowered: nothing said (as asked, the dial's half pounds, or raised to the minimum)
        assertNull(tonal1.loweredLoadMessage(80.0, 80.0, "eccentric", 25, 25, "LB"))
        assertNull(tonal1.loweredLoadMessage(50.2, 50.0, "standard", 0, 0, "LB"))
        assertNull(tonal1.loweredLoadMessage(2.0, 5.0, "standard", 0, 0, "LB"))
        assertNull(tonal1.loweredLoadMessage(Double.NaN, 5.0, "standard", 0, 0, "LB"))
        // Lowered, but not so the lifter could see it: 45.5 KG stored as 100.5 lb goes out at 100 lb, also 45.5 KG
        assertNull(tonal1.loweredLoadMessage(100.5, 100.0, "standard", 0, 0, "KG"))
    }
}
