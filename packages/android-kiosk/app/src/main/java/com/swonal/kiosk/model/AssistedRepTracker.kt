package com.swonal.kiosk.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Which reps of the current set an assist (Spotter, Burnout) made lighter, from the motor's own base
 * and spotted weight on live frames. Only full-weight reps count toward Auto-Adjust's rep goal.
 *
 * - A frame is lighter when the weight is on, its mode has an assist ([ModeCombos.assistPart]), and the base reads at least
 *   max([MIN_DROP_LB], [DROP_FRACTION] x target) under the target, or the spotted weight's size reads [MIN_SPOTTED_LB] to
 *   target − [MIN_SPOTTED_LB], either sign (a V1 in Burnout keeps the base at the target and reads spotted negative). A missing field (an older daemon) is never lighter: every rep counts as full, as before.
 * - A rep is lighter after [DEBOUNCE_FRAMES] lighter frames in a row since the previous rep; it
 *   weighs the lowest frame of such runs (base, else target − spotted), within 0 and the target.
 * - Frames are not judged for [SETTLE_MS] after the target or mode changes (the base lags). An engagement's first
 *   frames (before [SETTLE_MS] and its first rep) are only checked, outside the settle time: if they already read lighter
 *   [DEBOUNCE_FRAMES] times in a row, the fields can't be trusted and nothing more of that engagement is judged.
 * - It follows [SetRepTracker]'s held count: a new set ([SetRepTracker.generation]) or a new count ([SetRepTracker.countId]:
 *   latest engagement wins, or the count after a 0) starts at 0, crediting its first frame's rep under way only; a paused set's
 *   count that goes on ([SetRepTracker.carriedReps]) keeps its lighter reps, crediting that frame the same way; a count that drops without 0 (a stale
 *   frame, a board restart) keeps it and judges the reps counted again, and a jump counts each as the rep under way. Readers cap it at the count
 *   ([shownLighter], [split]); a −1 trims at most one ([trimTo]): never above counting every rep. [onFrame] allocates nothing (30 Hz).
 *   Not thread-safe: SwonalRepository calls it under its telemetry lock.
 */
class AssistedRepTracker {
    private var lighterReps = 0
    private var lighterVolumeLb = 0.0
    /** The assist that lightened the latest lighter rep ("spotter" / "burnout"), or null. */
    var lighterAssist: String? = null
        private set
    /** The lighter reps held when a paused set's count went on (among [SetRepTracker.pausedReps]); 0 for a set counted in one go. */
    var pausedLighterReps = 0
        private set
    /** The assist part of the latest frame's mode, or null. */
    var frameAssist: String? = null
        private set

    /** What the count before this one held, for a -1 that brings it back. */
    private var pausedLighterBefore = 0
    private var lighterRepsBefore = 0
    private var lighterVolumeBefore = 0.0
    private var lighterAssistBefore: String? = null
    private var generation = Long.MIN_VALUE
    private var countId = Long.MIN_VALUE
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
    private var runLowestLb = Double.POSITIVE_INFINITY
    private var repLighter = false
    private var repAssist: String? = null
    private var repLowestLb = Double.POSITIVE_INFINITY

    /** Lighter reps held for set [setGeneration], and their volume (lb); 0 for any other set. */
    fun lighterRepsFor(setGeneration: Long): Int = if (setGeneration == generation) lighterReps else 0
    fun lighterVolumeLbFor(setGeneration: Long): Double = if (setGeneration == generation) lighterVolumeLb else 0.0

    /** A −1 took set [setGeneration] to [setReps]: a rep taken away is full first, so a lighter rep above it is gone for good (one at most, also in a dip). Returns how many. */
    fun trimTo(setGeneration: Long, setReps: Int): Int {
        val drop = if (setGeneration == generation) min(1, lighterReps - setReps.coerceAtLeast(0)) else 0
        if (drop <= 0) return 0
        lighterVolumeLb = lighterVolumeLb * (lighterReps - drop) / lighterReps
        lighterReps -= drop
        return drop
    }

    /** One live frame (never a cached replay), with [SetRepTracker]'s values after it took the frame; [nowMs] monotonic. */
    fun onFrame(
        weightOn: Boolean, linkLost: Boolean, targetLb: Double, mode: String, baseLb: Double?, spottedLb: Double?,
        countedReps: Int, setGeneration: Long, setCountId: Long, nowMs: Long, carriedReps: Int = 0
    ) {
        // A -1 took back the rep seen in the cables: the count before it is held again, not a new one
        val restored = setGeneration == generation && setCountId < countId
        // A paused set counting on: the reps held from before the pause, and the lighter ones among them, stay
        val continued = setGeneration == generation && setCountId > countId && carriedReps > 0
        // A new set or a new count (a later engagement's first rep, or the count after a 0, replaces the held one): nothing held. A count
        // that dropped without 0 keeps them (readers cap at the count; reps counted again only add lighter ones). The rep under way keeps its frames
        if (setGeneration != generation || setCountId != countId) {
            generation = setGeneration
            countId = setCountId
            if (restored) {
                lighterReps = lighterRepsBefore
                lighterVolumeLb = lighterVolumeBefore
                lighterAssist = lighterAssistBefore
                pausedLighterReps = pausedLighterBefore
            } else {
                lighterRepsBefore = lighterReps
                lighterVolumeBefore = lighterVolumeLb
                lighterAssistBefore = lighterAssist
                pausedLighterBefore = pausedLighterReps
                if (!continued) {
                    lighterReps = 0
                    lighterVolumeLb = 0.0
                    lighterAssist = null
                }
                pausedLighterReps = lighterReps
            }
            lastCounted = if (restored) countedReps else if (continued) carriedReps else 0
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
            // The engagement's first frames: only checked for signals that already read lighter, outside the settle time.
            guardRun = if (lighterLb.isNaN() || nowMs < settleUntilMs) 0 else guardRun + 1
            if (guardRun >= DEBOUNCE_FRAMES) engagementUntrusted = true
            lighterRun = 0
        } else if (lighterLb.isNaN() || engagementUntrusted || nowMs < settleUntilMs) {
            lighterRun = 0
            runLowestLb = Double.POSITIVE_INFINITY
        } else {
            lighterRun++
            runLowestLb = min(runLowestLb, lighterLb)
            // Only a qualifying run's frames weigh the rep: a shorter glitch before it doesn't
            if (lighterRun >= DEBOUNCE_FRAMES) {
                repLighter = true
                repAssist = assist
                repLowestLb = min(repLowestLb, runLowestLb)
            }
        }

        if (countedReps > lastCounted) {
            if (weightOn) engagementRepSeen = true
            if (repLighter && lighterReps < countedReps) {
                val n = if (lastCounted == 0 || continued) 1 else min(countedReps - lastCounted, countedReps - lighterReps)
                lighterReps += n
                lighterVolumeLb += n * repLowestLb.coerceIn(0.0, max(targetLb, 0.0))
                lighterAssist = repAssist
            }
            clearRep()
        }
        lastCounted = countedReps
    }

    private fun lighterWeightLb(targetLb: Double, baseLb: Double?, spottedLb: Double?): Double {
        if (baseLb != null && baseLb <= targetLb - max(MIN_DROP_LB, DROP_FRACTION * targetLb)) return baseLb
        // Either sign is help of that size: a V1 reads it negative while Burnout takes weight off
        val helpLb = if (spottedLb != null) abs(spottedLb) else return Double.NaN
        return if (helpLb >= MIN_SPOTTED_LB && helpLb <= targetLb - MIN_SPOTTED_LB) targetLb - helpLb else Double.NaN
    }

    private fun clearRep() {
        lighterRun = 0
        runLowestLb = Double.POSITIVE_INFINITY
        repLighter = false
        repAssist = null
        repLowestLb = Double.POSITIVE_INFINITY
    }

    /** A logged set's reps: [fullReps] count toward the goal; [assistedReps] null when none. */
    data class Split(val fullReps: Int, val assistedReps: Int?, val assistedVolumeLb: Double?)

    /** What COMPLETED REPS shows: the full reps, the lighter reps and the assist's name; [slot]: keep the label's room (lighter reps shown or an assist on). */
    data class Shown(val fullReps: Int, val lighterReps: Int, val assist: String?, val slot: Boolean) {
        /** "+3 Burnout"; empty with no lighter reps. */
        fun text(): String = if (lighterReps <= 0 || assist == null) "" else "+$lighterReps ${ModeCombos.label(assist)}"

        companion object { val NONE = Shown(0, 0, null, false) }
    }

    companion object {
        const val MIN_DROP_LB = 1.0
        const val DROP_FRACTION = 0.03
        const val MIN_SPOTTED_LB = 1.0
        const val DEBOUNCE_FRAMES = 3
        const val SETTLE_MS = 500L

        /** Splits [loggedReps] (held, typed or corrected) into full and lighter reps: a rep added by hand is full, one taken
         *  away is a full one first, never more lighter reps than logged; their volume in proportion, to 0.1 lb (halves up). */
        fun split(loggedReps: Int, lighterReps: Int, lighterVolumeLb: Double): Split {
            val logged = loggedReps.coerceAtLeast(0)
            val lighter = min(lighterReps, logged).coerceAtLeast(0)
            if (lighter == 0) return Split(logged, null, null)
            val volume = lighterVolumeLb.coerceAtLeast(0.0) * lighter / lighterReps
            return Split(logged - lighter, lighter, Math.round(volume * 10.0 + 1e-9) / 10.0)
        }

        /** The full reps among a release's [ownReps]: the set's [lighterReps] less those a mid-lift log took ([loggedLighter], capped at its count). */
        fun releasedFullReps(ownReps: Int, lighterReps: Int, loggedLighter: Int): Int = split(ownReps, lighterReps - loggedLighter, 0.0).fullReps

        /** What COMPLETED REPS shows for [setReps] with [lighterReps] held: never more than the count. */
        fun shownLighter(setReps: Int, lighterReps: Int): Int = min(lighterReps, setReps).coerceAtLeast(0)
    }
}
