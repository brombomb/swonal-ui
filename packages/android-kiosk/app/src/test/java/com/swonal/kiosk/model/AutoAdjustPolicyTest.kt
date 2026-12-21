package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Auto-Adjust Weights rules in [ExerciseSettingsPolicy]: what an AUTO routine step loads and saves. */
class AutoAdjustPolicyTest {

    private val bench = Exercise(id = "bench", name = "Bench Press", muscleGroup = "Chest", accessory = "BAR")

    private fun step(weightLb: Double = 60.0, auto: Boolean = false, targetReps: Int = 10, mode: String = "standard", pct: Int = 0) =
        RoutineStep(
            blockIndex = 0, blockType = "STRAIGHT_SET", itemIndex = 0, exerciseId = bench.id,
            setNumber = 1, totalSetsInItem = 3, targetReps = targetReps, targetWeightLb = weightLb,
            mode = mode, modifierPct = pct, restSeconds = 60, autoWeight = auto
        )

    private fun pref(weightLb: Double, scope: String) = ExercisePref(
        userId = "u1", exerciseId = bench.id, weightLb = weightLb, mode = "chains", modifierPct = 25,
        accessory = "BAR", scope = scope
    )

    private fun routinePref(weightLb: Double, reps: Int = 10) = pref(weightLb, ExercisePref.routineScope(reps))

    private fun weight(step: RoutineStep, pref: ExercisePref?, on: Boolean, prMax: Double? = null, pr1Rm: Double? = null) =
        ExerciseSettingsPolicy.routineStepWeightLb(step, pref, on, prMax, pr1Rm)

    private fun afterSet(
        weightLb: Double,
        reps: Int,
        target: Int = 10,
        mode: String = "standard",
        pct: Int = 0,
        unit: String = "LB",
        cutout: Boolean = false,
        stepMode: String? = null,
        stepPct: Int? = null,
        maxLb: Double = Units.MAX_WEIGHT_LB
    ) = ExerciseSettingsPolicy.autoStepAfterSet(
        "u1", bench.id, weightLb, mode, pct, "BAR", reps, target, unit,
        safetyCutout = cutout, stepMode = stepMode, stepModifierPct = stepPct, maxLb = maxLb
    )

    private fun msg(change: WeightChange?, unit: String = "LB", sameNext: Boolean = true, lifter: String? = null) =
        change?.let { ExerciseSettingsPolicy.changeMessage(it, unit, bench.name, sameNext, lifter) }

    // --- Loading a routine step ---

    @Test
    fun `a fixed step always loads its typed weight, whatever is remembered or the lifter's best`() {
        val fixed = step(weightLb = 45.0)
        listOf(true, false).forEach { on ->
            assertEquals(45.0, weight(fixed, null, on, prMax = 100.0))
            assertEquals(45.0, weight(fixed, routinePref(42.0), on, prMax = 100.0))
        }
    }

    @Test
    fun `first time on an AUTO step depends on the lifter's auto-adjust setting`() {
        val auto = step(weightLb = 45.0, auto = true)
        assertEquals(AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB, weight(auto, null, on = true))
        assertEquals(85.0, weight(auto, null, on = true, prMax = 100.0))
        // Auto-Adjust OFF: the routine's stored weight, not 85% of their best
        assertEquals(45.0, weight(auto, null, on = false, prMax = 100.0))
    }

    @Test
    fun `an AUTO step with auto-adjust ON uses the remembered weight at that rep goal only`() {
        val auto = step(weightLb = 60.0, auto = true)
        assertEquals(42.0, weight(auto, routinePref(42.0), on = true, prMax = 100.0)) // never adjusted twice
        // Another rep goal starts fresh; Free Lift memory is never a routine weight
        assertEquals(AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB, weight(auto, routinePref(110.0, reps = 5), on = true))
        assertEquals(AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB, weight(auto, pref(150.0, ExercisePref.SCOPE_FREE_LIFT), on = true))
        // Auto-Adjust OFF: the routine's own weight
        assertEquals(60.0, weight(auto, routinePref(80.0), on = false))
    }

    // --- After an AUTO set ---

    @Test
    fun `missing or beating the goal saves the adjusted weight at the step's rep goal`() {
        val down = afterSet(50.0, reps = 8)
        assertEquals(45.0, down.pref.weightLb)
        assertEquals(8, down.pref.lastReps)
        assertEquals(10, down.pref.lastTargetReps)
        assertEquals(ExercisePref.routineScope(10), down.pref.scope)
        assertEquals(WeightChange.Adjusted(45.0, -10, -2), down.change)
        assertEquals("Next set: 45 lb (↓10%, missed rep goal by 2 reps)", msg(down.change))

        val up = afterSet(50.0, reps = 11)
        assertEquals(52.0, up.pref.weightLb)
        assertEquals("Next set: 52 lb (↑5%, beat rep goal by 1 rep)", msg(up.change))
    }

    @Test
    fun `hitting the goal saves the weight as used, with the set's mode and attachment`() {
        val o = afterSet(50.0, reps = 10, mode = "eccentric", pct = 20)
        assertEquals(50.0, o.pref.weightLb)
        assertNull(o.change)
        assertEquals("eccentric", o.pref.mode)
        assertEquals(20, o.pref.modifierPct)
        assertEquals("BAR", o.pref.accessory)
    }

    @Test
    fun `a rest-pause re-release recomputes from the lifted weight and total reps`() {
        assertEquals(45.0, afterSet(50.0, reps = 8).pref.weightLb)
        val resumed = afterSet(50.0, reps = 10)
        assertEquals(50.0, resumed.pref.weightLb)
        assertNull(resumed.change)
    }

    @Test
    fun `a safety cutout is remembered but never adjusts the weight`() {
        val o = afterSet(50.0, reps = 4, cutout = true)
        assertEquals(50.0, o.pref.weightLb)
        assertEquals(4, o.pref.lastReps)
        assertNull(o.change)
    }

    @Test
    fun `maximum and minimum weight give feedback instead of a fake change`() {
        val max = afterSet(200.0, reps = 12)
        assertEquals(200.0, max.pref.weightLb)
        assertEquals("Maximum weight reached (200 lb)", msg(max.change))
        val min = afterSet(5.0, reps = 6)
        assertEquals(5.0, min.pref.weightLb)
        assertEquals("Minimum weight reached (5 lb)", msg(min.change))
    }

    @Test
    fun `a load-adding mode doesn't cap the next base, its extra is trimmed when it loads`() {
        // Tonal's own rule (DECISIONS section 14): the base keeps progressing; the mode's % is trimmed at the send.
        val up = afterSet(160.0, reps = 12, mode = "chains", pct = 25)
        assertEquals(176.0, up.pref.weightLb)
        val partial = afterSet(190.0, reps = 12, mode = "chains", pct = 25)
        assertEquals(200.0, partial.pref.weightLb)
    }

    @Test
    fun `the next set never names more than the machine's per-cable top`() {
        // A Tonal 1 (100 lb per cable): 12 reps at 100 against a goal of 10 is at the top, not "Next set: 110 lb"
        val atTop = afterSet(100.0, reps = 12, maxLb = 100.0)
        assertEquals(100.0, atTop.pref.weightLb)
        assertEquals("Maximum weight reached (100 lb)", msg(atTop.change))
        // 95 + 10%: the next set is the 100 it sends (the % names the step Auto-Adjust took)
        val partial = afterSet(95.0, reps = 12, maxLb = 100.0)
        assertEquals(100.0, partial.pref.weightLb)
        assertEquals("Next set: 100 lb (↑10%, beat rep goal by 2 reps)", msg(partial.change))
        // Kevin's own 60 lb cap
        assertEquals("Maximum weight reached (60 lb)", msg(afterSet(60.0, reps = 12, maxLb = 60.0).change))
    }

    @Test
    fun `neither the set's mode nor the routine step's caps the next base`() {
        val up = afterSet(100.0, reps = 12, mode = "chains", pct = 100, stepMode = "chains", stepPct = 25)
        assertEquals(110.0, up.pref.weightLb)
        val stepChains100 = afterSet(100.0, reps = 12, mode = "chains", pct = 25, stepMode = "chains", stepPct = 100)
        assertEquals(110.0, stepChains100.pref.weightLb)
        // Lifted in standard on a chains +100% step: still the base that progresses
        val above = afterSet(120.0, reps = 12, stepMode = "chains", stepPct = 100)
        assertEquals(132.0, above.pref.weightLb)
    }

    @Test
    fun `kg lifters see kg in messages`() {
        val o = afterSet(20.0 / Units.LB_TO_KG, reps = 11, unit = "KG")
        assertEquals(21.0, Units.lbToKg(o.pref.weightLb))
        assertEquals("Next set: 21 kg (↑5%, beat rep goal by 1 rep)", msg(o.change, unit = "KG"))
    }

    // --- Messages ---

    @Test
    fun `message names the exercise when the next set doesn't load it, and the lifter when someone else is next`() {
        val change = afterSet(50.0, reps = 9).change
        assertEquals("Bench Press next time: 47 lb (↓5%, missed rep goal by 1 rep)", msg(change, sameNext = false))
        assertEquals("Bench Press: maximum weight reached (200 lb)", msg(afterSet(200.0, 12).change, sameNext = false))
        assertEquals("Bench Press: minimum weight reached (5 lb)", msg(afterSet(5.0, 6).change, sameNext = false))
        assertEquals("Alex: Bench Press next time: 47 lb (↓5%, missed rep goal by 1 rep)", msg(change, sameNext = false, lifter = "Alex"))
    }

    private fun nextLoads(
        next: RoutineStep?,
        liftedMode: String? = "standard",
        liftedPct: Int? = 0,
        sameLifterNext: Boolean = true,
        reps: Int? = 10
    ) = ExerciseSettingsPolicy.nextSetLoadsSavedWeight(next, bench.id, reps, liftedMode, liftedPct, sameLifterNext)

    @Test
    fun `next set says the saved weight only when the same lifter's next AUTO step loads it as saved`() {
        val nextAuto = step(auto = true)
        assertTrue(nextLoads(nextAuto))
        assertFalse(nextLoads(nextAuto, sameLifterNext = false))
        assertFalse(nextLoads(step(auto = false)))
        assertFalse(nextLoads(step(auto = true, targetReps = 8)))
        assertFalse(nextLoads(step(auto = true).copy(exerciseId = "row")))
        assertFalse(nextLoads(null))
        assertFalse(nextLoads(step(auto = true, mode = "chains", pct = 100)))
        assertFalse(nextLoads(step(auto = true, mode = "chains", pct = 50), liftedMode = "chains", liftedPct = 100))
        assertTrue(nextLoads(step(auto = true, mode = "chains", pct = 100), liftedMode = "CHAINS", liftedPct = 100))
        assertFalse(nextLoads(nextAuto, liftedMode = null))
    }
}
