package com.swonal.kiosk.model

import kotlin.math.round

/**
 * A logged set's volume, counting the lighter reps an assist (Spotter, Burnout) gave it.
 * `repsCompleted` holds the full-weight reps only; `assistedReps` / `assistedVolumeLb` (set_logs
 * `assisted_reps` / `assisted_volume_lb`) the lighter reps and their volume, each at the lowest
 * weight measured during the rep. Null = not measured (older sets, sets logged without the split).
 * Mirrors server-app's `src/server/setVolume.ts`.
 */
object SetVolume {
    /** Most reps one set holds, full-weight and lighter together (the logging cap). */
    const val MAX_SET_REPS = 500

    /** Lighter reps as saved: within 0 and what the cap leaves after [repsCompleted]. */
    fun assistedReps(assistedReps: Int?, repsCompleted: Int): Int? =
        assistedReps?.coerceIn(0, (MAX_SET_REPS - repsCompleted).coerceAtLeast(0))

    /**
     * The lighter reps' volume, within 0 and [assistedReps] x [weightLb] (no lighter rep weighs
     * more than the set's weight). Null without both values or for a value that isn't a number.
     */
    fun assistedVolumeLb(weightLb: Double, assistedReps: Int?, assistedVolumeLb: Double?): Double? {
        if (assistedReps == null || assistedVolumeLb == null || !assistedVolumeLb.isFinite()) return null
        return assistedVolumeLb.coerceIn(0.0, (assistedReps * weightLb).coerceAtLeast(0.0))
    }

    /** The set's volume: full-weight reps x [weightLb] (to 0.1 lb), plus the lighter reps' volume. */
    fun volumeLb(weightLb: Double, repsCompleted: Int, assistedReps: Int? = null, assistedVolumeLb: Double? = null): Double =
        round(weightLb * repsCompleted * 10.0) / 10.0 + (assistedVolumeLb(weightLb, assistedReps, assistedVolumeLb) ?: 0.0)
}
