package com.swonal.kiosk.model

import kotlin.math.abs

/**
 * Decides when a commanded target weight has settled and been confirmed loaded by motor telemetry
 * so the kiosk plays [com.swonal.kiosk.audio.SwonalSoundEngine.Cue.WEIGHT_READY] once.
 *
 * Allocation-free on the 30 Hz telemetry hot path: holds only primitive state.
 * Mirrors `packages/server-app/src/client/src/utils/weightReadyCue.ts`.
 */
class WeightReadyCuePolicy(
    private val settleMs: Long = SETTLE_MS,
    private val toleranceLb: Double = WEIGHT_TOLERANCE_LB
) {
    @Volatile
    private var pendingTargetLb: Double = Double.NaN
    private var commandedAtMs: Long = 0L

    /** True when a commanded target weight is still waiting for confirmation. */
    val hasPending: Boolean
        get() = !pendingTargetLb.isNaN()

    /** Records a newly commanded target weight sent to the motor board at [nowMs]. */
    fun onWeightCommanded(targetWeightLb: Double, nowMs: Long) {
        if (!targetWeightLb.isFinite()) return
        pendingTargetLb = targetWeightLb
        commandedAtMs = nowMs
    }

    /** Clears any pending confirmation (e.g. on refusal, disconnect, or engagement). */
    fun clear() {
        pendingTargetLb = Double.NaN
        commandedAtMs = 0L
    }

    /**
     * Evaluates a live telemetry frame at [nowMs].
     *
     * Returns `true` at most once per settled commanded load, when:
     * - a weight load was commanded ([onWeightCommanded]),
     * - weight is disengaged ([weightEnabled] is `false`),
     * - no partner switch load hold is active ([heldForSwitchLoad] is `false`),
     * - telemetry confirms `abs(targetWeightLb - commandedWeightLb) <= toleranceLb`, and
     * - at least [settleMs] have elapsed since the latest command so rapid +/- taps don't spam.
     */
    fun onFrame(
        targetWeightLb: Double,
        weightEnabled: Boolean,
        heldForSwitchLoad: Boolean,
        nowMs: Long
    ): Boolean {
        val target = pendingTargetLb
        if (target.isNaN()) return false
        if (weightEnabled) {
            // Lifter already engaged weight; never fire a stale ready chime after disengage.
            clear()
            return false
        }
        if (heldForSwitchLoad) return false
        if (!targetWeightLb.isFinite()) return false
        if (abs(targetWeightLb - target) > toleranceLb) return false
        if (nowMs - commandedAtMs < settleMs) return false
        clear()
        return true
    }

    companion object {
        const val WEIGHT_TOLERANCE_LB: Double = 0.25
        const val SETTLE_MS: Long = 250L
    }
}
