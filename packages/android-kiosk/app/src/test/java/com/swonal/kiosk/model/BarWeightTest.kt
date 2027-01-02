package com.swonal.kiosk.model

import com.swonal.kiosk.db.ExerciseCatalogTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BarWeightTest {

    private fun ex(accessory: String = "BAR", sides: String? = null, unilateral: Boolean = false): Exercise {
        val base = Exercise(id = "ex", name = "Move", muscleGroup = "Legs", accessory = accessory, unilateral = unilateral)
        return if (sides == null) base else base.copy(sides = sides)
    }

    /** 0.5 steps from [from] to [to], built from integers so every value is exact. */
    private fun halfSteps(from: Double, to: Double): List<Double> =
        ((from * 2).toInt()..(to * 2).toInt()).map { it / 2.0 }

    private val v1 = WeightLimits(5.0, 100.0)

    // --- which moves --------------------------------------------------------------------------

    @Test
    fun `a bar move is the BAR with both sides together, nothing else`() {
        assertTrue(BarWeight.isBarMove(ex()))
        assertTrue(BarWeight.isBarMove(ex(accessory = "bar", sides = "together")))
        assertFalse(BarWeight.isBarMove(ex(sides = "one-side", unilateral = true)))
        assertFalse(BarWeight.isBarMove(ex(sides = "alternating", unilateral = true)))
        assertFalse(BarWeight.isBarMove(ex(accessory = "HANDLES")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "ROPE")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "ANKLE_STRAPS")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "PILATES_LOOPS")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "BODYWEIGHT")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "STRAIGHT_BAR")))
    }

    @Test
    fun `a barbell move done off the Tonal is not a bar move, its weight is the one picked up`() {
        assertFalse(BarWeight.isBarMove(ex().copy(place = "off-tonal")))
        assertFalse(BarWeight.isBarMove("ex", listOf(ex().copy(place = "off-tonal"))))
        assertTrue(BarWeight.isBarMove(ex().copy(place = "tonal")))
    }

    @Test
    fun `no move, or a move not in the library, is not a bar move`() {
        assertFalse(BarWeight.isBarMove(null as Exercise?))
        assertFalse(BarWeight.isBarMove(null, listOf(ex())))
        assertFalse(BarWeight.isBarMove("gone", listOf(ex())))
        assertTrue(BarWeight.isBarMove("ex", listOf(ex())))
    }

    @Test
    fun `a stored sides value wins over unilateral, an unknown one follows unilateral`() {
        assertFalse(BarWeight.isBarWithSidesTogether("BAR", "one-side", unilateral = false))
        assertTrue(BarWeight.isBarWithSidesTogether("BAR", null, unilateral = false))
        assertFalse(BarWeight.isBarWithSidesTogether("BAR", null, unilateral = true))
        assertFalse(BarWeight.isBarWithSidesTogether("BAR", "sideways", unilateral = true))
    }

    @Test
    fun `the catalog's bar moves are its BAR moves with both sides together`() {
        val catalog = ExerciseCatalogTest.catalog()
        val bar = catalog.filter { BarWeight.isBarWithSidesTogether(it.accessory, it.sides.ifEmpty { null }, it.unilateral) }
        assertEquals(
            catalog.filter { it.accessory == "BAR" && it.sides == "together" }.map { it.key },
            bar.map { it.key }
        )
        assertTrue(bar.isNotEmpty())
        // The one-side bar moves stay per arm.
        assertTrue(catalog.any { it.accessory == "BAR" && it.sides == "one-side" })
    }

    // --- shown vs sent ------------------------------------------------------------------------

    @Test
    fun `a bar move shows twice the per-arm weight, other moves the weight itself`() {
        assertEquals(40.0, BarWeight.shownLb(20.0, bar = true))
        assertEquals(20.0, BarWeight.shownLb(20.0, bar = false))
        assertEquals("41", BarWeight.compact(20.5, "LB", bar = true))
        assertEquals("20.5", BarWeight.compact(20.5, "LB", bar = false))
        assertEquals("LB TOTAL", BarWeight.unitLabel("lb", bar = true))
        assertEquals("KG", BarWeight.unitLabel("KG", bar = false))
        assertEquals("lb total", BarWeight.unitWord("LB", bar = true))
    }

    @Test
    fun `stock's 40 lb total sends 20 per arm`() {
        assertEquals(20.0, BarWeight.perArmFromShown(40.0, "LB", bar = true))
        assertEquals(20.5, BarWeight.perArmFromShown(41.0, "LB", bar = true))
    }

    @Test
    fun `SAFETY a bar move never sends more per arm than half the total typed, lb and kg`() {
        for (unit in listOf("LB", "KG")) {
            for (total in halfSteps(0.5, 450.0)) {
                val perArm = BarWeight.perArmFromShown(total, unit, bar = true)
                val totalLb = if (unit == "KG") total * Units.KG_TO_LB else total
                if (totalLb >= 2 * WeightLimits.DEFAULT.minLb) {
                    assertTrue(perArm * 2 <= totalLb + 1e-9, "$total $unit gave $perArm per arm")
                    // and no more than 0.5 lb under half of it (a 1 lb total grid)
                    assertTrue(perArm * 2 > totalLb - 1.0 - 1e-9 || perArm == WeightLimits.DEFAULT.barPerArm.maxLb, "$total $unit gave $perArm")
                } else {
                    assertEquals(WeightLimits.DEFAULT.minLb, perArm, "below the range goes up to its minimum")
                }
                assertEquals(0.0, (perArm * 2) % 1.0, "per arm on the 0.5 lb grid: $perArm")
                // Never over the bar's top: 125 lb per arm, 250 on the bar, the most any Tonal takes.
                assertTrue(perArm in WeightLimits.DEFAULT.minLb..BarWeight.MAX_TOTAL_LB / 2, "$total $unit gave $perArm")
            }
        }
    }

    @Test
    fun `SAFETY a whole kg total that is an exact lb value is not rounded down a whole lb by float error`() {
        // 9.0718474 kg is exactly 20 lb
        assertEquals(10.0, BarWeight.perArmFromShown(9.0718474, "KG", bar = true))
    }

    @Test
    fun `SAFETY a non-bar move is converted exactly as before`() {
        for (unit in listOf("LB", "KG")) {
            for (v in halfSteps(0.5, 450.0)) {
                assertEquals(Units.parseDisplayWeightToLb(v, unit, v1), BarWeight.perArmFromShown(v, unit, false, v1))
                for (d in listOf(-5.0, -2.5, -1.0, -0.5, 0.5, 1.0, 2.5, 5.0)) {
                    assertEquals(
                        Units.stepWeightLb(v, d, unit, v1), BarWeight.stepPerArm(v, d, unit, false, v1),
                        "$v $unit step $d"
                    )
                }
            }
            assertEquals(v1, BarWeight.shownLimits(v1, bar = false))
        }
    }

    @Test
    fun `SAFETY rounding never shows less than what is sent`() {
        // Whatever per-arm value a bar total turns into, showing it again gives at most the total typed.
        for (total in halfSteps(10.0, 400.0)) {
            val perArm = BarWeight.perArmFromShown(total, "LB", bar = true)
            assertTrue(BarWeight.shownLb(perArm, true) <= total, "$total")
            assertEquals(perArm, BarWeight.perArmFromShown(BarWeight.shownLb(perArm, true), "LB", bar = true), "round trip $total")
        }
    }

    @Test
    fun `SAFETY a total typed for a bar move is never sent doubled when the move changes`() {
        // The value a lifter typed as a total, read for a non-bar move, would be sent as per arm: twice the load.
        // Callers capture the bar status the number was shown with (the keypad, coach actions); this pins
        // why: the two readings differ by the factor.
        val typedTotal = 80.0
        val asBar = BarWeight.perArmFromShown(typedTotal, "LB", bar = true)
        val asHandles = BarWeight.perArmFromShown(typedTotal, "LB", bar = false)
        assertEquals(40.0, asBar)
        assertEquals(80.0, asHandles)
        // A stored per-arm weight is the same load whichever way it is shown.
        assertEquals(40.0, BarWeight.perArmFromShown(BarWeight.shownLb(asBar, true), "LB", true))
        assertEquals(40.0, BarWeight.perArmFromShown(BarWeight.shownLb(asBar, false), "LB", false))
    }

    // --- routine builder ----------------------------------------------------------------------

    @Test
    fun `a total typed for a routine step on a bar move is halved, and an unchanged weight is kept`() {
        assertEquals(40.0, BarWeight.routineStepPerArmFromEntry(80.0, "LB", null, bar = true))
        assertEquals(40.5, BarWeight.routineStepPerArmFromEntry(81.0, "LB", null, bar = true))
        // Typed as it was shown: kept exactly, even off the 0.5 grid.
        assertEquals(20.25, BarWeight.routineStepPerArmFromEntry(40.5, "LB", 20.25, bar = true))
        // kg: 0.5 kg display rounding never moves a weight nobody changed.
        val saved = 22.5
        val shownKg = Units.formatDisplayWeight(BarWeight.shownLb(saved, true), "KG")
        assertEquals(saved, BarWeight.routineStepPerArmFromEntry(shownKg, "KG", saved, bar = true))
    }

    @Test
    fun `SAFETY a stored bar weight is held to the machine's bar total`() {
        // Kevin 12-20: a routine step or History edit on a bar move saves at most the machine's bar total.
        val tonal1 = WeightLimits.fromDaemon(5.0, 100.0, 100.0)
        val tonal2 = WeightLimits.fromDaemon(5.0, 125.0, 125.0)
        assertEquals(WeightLimits(5.0, 100.0), BarWeight.storedPerArmLimits(tonal1))
        assertEquals(WeightLimits(5.0, 125.0), BarWeight.storedPerArmLimits(tonal2))
        // A model the daemon doesn't report (or no daemon): a Tonal 1's.
        assertEquals(WeightLimits(5.0, 100.0), BarWeight.storedPerArmLimits(WeightLimits.MACHINE_DEFAULT))
        // An owner's lower top: that, 120 total.
        assertEquals(WeightLimits(5.0, 60.0), BarWeight.storedPerArmLimits(WeightLimits.fromDaemon(5.0, 60.0, 125.0)))
        // Never past the 125 lb ceiling, whatever range is handed in.
        assertEquals(WeightLimits(5.0, 125.0), BarWeight.storedPerArmLimits(WeightLimits.DEFAULT))

        // The routine step keypad: 240 total typed on a Tonal 1 (the default) saves 100 per arm; on a Tonal 2 120.
        assertEquals(100.0, BarWeight.routineStepPerArmFromEntry(240.0, "LB", null, bar = true))
        assertEquals(100.0, BarWeight.routineStepPerArmFromEntry(240.0, "LB", null, bar = true, machine = tonal1))
        assertEquals(120.0, BarWeight.routineStepPerArmFromEntry(240.0, "LB", null, bar = true, machine = tonal2))
        assertEquals(125.0, BarWeight.routineStepPerArmFromEntry(300.0, "LB", null, bar = true, machine = tonal2))
        // A step saved above the cap keeps its weight while it is left as shown (lowered with a notice as it loads).
        assertEquals(120.0, BarWeight.routineStepPerArmFromEntry(240.0, "LB", 120.0, bar = true, machine = tonal1))
        // Handle steps keep the stored range: 200 per arm, whatever the machine.
        assertEquals(180.0, BarWeight.routineStepPerArmFromEntry(180.0, "LB", null, bar = false, machine = tonal1))
    }

    @Test
    fun `SAFETY a weight typed for a non-bar routine step converts exactly as before`() {
        for (v in halfSteps(5.0, 200.0)) {
            for (saved in listOf(null, v, 20.25)) {
                for (unit in listOf("LB", "KG")) {
                    assertEquals(
                        Units.routineStepWeightLbToSave(v, unit, saved),
                        BarWeight.routineStepPerArmFromEntry(v, unit, saved, bar = false)
                    )
                }
            }
        }
    }

    // --- steps --------------------------------------------------------------------------------

    @Test
    fun `bar steps move the total by the button's step, half of it per arm`() {
        assertEquals(20.5, BarWeight.stepPerArm(20.0, 1.0, "LB", bar = true))
        assertEquals(22.5, BarWeight.stepPerArm(20.0, 5.0, "LB", bar = true))
        assertEquals(19.5, BarWeight.stepPerArm(20.0, -1.0, "LB", bar = true))
        assertEquals(17.5, BarWeight.stepPerArm(20.0, -5.0, "LB", bar = true))
        // An off-grid stored weight (20.25 = 40.5 total) lands back on the grid, rounding down: 41.5 -> 41, 39.5 -> 39.
        assertEquals(20.5, BarWeight.stepPerArm(20.25, 1.0, "LB", bar = true))
        assertEquals(19.5, BarWeight.stepPerArm(20.25, -1.0, "LB", bar = true))
    }

    @Test
    fun `SAFETY bar steps always move the way pressed, never more than the step, in lb and kg`() {
        for (unit in listOf("LB", "KG")) {
            val steps = if (unit == "KG") listOf(0.5, 2.5) else listOf(1.0, 5.0)
            for (perArm in halfSteps(5.0, 100.0)) {
                for (s in steps) {
                    val up = BarWeight.stepPerArm(perArm, s, unit, true)
                    val down = BarWeight.stepPerArm(perArm, -s, unit, true)
                    val stepLb = if (unit == "KG") s * Units.KG_TO_LB else s
                    if (perArm < 100.0) assertTrue(up > perArm, "$perArm +$s $unit stuck at $up")
                    if (perArm > 5.0) assertTrue(down < perArm, "$perArm -$s $unit stuck at $down")
                    // The total moves by about the step: never more than the step plus the 0.5 kg display rounding.
                    val slackLb = if (unit == "KG") 0.25 * Units.KG_TO_LB + 0.5 else 0.0
                    assertTrue((up - perArm) * 2 <= stepLb + slackLb + 1e-9, "$perArm +$s $unit jumped to $up")
                    assertTrue((perArm - down) * 2 <= stepLb + slackLb + 1.0 + 1e-9, "$perArm -$s $unit dropped to $down")
                }
            }
        }
    }

    @Test
    fun `bar steps and entries stay inside the per-arm range`() {
        assertEquals(100.0, BarWeight.stepPerArm(100.0, 5.0, "LB", true, v1))
        assertEquals(5.0, BarWeight.stepPerArm(5.0, -5.0, "LB", true, v1))
        assertEquals(100.0, BarWeight.perArmFromShown(250.0, "LB", true, v1))
        assertEquals(5.0, BarWeight.perArmFromShown(7.0, "LB", true, v1))
    }

    @Test
    fun `the range on a bar move is twice the per-arm range`() {
        val shown = BarWeight.shownLimits(v1, bar = true)
        assertEquals(10.0, shown.minLb)
        assertEquals(200.0, shown.maxLb)
        assertEquals("10–200 LB", shown.rangeLabel("LB"))
        // Any range is held to 250 lb total on the bar, the most any Tonal takes (a ceiling: a stored bar weight is held
        // to the machine's own bar total first, BarWeight.storedPerArmLimits).
        assertEquals("10–250 LB", BarWeight.shownLimits(WeightLimits.DEFAULT, true).rangeLabel("LB"))
        assertEquals("10–250 LB TOTAL", WeightLimits.DEFAULT.barTotalRangeLabel("LB"))
        assertEquals("4.5–113.5 KG TOTAL", WeightLimits.DEFAULT.barTotalRangeLabel("KG"))
        // The motor's range follows the model: 200 total on a Tonal 1, 250 on a Tonal 2.
        assertEquals("10–200 LB TOTAL", WeightLimits.fromDaemon(5.0, 100.0, 100.0).barTotalRangeLabel("LB"))
        assertEquals("4.5–90.5 KG TOTAL", WeightLimits.MACHINE_DEFAULT.barTotalRangeLabel("KG"))
        assertEquals("10–250 LB TOTAL", WeightLimits.fromDaemon(5.0, 125.0, 125.0).barTotalRangeLabel("LB"))
    }

    @Test
    fun `the dial's bar range label fits its slot on two lines`() {
        // The slot between -1 and +1 (tvWeightCenterInfo) is a fixed width: on one line "10–120 LB TOTAL" read
        // "10–120 LB TO…" on a V1 with a 60 lb per cable config, so it shows 13 characters (the monospace font makes
        // width = characters). Each line fits that, a Tonal 2's in kg too ("4.5–113.5 KG", 12).
        assertEquals("10–200 LB\nTOTAL", WeightLimits.MACHINE_DEFAULT.barTotalDialLabel("LB"))
        assertEquals("4.5–90.5 KG\nTOTAL", WeightLimits.MACHINE_DEFAULT.barTotalDialLabel("KG"))
        assertEquals("10–250 LB\nTOTAL", WeightLimits.fromDaemon(5.0, 125.0, 125.0).barTotalDialLabel("LB"))
        assertEquals("4.5–113.5 KG\nTOTAL", WeightLimits.DEFAULT.barTotalDialLabel("KG"))
        assertEquals("10–120 LB\nTOTAL", WeightLimits(5.0, 60.0).barTotalDialLabel("LB"))
        val slot = "10–120 LB TO…".length
        for (min in halfSteps(5.0, 10.0)) for (max in halfSteps(20.0, 200.0)) for (unit in listOf("LB", "KG")) {
            val limits = WeightLimits(min, max)
            val lines = limits.barTotalDialLabel(unit).split("\n")
            assertEquals(listOf(limits.barTotal.rangeLabel(unit), "TOTAL"), lines, "$min–$max $unit")
            assertTrue(lines.all { it.length <= slot }, "$min–$max $unit: $lines")
        }
        // The layout lets the label take its second line (it ellipsized at one before).
        val layout = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(java.io.File("src/main/res/layout/activity_kiosk.xml"))
        val views = layout.getElementsByTagName("TextView")
        val label = (0 until views.length).map { views.item(it) as org.w3c.dom.Element }
            .single { it.getAttribute("android:id") == "@+id/tvWeightCenterInfo" }
        assertEquals("2", label.getAttribute("android:maxLines"))
        val main = java.io.File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        assertTrue("ui.weightLimits.barTotalDialLabel(unit)" in main, "the dial no longer uses the two-line label")
    }

    @Test
    fun `SAFETY the bar range is twice the model's per-cable range, never over 250 lb total`() {
        val tonal1 = WeightLimits.fromDaemon(5.0, 100.0, 100.0)
        val tonal2 = WeightLimits.fromDaemon(5.0, 125.0, 125.0)
        // The motor's range on a Tonal 1 (100 lb per cable): 100 per arm on the bar, 200 total, as before.
        assertEquals(WeightLimits(5.0, 100.0), tonal1.barPerArm)
        assertEquals(WeightLimits(10.0, 200.0), tonal1.barTotal)
        assertEquals(WeightLimits(10.0, 200.0), WeightLimits.MACHINE_DEFAULT.barTotal)
        // A Tonal 2 (125 lb per cable): 125 per arm, 250 total.
        assertEquals(WeightLimits(5.0, 125.0), tonal2.barPerArm)
        assertEquals(WeightLimits(10.0, 250.0), tonal2.barTotal)
        // A stored range (200 lb per cable): held to 125 per arm on the bar, and handle moves keep 200.
        assertEquals(WeightLimits(5.0, 125.0), WeightLimits.DEFAULT.barPerArm)
        assertEquals(WeightLimits(10.0, 250.0), WeightLimits.DEFAULT.barTotal)
        assertEquals(WeightLimits.DEFAULT, BarWeight.perArmLimits(WeightLimits.DEFAULT, bar = false))
        // A lower range is just doubled.
        assertEquals(WeightLimits(10.0, 120.0), WeightLimits(5.0, 60.0).barTotal)
        // Typed, stepped or spoken past the top: the model's per-cable top per arm, never more.
        for ((limits, top) in listOf(tonal1 to 100.0, tonal2 to 125.0, WeightLimits.DEFAULT to 125.0)) {
            assertEquals(top, BarWeight.perArmFromShown(400.0, "LB", true, limits))
            assertEquals(top, BarWeight.perArmFromShown(top * 2 + 1.0, "LB", true, limits))
            assertEquals(top, BarWeight.stepPerArm(top - 2.0, 5.0, "LB", true, limits))
            assertEquals(top, BarWeight.stepPerArm(top, 1.0, "LB", true, limits))
            // A per-arm weight above the bar's top from before (a handle-era number): any press brings it down to it.
            assertEquals(top, BarWeight.stepPerArm(150.0, 5.0, "LB", true, limits))
            assertEquals(top, BarWeight.stepPerArm(150.0, -5.0, "LB", true, limits))
            // The keypad's presets and range follow it.
            assertEquals(top * 2, BarWeight.shownLimits(limits, true).maxDisplay("LB"))
        }
        // Nothing for any model goes past 250 on the bar.
        assertEquals(250.0, BarWeight.MAX_TOTAL_LB)
    }

    @Test
    fun `a lowered load on a bar move is told in bar totals, a handle move's per cable`() {
        val tonal1 = WeightLimits.MACHINE_DEFAULT
        // 120 per arm asked (240 on the bar), sent at the Tonal 1's 100 per cable.
        assertEquals(
            "240 LB total is over the 200 LB total limit. Set to 200 LB total.",
            tonal1.loweredLoadMessage(120.0, 100.0, "standard", 0, 0, "LB", bar = true)
        )
        assertEquals(
            "120 LB is over the 100 LB per cable limit. Set to 100 LB.",
            tonal1.loweredLoadMessage(120.0, 100.0, "standard", 0, 0, "LB")
        )
        // The mode's extra trimmed so the peak fits: the top as the bar total.
        assertEquals(
            "Eccentric trimmed to 11% to keep the peak within 200 LB total.",
            tonal1.loweredLoadMessage(90.0, 90.0, "eccentric", 25, 11, "LB", includeBase = false, bar = true)
        )
        // A Tonal 2 and kg: 125 per cable is 250 lb total, 113.5 kg as the dial rounds it.
        val tonal2 = WeightLimits.fromDaemon(5.0, 125.0, 125.0)
        assertEquals(
            "136 KG total is over the 113.5 KG total limit. Set to 113.5 KG total.",
            tonal2.loweredLoadMessage(150.0, 125.0, "standard", 0, 0, "KG", bar = true)
        )
        // Nothing lowered: nothing said, on the bar too.
        assertNull(tonal1.loweredLoadMessage(90.0, 90.0, "standard", 0, 0, "LB", bar = true))
    }

    @Test
    fun `SAFETY bar entries and steps stay on the 0_5 lb grid under an off-grid machine top (CodeRabbit #380)`() {
        val top = WeightLimits(5.0, 60.3)
        assertEquals(WeightLimits(5.0, 60.0), BarWeight.onGrid(top))
        assertEquals(v1, BarWeight.onGrid(v1))
        assertEquals(60.0, BarWeight.perArmFromShown(200.0, "LB", true, top))
        for (total in halfSteps(1.0, 200.0)) {
            val perArm = BarWeight.perArmFromShown(total, "LB", true, top)
            assertEquals(Math.round(perArm * 2).toDouble(), perArm * 2, "lb $total")
            assertTrue(perArm <= 60.3)
        }
        for (kg in halfSteps(0.5, 90.0)) {
            val perArm = BarWeight.perArmFromShown(kg, "KG", true, top)
            assertEquals(Math.round(perArm * 2).toDouble(), perArm * 2, "kg $kg")
        }
        // Steps: at the grid's top an up tap stays; above it (an older 60.3) any tap comes down onto the grid.
        assertEquals(60.0, BarWeight.stepPerArm(60.0, 1.0, "LB", true, top))
        assertEquals(60.0, BarWeight.stepPerArm(60.3, 1.0, "LB", true, top))
        for (start in halfSteps(5.0, 60.0)) for (d in listOf(1.0, 5.0, -1.0, -5.0)) {
            val next = BarWeight.stepPerArm(start, d, "LB", true, top)
            assertEquals(Math.round(next * 2).toDouble(), next * 2, "step $start $d")
            assertTrue(next <= 60.0)
            if (d > 0) assertTrue(next >= start) else assertTrue(next <= start)
        }
        // A routine step: a new bar entry is held to the grid under the machine top; an untouched weight is kept.
        assertEquals(60.0, BarWeight.routineStepPerArmFromEntry(200.0, "LB", null, true, top))
        assertEquals(60.3, BarWeight.routineStepPerArmFromEntry(120.6, "LB", 60.3, true, top))
    }
}
