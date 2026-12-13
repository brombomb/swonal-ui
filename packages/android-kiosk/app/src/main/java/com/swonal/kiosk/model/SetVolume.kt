package com.swonal.kiosk.model

import kotlin.math.round

/**
 * A logged set's volume, counting the lighter reps an assist (Spotter, Burnout) gave it.
 * `repsCompleted` holds the full-weight reps only; `assistedReps` / `assistedVolumeLb` (set_logs
 * `assisted_reps` / `assisted_volume_lb`) the lighter reps and their volume, each at the lowest
 * weight measured during the rep. Null = not measured (older sets, sets logged without the split).
 * Mirrors server-app's `src/server/setVolume.ts` (its rounding of a 0.05 lb tie can differ by
 * 0.1 lb, as logged volumes always could between the engines).
 */
object SetVolume {
    /** Lighter reps as saved: within 0 and what the rep cap ([SetRepsPolicy.MAX_REPS]) leaves after [repsCompleted]. */
    fun assistedReps(assistedReps: Int?, repsCompleted: Int): Int? =
        assistedReps?.coerceIn(0, (SetRepsPolicy.MAX_REPS - repsCompleted).coerceAtLeast(0))

    /**
     * The lighter reps' volume, within 0 and [assistedReps] x [weightLb] (no lighter rep weighs
     * more than the set's weight). Null without both values or for a value that isn't a number.
     */
    fun assistedVolumeLb(weightLb: Double, assistedReps: Int?, assistedVolumeLb: Double?): Double? {
        if (assistedReps == null || assistedVolumeLb == null || !assistedVolumeLb.isFinite()) return null
        return assistedVolumeLb.coerceIn(0.0, (assistedReps * weightLb).coerceAtLeast(0.0))
    }

    /**
     * A synced set's stored lighter-reps volume, within 0 and [assistedReps] x [Units.MAX_WEIGHT_LB]. Not
     * capped by the set's weight: the peer may have edited the weight since, and the stored value
     * stays as logged on every peer ([volumeLb] applies the weight cap).
     */
    fun storedAssistedVolumeLb(assistedReps: Int?, assistedVolumeLb: Double?): Double? =
        assistedVolumeLb(Units.MAX_WEIGHT_LB, assistedReps, assistedVolumeLb)

    /** The lighter reps' volume a set counts: of the lighter reps the rep cap leaves after [repsCompleted], each at most [weightLb]. */
    fun countedAssistedVolumeLb(weightLb: Double, repsCompleted: Int, assistedReps: Int?, assistedVolumeLb: Double?): Double? =
        assistedVolumeLb(weightLb, assistedReps(assistedReps, repsCompleted), assistedVolumeLb)

    /** The set's volume: full-weight reps x [weightLb] (to 0.1 lb), plus the lighter reps' counted volume. */
    fun volumeLb(weightLb: Double, repsCompleted: Int, assistedReps: Int? = null, assistedVolumeLb: Double? = null): Double =
        round(weightLb * repsCompleted * 10.0) / 10.0 +
            (countedAssistedVolumeLb(weightLb, repsCompleted, assistedReps, assistedVolumeLb) ?: 0.0)
}
