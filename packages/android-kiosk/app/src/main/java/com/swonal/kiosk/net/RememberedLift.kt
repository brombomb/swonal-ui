package com.swonal.kiosk.net

import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.ExerciseSettingsPolicy
import com.swonal.kiosk.model.SetOutcome
import com.swonal.kiosk.model.Units

/**
 * One lift to remember for a lifter on an exercise: what was on the motor, the reps, and which lift it was.
 *
 * Built under the repository's telemetry lock, at the release (the raw save: the counted reps) or at the
 * set's log (the logged save: the logged reps), and then saved in that order ([ReleaseSaveQueue]).
 *
 * @param routineTargetReps the routine step's rep goal when the lift was a routine step, null in Free Lift.
 *   A routine lift remembers only its attachment: fixed routine steps load their own prescription.
 * @param accessory the attachment the kiosk had on the motor for the exercise (the lifter's own pick for it,
 *   else the one it resolves to), never the frame's reported field, which reads HANDLES by default.
 * @param liftId the repository's lift number ([NewestReleaseTracker]): a higher one is a newer lift.
 * @param logged the save holds the logged reps, so within one lift it wins over the raw release save.
 * @param autoStep the lift was an AUTO routine step for a lifter with Auto-Adjust Weights ON: it also saves
 *   the weight the next AUTO set at this rep goal loads ([autoStepOutcome]).
 * @param stepMode / [stepModifierPct] the AUTO step's own mode and modifier (the next set loads these).
 * @param unit the lifter's display unit, which the adjustment rounds in.
 * @param safetyCutout a safety cutout counted for this lift ([CutoutAttribution]): never adjusted.
 * @param adjustReps the full-weight reps among [reps] (the reps an assist made lighter left out), which alone count toward the
 *   rep goal for Auto-Adjust, never saving more than all of [reps] would (a goal met exactly skips the per-cable top); null = all.
 * @param pausedReps the full-weight reps among [reps] from before the weight was turned off and on again mid-set (0: one go). They help
 *   meet the rep goal, but only the reps after the pause can beat it: a rest mid-set never earns a heavier weight.
 */
data class RememberedLift(
    val lifterId: String,
    val exerciseId: String,
    val routineTargetReps: Int?,
    val weightLb: Double,
    val mode: String,
    val modifierPct: Int,
    val accessory: String,
    val reps: Int,
    val liftId: Long,
    val logged: Boolean,
    val autoStep: Boolean = false,
    val stepMode: String? = null,
    val stepModifierPct: Int? = null,
    val unit: String = "LB",
    val safetyCutout: Boolean = false,
    /**
     * One side of a one-side move's set, the set not finished yet (Side 1, or Side 2 before its log): remembered,
     * never adjusted. Side 2's log decides for the whole set.
     */
    val setUnfinished: Boolean = false,
    val adjustReps: Int? = null,
    val pausedReps: Int = 0,
    /** The motor range's top per cable when the lift was saved: Auto-Adjust's next set never names more. */
    val maxLb: Double = Units.MAX_WEIGHT_LB
) {
    /** The Free Lift row to save for this lift, or null for a routine step (see [ExerciseSettingsPolicy.afterSet]). */
    fun freeLiftPref(): ExercisePref? = ExerciseSettingsPolicy.afterSet(
        userId = lifterId,
        exerciseId = exerciseId,
        weightLb = weightLb,
        mode = mode,
        modifierPct = modifierPct,
        accessory = accessory,
        reps = reps,
        routineTargetReps = routineTargetReps
    )

    /**
     * The AUTO weight row to save for this lift (its rep goal's [ExercisePref.routineScope]) and how the weight
     * changed, or null unless it was an AUTO step for a lifter with Auto-Adjust ON ([autoStep]).
     */
    fun autoStepOutcome(): SetOutcome? {
        val target = routineTargetReps ?: return null
        if (!autoStep) return null
        fun outcomeFor(counted: Int) = ExerciseSettingsPolicy.autoStepAfterSet(
            userId = lifterId,
            exerciseId = exerciseId,
            weightLb = weightLb,
            mode = mode,
            modifierPct = modifierPct,
            accessory = accessory,
            reps = counted,
            routineTargetReps = target,
            unit = unit,
            safetyCutout = safetyCutout || setUnfinished,
            stepMode = stepMode,
            stepModifierPct = stepModifierPct,
            maxLb = maxLb
        )
        val full = adjustReps?.coerceIn(0, reps.coerceAtLeast(0)) ?: reps
        val outcome = outcomeFor(goalReps(full, pausedReps, target))
        val all = outcomeFor(reps)
        return if (all.pref.weightLb < outcome.pref.weightLb) all.copy(pref = all.pref.copy(lastReps = outcome.pref.lastReps)) else outcome
    }

    /** The attachment row to save for this lift (Free Lift or routine), or null with no attachment. */
    fun attachmentPref(): ExercisePref? =
        ExerciseSettingsPolicy.attachmentAfterSet(lifterId, exerciseId, weightLb, accessory)

    companion object {
        /**
         * The reps of [full] that Auto-Adjust reads against [target] when [paused] of them came before a pause:
         * those help meet the goal, only the reps after them can beat it.
         */
        fun goalReps(full: Int, paused: Int, target: Int): Int =
            if (paused > 0) minOf(full, maxOf(target, full - paused)) else full
    }
}
