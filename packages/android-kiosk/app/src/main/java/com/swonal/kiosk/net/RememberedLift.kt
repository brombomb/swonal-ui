package com.swonal.kiosk.net

import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.ExerciseSettingsPolicy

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
    val logged: Boolean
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

    /** The attachment row to save for this lift (Free Lift or routine), or null with no attachment. */
    fun attachmentPref(): ExercisePref? =
        ExerciseSettingsPolicy.attachmentAfterSet(lifterId, exerciseId, weightLb, accessory)
}
