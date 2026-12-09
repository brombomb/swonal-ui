package com.swonal.kiosk.engine

import com.swonal.kiosk.model.Units

/**
 * The routine step a Work-In partner lifts next, for [LocalWorkoutEngine.logSet]: when it is another
 * exercise than the set logged, or the same one in another mode or %, the partner's weight is worked
 * out for it and sent in its mode and %, rather than for the set just logged.
 *
 * @param prescribedWeightLb the step's weight for a lifter, the last fallback for the partner's weight
 *   (after 85% of their PR on [exerciseId]): a fixed step's typed weight, or what an AUTO step loads
 *   for that lifter.
 */
class PartnerNextStep(
    val exerciseId: String,
    val mode: String,
    val modifierPct: Int,
    val prescribedWeightLb: suspend (userId: String) -> Double
) {
    /**
     * Whether this step differs from a set logged on [loggedExerciseId] at [loggedMode] and
     * [loggedModifierPct]: another exercise, mode or effective %. [LocalWorkoutEngine.logSet] decides
     * with it which load the partner gets, and the kiosk's log follow-up with the same values, to
     * send that load again in the same mode and %.
     */
    fun differsFrom(loggedExerciseId: String, loggedMode: String, loggedModifierPct: Int): Boolean =
        exerciseId != loggedExerciseId ||
            !mode.equals(loggedMode, ignoreCase = true) ||
            Units.effectiveModifierPct(mode, modifierPct) != Units.effectiveModifierPct(loggedMode, loggedModifierPct)
}
