package com.swonal.kiosk.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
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
    /** Each counted rep as the cables moved. Saved apart (set_logs `reps_json`), so lists of sets stay small. */
    @Transient val reps: List<RepRow>? = null,
    /** Both cables through the whole set ([CableTrace]). Saved apart too, in a table of its own. */
    @Transient val trace: String? = null
) {
    private fun isValid(): Boolean =
        listOf(workSec, pausedSec, repsSec, breakSec).all { it == null || it >= 0.0 } &&
            (plannedBreakSec ?: 0) >= 0 && (breakKind == null || breakKind == SETUP || breakKind == REST)

    fun toJson(): String = SwonalJson.encodeToString(this)

    companion object {
        const val SETUP = "setup"
        const val REST = "rest"
        const val MAX_JSON = 4_000

        fun parse(json: String?): SetTiming? =
            json?.takeIf { it.length <= MAX_JSON }?.let { runCatching { SwonalJson.decodeFromString<SetTiming>(it) }.getOrNull() }
                ?.takeIf { it.isValid() }
    }
}

/**
 * Times the set [SetRepTracker] counts, from live frames. Only engagements that counted a rep belong to a set, so
 * trying the weight during a break is still the break. Allocates nothing per frame. Not thread-safe:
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
    /** When the weight went off after the last set. */
    private var previousEnd = NONE
    /** The last set was logged with the weight still on: its end moves to when that goes off. */
    private var endsAtRelease = false

    private class CountedPull(val rep: Int, val weightLb: Double, val pull: RepMotion.Pull)
    private val motion = RepMotion()
    private val pulls = ArrayList<CountedPull>()
    private val trace = CableTrace()

    /**
     * [carriedReps]: reps the count held goes on from after a pause ([SetRepTracker.carriedReps]). [left], [right]: how far
     * out each cable is, in the motor board's own unit (a tenth of an inch).
     */
    fun onFrame(
        weightOn: Boolean, countedReps: Int, setGeneration: Long, setCountId: Long, nowMs: Long, carriedReps: Int = 0,
        weightLb: Double = 0.0, left: Double = Double.NaN, right: Double = Double.NaN
    ) {
        if (weightOn) {
            if (!weightWasOn) motion.restart()
            motion.onFrame(left, right, nowMs)
        }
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
            } else {
                clear(0, repCounted = true)
                // Started over with the weight still on: the new count's work starts here
                if (startedOver && weightOn && weightWasOn) engagedAt = nowMs
            }
        }
        if (weightOn && !weightWasOn) {
            engagedAt = nowMs
            repsThisEngagement = false
            // Trying the weight before the set isn't part of it
            if (firstOn == NONE) trace.clear()
        }
        if (weightOn) trace.add(left, right, nowMs)
        if (countedReps > lastCounted && engagedAt != NONE) {
            endsAtRelease = false
            if (!repsThisEngagement) {
                repsThisEngagement = true
                if (firstOn == NONE) firstOn = engagedAt else if (lastOff != NONE) pausedMs += (engagedAt - lastOff).coerceAtLeast(0L)
            }
            if (firstRep == NONE) firstRep = nowMs
            lastRep = nowMs
            val counted = motion.counted(countedReps - lastCounted)
            counted.forEachIndexed { i, p -> if (pulls.size < RepRow.MAX_ROWS) pulls += CountedPull(countedReps - counted.size + 1 + i, weightLb, p) }
        }
        lastCounted = countedReps
        if (!weightOn && weightWasOn) {
            if (repsThisEngagement) lastOff = nowMs else if (endsAtRelease) previousEnd = nowMs
            endsAtRelease = false
        }
        weightWasOn = weightOn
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
            reps = rows().takeIf { it.isNotEmpty() },
            trace = trace.toJson(firstOn)
        )
    }

    private fun rows(): List<RepRow> {
        // A move that starts at the top comes down before its first lift: each way down belongs to the lift after it.
        // One from before the set (its weight was on already) says nothing about it.
        val first = pulls.firstOrNull()?.pull
        val fromTop = first != null && first.dropBefore >= RepMotion.DOWN * first.rise && first.startMs - first.bottomMs - first.lowerBeforeMs >= firstOn
        return pulls.map { c ->
            val p = c.pull
            RepRow(
                rep = c.rep, at = seconds(p.startMs - firstOn), lift = fine(p.topMs - p.startMs) ?: 0.0,
                lower = fine(if (fromTop) p.lowerBeforeMs else motion.lowerMs(p)),
                top = if (motion.hasLeftTop(p)) fine(p.leaveTopMs - p.topMs) else null, bottom = if (p.bottomMs != NONE && p.startMs - p.bottomMs >= firstOn) fine(p.bottomMs) else null,
                weightLb = c.weightLb,
                leftRange = tenth(p.leftHigh - p.leftLow), rightRange = tenth(p.rightHigh - p.rightLow),
                leftPeak = tenth(p.leftPeak), rightPeak = tenth(p.rightPeak)
            )
        }
    }

    private fun fine(ms: Long): Double? = if (ms == NONE) null else Math.round(ms.coerceAtLeast(0L) / 10.0) / 100.0
    private fun tenth(v: Double) = Math.round(v * 10.0) / 10.0

    /** [repCounted]: the new count starts with a rep, whose pull is over already. */
    private fun clear(counted: Int, repCounted: Boolean = false) {
        firstOn = NONE
        lastOff = NONE
        firstRep = NONE
        lastRep = NONE
        resumedOn = NONE
        pausedMs = 0L
        repsThisEngagement = false
        lastCounted = counted
        pulls.clear()
        motion.startOver(keepLast = repCounted)
        // A count that starts over before its first rep is timed from the weight coming on, so is the trace
        if (weightWasOn && engagedAt != NONE) trace.dropBefore(engagedAt) else trace.clear()
    }

    private fun seconds(ms: Long) = Math.round(ms.coerceAtLeast(0L) / 100.0) / 10.0

    private companion object {
        const val NONE = Long.MIN_VALUE
    }
}
