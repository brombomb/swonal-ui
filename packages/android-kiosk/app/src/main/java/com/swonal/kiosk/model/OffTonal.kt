package com.swonal.kiosk.model

/**
 * Exercises done away from the Tonal ([ExerciseFields.PLACE_OFF_TONAL]: dumbbells, a kettlebell, bodyweight).
 * On such an exercise the kiosk never puts resistance on the cables: the motor gets only its lowest weight
 * ([com.swonal.kiosk.net.SwonalRepository]'s load guard), Weight On is refused, the daemon is asked to hold
 * handle / bar button engages (`off_tonal_step`), and Complete Set asks what was done ("Done off the Tonal":
 * reps and the weight used), which is the weight the set is logged at. With the weight off, the load dial shows the
 * move's target ([dialTarget]) under an "OFF THE TONAL" badge, and the motor's real state on a small line.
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

    /**
     * Another app turned the weight on on an off-Tonal exercise: the kiosk is turning it off (sent, not yet confirmed;
     * the dial shows the weight on until a frame reads it off).
     */
    const val WEIGHT_TURNING_OFF =
        "This move is done off the Tonal, so the kiosk is turning the weight off. Log your reps and the weight you used with Complete Set."

    /** The daemon held a handle / bar button engage (`safety_event` OFF_TONAL_STEP). */
    const val BUTTON_HELD_MESSAGE = "This move is done off the Tonal, so the handle buttons don't turn the weight on."

    /** The badge that stands where the dial's WEIGHT ON / OFF pill is, on an off-Tonal exercise with the weight off. */
    const val DIAL_BADGE = "OFF THE TONAL"

    /** The dial's centre with no target to show (a Free Lift, a step with no weight or reps). */
    const val NO_TARGET = "—"

    /**
     * What the load dial's centre shows on an off-Tonal exercise while the weight is off: [value] in the big number's
     * place over [label] (the unit label's place). It is the move's target, never the motor's load; the motor's own
     * state goes on the dial's small motor line ([motorLine]).
     */
    data class DialTarget(val value: String, val label: String)

    /**
     * The dial's centre for [exercise] ([step] of a routine, or a Free Lift when null; [accessory] the attachment it
     * uses, [unit] the lifter's, [autoAdjust] the shown lifter's own Auto-Adjust setting, null while it isn't known
     * yet, e.g. just after a lifter switch, which counts as on), or null when it is done on the Tonal (the
     * dial shows the motor as usual). The step's weight to pick up ("25" over "TARGET LB"); on a Bodyweight move, a
     * step with no weight, or an AUTO step with Auto-Adjust on (its stored weight is only the builder's placeholder,
     * [stepWeightToPickUp]), its rep goal ("10" over "TARGET REPS"); else [NO_TARGET] over "LOG WHEN DONE".
     * Bodyweight is the rule the "Done off the Tonal" card uses to ask for reps only.
     */
    fun dialTarget(exercise: Exercise?, step: RoutineStep?, accessory: String?, unit: String, autoAdjust: Boolean?): DialTarget? {
        if (exercise == null || !isOffTonal(exercise)) return null
        val routineStep = step?.takeIf { it.exerciseId == exercise.id }
        val bodyweight = accessory.equals(Accessories.BODYWEIGHT, ignoreCase = true)
        val weightLb = routineStep?.let { stepWeightToPickUp(it, autoAdjust) }?.takeIf { !bodyweight }
        if (weightLb != null) {
            return DialTarget(Units.formatCompactWeight(weightLb, unit), "TARGET ${unitLabel(unit)}")
        }
        val reps = routineStep?.targetReps?.takeIf { it > 0 }
        if (reps != null) return DialTarget(reps.toString(), "TARGET REPS")
        return DialTarget(NO_TARGET, "LOG WHEN DONE")
    }

    /**
     * The weight [step] of an off-Tonal move asks you to pick up, or null when it names none: no weight, or an AUTO
     * step while [autoAdjust] is on (or not known yet), whose stored weight is the routine builder's placeholder
     * (45 lb) rather than one anybody chose. Shared by the dial and the "Done off the Tonal" card's prefill.
     */
    fun stepWeightToPickUp(step: RoutineStep, autoAdjust: Boolean?): Double? =
        step.targetWeightLb.takeIf { it > 0.0 && !(step.autoWeight && autoAdjust != false) }

    /**
     * The dial's small motor line under [DIAL_BADGE]: what the motor really has, [motorLb] (the frame's target, per
     * cable, as the dial's usual "… PER SIDE" label says) with the weight off, e.g.
     * "MOTOR 5 LB PER SIDE · WEIGHT OFF". The dial shows it only while a frame reads the weight off.
     */
    fun motorLine(motorLb: Double, unit: String): String =
        "MOTOR ${Units.formatDialWeightString(motorLb, unit, exact = false)} ${unitLabel(unit)} PER SIDE · WEIGHT OFF"

    private fun unitLabel(unit: String): String = if (Units.isKg(unit)) "KG" else "LB"
}
