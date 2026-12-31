package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutineCuesTest {

    private val exercises = listOf(
        Exercise(id = "abd", name = "Hip Abduction", muscleGroup = "Legs", accessory = "ANKLE_STRAPS", unilateral = true, sides = "one-side"),
        Exercise(id = "squat", name = "Goblet Squat", muscleGroup = "Legs"),
        Exercise(id = "row", name = "Seated Cable Row", muscleGroup = "Back"),
        Exercise(id = "pull", name = "Face Pull", muscleGroup = "Back", accessory = "ROPE"),
        Exercise(id = "plank", name = "Plank", muscleGroup = "Core", accessory = "BODYWEIGHT")
    ).associateBy { it.id }

    private fun item(id: String, sets: Int) = WorkoutBlockItem(exerciseId = id, sets = sets)
    private fun steps(vararg blocks: WorkoutBlock) = Units.flattenTemplateBlocks(blocks.toList())
    private fun text(steps: List<RoutineStep>, idx: Int = 0, restOn: Boolean = true) =
        RoutineCues.textsFor(steps, idx, restOn, { exercises[it] }, { e, _ -> e.accessory }).joinToString(" ").ifEmpty { null }

    private val warmup = WorkoutBlock("WARMUP", 15, listOf(item("abd", 1), item("abd", 1)))
    private val superset = WorkoutBlock("SUPERSET", 60, listOf(item("squat", 3), item("row", 3)))

    @Test
    fun `the first step tells the whole workout, then its block`() {
        val run = steps(warmup, superset, WorkoutBlock("STRAIGHT_SET", 45, listOf(item("pull", 2), item("plank", 1))))
        assertEquals(
            "This workout has 3 parts and 11 sets. You'll use the ankle straps, then the handles, then the rope. " +
                "Warm-up. 1 set of Hip Abduction on each side. Rest 15 seconds between sets.",
            text(run)
        )
        assertNull(text(run, 1), "the other side is the same block")
        assertEquals(
            "Superset, 3 rounds. Goblet Squat, then Seated Cable Row, and repeat. Rest 60 seconds between sets.",
            text(run, 2)
        )
        assertEquals("2 sets of Face Pull, then 1 set of Plank. Rest 45 seconds between sets.", text(run, 8))
    }

    @Test
    fun `a move done per side is one set with both sides, also at the routine's own start`() {
        val warm = WorkoutBlock("STRAIGHT_SET", 45, listOf(item("abd", 2)))
        val run = Units.flattenTemplateBlocks(listOf(warm, superset), Units.oneSideLookup(exercises.values.toList()))
        assertEquals(10, run.size)
        assertEquals(
            "This workout has 2 parts and 8 sets. You'll use the ankle straps, then the handles. " +
                "2 sets of Hip Abduction on each side. Rest 45 seconds between sets.",
            text(run)
        )
    }

    @Test
    fun `a superset that swaps attachments names each once`() {
        val swap = WorkoutBlock("SUPERSET", 60, listOf(item("pull", 3), item("row", 3)))
        assertEquals(
            "This workout has 2 parts and 12 sets. You'll use the rope, then the handles.",
            RoutineCues.intro(steps(swap, superset), { exercises[it] }, { e, _ -> e.accessory })
        )
    }

    @Test
    fun `sides, uneven rounds and a single round`() {
        val circuit = WorkoutBlock("CIRCUIT", 30, listOf(item("abd", 3), item("abd", 3), item("plank", 2)))
        assertEquals(
            "Circuit, 3 rounds. Hip Abduction, one side, then the other, then Plank, and repeat. Plank only for 2 rounds.",
            text(steps(circuit), restOn = false)
        )
        assertEquals(
            "Superset, 1 round. Goblet Squat, then Seated Cable Row.",
            text(steps(WorkoutBlock("SUPERSET", 0, listOf(item("squat", 1), item("row", 1)))))
        )
    }

    @Test
    fun `one set has no rest to announce, and an exercise it doesn't know means no format cue`() {
        assertEquals("1 set of Goblet Squat.", text(steps(WorkoutBlock("STRAIGHT_SET", 60, listOf(item("squat", 1))))))
        assertNull(text(steps(WorkoutBlock("STRAIGHT_SET", 60, listOf(item("gone", 3))))))
        assertNull(text(emptyList()))
    }

    @Test
    fun `each block is told once per lifter and run`() {
        val run = steps(warmup, superset)
        val cues = ExerciseCues()
        assertTrue(cues.takeFormat(run, 0, "a"))
        assertFalse(cues.takeFormat(run, 0, "a"))
        assertTrue(cues.takeFormat(run, 0, "b"))
        assertFalse(cues.takeFormat(run, 1, "a"))
        assertTrue(cues.takeFormat(run, 2, "a"))
        assertTrue(cues.takeFormat(steps(warmup, superset), 0, "a"), "a new run tells it again")
    }
}
