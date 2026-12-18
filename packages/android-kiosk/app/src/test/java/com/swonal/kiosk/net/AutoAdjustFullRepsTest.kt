package com.swonal.kiosk.net

import com.swonal.kiosk.model.WeightChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Auto-Adjust counts only a lift's full-weight reps ([RememberedLift.adjustReps]) toward the rep goal. */
class AutoAdjustFullRepsTest {

    private fun lift(reps: Int, adjustReps: Int?, target: Int = 8) = RememberedLift(
        "alex", "bench", target, 50.0, "burnout", 0, "BAR", reps, 1L, true,
        autoStep = true, stepMode = "burnout", stepModifierPct = 0, unit = "LB", adjustReps = adjustReps
    )

    @Test
    fun `goal 8 with 8 full reps and 20 Burnout reps keeps the weight`() {
        val o = lift(reps = 28, adjustReps = 8).autoStepOutcome()!!
        assertNull(o.change)
        assertEquals(50.0, o.pref.weightLb)
        assertEquals(8, o.pref.lastReps)
    }

    @Test
    fun `goal 8 with 10 full reps and 5 Burnout reps adds what beating the goal by 2 gives`() {
        val o = lift(reps = 15, adjustReps = 10).autoStepOutcome()!!
        assertEquals(WeightChange.Adjusted(55.0, 10, 2), o.change)
        assertEquals(55.0, o.pref.weightLb)
    }

    @Test
    fun `without a measured split every rep counts, as before`() {
        // 28 reps on goal 8: +10%, today's rule
        assertEquals(WeightChange.Adjusted(55.0, 10, 20), lift(reps = 28, adjustReps = null).autoStepOutcome()!!.change)
    }

    @Test
    fun `full reps never count above the reps, so the next weight is never heavier than today's rule`() {
        for (reps in 0..20) {
            for (adjust in listOf(-3, 0, 4, 8, 9, 10, 20, 40)) {
                val split = lift(reps = reps, adjustReps = adjust).autoStepOutcome()!!.pref.weightLb
                val today = lift(reps = reps, adjustReps = null).autoStepOutcome()!!.pref.weightLb
                assertTrue(split <= today, "reps=$reps adjust=$adjust: $split > $today")
            }
        }
        assertEquals(8, lift(reps = 8, adjustReps = 40).autoStepOutcome()!!.pref.lastReps)
        assertEquals(0, lift(reps = 8, adjustReps = -3).autoStepOutcome()!!.pref.lastReps)
    }

    // An AUTO chains step at 100% (its ceiling is 100 lb) lifted at 150 lb after the dial went to Burnout
    private fun chainsStepLift(reps: Int, adjustReps: Int?, weightLb: Double = 150.0) = RememberedLift(
        "alex", "bench", 8, weightLb, "burnout", 0, "BAR", reps, 1L, true,
        autoStep = true, stepMode = "chains", stepModifierPct = 100, unit = "LB", adjustReps = adjustReps
    )

    @Test
    fun `a goal met by full reps alone still saves no more than counting every rep, at the step's ceiling`() {
        // Every rep counting (today's rule): 9 on goal 8 is +5%, capped at the chains step's 100 lb
        assertEquals(100.0, chainsStepLift(reps = 9, adjustReps = null).autoStepOutcome()!!.pref.weightLb)
        // 8 full + 1 Burnout rep: the goal is met exactly, but the next weight is still never above 100 lb
        val o = chainsStepLift(reps = 9, adjustReps = 8).autoStepOutcome()!!
        assertEquals(100.0, o.pref.weightLb)
        assertEquals(WeightChange.AtMaximum(100.0), o.change)
        assertEquals(8, o.pref.lastReps)
        for (weight in listOf(60.0, 100.0, 120.0, 150.0, 200.0)) {
            for (reps in 0..14) {
                for (adjust in listOf(0, 4, 7, 8, 9, 12)) {
                    val split = chainsStepLift(reps, adjust, weight).autoStepOutcome()!!.pref.weightLb
                    val today = chainsStepLift(reps, null, weight).autoStepOutcome()!!.pref.weightLb
                    assertTrue(split <= today, "weight=$weight reps=$reps adjust=$adjust: $split > $today")
                }
            }
        }
    }
}
