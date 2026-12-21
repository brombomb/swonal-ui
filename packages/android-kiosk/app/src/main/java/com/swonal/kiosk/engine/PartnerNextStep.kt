package com.swonal.kiosk.engine

import com.swonal.kiosk.model.Units

/**
 * The routine step a Work-In partner lifts next, for [LocalWorkoutEngine.logSet]: when it is another
 * exercise than the set logged, or the same one in another mode or %, the partner's weight is also
 * worked out for it ([com.swonal.kiosk.model.PartnerRotation.nextStepTargetLb]), for the kiosk to
 * send in its mode and % with the advance to it (a Companion's log: with the switch to the partner).
 * The weight the kiosk's own log sends at once is still the logged set's.
 *
 * @param prescribedWeightLb the step's weight for a lifter, the last fallback for the partner's weight
 *   (after 85% of their PR on [exerciseId]): a fixed step's typed weight, or what an AUTO step loads
 *   for that lifter.
 */
class PartnerNextStep(
    val exerciseId: String,
    val mode: String,
    val modifierPct: Int,
    val program: Boolean = false,
    val prescribedWeightLb: suspend (userId: String) -> Double
) {
    /**
     * Whether this step differs from a set logged on [loggedExerciseId] at [loggedMode] and
     * [loggedModifierPct]: another exercise, mode or effective %. [LocalWorkoutEngine.logSet] decides
     * with it whether the partner's weight for this step is worked out too.
     */
    fun differsFrom(loggedExerciseId: String, loggedMode: String, loggedModifierPct: Int): Boolean =
        program || exerciseId != loggedExerciseId ||
            !mode.equals(loggedMode, ignoreCase = true) ||
            Units.effectiveModifierPct(mode, modifierPct) != Units.effectiveModifierPct(loggedMode, loggedModifierPct)
}
