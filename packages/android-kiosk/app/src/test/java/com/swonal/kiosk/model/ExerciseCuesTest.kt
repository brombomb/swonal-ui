package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ExerciseCuesTest {

    private val row = Exercise(id = "row", name = "Seated Cable Row", muscleGroup = "Back", notes = "Squeeze your shoulder blades")
    private val curl = Exercise(id = "curl", name = "Bicep Curl", muscleGroup = "Arms", notes = "Pin your elbows.")

    private fun step(exerciseId: String, set: Int, note: String? = null, block: Int = 0) = RoutineStep(
        blockIndex = block, blockType = "STRAIGHT_SET", itemIndex = 0, exerciseId = exerciseId, setNumber = set,
        totalSetsInItem = 2, targetReps = 10, targetWeightLb = 20.0, mode = "standard", modifierPct = 0,
        restSeconds = 60, note = note
    )

    @Test
    fun `each exercise is read once, on its first set`() {
        val cues = ExerciseCues()
        val run = listOf(step("row", 1), step("curl", 1), step("row", 2), step("curl", 2))
        assertEquals("Seated Cable Row. Squeeze your shoulder blades.", cues.take(run, 0, "a", row))
        assertNull(cues.take(run, 0, "a", row), "a redraw doesn't repeat it")
        assertEquals("Bicep Curl. Pin your elbows.", cues.take(run, 1, "a", curl))
        assertNull(cues.take(run, 2, "a", row))
        assertNull(cues.take(run, 3, "a", curl))
        assertNull(cues.take(run, 0, "a", row), "going back doesn't repeat it")
    }

    @Test
    fun `the other side and a later block of the same move are not read again`() {
        val cues = ExerciseCues()
        val run = listOf(step("row", 1), step("row", 1, block = 1))
        assertNotNull(cues.take(run, 0, "a", row))
        assertNull(cues.take(run, 1, "a", row))
    }

    @Test
    fun `the plan's note replaces the exercise's own, and a new note is read`() {
        val cues = ExerciseCues()
        val run = listOf(step("row", 1, note = "Easy warm-up."), step("row", 1, note = "Now go heavy.", block = 1))
        assertEquals("Seated Cable Row. Easy warm-up.", cues.take(run, 0, "a", row))
        assertEquals("Seated Cable Row. Now go heavy.", cues.take(run, 1, "a", row))
        assertEquals("Seated Cable Row. Squeeze your shoulder blades.", ExerciseCues.textFor(step("row", 1, note = "  "), row))
    }

    @Test
    fun `a new run and another lifter hear it again`() {
        val cues = ExerciseCues()
        val run = listOf(step("row", 1))
        assertNotNull(cues.take(run, 0, "a", row))
        assertNotNull(cues.take(run, 0, "b", row))
        assertNotNull(cues.take(listOf(step("row", 1)), 0, "a", row))
    }

    @Test
    fun `nothing is read without a cue, a step, or while the exercise shown is still the previous one`() {
        val cues = ExerciseCues()
        val run = listOf(step("row", 1))
        assertNull(cues.take(run, 0, "a", row.copy(notes = null)))
        assertNull(cues.take(run, 0, "a", curl))
        assertNull(cues.take(run, 3, "a", row))
        assertNull(cues.take(emptyList(), 0, "a", row))
        assertNotNull(cues.take(run, 0, "a", row), "none of those used it up")
    }

    @Test
    fun `a numbered list is read as sentences`() {
        val raw = "How to do it:\r\n\r\n1. Set the arms high and face the Swonal.\n2) Hold the bar **underhand**\n- 10 slow reps"
        assertEquals(
            "How to do it: Set the arms high and face the Swonal. Hold the bar underhand. 10 slow reps.",
            ExerciseCues.spoken(raw)
        )
        assertNull(ExerciseCues.spoken(" \n "))
    }
}
