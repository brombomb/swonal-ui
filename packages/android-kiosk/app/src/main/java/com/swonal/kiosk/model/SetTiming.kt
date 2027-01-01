package com.swonal.kiosk.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * How long a set really took, saved with it (set_logs `timing_json`) for reviewing a plan afterwards. Every field
 * may be missing: a set logged without lifting on the cables has none, and nothing is filled in by guessing.
 */
@Serializable
data class SetTiming(
    /** Weight on to weight off, without [pausedSec]. */
    val workSec: Double? = null,
    /** Weight off in the middle of the set. */
    val pausedSec: Double? = null,
    /** First counted rep to the last. */
    val repsSec: Double? = null,
    /** Weight off after the set before to weight on for this one. */
    val breakSec: Double? = null,
    val plannedBreakSec: Int? = null,
    /** What the break was planned as: "setup" before a group's first set, else "rest". */
    val breakKind: String? = null,
    /** Which weight the full-weight reps were done at, in order; only when it changed in the set. */
    val parts: List<Part>? = null
) {
    @Serializable
    data class Part(val weightLb: Double, val reps: Int)

    private fun isValid(): Boolean =
        listOf(workSec, pausedSec, repsSec, breakSec).all { it == null || it >= 0.0 } &&
            (plannedBreakSec ?: 0) >= 0 && (breakKind == null || breakKind == SETUP || breakKind == REST) &&
            (parts == null || parts.size <= MAX_PARTS && parts.all { it.weightLb in 0.0..500.0 && it.reps in 0..SetRepsPolicy.MAX_REPS })

    fun toJson(): String = SwonalJson.encodeToString(this)

    companion object {
        const val SETUP = "setup"
        const val REST = "rest"
        const val MAX_JSON = 4_000
        const val MAX_PARTS = 50

        fun parse(json: String?): SetTiming? =
            json?.takeIf { it.length <= MAX_JSON }?.let { runCatching { SwonalJson.decodeFromString<SetTiming>(it) }.getOrNull() }
                ?.takeIf { it.isValid() }
    }
}

/**
 * Times the set [SetRepTracker] counts, from live frames. Only engagements that counted a rep belong to a set, so
 * trying the weight during a break is still the break. Allocates only when a rep is counted. Not thread-safe:
 * SwonalRepository calls it under its telemetry lock.
 */
class SetTimingTracker {
    private var generation = Long.MIN_VALUE
    private var weightWasOn = false
    private var engagedAt = NONE
    private var lastCounted = 0
    private var firstOn = NONE
    private var lastOff = NONE
    private var pausedMs = 0L
    private var firstRep = NONE
    private var lastRep = NONE
    private var repsThisEngagement = false
    private var countId = Long.MIN_VALUE
    /** The set's count before the one held, and its time: a log of it can run after the next count started. */
    private var replacedCountId = Long.MIN_VALUE
    private var replaced: SetTiming? = null
    private var replacedEnd = NONE
    /** The count held goes on from the replaced one after a pause: when that lift's weight came on, and its first rep. */
    private var resumedOn = NONE
    private var resumedRep = NONE
    private var resumedAfterReps = 0
    private var resumedAfterLighter = 0
    /** The full-weight reps held by the weight they were counted at, in order; one of no reps if an assist lightened all at it. */
    private val parts = ArrayList<SetTiming.Part>()
    /** The reps held that an assist lightened: in no part ([onLighterReps]). */
    private var lighterHeld = 0
    /** When the weight went off after the last set. */
    private var previousEnd = NONE
    /** The last set was logged with the weight still on: its end moves to when that goes off. */
    private var endsAtRelease = false

    /** [carriedReps]: reps the count held goes on from after a pause ([SetRepTracker.carriedReps]). */
    fun onFrame(
        weightOn: Boolean, countedReps: Int, setGeneration: Long, setCountId: Long, weightLb: Double, nowMs: Long,
        carriedReps: Int = 0
    ) {
        if (setGeneration != generation) {
            val lifted = firstOn != NONE
            generation = setGeneration
            countId = setCountId
            replaced = null
            replacedCountId = Long.MIN_VALUE
            if (lifted) endSet(nowMs)
            clear(0)
            if (weightOn && weightWasOn) engagedAt = nowMs
        } else if (setCountId != countId) {
            // The first rep of an engagement starts its count (its work began as the weight came on), or a count
            // started over without a log: only the new one is timed
            val startedOver = repsThisEngagement
            replacedEnd = if (weightWasOn && repsThisEngagement) nowMs else lastOff
            replaced = timing(replacedEnd)
            replacedCountId = countId
            countId = setCountId
            if (carriedReps > 0) {
                // A paused set goes on: its times stay, unless what was held turns out to be logged ([logged])
                resumedOn = if (weightOn && !weightWasOn) nowMs else engagedAt
                resumedRep = nowMs
                resumedAfterReps = carriedReps
                resumedAfterLighter = lighterHeld
            } else {
                clear(0)
                // Started over with the weight still on: the new count's work starts here
                if (startedOver && weightOn && weightWasOn) engagedAt = nowMs
            }
        }
        if (weightOn && !weightWasOn) {
            engagedAt = nowMs
            repsThisEngagement = false
        }
        if (countedReps > lastCounted && engagedAt != NONE) {
            endsAtRelease = false
            if (!repsThisEngagement) {
                repsThisEngagement = true
                if (firstOn == NONE) firstOn = engagedAt else if (lastOff != NONE) pausedMs += (engagedAt - lastOff).coerceAtLeast(0L)
            }
            if (firstRep == NONE) firstRep = nowMs
            lastRep = nowMs
            countAt(weightLb, countedReps - lastCounted)
        } else if (countedReps < lastCounted && parts.isNotEmpty()) {
            val kept = MixedWeightSet.fit(parts, countedReps - lighterHeld)
            parts.clear()
            parts += kept
        }
        lastCounted = countedReps
        if (!weightOn && weightWasOn) {
            if (repsThisEngagement) lastOff = nowMs else if (endsAtRelease) previousEnd = nowMs
            endsAtRelease = false
        }
        weightWasOn = weightOn
    }

    /** An assist lightened the last [reps] counted ([AssistedRepTracker.lighterThisFrame]): logged apart, so in no part. */
    fun onLighterReps(reps: Int) {
        val last = parts.lastOrNull() ?: return
        val lighter = minOf(reps, last.reps)
        if (lighter <= 0) return
        parts[parts.lastIndex] = last.copy(reps = last.reps - lighter)
        lighterHeld += lighter
    }

    private fun countAt(weightLb: Double, reps: Int) {
        val last = parts.lastOrNull()
        if (last == null || (last.weightLb != weightLb && parts.size < SetTiming.MAX_PARTS)) {
            parts += SetTiming.Part(weightLb, reps)
        } else {
            parts[parts.lastIndex] = SetTiming.Part(minOf(last.weightLb, weightLb), last.reps + reps)
        }
    }

    /** The next set's break starts as the weight went off, or goes off if it is still on. */
    private fun endSet(nowMs: Long) {
        endsAtRelease = weightWasOn && repsThisEngagement
        previousEnd = if (endsAtRelease) nowMs else lastOff
    }

    /**
     * The set counted in [setCountId] was logged by another client, which leaves its reps held: its time is used up.
     * If the next count started while it saved, that one's break starts where the logged set ended, and it keeps none
     * of that set's time if it went on from it. Not if another workout started meanwhile (not [sameWorkout]): its
     * first set has no break.
     */
    fun logged(setCountId: Long, nowMs: Long, sameWorkout: Boolean = true) {
        if (setCountId == replacedCountId && setCountId != countId) {
            if (sameWorkout && replacedEnd != NONE) previousEnd = replacedEnd
            replacedEnd = NONE
            if (resumedOn != NONE) {
                firstOn = resumedOn
                firstRep = resumedRep
                pausedMs = 0L
                resumedOn = NONE
                dropFirst(resumedAfterReps - resumedAfterLighter)
                lighterHeld -= resumedAfterLighter
            }
            return
        }
        if (setCountId != countId || firstOn == NONE) return
        endSet(nowMs)
        clear(lastCounted)
        if (weightWasOn) engagedAt = nowMs
        if (!sameWorkout) forgetBreak()
    }

    /** A workout started: what came before isn't its first set's break. */
    fun startWorkout() {
        previousEnd = NONE
        replacedEnd = NONE
        endsAtRelease = false
        clear(lastCounted)
    }

    /** Another workout took over with its lifter's set under way: that set stays timed, without a break. */
    fun forgetBreak() {
        previousEnd = NONE
        replacedEnd = NONE
        endsAtRelease = false
    }

    /** The first set's setup time starts, with no set before it. */
    fun startBreak(nowMs: Long) {
        if (previousEnd == NONE) previousEnd = nowMs
    }

    /** A set done off the Tonal was logged: it isn't timed, and the next set's break starts here. */
    fun setDoneOffTonal(nowMs: Long) {
        previousEnd = nowMs
        endsAtRelease = false
        clear(lastCounted)
    }

    /** The set under way or just released, as counted in [setCountId]; null if none was lifted. */
    fun take(setGeneration: Long, setCountId: Long, nowMs: Long): SetTiming? = when {
        setGeneration != generation -> null
        setCountId == countId -> timing(if (weightWasOn && repsThisEngagement) nowMs else lastOff)
        setCountId == replacedCountId -> replaced
        else -> null
    }

    private fun timing(end: Long): SetTiming? {
        if (firstOn == NONE || end == NONE) return null
        return SetTiming(
            workSec = seconds(end - firstOn - pausedMs),
            pausedSec = seconds(pausedMs).takeIf { it > 0.0 },
            repsSec = seconds(lastRep - firstRep),
            breakSec = if (previousEnd == NONE) null else seconds(firstOn - previousEnd),
            parts = parts.toList().takeIf { it.size > 1 }
        )
    }

    private fun dropFirst(reps: Int) {
        var over = reps
        while (over > 0 && parts.isNotEmpty()) {
            val first = parts.removeAt(0)
            if (first.reps > over) parts.add(0, first.copy(reps = first.reps - over))
            over -= first.reps
        }
    }

    private fun clear(counted: Int) {
        firstOn = NONE
        lastOff = NONE
        firstRep = NONE
        lastRep = NONE
        resumedOn = NONE
        pausedMs = 0L
        repsThisEngagement = false
        lastCounted = counted
        parts.clear()
        lighterHeld = 0
    }

    private fun seconds(ms: Long) = Math.round(ms.coerceAtLeast(0L) / 100.0) / 10.0

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}

/**
 * How a set whose weight changed partway is saved: at its lightest weight, which every rep was done at or above, with
 * the volume really lifted. So a record, or a reader that doesn't know [SetTiming.parts], never sees reps at a weight
 * they weren't done at. Mirrors server-app's `mixedWeightSet`.
 */
object MixedWeightSet {
    data class Saved(val weightLb: Double, val volumeLb: Double, val parts: List<SetTiming.Part>) {
        /** The reps before those at the weight the set ended at. */
        val earlierReps: Int get() = parts.dropLast(1).sumOf { it.reps }

        /** What is stored with the set: null when all its reps are at [weightLb] after all. */
        val storedParts: List<SetTiming.Part>? get() = parts.takeIf { p -> p.any { it.weightLb != weightLb } }
    }

    /**
     * Null unless the weight changed during the set. The [reps] full-weight reps logged can still be at one weight (the
     * others corrected away, or lightened by an assist): that one is the set's, not the one it ended at.
     */
    fun of(parts: List<SetTiming.Part>?, reps: Int): Saved? {
        if (parts == null || parts.size < 2) return null
        val fitted = fit(parts, reps)
        if (fitted.isEmpty()) return null
        return Saved(fitted.minOf { it.weightLb }, fitted.sumOf { it.weightLb * it.reps }, fitted)
    }

    /** [parts] summing to [reps]: a correction made by hand is taken from, or added to, the end. */
    fun fit(parts: List<SetTiming.Part>, reps: Int): List<SetTiming.Part> {
        val out = parts.filterTo(ArrayList()) { it.reps > 0 }
        var over = out.sumOf { it.reps } - reps.coerceAtLeast(0)
        while (over > 0) {
            val last = out.removeAt(out.lastIndex)
            if (last.reps > over) out += last.copy(reps = last.reps - over)
            over = (over - last.reps).coerceAtLeast(0)
        }
        if (over < 0 && out.isNotEmpty()) out[out.lastIndex] = out.last().let { it.copy(reps = it.reps - over) }
        return out
    }
}
