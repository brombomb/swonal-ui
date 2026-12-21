package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * [OffTonal.dialTarget] and [OffTonal.motorLine]: what the load dial shows on a move done off the Tonal with the
 * weight off. The big number is the move's target (the weight to pick up, or the rep goal), never the motor's load;
 * the motor's real state is the small line.
 */
class OffTonalDialTest {

    private val curl = Exercise(id = "curl", name = "Dumbbell Curl", muscleGroup = "Arms", place = ExerciseFields.PLACE_OFF_TONAL)
    private val pushUp = Exercise(
        id = "push-up",
        name = "Push-Up",
        muscleGroup = "Chest",
        accessory = Accessories.BODYWEIGHT,
        place = ExerciseFields.PLACE_OFF_TONAL
    )
    private val bench = Exercise(id = "bench", name = "Bench Press", muscleGroup = "Chest")

    private fun step(exerciseId: String, weightLb: Double, reps: Int = 10, auto: Boolean = false) = RoutineStep(
        blockIndex = 0,
        blockType = "straight",
        itemIndex = 0,
        exerciseId = exerciseId,
        setNumber = 1,
        totalSetsInItem = 1,
        targetReps = reps,
        targetWeightLb = weightLb,
        mode = "chains+burnout",
        modifierPct = 40,
        restSeconds = 60,
        autoWeight = auto
    )

    @Test
    fun `a move on the Tonal keeps the usual dial`() {
        assertNull(OffTonal.dialTarget(bench, step("bench", 15.0), Accessories.HANDLES, "LB", autoAdjust = false))
        assertNull(OffTonal.dialTarget(null, null, null, "LB", autoAdjust = false))
    }

    @Test
    fun `a weighted off-Tonal step shows the weight to pick up, in the lifter's unit`() {
        assertEquals(OffTonal.DialTarget("25", "TARGET LB"), OffTonal.dialTarget(curl, step("curl", 25.0), Accessories.HANDLES, "LB", autoAdjust = false))
        assertEquals(
            OffTonal.DialTarget(Units.formatCompactWeight(25.0, "KG"), "TARGET KG"),
            OffTonal.dialTarget(curl, step("curl", 25.0), Accessories.HANDLES, "KG", autoAdjust = false)
        )
        // Never the step's combined mode or %: the dial shows a weight, the mode never reaches the motor.
        assertEquals("TARGET LB", OffTonal.dialTarget(curl, step("curl", 22.5), Accessories.HANDLES, "LB", autoAdjust = false)?.label)
        assertEquals("22.5", OffTonal.dialTarget(curl, step("curl", 22.5), Accessories.HANDLES, "LB", autoAdjust = false)?.value)
    }

    @Test
    fun `a Bodyweight off-Tonal step shows its rep goal, never a weight`() {
        // Build 17: a Push-Up step carrying 5 lb read "TARGET 5 LB"; a weight means nothing there.
        assertEquals(OffTonal.DialTarget("10", "TARGET REPS"), OffTonal.dialTarget(pushUp, step("push-up", 5.0), Accessories.BODYWEIGHT, "LB", autoAdjust = false))
        assertEquals(OffTonal.DialTarget("12", "TARGET REPS"), OffTonal.dialTarget(pushUp, step("push-up", 0.0, reps = 12), "bodyweight", "KG", autoAdjust = false))
    }

    @Test
    fun `an off-Tonal step with no weight shows its rep goal`() {
        assertEquals(OffTonal.DialTarget("8", "TARGET REPS"), OffTonal.dialTarget(curl, step("curl", 0.0, reps = 8), Accessories.HANDLES, "LB", autoAdjust = false))
    }

    @Test
    fun `an AUTO step's stored weight is only a placeholder while Auto-Adjust is on`() {
        val auto = step("curl", AutoAdjust.FIXED_DEFAULT_WEIGHT_LB, reps = 12, auto = true)
        assertEquals(OffTonal.DialTarget("12", "TARGET REPS"), OffTonal.dialTarget(curl, auto, Accessories.HANDLES, "LB", autoAdjust = true))
        // Auto-Adjust off: an AUTO item loads (on the Tonal) and asks for its stored weight, as a fixed step does.
        assertEquals(OffTonal.DialTarget("45", "TARGET LB"), OffTonal.dialTarget(curl, auto, Accessories.HANDLES, "LB", autoAdjust = false))
        // The lifter's setting not read yet (just after a switch): the rep goal, never the placeholder as a weight.
        assertEquals(OffTonal.DialTarget("12", "TARGET REPS"), OffTonal.dialTarget(curl, auto, Accessories.HANDLES, "LB", autoAdjust = null))
        // The card's prefill reads the same rule; a setting not known yet counts as on.
        assertNull(OffTonal.stepWeightToPickUp(auto, autoAdjust = true))
        assertNull(OffTonal.stepWeightToPickUp(auto, autoAdjust = null))
        assertEquals(45.0, OffTonal.stepWeightToPickUp(auto, autoAdjust = false))
        assertEquals(25.0, OffTonal.stepWeightToPickUp(step("curl", 25.0), autoAdjust = true))
        assertNull(OffTonal.stepWeightToPickUp(step("curl", 0.0), autoAdjust = false))
    }

    @Test
    fun `with no target (a Free Lift, a step without weight or reps) the dial asks for a log when done`() {
        val none = OffTonal.DialTarget(OffTonal.NO_TARGET, "LOG WHEN DONE")
        assertEquals(none, OffTonal.dialTarget(curl, null, Accessories.HANDLES, "LB", autoAdjust = false))
        assertEquals(none, OffTonal.dialTarget(pushUp, step("push-up", 5.0, reps = 0), Accessories.BODYWEIGHT, "LB", autoAdjust = false))
        // A step for another exercise isn't this move's target.
        assertEquals(none, OffTonal.dialTarget(curl, step("bench", 15.0), Accessories.HANDLES, "LB", autoAdjust = false))
    }

    @Test
    fun `the motor line says what the motor really has per cable, in the lifter's unit`() {
        assertEquals("MOTOR 5 LB PER SIDE · WEIGHT OFF", OffTonal.motorLine(5.0, "LB"))
        assertEquals("MOTOR ${Units.formatDialWeightString(5.0, "KG", exact = false)} KG PER SIDE · WEIGHT OFF", OffTonal.motorLine(5.0, "KG"))
        // A load that raced onto the motor before the kiosk put the lowest weight back reads as what it is.
        assertEquals("MOTOR 25 LB PER SIDE · WEIGHT OFF", OffTonal.motorLine(25.0, "LB"))
    }
}
