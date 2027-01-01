package com.swonal.kiosk.model

import java.util.Locale

/**
 * What the workout screen says about how a move's two sides are worked. Display only: nothing here
 * changes steps, weights or logging.
 *
 * - alternating: one side, then the other, rep by rep, in one set. The rep target counts both sides
 *   (Tonal's own convention, and the rep counter counts every rep): an even target also shows the
 *   per-side half, "Target 12 reps (6 per side)"; an odd one says "Target 13 reps total".
 * - one-side: all reps on one side. A routine runs each set of a one-side move as two per-side
 *   steps (Side 1, then Side 2, [Units.flattenTemplateBlocks]), and their set line names the side:
 *   "Set 1 of 2 • Side 1 of 2 • Target 10 reps" ([PerSide.setLine]). An item with `perSide: false`
 *   runs one step per set, which is ONE side: the board count is compared to the target and logged
 *   once. That line says so, "Target 10 reps · one side", so nobody does 10 left + 10 right in one
 *   step (the count would reach 10 halfway, cues and Auto-Complete would fire mid-set, and 20 reps
 *   would be logged against 10).
 * - together: nothing extra.
 *
 * The Up next card puts the sides word in its heading ("UP NEXT · ONE SIDE") rather than after the
 * reps: its one-line meta ("HANDLES • H3-6 R4-5 A3 • 10 reps") is cut off at the end on the Tonal's
 * screen, and the sides wording was the part that got cut.
 *
 * Same rules as server-app's client `utils/sidesLabel.ts`.
 */
object SidesLabel {
    const val ALTERNATING_TAG = "ALTERNATING"
    const val ONE_SIDE_TAG = "ONE SIDE AT A TIME"

    /** The exercise's effective sides (a row with none stored follows [Exercise.unilateral]); null = no exercise. */
    fun sidesOf(ex: Exercise?): String? = ex?.let { ExerciseFields.effectiveSides(it.sides, it.unilateral) }

    /** The tag shown by the exercise name, or null when there is nothing to say (together, or no exercise). */
    fun tag(sides: String?): String? = when (sides) {
        ExerciseFields.SIDES_ALTERNATING -> ALTERNATING_TAG
        ExerciseFields.SIDES_ONE_SIDE -> ONE_SIDE_TAG
        else -> null
    }

    /** "Left side" / "Right side" for a library program row's side ([RoutineStep.programSide]); null = none. */
    fun programName(programSide: String?): String? = when (programSide) {
        "left" -> "Left side"
        "right" -> "Right side"
        else -> null
    }

    /** The header tag of a program step made from a left or right row. */
    fun programTag(programSide: String?): String? = programName(programSide)?.uppercase(Locale.US)

    /**
     * Text added after "N reps": " (6 per side)" for an even alternating target, " total" for an odd one,
     * " · one side" for one-side.
     */
    fun repsSuffix(targetReps: Int, sides: String?): String = when {
        targetReps <= 0 -> ""
        sides == ExerciseFields.SIDES_ALTERNATING && targetReps % 2 == 0 -> " (${targetReps / 2} per side)"
        sides == ExerciseFields.SIDES_ALTERNATING -> " total"
        sides == ExerciseFields.SIDES_ONE_SIDE -> " · one side"
        else -> ""
    }

    /** "N reps" plus the sides suffix (the set line). */
    fun repsText(targetReps: Int, sides: String?): String = "$targetReps reps${repsSuffix(targetReps, sides)}"

    /**
     * The Up next card's heading: "UP NEXT", plus the sides word for an alternating or one-side move. A
     * per-side step names its [side] there ("UP NEXT · SIDE 2"), where nothing is cut off; so does a program
     * step from a left or right row ("UP NEXT · LEFT SIDE").
     */
    fun upNextLabel(sides: String?, side: Int? = null, programSide: String? = null): String = if (side != null) "UP NEXT · SIDE $side"
    else programTag(programSide)?.let { "UP NEXT · $it" } ?: when (sides) {
        ExerciseFields.SIDES_ALTERNATING -> "UP NEXT · ALTERNATING"
        ExerciseFields.SIDES_ONE_SIDE -> "UP NEXT · ONE SIDE"
        else -> "UP NEXT"
    }

    /**
     * The Up next card's one line when the lifter set it to Compact (no heading, no meta): "Next: Bench Press",
     * with the sides word ahead of the name ("Next · one side: Pallof Press"), which is cut off first; a per-side step names its [side].
     */
    fun compactUpNextTitle(name: String, sides: String?, side: Int? = null, programSide: String? = null): String = if (side != null) "Next · side $side: $name"
    else programName(programSide)?.let { "Next · ${it.lowercase(Locale.US)}: $name" } ?: when (sides) {
        ExerciseFields.SIDES_ALTERNATING -> "Next · alternating: $name"
        ExerciseFields.SIDES_ONE_SIDE -> "Next · one side: $name"
        else -> "Next: $name"
    }

    /**
     * The routine set line under the exercise name. A per-side step (its [RoutineStep.side] set) names
     * its side instead ([PerSide.setLine]): its target is already per side. So is a left or right program row's.
     */
    fun setLine(step: RoutineStep, sides: String?): String {
        val rowSide = programName(step.programSide)
        val line = if (step.side != null) PerSide.setLine(step) else {
            val target = when {
                step.targetSeconds != null -> step.targetLabel()
                rowSide != null -> "${step.targetReps} reps"
                else -> repsText(step.targetReps, sides)
            }
            "Set ${step.setNumber} of ${step.totalSetsInItem}${rowSide?.let { " • $it" }.orEmpty()} • Target $target"
        }
        return line + step.note?.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
    }
}
