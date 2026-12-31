package com.swonal.kiosk.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Sees the first rep of an engagement in the cable positions. The V1 board's rep count stays 0 through
 * rep 1 and jumps to 2 at the top of rep 2, so without this a one-rep set reads 0.
 *
 * A rep is one cable going out and back (curl, press) or in and back out (squat) to where it was: a
 * place it started from, stopped at or turned at. Positions are the board's, in 0.1 in.
 * - At least [MIN_TRAVEL] each way, back at least [MIN_RETURN] of the way out, and ending within
 *   max([SLOP], 1 − [MIN_RETURN] of it) of where it began. Pulling out to the start position is
 *   never undone, so it is no cycle.
 * - [MIN_TRAVEL] is well over the board's own shortest move: swaying or shifting the stance under
 *   load moves a cable 2 to 3 in and back, and a false 1 held at weight off is gone on from. So rep 1
 *   of a short move (calf raise, shrug) is left to the board, as late as without this.
 * - It counts only once the cable turns ([TURN]) or stops ([STOP_MS]) there: a handle on its way back
 *   to the arm only passes through.
 * - The cable stays at least [HOME] out all the way. A pull from the arm and back reads the same as
 *   putting the handle back, so such a rep is left to the board. The zero the board measures from is
 *   never short of the arm, so a reading of [HOME] is at least that far out.
 * - One exception, for a lifter seated close to the machine, whose start position is only 2 to 5 in
 *   out: a rep out and back from where the weight came on, if the cable was still there for
 *   [NEAR_START_MS] first, goes [NEAR_TRAVEL] from there, stays at least [NEAR] out all the way, ends
 *   within [SLOP] of it (before or after the slack was drawn in), and then stays there for
 *   [NEAR_HOLD_MS] or pulls out [MIN_TRAVEL] again. A handle going back into the arm does neither. One held still short of it for that long
 *   on its way in reads as a rep.
 *
 * At most one rep per engagement, and none once the board counts. Anything that makes the positions
 * or the set doubtful ([onFrame]'s `blocked`, a frame gap, a set that changed) gives up until the
 * weight is next off. In doubt it sees nothing: the board's count still comes. Nothing here sends
 * anything to the motor.
 *
 * Pure Kotlin, no allocation per frame (30 Hz). Not thread-safe: SwonalRepository calls it under its
 * telemetry lock.
 */
class FirstRepDetector {
    /** One cable's path as the places it turned or stopped at, oldest first; the first is where it was at engage. */
    private class Cable {
        private val pivots = DoubleArray(MAX_PIVOTS)
        private var size = 0
        private var direction = 0
        private var extreme = 0.0
        private var stillAt = 0.0
        private var stillSinceMs = 0L
        private var engagedAt = 0.0
        private var engagedAtMs = 0L
        // Where the path starts, for a rep from a start position near the arm
        private var startPos = 0.0
        private var startMs = 0L
        private var startHeld = false
        private var leftStart = false
        private var low = 0.0
        private var high = 0.0
        /** The nearest to the arm it has been since it came back to the start, or NaN before that. */
        private var backAt = Double.NaN
        /** Since when it has been near the start again without a break. */
        private var backSinceMs = 0L

        fun start(pos: Double, nowMs: Long) {
            engagedAt = pos
            engagedAtMs = nowMs
            restart(pos, nowMs)
        }

        private fun restart(pos: Double, nowMs: Long) {
            pivots[0] = pos
            size = 1
            direction = 0
            extreme = pos
            stillAt = pos
            stillSinceMs = nowMs
            startPos = pos
            startMs = nowMs
            startHeld = false
            leftStart = false
            low = pos
            high = pos
            backAt = Double.NaN
        }

        /** Returns true when this frame completes a rep. */
        fun onFrame(pos: Double, nowMs: Long): Boolean {
            // The weight coming on draws the slack in a little: that is where the path starts
            if (size == 1 && nowMs - engagedAtMs < SLACK_MS && pos < pivots[0] && engagedAt - pos <= SLACK) {
                restart(pos, nowMs)
                return false
            }
            var completed = false
            if (direction == 0) {
                if (abs(pos - pivots[0]) >= TURN) {
                    direction = if (pos > pivots[0]) 1 else -1
                    extreme = pos
                }
            } else if ((pos - extreme) * direction > 0) {
                extreme = pos
            } else if ((extreme - pos) * direction >= TURN) {
                completed = add(extreme)
                direction = -direction
                extreme = pos
            }
            if (abs(pos - stillAt) > TURN) {
                stillAt = pos
                stillSinceMs = nowMs
            } else if (nowMs - stillSinceMs >= STOP_MS) {
                completed = add(pos) || completed
            }
            return isNearArmRep(pos, nowMs) || completed
        }

        /** The exception to [HOME]: out from a start held near the arm and back to it. */
        private fun isNearArmRep(pos: Double, nowMs: Long): Boolean {
            low = min(low, pos)
            high = max(high, pos)
            if (!leftStart) {
                if (abs(pos - startPos) <= TURN) startHeld = nowMs - startMs >= NEAR_START_MS
                else leftStart = true
            }
            if (!startHeld || startPos >= HOME + SLOP || low < NEAR || startPos - low > SLOP) return false
            if (pos - backAt >= MIN_TRAVEL) return true
            val travel = high - startPos
            val top = min(engagedAt, startPos + NEAR_SLACK) + SLOP
            if (travel < NEAR_TRAVEL || pos < startPos - SLOP || pos > top || high - pos < travel * MIN_RETURN) {
                backSinceMs = nowMs
                return false
            }
            backAt = if (backAt.isNaN()) pos else min(backAt, pos)
            return nowMs - max(stillSinceMs, backSinceMs) >= NEAR_HOLD_MS
        }

        private fun add(pos: Double): Boolean {
            if (abs(pos - pivots[size - 1]) < TURN) return false
            if (size == MAX_PIVOTS) {
                System.arraycopy(pivots, 1, pivots, 0, MAX_PIVOTS - 1)
                size--
            }
            pivots[size++] = pos
            return isCycle()
        }

        /** Whether the newest pivot ends a rep that began at an earlier one. */
        private fun isCycle(): Boolean {
            val end = pivots[size - 1]
            var low = end
            var high = end
            for (i in size - 2 downTo 0) {
                val begin = pivots[i]
                low = min(low, begin)
                high = max(high, begin)
                if (low < HOME) return false
                val out = high - begin
                val inward = begin - low
                val travel = max(out, inward)
                if (travel < MIN_TRAVEL) continue
                val slop = max(SLOP, travel * (1 - MIN_RETURN))
                val back = if (out >= inward) high - end else end - low
                if (min(out, inward) <= slop && abs(end - begin) <= slop &&
                    back >= travel * MIN_RETURN
                ) return true
            }
            return false
        }
    }

    private val left = Cable()
    private val right = Cable()
    /** The weight has been seen off, so the next frame with it on starts an engagement. */
    private var armed = false
    private var engaged = false
    private var done = false
    private var setKey: String? = null
    private var setGeneration = 0L
    private var lastFrameAtMs = 0L

    /**
     * One live frame; [nowMs] monotonic. [blocked]: the positions can't be trusted or the set takes no
     * cable rep. [boardReps]: the board's raw count. [setKey] and [setGeneration]: the set it belongs to.
     * Returns true on the one frame that completes the engagement's first rep.
     */
    fun onFrame(
        nowMs: Long, weightOn: Boolean, blocked: Boolean, boardReps: Int, setKey: String, setGeneration: Long,
        leftPos: Double, rightPos: Double
    ): Boolean {
        if (!weightOn) {
            armed = true
            engaged = false
            return false
        }
        if (!engaged) {
            engaged = true
            done = !armed
            armed = false
            this.setKey = setKey
            this.setGeneration = setGeneration
            left.start(leftPos, nowMs)
            right.start(rightPos, nowMs)
        } else if (nowMs - lastFrameAtMs > MAX_GAP_MS) {
            done = true
        }
        lastFrameAtMs = nowMs
        if (blocked || boardReps > 0 || setKey != this.setKey || setGeneration != this.setGeneration) done = true
        if (done) return false
        val l = left.onFrame(leftPos, nowMs)
        val r = right.onFrame(rightPos, nowMs)
        done = l || r
        return done
    }

    /** The telemetry source changed: nothing until the weight is next off. */
    fun giveUp() {
        done = true
        armed = false
    }

    companion object {
        /** The shortest first rep seen: 4 in. */
        const val MIN_TRAVEL = 40.0
        /** How far from where it began a rep may always end: 1.5 in. */
        const val SLOP = 15.0
        const val MIN_RETURN = 0.75
        const val HOME = 60.0
        /** Seated sets began at 1.85 in and came back to 2.2 in; a handle put back in the arm read up to 0.9 in. */
        const val NEAR = 15.0
        /** Longer than [MIN_TRAVEL]: a grip or seat adjusted there moves a handle a few inches, seated reps over 20 in. */
        const val NEAR_TRAVEL = 80.0
        /** How much of the slack drawn in counts for where a rep may end: 0.4 to 0.75 in was seen. */
        const val NEAR_SLACK = 10.0
        /** Lifters pull 0.35 to 0.7 s after the slack is in. */
        const val NEAR_START_MS = 250L
        const val NEAR_HOLD_MS = 1_000L
        const val TURN = 5.0
        const val STOP_MS = 400L
        const val SLACK = 25.0
        const val SLACK_MS = 1_000L
        const val MAX_GAP_MS = 1_000L
        private const val MAX_PIVOTS = 24
    }
}
