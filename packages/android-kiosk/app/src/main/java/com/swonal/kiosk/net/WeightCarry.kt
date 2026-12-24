package com.swonal.kiosk.net

import com.swonal.kiosk.model.RoutineStep

/**
 * "Keep Weight Changes": the weight a lifter set by hand on a routine step, for the routine's other steps of the
 * same exercise planned the same way ([Key]: their planned weight, mode, modifier, and warm-up or not). Swonal
 * runs one step per set, and per side for a move done one side at a time, so this is what takes a change to the
 * later sets and to the other side. Steps planned at another weight (back-off sets, a pyramid) keep their own.
 *
 * Per lifter, and for one run of a routine: [run] is the step list shown, compared by identity, so a routine started
 * again starts at its planned weights. In memory only; the saved routine is never changed.
 *
 * Not thread-safe: the repository calls it under its telemetry lock.
 */
internal class WeightCarry {

    private data class Key(
        val lifterId: String,
        val exerciseId: String,
        val plannedLb: Double,
        val mode: String,
        val modifierPct: Int,
        val warmup: Boolean
    )

    private var run: List<RoutineStep>? = null
    private val carried = HashMap<Key, Double>()

    /** [lifterId] set [weightLb] by hand on [step] of [run]. Setting the planned weight again ends the carry. */
    fun note(run: List<RoutineStep>, lifterId: String, step: RoutineStep, weightLb: Double) {
        if (this.run !== run) {
            carried.clear()
            this.run = run
        }
        val key = keyOf(lifterId, step)
        if (weightLb == step.targetWeightLb) carried.remove(key) else carried[key] = weightLb
    }

    /** The weight carried to [step] for [lifterId], or null: none, or [step] isn't one of the run it was set in. */
    fun weightFor(lifterId: String, step: RoutineStep): Double? {
        val lb = carried[keyOf(lifterId, step)] ?: return null
        return lb.takeIf { run?.any { it === step } == true }
    }

    private fun keyOf(lifterId: String, step: RoutineStep) = Key(
        lifterId, step.exerciseId, step.targetWeightLb, step.mode.lowercase(), step.modifierPct,
        warmup = step.blockType == "WARMUP"
    )
}
