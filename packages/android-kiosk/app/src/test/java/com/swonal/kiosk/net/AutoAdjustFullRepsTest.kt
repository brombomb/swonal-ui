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
}
