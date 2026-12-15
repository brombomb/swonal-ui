package com.swonal.kiosk.model

/**
 * Exercises done away from the Tonal ([ExerciseFields.PLACE_OFF_TONAL]: dumbbells, a kettlebell, bodyweight).
 * On such an exercise the kiosk never puts resistance on the cables: the motor gets only its lowest weight
 * ([com.swonal.kiosk.net.SwonalRepository]'s load guard), Weight On is refused, the daemon is asked to hold
 * handle / bar button engages (`off_tonal_step`), and Complete Set asks what was done ("Done off the Tonal":
 * reps and the weight used), which is the weight the set is logged at.
 */
object OffTonal {
    /** Whether [exercise] is done off the Tonal. An unknown exercise (null) counts as on the Tonal, as before. */
    fun isOffTonal(exercise: Exercise?): Boolean =
        exercise?.place?.trim().equals(ExerciseFields.PLACE_OFF_TONAL, ignoreCase = true)

    /** Weight On (the dial, a phone, a voice command) on an off-Tonal exercise: refused, nothing sent. */
    const val WEIGHT_ON_REFUSED =
        "This move is done off the Tonal, so Weight On is off. Tap Complete Set to log your reps and the weight you used."

    /** A weight, mode or modifier change on an off-Tonal exercise: the motor stays at its lowest weight. */
    const val MOTOR_STAYS_AT_LOWEST =
        "This move is done off the Tonal, so the motor stays at its lowest weight. Log the weight you used with Complete Set."

    /** Another app turned the weight on with a load on an off-Tonal exercise: the kiosk turned it off again. */
    const val WEIGHT_TURNED_OFF =
        "This move is done off the Tonal, so the weight was turned off. Log your reps and the weight you used with Complete Set."

    /** The daemon held a handle / bar button engage (`safety_event` OFF_TONAL_STEP). */
    const val BUTTON_HELD_MESSAGE = "This move is done off the Tonal, so the handle buttons don't turn the weight on."
}
