package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SidesLabelTest {

    private fun step(setNumber: Int = 1, totalSets: Int = 2, targetReps: Int = 12) = RoutineStep(
        blockIndex = 0,
        blockType = "SUPERSET",
        itemIndex = 0,
        exerciseId = "ex",
        setNumber = setNumber,
        totalSetsInItem = totalSets,
        targetReps = targetReps,
        targetWeightLb = 20.0,
        mode = "standard",
        modifierPct = 0,
        restSeconds = 60
    )

    private fun exercise(sides: String? = null, unilateral: Boolean = false): Exercise {
        val base = Exercise(id = "ex", name = "Move", muscleGroup = "Core", unilateral = unilateral)
        return if (sides == null) base else base.copy(sides = sides)
    }

    @Test
    fun `alternating and one-side moves get a tag, together moves none`() {
        assertEquals("ALTERNATING", SidesLabel.tag(ExerciseFields.SIDES_ALTERNATING))
        assertEquals("ONE SIDE AT A TIME", SidesLabel.tag(ExerciseFields.SIDES_ONE_SIDE))
        assertNull(SidesLabel.tag(ExerciseFields.SIDES_TOGETHER))
        assertNull(SidesLabel.tag(null))
        assertNull(SidesLabel.tag("sideways"))
    }

    @Test
    fun `an alternating target counts both sides, so an even one shows the per-side half`() {
        assertEquals(
            "Set 1 of 2 • Target 12 reps (6 per side)",
            SidesLabel.setLine(step(targetReps = 12), ExerciseFields.SIDES_ALTERNATING)
        )
        assertEquals(" (8 per side)", SidesLabel.repsSuffix(16, ExerciseFields.SIDES_ALTERNATING))
    }

    @Test
    fun `an odd alternating target says total`() {
        assertEquals("Set 2 of 3 • Target 13 reps total", SidesLabel.setLine(step(2, 3, 13), ExerciseFields.SIDES_ALTERNATING))
    }

    @Test
    fun `a one-side step is one side, so the line says one side, not per side`() {
        assertEquals(
            "Set 1 of 2 • Target 10 reps · one side",
            SidesLabel.setLine(step(targetReps = 10), ExerciseFields.SIDES_ONE_SIDE)
        )
        assertEquals(" · one side", SidesLabel.repsSuffix(9, ExerciseFields.SIDES_ONE_SIDE))
    }

    @Test
    fun `the reps text uses the same wording`() {
        assertEquals("12 reps (6 per side)", SidesLabel.repsText(12, ExerciseFields.SIDES_ALTERNATING))
        assertEquals("13 reps total", SidesLabel.repsText(13, ExerciseFields.SIDES_ALTERNATING))
        assertEquals("10 reps · one side", SidesLabel.repsText(10, ExerciseFields.SIDES_ONE_SIDE))
        assertEquals("10 reps", SidesLabel.repsText(10, ExerciseFields.SIDES_TOGETHER))
        assertEquals("10 reps", SidesLabel.repsText(10, null))
    }

    @Test
    fun `the Up next heading carries the sides word, so a cut-off meta line can't hide it`() {
        assertEquals("UP NEXT · ONE SIDE", SidesLabel.upNextLabel(ExerciseFields.SIDES_ONE_SIDE))
        // A per-side step names its side in the heading, not at the end of the line that gets cut off.
        assertEquals("UP NEXT · SIDE 2", SidesLabel.upNextLabel(ExerciseFields.SIDES_ONE_SIDE, 2))
        assertEquals("UP NEXT · ALTERNATING", SidesLabel.upNextLabel(ExerciseFields.SIDES_ALTERNATING))
        assertEquals("UP NEXT", SidesLabel.upNextLabel(ExerciseFields.SIDES_TOGETHER))
        assertEquals("UP NEXT", SidesLabel.upNextLabel(null))
        assertEquals("UP NEXT", SidesLabel.upNextLabel("sideways"))
    }

    @Test
    fun `a compact Up next line puts the sides word ahead of the name`() {
        assertEquals("Next · one side: Pallof Press", SidesLabel.compactUpNextTitle("Pallof Press", ExerciseFields.SIDES_ONE_SIDE))
        assertEquals("Next · alternating: Resisted Dead Bug", SidesLabel.compactUpNextTitle("Resisted Dead Bug", ExerciseFields.SIDES_ALTERNATING))
        assertEquals("Next: Bench Press", SidesLabel.compactUpNextTitle("Bench Press", ExerciseFields.SIDES_TOGETHER))
        assertEquals("Next: Bench Press", SidesLabel.compactUpNextTitle("Bench Press", null))
    }

    @Test
    fun `together moves and unknown values keep today's set line`() {
        val today = "Set 1 of 2 • Target 12 reps"
        assertEquals(today, SidesLabel.setLine(step(), ExerciseFields.SIDES_TOGETHER))
        assertEquals(today, SidesLabel.setLine(step(), null))
        assertEquals(today, SidesLabel.setLine(step(), "both"))
    }

    @Test
    fun `a per-side step names its side instead of the one-side suffix`() {
        val side1 = step(setNumber = 1, totalSets = 2, targetReps = 10).copy(side = 1)
        val side2 = side1.copy(side = 2)
        assertEquals("Set 1 of 2 • Side 1 of 2 • Target 10 reps", SidesLabel.setLine(side1, ExerciseFields.SIDES_ONE_SIDE))
        assertEquals("Set 1 of 2 • Side 2 of 2 • Target 10 reps", SidesLabel.setLine(side2, ExerciseFields.SIDES_ONE_SIDE))
        // A one-side move run one step per set (perSide: false) keeps "· one side".
        assertEquals("Set 1 of 2 • Target 10 reps · one side", SidesLabel.setLine(side1.copy(side = null), ExerciseFields.SIDES_ONE_SIDE))
    }

    @Test
    fun `a zero target gets no per-side text`() {
        assertEquals("", SidesLabel.repsSuffix(0, ExerciseFields.SIDES_ALTERNATING))
        assertEquals("", SidesLabel.repsSuffix(0, ExerciseFields.SIDES_ONE_SIDE))
    }

    @Test
    fun `an exercise with no stored sides follows its unilateral flag`() {
        assertEquals(ExerciseFields.SIDES_ONE_SIDE, SidesLabel.sidesOf(exercise(unilateral = true)))
        assertEquals(ExerciseFields.SIDES_TOGETHER, SidesLabel.sidesOf(exercise(unilateral = false)))
        assertEquals(ExerciseFields.SIDES_ALTERNATING, SidesLabel.sidesOf(exercise(ExerciseFields.SIDES_ALTERNATING, true)))
        // A value this version doesn't know falls back like a missing one.
        assertEquals(ExerciseFields.SIDES_ONE_SIDE, SidesLabel.sidesOf(exercise("sideways", true)))
        assertNull(SidesLabel.sidesOf(null))
    }

    @Test
    fun aProgramStepNamesItsRowSide() {
        val step = RoutineStep(
            blockIndex = 0, blockType = "STRAIGHT_SET", itemIndex = 0, exerciseId = "x", setNumber = 1,
            totalSetsInItem = 2, targetReps = 10, targetWeightLb = 20.0, mode = "standard", modifierPct = 0,
            restSeconds = 60, programSide = "left"
        )
        assertEquals("LEFT SIDE", SidesLabel.programTag(step.programSide))
        assertEquals(null, SidesLabel.programTag(null))
        assertEquals("Set 1 of 2 • Left side • Target 10 reps", SidesLabel.setLine(step, ExerciseFields.SIDES_ONE_SIDE))
        assertEquals("UP NEXT · RIGHT SIDE", SidesLabel.upNextLabel(ExerciseFields.SIDES_ONE_SIDE, null, "right"))
        assertEquals("Next · right side: Row", SidesLabel.compactUpNextTitle("Row", ExerciseFields.SIDES_ONE_SIDE, null, "right"))
        // A step split into sides says which of the two it is.
        assertEquals("UP NEXT · SIDE 2", SidesLabel.upNextLabel(null, 2, "left"))
    }
}
