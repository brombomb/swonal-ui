package com.swonal.kiosk.model

import com.swonal.kiosk.db.ExerciseCatalogTest
import org.junit.jupiter.api.Assertions.assertEquals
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
        assertFalse(BarWeight.isBarMove(ex(accessory = "BODYWEIGHT")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "")))
        assertFalse(BarWeight.isBarMove(ex(accessory = "STRAIGHT_BAR")))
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
        assertFalse(BarWeight.isBarMove("BAR", "one-side", unilateral = false))
        assertTrue(BarWeight.isBarMove("BAR", null, unilateral = false))
        assertFalse(BarWeight.isBarMove("BAR", null, unilateral = true))
        assertFalse(BarWeight.isBarMove("BAR", "sideways", unilateral = true))
    }

    @Test
    fun `the catalog's bar moves are its BAR moves with both sides together`() {
        val catalog = ExerciseCatalogTest.catalog()
        val bar = catalog.filter { BarWeight.isBarMove(it.accessory, it.sides.ifEmpty { null }, it.unilateral) }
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
                    assertTrue(perArm * 2 > totalLb - 1.0 - 1e-9 || perArm == WeightLimits.DEFAULT.maxLb, "$total $unit gave $perArm")
                } else {
                    assertEquals(WeightLimits.DEFAULT.minLb, perArm, "below the range goes up to its minimum")
                }
                assertEquals(0.0, (perArm * 2) % 1.0, "per arm on the 0.5 lb grid: $perArm")
                assertTrue(perArm in WeightLimits.DEFAULT.minLb..WeightLimits.DEFAULT.maxLb)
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
    fun `a routine step on a bar move saves half the total shown, and keeps an unchanged saved weight`() {
        assertEquals(40.0, BarWeight.routineStepPerArmToSave(80.0, "LB", null, bar = true))
        assertEquals(40.5, BarWeight.routineStepPerArmToSave(81.0, "LB", null, bar = true))
        // Shown as the builder opened it: kept exactly, even off the 0.5 grid.
        assertEquals(20.25, BarWeight.routineStepPerArmToSave(40.5, "LB", 20.25, bar = true))
        // kg: 0.5 kg display rounding never moves a weight nobody changed.
        val saved = 22.5
        val shownKg = Units.formatDisplayWeight(BarWeight.shownLb(saved, true), "KG")
        assertEquals(saved, BarWeight.routineStepPerArmToSave(shownKg, "KG", saved, bar = true))
    }

    @Test
    fun `SAFETY a non-bar routine step saves exactly as before`() {
        for (v in halfSteps(5.0, 200.0)) {
            for (saved in listOf(null, v, 20.25)) {
                for (unit in listOf("LB", "KG")) {
                    assertEquals(
                        Units.routineStepWeightLbToSave(v, unit, saved),
                        BarWeight.routineStepPerArmToSave(v, unit, saved, bar = false)
                    )
                }
            }
        }
    }

    @Test
    fun `SAFETY changing a routine step's move keeps its per-arm weight, never doubling it`() {
        // 80 lb total on a deadlift step, the step changed to a handle move: 40 per arm, shown 40 (not 80).
        val toHandles = BarWeight.redisplayForMove(80.0, "LB", null, fromBar = true, toBar = false)
        assertEquals(40.0, toHandles)
        assertEquals(40.0, BarWeight.routineStepPerArmToSave(toHandles, "LB", null, bar = false))
        // 40 per arm on a handle move, changed to a bar move: shown as 80 total, still 40 per arm.
        val toBar = BarWeight.redisplayForMove(40.0, "LB", null, fromBar = false, toBar = true)
        assertEquals(80.0, toBar)
        assertEquals(40.0, BarWeight.routineStepPerArmToSave(toBar, "LB", null, bar = true))
        // A saved weight survives the round trip.
        val there = BarWeight.redisplayForMove(Units.formatDisplayWeight(20.25, "LB"), "LB", 20.25, fromBar = false, toBar = true)
        assertEquals(20.25, BarWeight.routineStepPerArmToSave(there, "LB", 20.25, bar = true))
        assertEquals(55.5, BarWeight.redisplayForMove(55.5, "LB", null, fromBar = true, toBar = true))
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
            for (perArm in halfSteps(5.0, 200.0)) {
                for (s in steps) {
                    val up = BarWeight.stepPerArm(perArm, s, unit, true)
                    val down = BarWeight.stepPerArm(perArm, -s, unit, true)
                    val stepLb = if (unit == "KG") s * Units.KG_TO_LB else s
                    if (perArm < 200.0) assertTrue(up > perArm, "$perArm +$s $unit stuck at $up")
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
        assertEquals("10–400 LB", BarWeight.shownLimits(WeightLimits.DEFAULT, true).rangeLabel("LB"))
    }
}
