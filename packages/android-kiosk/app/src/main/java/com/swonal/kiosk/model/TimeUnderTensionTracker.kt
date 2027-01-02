package com.swonal.kiosk.model

import kotlin.math.roundToInt

/**
 * Allocation-free tracker for active Time Under Tension (TUT) during a set.
 *
 * Accumulates milliseconds while motorized resistance is engaged (`weightEnabled == true`),
 * clamping each telemetry interval to [0, MAX_TICK_DELTA_MS] so sleep/suspend gaps or
 * dropped links never inflate TUT.
 */
class TimeUnderTensionTracker {
    private val lock = Any()
    private var accumulatedMs: Long = 0L
    private var lastTickMs: Long = -1L
    private var lastWeightEnabled: Boolean = false

    /**
     * Records a live telemetry tick. Allocation-free for the 30 Hz hot path.
     *
     * When [weightEnabled] is true on the previous tick, the clamped elapsed time up to
     * [nowMs] is added — including the final segment on the `true -> false` disengage frame.
     */
    fun recordTelemetry(weightEnabled: Boolean, nowMs: Long) {
        synchronized(lock) {
            if (lastWeightEnabled && lastTickMs >= 0L) {
                val delta = nowMs - lastTickMs
                if (delta > 0L) {
                    accumulatedMs += if (delta > MAX_TICK_DELTA_MS) MAX_TICK_DELTA_MS else delta
                }
            }
            lastWeightEnabled = weightEnabled
            lastTickMs = if (weightEnabled) nowMs else -1L
        }
    }

    /**
     * Returns accumulated Time Under Tension in whole seconds, or `null` if no tension
     * has been recorded (`0` ms). Any positive duration rounds to at least `1` second,
     * bounded to [MAX_TUT_SEC].
     */
    fun elapsedSeconds(): Int? {
        val ms = synchronized(lock) { accumulatedMs }
        if (ms <= 0L) return null
        val rounded = (ms / 1000.0).roundToInt()
        return rounded.coerceIn(1, MAX_TUT_SEC)
    }

    /** Clears accumulated tension and timestamp state for the next set. */
    fun reset() {
        synchronized(lock) {
            accumulatedMs = 0L
            lastTickMs = -1L
            lastWeightEnabled = false
        }
    }

    companion object {
        /** Upper clamp per telemetry tick (2 seconds) to guard against suspend/reconnect gaps. */
        const val MAX_TICK_DELTA_MS: Long = 2_000L

        /** Upper bound for stored TUT per set (2 hours). */
        const val MAX_TUT_SEC: Int = 7_200

        /** Sanitizes a nullable TUT value to `0..MAX_TUT_SEC` (null if absent or out of range). */
        fun sanitizeSeconds(value: Int?): Int? =
            value?.takeIf { it in 0..MAX_TUT_SEC }

        /** Sums positive TUT values across sets; returns `null` when none have positive TUT. */
        fun sumSeconds(values: Iterable<Int?>): Int? {
            var total = 0
            var any = false
            for (v in values) {
                if (v != null && v > 0) {
                    total += v.coerceAtMost(MAX_TUT_SEC)
                    any = true
                }
            }
            return if (any) total else null
        }

        /**
         * Formats TUT seconds for display: `"42s"`, `"1m"`, `"1m 15s"`, or `null` when
         * [seconds] is `null` or `<= 0`.
         */
        fun formatTut(seconds: Int?): String? {
            if (seconds == null || seconds <= 0) return null
            val mins = seconds / 60
            val rem = seconds % 60
            return when {
                mins == 0 -> "${rem}s"
                rem == 0 -> "${mins}m"
                else -> "${mins}m ${rem}s"
            }
        }
    }
}
