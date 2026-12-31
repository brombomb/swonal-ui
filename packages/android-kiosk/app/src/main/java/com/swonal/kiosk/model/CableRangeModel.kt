package com.swonal.kiosk.model

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * What the cable bars' bottom and top stand for: a cable at its zero reads empty, [span] further out
 * reads full. Positions are the frame's (tenths of an inch from the arm). Each side has its own zero
 * (the handles don't rest at quite the same length); the span is shared, so the same pull is the same
 * height left and right. [ARM] is the scale before anything is known: how far out the handle is.
 */
data class CableScale(val leftZero: Double, val rightZero: Double, val span: Double) {
    companion object {
        val ARM = CableScale(0.0, 0.0, Units.MAX_CABLE_POSITION)
    }
}

/**
 * Finds the lifter's own range from the cable positions of the current set, for display only: nothing
 * is sent to the motor and no safety decision reads this.
 *
 * - The bottom of a bar is the cable-in end of the rep, the top the cable-out end, for every move: out
 *   is the direction that lifts the weight, so a curl starts empty and a squat stands up to full.
 * - Before anything is known the scale is [CableScale.ARM].
 * - Where a cable is when the weight turns on, away from the arm, is the start: the zero moves there and
 *   the span stays. A later place it lies still replaces it only further in. A first move inwards from it (a squat) makes
 *   that rest the top instead.
 * - Once the cable has gone there and back (two strokes), the smaller stroke is the range: its in end is
 *   the zero, its length the span. So a pull from the arm to the start, or letting the handles back
 *   afterwards, isn't taken for a rep. The zero follows the latest rep; the span is the set's largest.
 * - Weight off keeps the range once a rep is known (only the strokes in progress are dropped); a new set ([SetRepTracker.generation])
 *   drops everything.
 *
 * Pure Kotlin, not thread-safe (SwonalRepository calls it under its telemetry lock). [scale] is a new
 * object only when it changes.
 */
class CableRangeModel {
    var scale: CableScale = CableScale.ARM
        private set

    private val left = Side()
    private val right = Side()
    /** The largest rep of the set on either side, or 0 while none is known. */
    private var repSpan = 0.0
    private var generation: Long? = null

    /** One live frame. [weightOn] false also for a frame that is no evidence of movement (link lost). */
    fun onFrame(weightOn: Boolean, leftPos: Double, rightPos: Double, setGeneration: Long, nowMs: Long) {
        if (generation != setGeneration) {
            generation = setGeneration
            repSpan = 0.0
            left.reset()
            right.reset()
        }
        if (weightOn) {
            left.onPosition(leftPos, nowMs)
            right.onPosition(rightPos, nowMs)
        } else {
            left.release()
            right.release()
        }
        val leftZero = left.zero
        val rightZero = right.zero
        val span = if (repSpan > 0.0) repSpan else CableScale.ARM.span
        if (leftZero != scale.leftZero || rightZero != scale.rightZero || span != scale.span) {
            scale = CableScale(leftZero, rightZero, span)
        }
    }

    private inner class Side {
        var zero = 0.0
            private set
        private var rest = Double.NaN
        /** Has been out from [rest]: coming in past it then is the end of a rep, not a move that goes in first. */
        private var wentOut = false
        private var learned = false

        private var stillAt = Double.NaN
        private var stillSinceMs = 0L

        /** Where the stroke in progress began, its furthest point so far, and its direction (0: none yet). */
        private var from = Double.NaN
        private var extreme = 0.0
        private var direction = 0
        /** The finished stroke before this one: its in end and length (0: none). */
        private var lastIn = 0.0
        private var lastLength = 0.0

        fun reset() {
            learned = false
            startAt(0.0)
            release()
        }

        /** Takes [position] as the start, or none if that is at the arm. */
        private fun startAt(position: Double) {
            val out = position > AT_ARM
            zero = if (out) position else 0.0
            rest = if (out) position else Double.NaN
            wentOut = false
        }

        /**
         * The weight is off. With no rep of the set known on either side the bar shows how far out the handle is
         * again; else a side at rest stays empty.
         */
        fun release() {
            if (repSpan == 0.0) startAt(0.0)
            stillAt = Double.NaN
            from = Double.NaN
            direction = 0
            lastLength = 0.0
        }

        fun onPosition(position: Double, nowMs: Long) {
            val engaging = from.isNaN()
            followStrokes(position)
            if (learned) return
            // Weight turned on with the handle out: a start already, as the first pull often follows at once.
            if (engaging) startAt(position)
            if (stillAt.isNaN() || abs(position - stillAt) > STILL_BAND) {
                stillAt = position
                stillSinceMs = nowMs
            } else if (nowMs - stillSinceMs >= STILL_MS && position > AT_ARM && (rest.isNaN() || position < rest - STILL_BAND)) {
                startAt(position)
            }
            // Gone well in from the rest before any rep: the rest was the top (a squat stood up).
            if (rest.isNaN()) return
            if (position > rest + TURN) wentOut = true
            if (!wentOut && position < rest - INWARD) zero = max(0.0, rest - CableScale.ARM.span)
        }

        private fun followStrokes(position: Double) {
            if (from.isNaN()) {
                from = position
                extreme = position
                return
            }
            if (direction == 0) {
                if (abs(position - from) >= TURN) {
                    direction = if (position > from) 1 else -1
                    extreme = position
                }
                return
            }
            if ((position - extreme) * direction > 0) {
                extreme = position
            } else if ((extreme - position) * direction >= TURN) {
                onStroke(min(from, extreme), abs(extreme - from))
                from = extreme
                extreme = position
                direction = -direction
            }
        }

        private fun onStroke(inEnd: Double, length: Double) {
            if (lastLength > 0.0) {
                val shorter = min(length, lastLength)
                val shorterIn = if (length <= lastLength) inEnd else lastIn
                // Under half the set's rep it is a wobble or a partial: it moves nothing.
                if (shorter >= MIN_REP && shorterIn > AT_ARM && shorter * 2 >= repSpan) {
                    learned = true
                    zero = shorterIn
                    repSpan = max(repSpan, shorter)
                }
            }
            lastIn = inEnd
            lastLength = length
        }
    }

    private companion object {
        // All in tenths of an inch
        /** A cable this close to the arm holds nothing: never a start. */
        const val AT_ARM = 15.0
        /** Staying within this for [STILL_MS] is lying still. */
        const val STILL_BAND = 6.0
        const val STILL_MS = 500L
        /** Coming back this far ends a stroke. */
        const val TURN = 15.0
        /** The shortest there-and-back that is a rep (a calf raise travels about 27). */
        const val MIN_REP = 25.0
        const val INWARD = 40.0
    }
}
