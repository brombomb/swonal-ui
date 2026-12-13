package com.swonal.kiosk.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Which of the current set's reps an assist (Spotter, Burnout) made lighter, from the motor's own
 * fields on live telemetry frames (`motor_base_weight_lb`, `spotted_weight_lb`). Only full-weight
 * reps count toward the rep goal for Auto-Adjust and records; the lighter ones are saved apart.
 *
 * Rules:
 * - A frame is lighter when the weight is on, the frame's mode has an assist
 *   ([ModeCombos.assistPart]) and the motor's base weight reads at least
 *   max([MIN_DROP_LB], [DROP_FRACTION] x target) under the target, or its spotted weight reads
 *   between [MIN_SPOTTED_LB] and target − [MIN_SPOTTED_LB]. A missing field (an older daemon) is
 *   never lighter, so every rep counts as full, as before.
 * - A rep is lighter when at least [DEBOUNCE_FRAMES] lighter frames in a row came after the
 *   previous rep. Its weight is the lowest one read in those frames (the base, or target − spotted
 *   when only the spotted rule fired), within 0 and the target.
 * - For [SETTLE_MS] after the target or the mode changes, frames are not judged (the base lags).
 * - An engagement whose first frames already read lighter for [DEBOUNCE_FRAMES] in a row, before
 *   [SETTLE_MS] and before its first rep, judges nothing until the weight goes off: the fields
 *   can't be trusted then, so all its reps count as full.
 * - The lighter reps follow the held count of [SetRepTracker]: a new set ([SetRepTracker.generation])
 *   starts at 0, and a new count ([SetRepTracker.countStarts], the latest engagement wins) replaces
 *   what was held.
 *
 * It only ever moves reps from full to lighter: never adds a rep or raises a weight. Pure Kotlin;
 * [onFrame] allocates nothing (30 Hz). Not thread-safe: SwonalRepository calls it under its
 * telemetry lock.
 */
class AssistedRepTracker {
    /** Lighter reps in the held count of set [generation]. */
    private var lighterReps = 0
    /** Their volume: each lighter rep at its lowest weight, lb. */
    private var lighterVolumeLb = 0.0
    /** The assist that lightened the latest lighter rep ("spotter" / "burnout"), or null. */
    var lighterAssist: String? = null
        private set
    /** The assist part of the latest live frame's mode, or null. */
    var frameAssist: String? = null
        private set

    private var generation = Long.MIN_VALUE
    private var countStarts = Long.MIN_VALUE
    private var lastCounted = 0
    private var weightWasOn = false
    private var engagedAtMs = 0L
    private var engagementRepSeen = false
    private var engagementUntrusted = false
    private var settleUntilMs = Long.MIN_VALUE
    private var lastTargetLb = Double.NaN
    private var lastMode: String? = null
    private var guardRun = 0
    private var lighterRun = 0
    private var repLighter = false
    private var repAssist: String? = null
    private var repLowestLb = Double.POSITIVE_INFINITY

    /** Lighter reps held for set [setGeneration]; 0 for any other set. */
    fun lighterRepsFor(setGeneration: Long): Int = if (setGeneration == generation) lighterReps else 0

    /** Volume of [lighterRepsFor], lb; 0 for any other set. */
    fun lighterVolumeLbFor(setGeneration: Long): Double = if (setGeneration == generation) lighterVolumeLb else 0.0

    /**
     * Feed one live telemetry frame (never a cached replay), after [SetRepTracker.onFrame] took it.
     * @param countedReps / [setGeneration] / [setCountStarts] the [SetRepTracker]'s values after it.
     * @param nowMs a monotonic clock.
     */
    fun onFrame(
        weightOn: Boolean,
        linkLost: Boolean,
        targetLb: Double,
        mode: String,
        baseLb: Double?,
        spottedLb: Double?,
        countedReps: Int,
        setGeneration: Long,
        setCountStarts: Long,
        nowMs: Long
    ) {
        if (setGeneration != generation) {
            generation = setGeneration
            clearHeld()
            lastCounted = 0
        }
        val assist = ModeCombos.assistPart(mode)
        frameAssist = assist
        if (targetLb != lastTargetLb || mode != lastMode) {
            lastTargetLb = targetLb
            lastMode = mode
            settleUntilMs = nowMs + SETTLE_MS
        }
        if (weightOn && !weightWasOn) {
            engagedAtMs = nowMs
            engagementRepSeen = false
            engagementUntrusted = false
            guardRun = 0
            clearRep()
        }
        weightWasOn = weightOn

        // The frame's weight if it reads lighter, else NaN (no allocation).
        val lighterLb = if (!weightOn || linkLost || assist == null) Double.NaN else lighterWeightLb(targetLb, baseLb, spottedLb)
        if (weightOn && !engagementRepSeen && nowMs - engagedAtMs < SETTLE_MS) {
            // The engagement's first frames: only checked for signals that already read lighter.
            guardRun = if (lighterLb.isNaN()) 0 else guardRun + 1
            if (guardRun >= DEBOUNCE_FRAMES) engagementUntrusted = true
            lighterRun = 0
        } else if (lighterLb.isNaN() || engagementUntrusted || nowMs < settleUntilMs) {
            lighterRun = 0
        } else {
            lighterRun++
            repLowestLb = min(repLowestLb, lighterLb)
            if (lighterRun >= DEBOUNCE_FRAMES) {
                repLighter = true
                repAssist = assist
            }
        }

        val newCount = setCountStarts != countStarts
        if (newCount) {
            countStarts = setCountStarts
            // The latest engagement's first rep replaces the held count, and its lighter reps.
            clearHeld()
            lastCounted = 0
        }
        if (countedReps > lastCounted) {
            if (weightOn) engagementRepSeen = true
            if (repLighter && lighterReps < countedReps) {
                lighterReps++
                lighterVolumeLb += repLowestLb.coerceIn(0.0, max(targetLb, 0.0))
                lighterAssist = repAssist
            }
            clearRep()
        }
        lastCounted = countedReps
        if (lighterReps > countedReps) {
            // The board restarted its count below what was held: never more lighter reps than reps.
            lighterVolumeLb = lighterVolumeLb * countedReps.coerceAtLeast(0) / lighterReps
            lighterReps = countedReps.coerceAtLeast(0)
        }
    }

    private fun lighterWeightLb(targetLb: Double, baseLb: Double?, spottedLb: Double?): Double {
        if (baseLb != null && baseLb <= targetLb - max(MIN_DROP_LB, DROP_FRACTION * targetLb)) return baseLb
        if (spottedLb != null && spottedLb >= MIN_SPOTTED_LB && spottedLb <= targetLb - MIN_SPOTTED_LB) return targetLb - spottedLb
        return Double.NaN
    }

    private fun clearHeld() {
        lighterReps = 0
        lighterVolumeLb = 0.0
        lighterAssist = null
    }

    private fun clearRep() {
        lighterRun = 0
        repLighter = false
        repAssist = null
        repLowestLb = Double.POSITIVE_INFINITY
    }

    /** A logged set's reps, split: [fullReps] count toward the goal; [assistedReps] null when none. */
    data class Split(val fullReps: Int, val assistedReps: Int?, val assistedVolumeLb: Double?)

    /** What COMPLETED REPS shows beside the count: the lighter reps held and the assist's name. */
    data class Shown(val lighterReps: Int, val assist: String?, val slot: Boolean) {
        /** "+3 Burnout" ("+3 lighter" with no assist named); empty with no lighter reps. */
        fun text(): String = when {
            lighterReps <= 0 -> ""
            assist == null -> "+$lighterReps lighter"
            else -> "+$lighterReps ${ModeCombos.label(assist)}"
        }

        companion object {
            val NONE = Shown(0, null, false)
        }
    }

    companion object {
        const val MIN_DROP_LB = 1.0
        const val DROP_FRACTION = 0.03
        const val MIN_SPOTTED_LB = 1.0
        const val DEBOUNCE_FRAMES = 3
        const val SETTLE_MS = 500L

        /**
         * Splits [loggedReps] (the count logged: the held count, or one typed or corrected) into
         * full and lighter reps (design D9): a rep added by hand is a full rep, and a rep taken away
         * takes a full one first, so there are never more lighter reps than logged reps. The lighter
         * volume shrinks in proportion when fewer lighter reps are kept, rounded to 0.1 lb.
         */
        fun split(loggedReps: Int, lighterReps: Int, lighterVolumeLb: Double): Split {
            val logged = loggedReps.coerceAtLeast(0)
            val lighter = min(lighterReps, logged).coerceAtLeast(0)
            if (lighter == 0) return Split(logged, null, null)
            val volume = lighterVolumeLb.coerceAtLeast(0.0) * lighter / lighterReps
            return Split(logged - lighter, lighter, round(volume * 10.0) / 10.0)
        }

        /** What COMPLETED REPS shows for [setReps] with [lighterReps] held: never more than the count. */
        fun shownLighter(setReps: Int, lighterReps: Int): Int = min(lighterReps, setReps).coerceAtLeast(0)
    }
}
