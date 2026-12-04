package com.swonal.kiosk.net

import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.WeightChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** Auto-Adjust Weights in the remembered lift ([RememberedLift]) and the in-memory cache ([RememberedSettingsCache]). */
class AutoAdjustMemoryTest {

    private fun lift(
        weightLb: Double = 50.0,
        reps: Int = 8,
        target: Int? = 10,
        liftId: Long = 1L,
        logged: Boolean = false,
        autoStep: Boolean = true,
        cutout: Boolean = false
    ) = RememberedLift(
        "alex", "bench", target, weightLb, "standard", 0, "BAR", reps, liftId, logged,
        autoStep = autoStep, stepMode = "standard", stepModifierPct = 0, unit = "LB", safetyCutout = cutout
    )

    @Test
    fun `an AUTO lift saves its adjusted weight at its rep goal, a fixed or Free Lift one doesn't`() {
        val o = lift().autoStepOutcome()!!
        assertEquals(45.0, o.pref.weightLb)
        assertEquals(ExercisePref.routineScope(10), o.pref.scope)
        assertEquals(WeightChange.Adjusted(45.0, -10, -2), o.change)
        assertNull(lift(autoStep = false).autoStepOutcome())
        assertNull(lift(target = null).autoStepOutcome())
        // A routine lift still saves no Free Lift row
        assertNull(lift().freeLiftPref())
    }

    @Test
    fun `a cutout lift is saved unadjusted`() {
        val o = lift(cutout = true).autoStepOutcome()!!
        assertEquals(50.0, o.pref.weightLb)
        assertNull(o.change)
    }

    @Test
    fun `the cache holds the AUTO weight per rep goal, newest lift first, logged over raw`() {
        val c = RememberedSettingsCache()
        c.note(lift(reps = 8, liftId = 1L))
        assertEquals(45.0, c.routineAuto("alex", "bench", 10)?.weightLb)
        assertNull(c.routineAuto("alex", "bench", 8))
        // The logged reps of the same lift win over the raw release
        c.note(lift(reps = 10, liftId = 1L, logged = true))
        assertEquals(50.0, c.routineAuto("alex", "bench", 10)?.weightLb)
        c.note(lift(reps = 6, liftId = 1L))
        assertEquals(50.0, c.routineAuto("alex", "bench", 10)?.weightLb)
        // An older lift never replaces a newer one
        c.note(lift(weightLb = 60.0, reps = 11, liftId = 2L))
        c.note(lift(weightLb = 30.0, reps = 10, liftId = 1L, logged = true))
        assertEquals(63.0, c.routineAuto("alex", "bench", 10)?.weightLb)
        // A fixed step notes no AUTO weight
        c.note(lift(weightLb = 90.0, reps = 10, liftId = 3L, autoStep = false))
        assertEquals(63.0, c.routineAuto("alex", "bench", 10)?.weightLb)
    }

    @Test
    fun `a reload reads the AUTO rows but keeps a note made after its read`() {
        val c = RememberedSettingsCache()
        val rows = listOf(
            ExercisePref("alex", "bench", weightLb = 70.0, scope = ExercisePref.routineScope(10)),
            ExercisePref("alex", "bench", weightLb = 90.0, scope = ExercisePref.routineScope(5)),
            ExercisePref("alex", "bench", weightLb = 120.0, scope = ExercisePref.SCOPE_FREE_LIFT)
        )
        c.reload(rows, c.version())
        assertEquals(70.0, c.routineAuto("alex", "bench", 10)?.weightLb)
        assertEquals(90.0, c.routineAuto("alex", "bench", 5)?.weightLb)
        val before = c.version()
        c.note(lift(reps = 10, liftId = 5L))
        c.reload(rows, before)
        assertEquals(50.0, c.routineAuto("alex", "bench", 10)?.weightLb)
        assertEquals(90.0, c.routineAuto("alex", "bench", 5)?.weightLb)
    }
}
