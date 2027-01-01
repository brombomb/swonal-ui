package com.swonal.kiosk.model

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/** Whether left and right should match: any lift on the bar, or both arms together. [accessory] is the one in use, which the lifter may have picked. */
fun armsShouldMatch(ex: Exercise?, accessory: String? = ex?.accessory): Boolean =
    ex == null || accessory.equals("BAR", ignoreCase = true) || SidesLabel.sidesOf(ex) == ExerciseFields.SIDES_TOGETHER

/**
 * How far and how fast each arm pulled through the set, for the two graphs. Fixed size: it holds the whole set by
 * halving its detail when full, so a frame never allocates. On screen only, never saved.
 */
class ArmTrace {
    val leftRange = FloatArray(CAP)
    val rightRange = FloatArray(CAP)
    val leftSpeed = FloatArray(CAP)
    val rightSpeed = FloatArray(CAP)

    /** Whether the arms should match in this set (see [armsShouldMatch]). Kept with it: the next exercise may differ. */
    var even = false
    var size = 0
        private set

    /** Frames each point stands for. */
    var perPoint = 1
        private set
    private var held = 0
    private var baseL = Float.NaN
    private var baseR = Float.NaN
    private var prevL = 0f
    private var prevR = 0f
    private var sL = 0f
    private var sR = 0f
    var peakRange = 0f
        private set
    var peakSpeed = 0f
        private set
    private var repL = 0f
    private var repR = 0f
    private var reps = 0
    private var pullL = false
    private var pullR = false
    private var lastL = 0f
    private var lastR = 0f

    /** Each arm's fastest pull in the last finished rep, in the board's unit. */
    var lastRepLeft = 0f
        private set
    var lastRepRight = 0f
        private set

    /** Far enough for [oneCable] to say something. */
    val moved: Boolean get() = max(peakLeft, peakRight) > ONE_CABLE_CM

    /** Only one cable was pulled so far: one arm still as the other moved well past where it could be just ahead. */
    val oneCable: Boolean get() = max(peakLeft, peakRight) > ONE_CABLE_CM && minOf(peakLeft, peakRight) < 0.15f * max(peakLeft, peakRight)
    private var peakLeft = 0f
    private var peakRight = 0f

    /** Points the graph's full width stands for: ten seconds at least, so the first rep isn't stretched across it. */
    val span: Int get() = max(size, FRAMES_MIN / perPoint)

    /**
     * One telemetry frame. Records while the weight is on; a new lift starts over unless [setReps] says the set goes on.
     * With the cables still, frames repeat and never arrive here: [nowMs] tells how long that took, so a hold keeps its
     * length. [corrected]: the lifter changed the count by hand, so a 0 is not a set just logged. Returns whether there is
     * something new to draw.
     */
    fun onFrame(frame: TelemetryFrame, weightOn: Boolean, setReps: Int, exercise: Exercise?, nowMs: Long, corrected: Boolean = false): Boolean {
        if (!weightOn) {
            // A hold right up to the weight going off: no frame came to show how long it was
            val held = recording && frame.live && addHeld(nowMs) > 0
            recording = false
            return held
        }
        if (!recording) {
            recording = true
            if (setReps == 0) reset()
        } else if (setReps == 0 && seenReps > 0 && !corrected) {
            // Logged with the weight still on: this is the next set
            reset()
        } else {
            addHeld(nowMs)
        }
        lastMs = nowMs
        if (setReps > 0 || !corrected) seenReps = setReps
        heldLeft = frame.leftCable.position
        heldRight = frame.rightCable.position
        heldLeftVel = frame.leftCable.velocity
        heldRightVel = frame.rightCable.velocity
        add(frame.leftCable.position, frame.rightCable.position, frame.leftCable.velocity, frame.rightCable.velocity, frame.repCount)
        // One handle used on a move for two: the arm at rest is not behind
        even = armsShouldMatch(exercise, frame.accessory) && (frame.accessory.equals("BAR", ignoreCase = true) || !oneCable)
        return true
    }

    /** The frames since the last one, which stood still. Returns how many. */
    private fun addHeld(nowMs: Long): Int {
        val missed = ((nowMs - lastMs) / FRAME_MS - 1).coerceIn(0L, HOLD_MAX).toInt()
        repeat(missed) { add(heldLeft, heldRight, heldLeftVel, heldRightVel, reps) }
        return missed
    }

    /** Not a replayed or a lost link's frame: those don't say when the weight went off. */
    private val TelemetryFrame.live: Boolean get() = !snapshot && !linkLost

    private var recording = false
    private var lastMs = 0L
    private var seenReps = 0

    // The last frame, which stands until the next one
    private var heldLeft = 0.0
    private var heldRight = 0.0
    private var heldLeftVel = 0.0
    private var heldRightVel = 0.0

    fun reset() {
        size = 0
        perPoint = 1
        held = 0
        pullL = false
        pullR = false
        baseL = Float.NaN
        baseR = Float.NaN
        sL = 0f
        sR = 0f
        peakRange = 0f
        peakLeft = 0f
        peakRight = 0f
        peakSpeed = 0f
        repL = 0f
        repR = 0f
        reps = 0
        lastRepLeft = 0f
        lastRepRight = 0f
    }

    fun add(left: Double, right: Double, leftVel: Double, rightVel: Double, repCount: Int) {
        val l = left.toFloat()
        val r = right.toFloat()
        if (baseL.isNaN()) {
            baseL = l
            baseR = r
            prevL = l
            prevR = r
            lastL = l
            lastR = r
            reps = repCount
        }
        // A lift begun with the cable out: what was drawn is moved up to the new resting place
        if (l < baseL) {
            for (i in 0 until size) leftRange[i] += baseL - l
            peakLeft += baseL - l
            baseL = l
            peakRange = highest()
        }
        if (r < baseR) {
            for (i in 0 until size) rightRange[i] += baseR - r
            peakRight += baseR - r
            baseR = r
            peakRange = highest()
        }
        peakLeft = max(peakLeft, l - baseL)
        peakRight = max(peakRight, r - baseR)
        // The pull only: the way back is left at zero, so a rep is one hump.
        // Which way is taken from the last [STILL] of movement, however many frames that took: a slow pull counts too.
        if (abs(l - prevL) > STILL) {
            pullL = l > prevL
            prevL = l
        }
        if (abs(r - prevR) > STILL) {
            pullR = r > prevR
            prevR = r
        }
        // The way back stops counting at once, before it is far enough to turn [pullL] off.
        val vl = if (pullL && l >= lastL) abs(leftVel).toFloat() else 0f
        val vr = if (pullR && r >= lastR) abs(rightVel).toFloat() else 0f
        lastL = l
        lastR = r
        sL = max(sL, vl)
        sR = max(sR, vr)
        repL = max(repL, vl)
        repR = max(repR, vr)
        if (repCount != reps) {
            if (repCount > reps) {
                lastRepLeft = repL
                lastRepRight = repR
            }
            reps = repCount
            repL = 0f
            repR = 0f
        }
        if (++held < perPoint) return
        held = 0
        if (size == CAP) halve()
        leftRange[size] = l - baseL
        rightRange[size] = r - baseR
        leftSpeed[size] = sL
        rightSpeed[size] = sR
        peakRange = max(peakRange, max(leftRange[size], rightRange[size]))
        peakSpeed = max(peakSpeed, max(sL, sR))
        size++
        sL = 0f
        sR = 0f
    }

    private fun highest(): Float {
        var top = 0f
        for (i in 0 until size) top = max(top, max(leftRange[i], rightRange[i]))
        return top
    }

    private fun halve() {
        for (i in 0 until CAP / 2) {
            leftRange[i] = max(leftRange[2 * i], leftRange[2 * i + 1])
            rightRange[i] = max(rightRange[2 * i], rightRange[2 * i + 1])
            leftSpeed[i] = max(leftSpeed[2 * i], leftSpeed[2 * i + 1])
            rightSpeed[i] = max(rightSpeed[2 * i], rightSpeed[2 * i + 1])
        }
        size = CAP / 2
        perPoint *= 2
    }

    companion object {
        const val CAP = 600
        private const val FRAMES_MIN = 300
        private const val FRAME_MS = 33L

        /** Five minutes of frames: the longest hold made up for in one go. */
        private const val HOLD_MAX = 9_000L
        private const val STILL = 0.15f
        private const val ONE_CABLE_CM = 12f
    }
}

/**
 * One arm's line as it is drawn: [ArmTrace]'s points without the steps the motor's readings come in. For the picture
 * only: every number shown or saved comes from the readings themselves. Nothing is allocated once it is made.
 */
class ArmCurve {
    /** The line, as many points as were given to [draw]. */
    var line = FloatArray(ArmTrace.CAP)
        private set
    private var spare = FloatArray(ArmTrace.CAP)
    private val weights = FloatArray(REACH_MAX + 1)

    /** Smooths the first [size] of [v], each [perPoint] frames long. Returns the line's highest point. */
    fun draw(v: FloatArray, size: Int, perPoint: Int, speed: Boolean): Float {
        v.copyInto(line, 0, 0, size)
        if (speed) {
            // A pull's speed drops out for a few frames when the cable's steps are small: fill those gaps, then drop lone blips.
            val gap = (GAP / perPoint).roundToInt()
            val blip = (BLIP / perPoint).roundToInt()
            widen(size, gap, up = true)
            widen(size, gap, up = false)
            widen(size, blip, up = false)
            widen(size, blip, up = true)
        }
        return blur(size, (if (speed) SPEED_BLUR else RANGE_BLUR) / perPoint)
    }

    /** Each point becomes the highest (or lowest) within [reach] of it. */
    private fun widen(size: Int, reach: Int, up: Boolean) {
        if (reach == 0) return
        for (i in 0 until size) {
            var x = line[i]
            for (j in max(0, i - reach)..minOf(size - 1, i + reach)) x = if (up) max(x, line[j]) else minOf(x, line[j])
            spare[i] = x
        }
        swap()
    }

    /** Averages each point with its neighbours, nearer ones counting more. Before the set is zero, after it the last point. */
    private fun blur(size: Int, width: Float): Float {
        val reach = ceil(2.5f * width).toInt().coerceIn(1, REACH_MAX)
        var total = 0f
        for (j in 0..reach) {
            weights[j] = exp(-j * j / (2f * width * width))
            total += if (j == 0) weights[j] else 2 * weights[j]
        }
        var top = 0f
        for (i in 0 until size) {
            var x = 0f
            for (j in -reach..reach) if (i + j >= 0) x += weights[abs(j)] * line[minOf(i + j, size - 1)]
            spare[i] = x / total
            top = max(top, spare[i])
        }
        swap()
        return top
    }

    private fun swap() {
        val was = line
        line = spare
        spare = was
    }

    private companion object {
        // In frames, 30 a second.
        const val GAP = 3f
        const val BLIP = 2f
        const val SPEED_BLUR = 3.5f
        const val RANGE_BLUR = 2.2f
        const val REACH_MAX = 9
    }
}

/** Where the two arms' lines are close enough to be drawn as one. For the picture only, as [ArmCurve]. */
object ArmsTogether {
    /** Of the graph's height: apart from this gap on, and together again only once well inside it, so it can't flicker. */
    private const val APART = 0.08f
    private const val TOGETHER = 0.05f

    /** Frames one arm may be behind the other, 30 a second: on a steep pull that is a wide gap between touching lines. */
    private const val LAG = 2f

    /**
     * Fills [out] for the first [size] points of [l] and [r], drawn up to [top], and puts both lines on their middle
     * where they are together.
     */
    fun join(l: FloatArray, r: FloatArray, size: Int, perPoint: Int, top: Float, out: BooleanArray) {
        val lag = (LAG / perPoint).roundToInt()
        var together = true
        for (i in 0 until size) {
            // The newest points stay as the one before: whether an arm is only behind shows in the next frames.
            if (i + lag < size) {
                val gap = max(away(l[i], r, i, lag), away(r[i], l, i, lag))
                together = gap <= top * (if (together) APART else TOGETHER)
            }
            out[i] = together
        }
        for (i in 0 until size) if (out[i]) {
            val mid = (l[i] + r[i]) / 2f
            l[i] = mid
            r[i] = mid
        }
    }

    /** How far [x] is outside what [other] goes through within [lag] points of [i]. */
    private fun away(x: Float, other: FloatArray, i: Int, lag: Int): Float {
        var low = other[i]
        var high = low
        for (j in max(0, i - lag)..i + lag) {
            low = minOf(low, other[j])
            high = max(high, other[j])
        }
        return max(0f, max(low - x, x - high))
    }
}
