package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [Units.routineStepWeightLbToSave]: the canonical lb a routine builder step saves. */
class RoutineStepWeightTest {

    /** Every weight the dial can set: 5 to 200 lb in 0.5 lb steps. */
    private val dialGridLb: List<Double> = (10..400).map { it / 2.0 }

    @Test
    fun `a kg lifter re-saving a routine keeps every weight nobody changed`() {
        assertEquals(391, dialGridLb.size)
        for (lb in dialGridLb) {
            val shown = Units.formatDisplayWeight(lb, "KG")
            assertEquals(lb, Units.routineStepWeightLbToSave(shown, "KG", lb), "$lb lb shown as $shown kg")
        }
    }

    @Test
    fun `an lb lifter re-saving a routine keeps every weight nobody changed`() {
        for (lb in dialGridLb) {
            val shown = Units.formatDisplayWeight(lb, "LB")
            assertEquals(lb, Units.routineStepWeightLbToSave(shown, "LB", lb), "$lb lb")
        }
    }

    @Test
    fun `a weight saved off the dial's grid is kept while it still shows as saved`() {
        // 47.3 lb from another client: shown 47.3 lb or 21.5 kg; the engine's save rounds it as the motor does.
        assertEquals(47.3, Units.routineStepWeightLbToSave(47.3, "LB", 47.3))
        assertEquals(47.3, Units.routineStepWeightLbToSave(21.5, "KG", 47.3))
    }

    @Test
    fun `a changed kg weight converts like the keypad and lands on the 0_5 lb grid`() {
        // 66 lb shows as 30 kg; typed 30.5 kg = 67.24 lb, saved as 67.0 lb.
        assertEquals(30.0, Units.formatDisplayWeight(66.0, "KG"))
        assertEquals(67.0, Units.routineStepWeightLbToSave(30.5, "KG", 66.0))
        assertEquals(Units.parseDisplayWeightToLb(30.5, "KG"), Units.routineStepWeightLbToSave(30.5, "KG", 66.0))
    }

    @Test
    fun `a changed lb weight saves as typed`() {
        assertEquals(50.0, Units.routineStepWeightLbToSave(50.0, "LB", 45.0))
        assertEquals(99.5, Units.routineStepWeightLbToSave(99.5, "LB", 45.0))
    }

    @Test
    fun `typing the shown kg value again keeps the saved lb`() {
        // 45 lb (about 20.41 kg) shows as 20.5 kg; 20.5 kg converts to 45.0 lb only by rounding.
        assertEquals(45.0, Units.routineStepWeightLbToSave(20.5, "KG", 45.0))
        // 50 lb shows as 22.5 kg, which would convert to 49.5 lb.
        assertEquals(49.5, Units.parseDisplayWeightToLb(22.5, "KG"))
        assertEquals(50.0, Units.routineStepWeightLbToSave(22.5, "KG", 50.0))
    }

    @Test
    fun `a new step converts its shown weight`() {
        assertEquals(44.0, Units.routineStepWeightLbToSave(20.0, "KG", null))
        assertEquals(45.0, Units.routineStepWeightLbToSave(45.0, "LB", null))
    }

    @Test
    fun `a converted weight stays within 5-200 lb`() {
        assertEquals(Units.MAX_WEIGHT_LB, Units.routineStepWeightLbToSave(100.0, "KG", null))
        assertEquals(Units.MIN_WEIGHT_LB, Units.routineStepWeightLbToSave(2.0, "KG", null))
    }
}
