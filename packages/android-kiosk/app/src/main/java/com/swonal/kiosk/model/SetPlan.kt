package com.swonal.kiosk.model

/**
 * The routine's plan saved with a logged set (set_logs.target_reps etc.): the step's target reps
 * and weight, and where it sits in the routine (0-based block, 0-based position in the flattened
 * steps). All null for a free lift and for sets logged before these columns existed.
 * [side] is which side of a one-side move's set it was: 1 or 2 on a per-side routine step
 * ([RoutineStep.side]) and on a Free Lift set of a one-side move (the Free Lift side tag); null
 * otherwise. Mirrors server-app's `SetPlanSchema` (src/server/setPlan.ts) and the web's `setPlanForStep`.
 */
data class SetPlan(
    val targetReps: Int? = null,
    val targetWeightLb: Double? = null,
    val blockIndex: Int? = null,
    val stepIndex: Int? = null,
    val side: Int? = null
) {
    /**
     * Out-of-range values become null instead of failing the set: the plan only describes it.
     * Same bounds as the server.
     */
    fun sanitized(): SetPlan = SetPlan(
        targetReps = targetReps?.takeIf { it in 0..MAX_TARGET_REPS },
        targetWeightLb = targetWeightLb?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_TARGET_WEIGHT_LB },
        blockIndex = blockIndex?.takeIf { it in 0..MAX_INDEX },
        stepIndex = stepIndex?.takeIf { it in 0..MAX_INDEX },
        side = side?.takeIf { it == 1 || it == 2 }
    )

    companion object {
        val NONE = SetPlan()
        const val MAX_TARGET_REPS = 1000
        const val MAX_TARGET_WEIGHT_LB = 1000.0
        const val MAX_INDEX = 100_000

        /**
         * The plan for a set of [exerciseId] logged on routine step [step] (index [stepIdx] in the
         * routine's flattened steps). No step, or a set of another exercise, has no plan. An AUTO
         * step ([RoutineStep.autoWeight]) has no fixed planned weight (null, as server-app's
         * get_workout_history reports it): what it loads depends on the lifter's Auto-Adjust, and the
         * set's own weightLb says what was lifted.
         */
        fun forStep(step: RoutineStep?, stepIdx: Int, exerciseId: String): SetPlan =
            if (step == null || step.exerciseId != exerciseId) {
                NONE
            } else {
                SetPlan(
                    targetReps = step.targetReps,
                    targetWeightLb = if (step.autoWeight) null else step.targetWeightLb,
                    blockIndex = step.blockIndex,
                    stepIndex = stepIdx,
                    side = step.side
                )
            }

        /**
         * [forStep], or for a Free Lift set ([step] null) of a one-side move, just the side the Free
         * Lift side tag shows ([freeLiftSide]; null when the move isn't one-side).
         */
        fun forLog(step: RoutineStep?, stepIdx: Int, exerciseId: String, freeLiftSide: Int?): SetPlan =
            if (step == null) SetPlan(side = freeLiftSide).sanitized() else forStep(step, stepIdx, exerciseId)
    }
}
