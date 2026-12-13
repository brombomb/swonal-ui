package com.swonal.kiosk.model

import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/**
 * Which reps of the current set an assist (Spotter, Burnout) made lighter, from the motor's own base
 * and spotted weight on live frames. Only full-weight reps count toward Auto-Adjust's rep goal.
 *
 * - A frame is lighter when the weight is on, its mode has an assist ([ModeCombos.assistPart]), and
 *   the base reads at least max([MIN_DROP_LB], [DROP_FRACTION] x target) under the target, or the
 *   spotted weight reads [MIN_SPOTTED_LB] to target − [MIN_SPOTTED_LB]. A missing field (an older
 *   daemon) is never lighter: every rep counts as full, as before.
 * - A rep is lighter after [DEBOUNCE_FRAMES] lighter frames in a row since the previous rep; it
 *   weighs the lowest of its lighter frames (base, else target − spotted), within 0 and the target.
 * - Frames are not judged for [SETTLE_MS] after the target or mode changes (the base lags), nor for
 *   the rest of an engagement whose first frames (before [SETTLE_MS] and its first rep) already read
 *   lighter [DEBOUNCE_FRAMES] times in a row: such fields can't be trusted.
 * - It follows [SetRepTracker]'s held count: a new set ([SetRepTracker.generation]) or a new count
 *   ([SetRepTracker.countStarts]: latest engagement wins) starts at 0.
 *
 * It only moves reps from full to lighter, never adds a rep or raises a weight. [onFrame] allocates
 * nothing (30 Hz). Not thread-safe: SwonalRepository calls it under its telemetry lock.
 */
class AssistedRepTracker {
    private var lighterReps = 0
    private var lighterVolumeLb = 0.0
    /** The assist of the latest lighter rep, and of the latest frame's mode ("spotter" / "burnout" / null). */
    var lighterAssist: String? = null
        private set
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

    /** Lighter reps held for set [setGeneration], and their volume (lb); 0 for any other set. */
    fun lighterRepsFor(setGeneration: Long): Int = if (setGeneration == generation) lighterReps else 0
    fun lighterVolumeLbFor(setGeneration: Long): Double = if (setGeneration == generation) lighterVolumeLb else 0.0

    /** One live frame (never a cached replay), with [SetRepTracker]'s values after it took the frame; [nowMs] monotonic. */
    fun onFrame(
        weightOn: Boolean, linkLost: Boolean, targetLb: Double, mode: String, baseLb: Double?, spottedLb: Double?,
        countedReps: Int, setGeneration: Long, setCountStarts: Long, nowMs: Long
    ) {
        // A new set, or a new count (a later engagement's first rep replaces the held one): nothing held
        if (setGeneration != generation || setCountStarts != countStarts) {
            generation = setGeneration
            countStarts = setCountStarts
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

        // The frame's weight if it reads lighter, else NaN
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

    /** A logged set's reps: [fullReps] count toward the goal; [assistedReps] null when none. */
    data class Split(val fullReps: Int, val assistedReps: Int?, val assistedVolumeLb: Double?)

    /** What COMPLETED REPS shows beside the count: the lighter reps held and the assist's name. */
    data class Shown(val lighterReps: Int, val assist: String?, val slot: Boolean) {
        /** "+3 Burnout" ("+3 lighter" with no assist named); empty with no lighter reps. */
        fun text(): String = when {
            lighterReps <= 0 -> ""
            assist == null -> "+$lighterReps lighter"
            else -> "+$lighterReps ${ModeCombos.label(assist)}"
        }

        companion object { val NONE = Shown(0, null, false) }
    }

    companion object {
        const val MIN_DROP_LB = 1.0
        const val DROP_FRACTION = 0.03
        const val MIN_SPOTTED_LB = 1.0
        const val DEBOUNCE_FRAMES = 3
        const val SETTLE_MS = 500L

        /**
         * Splits [loggedReps] (held, typed or corrected) into full and lighter reps: a rep added by hand
         * is full, one taken away is a full one first, never more lighter reps than logged. The lighter
         * volume shrinks in proportion when fewer are kept, rounded to 0.1 lb.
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
