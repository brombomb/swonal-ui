package com.swonal.kiosk.model

import kotlinx.serialization.encodeToString
import kotlin.math.abs
import kotlin.math.max

/**
 * One counted rep as the cables moved: times in seconds, ranges and speeds in the board's own unit, a tenth of an inch
 * (measured on a Tonal V1: 66 inches read 649). The server turns them into cm. Taken from the cable positions
 * themselves (the motor link's own speed reading is smoothed for the screen). Null = not seen. Saved with the set as
 * `reps_json`, a list of [toRow]s; the server reads the same order (`setReps.ts`).
 */
data class RepRow(
    val rep: Int,
    /** The lift's start, from the set's own start. */
    val at: Double,
    val lift: Double,
    /** The way back: after the lift, or before it in a move that starts at the top (a squat). */
    val lower: Double?,
    /** Held still at the top after the lift, and at the bottom before it. */
    val top: Double?,
    val bottom: Double?,
    val weightLb: Double,
    val leftRange: Double,
    val rightRange: Double,
    val leftPeak: Double,
    val rightPeak: Double
) {
    /** The order is the format: only ever add at the end. */
    private fun toRow(): List<Double?> =
        listOf(rep.toDouble(), at, lift, lower, top, bottom, weightLb, leftRange, rightRange, leftPeak, rightPeak)

    companion object {
        const val MAX_ROWS = 150
        const val MAX_JSON = 20_000
        private const val COLUMNS = 11

        fun toJson(rows: List<RepRow>?): String? =
            rows?.takeIf { it.isNotEmpty() }?.let { SwonalJson.encodeToString(it.takeLast(MAX_ROWS).map { r -> r.toRow() }) }

        fun parse(json: String?): List<RepRow>? {
            if (json == null || json.length > MAX_JSON) return null
            val rows = runCatching { SwonalJson.decodeFromString<List<List<Double?>>>(json) }.getOrNull() ?: return null
            if (rows.isEmpty() || rows.size > MAX_ROWS) return null
            return rows.map { r ->
                if (r.size < COLUMNS || r.any { it != null && (it.isNaN() || it < 0.0 || it > 100_000.0) }) return null
                RepRow(
                    (r[0] ?: return null).toInt(), r[1] ?: return null, r[2] ?: return null, r[3], r[4], r[5],
                    r[6] ?: return null, r[7] ?: return null, r[8] ?: return null, r[9] ?: return null, r[10] ?: return null
                )
            }
        }
    }
}

/**
 * Finds each pull in the cable positions and gives the motor board's counted reps theirs ([counted]). Fed by
 * [SetTimingTracker] only while the weight is on. Allocates only when a pull starts. Not thread-safe.
 *
 * Both arms are followed as one sum, so a one-arm or an alternating rep is one pull as well. The board decides what
 * counts as a rep; it can count two at once, so the latest pulls of a real size are taken, however many it added.
 */
internal class RepMotion {
    /** One way up and what followed it. Positions are the arms' sum. */
    internal class Pull(val low: Double, val leftLow: Double, val rightLow: Double, val startMs: Long) {
        var high = low
        var leftHigh = leftLow
        var rightHigh = rightLow
        var topMs = startMs
        var leaveTopMs = startMs
        var leftPeak = 0.0
        var rightPeak = 0.0
        var loweredMs = NONE
        /** The way down and the wait before this pull, when there was one. */
        var lowerBeforeMs = NONE
        var bottomMs = NONE
        /** How far down that way was. */
        var dropBefore = 0.0
        val rise get() = high - low
    }

    private var direction = 0
    private var pull: Pull? = null
    private var before: Pull? = null
    /** Pulls of this engagement no rep was counted for yet. */
    private val open = ArrayList<Pull>()
    private var counted: Pull? = null

    private var low = 0.0
    private var lowMark = 0.0
    private var leftLow = 0.0
    private var rightLow = 0.0
    private var arrivedLowMs = 0L
    private var leaveLowMs = 0L
    private var highMark = 0.0
    private var startHigh = 0.0
    private var startLeaveMs = 0L
    private var last = Double.NaN

    private val leftAt = DoubleArray(WINDOW)
    private val rightAt = DoubleArray(WINDOW)
    private val timeAt = LongArray(WINDOW)
    private var samples = 0L

    /** The weight came on, or the positions jumped: what moved before isn't part of a rep. */
    fun restart() {
        pull?.let { it.loweredMs = lowerMs(it) }
        last = Double.NaN
        counted = null
        pull = null
        before = null
        open.clear()
        samples = 0
    }

    /**
     * Another set starts with the weight still on: what moved before isn't its. The pull under way stays, and with
     * [keepLast] the last one, which its first rep was counted for.
     */
    fun startOver(keepLast: Boolean) {
        val kept = if (keepLast) open.lastOrNull() else pull?.takeIf { direction > 0 && it in open }
        open.clear()
        kept?.let { open.add(it) }
        counted = null
    }

    fun onFrame(left: Double, right: Double, nowMs: Long) {
        if (left.isNaN() || right.isNaN()) return
        val s = left + right
        // The board can move its zero point: no arms are that fast. It reads the cables about every 0.12 s and several
        // frames repeat each reading, so a quick pull goes up in steps: judged by the readings, not the frames.
        if (last.isNaN() || abs(s - last) > JUMP) {
            restart()
            direction = 0
            startHigh = s
            startLeaveMs = nowMs
            bottomAt(s, left, right, nowMs)
        }
        val changed = s != last || samples == 0L
        last = s
        var vl = 0.0
        var vr = 0.0
        // A speed needs fresh readings: a repeated one is old by the time it is seen again.
        val since = if (samples == 0L) Long.MAX_VALUE else nowMs - timeAt[((samples - 1) % WINDOW).toInt()]
        if (changed && since >= READING_MS || since >= STILL_MS) {
            val i = (samples % WINDOW).toInt()
            // The slot about to be overwritten is the oldest reading held.
            val dt = if (samples >= WINDOW) (nowMs - timeAt[i]) / 1000.0 else 0.0
            if (dt > 0) {
                vl = (left - leftAt[i]) / dt
                vr = (right - rightAt[i]) / dt
            }
            leftAt[i] = left
            rightAt[i] = right
            timeAt[i] = nowMs
            samples++
        }
        if (direction > 0) rising(s, left, right, nowMs) else falling(s, left, right, nowMs)
        // After it, so the reading a pull starts with counts: a quick one can have no faster
        if (direction > 0) pull?.let {
            it.leftPeak = max(it.leftPeak, vl)
            it.rightPeak = max(it.rightPeak, vr)
        }
    }

    private fun bottomAt(s: Double, left: Double, right: Double, nowMs: Long) {
        low = s
        lowMark = s
        leftLow = left
        rightLow = right
        arrivedLowMs = nowMs
        leaveLowMs = nowMs
    }

    private fun rising(s: Double, left: Double, right: Double, nowMs: Long) {
        val p = pull ?: return
        if (s > highMark + STEP) {
            highMark = s
            p.topMs = nowMs
        }
        p.high = max(p.high, s)
        p.leftHigh = max(p.leftHigh, left)
        p.rightHigh = max(p.rightHigh, right)
        if (s >= p.high - STEP) p.leaveTopMs = nowMs
        if (s > p.high - TURN) return
        direction = -1
        val b = before
        if (b != null && p in open && small(p.rise, b)) {
            // A small shift at the bottom, not a pull: still the end of the one before.
            open.remove(p)
            pull = b
            before = null
            return
        }
        bottomAt(s, left, right, nowMs)
    }

    private fun falling(s: Double, left: Double, right: Double, nowMs: Long) {
        if (s < lowMark - STEP) {
            lowMark = s
            arrivedLowMs = nowMs
        }
        if (s < low) {
            low = s
            leftLow = left
            rightLow = right
        }
        if (s <= low + STEP) leaveLowMs = nowMs
        if (pull == null && s >= startHigh - STEP) startLeaveMs = nowMs
        if (s <= low + TURN) return
        direction = 1
        val p = pull
        if (p != null && small(p.high - low, p)) return // Dipped, and goes on up
        val next = Pull(low, leftLow, rightLow, leaveLowMs)
        if (p != null) {
            next.lowerBeforeMs = arrivedLowMs - p.leaveTopMs
            next.bottomMs = leaveLowMs - arrivedLowMs
            next.dropBefore = p.high - low
            p.loweredMs = next.lowerBeforeMs
        } else if (startHigh - low >= TURN) {
            next.lowerBeforeMs = arrivedLowMs - startLeaveMs
            next.bottomMs = leaveLowMs - arrivedLowMs
            next.dropBefore = startHigh - low
        }
        next.high = s
        highMark = s
        next.topMs = nowMs
        next.leaveTopMs = nowMs
        next.leftHigh = max(left, leftLow)
        next.rightHigh = max(right, rightLow)
        before = p
        pull = next
        if (open.size == MAX_OPEN) open.removeAt(0)
        open.add(next)
    }

    /** A move too small beside [p] to be one of its own. Not by size alone: calf raises follow standing up with the bar. */
    private fun small(move: Double, p: Pull) = move < minOf(PART * p.rise, SWAY)

    /** The board counted [n] more reps: their pulls, oldest first. Fewer when fewer were seen. */
    fun counted(n: Int): List<Pull> {
        // The next pull can have just begun: it is the one counted only once it is about as far as the others go.
        val finished = open.lastOrNull { it.rise >= MIN && (hasLeftTop(it) || it.dropBefore > 0.0 && it.rise >= DOWN * it.dropBefore) }
        val size = (counted ?: finished)?.rise ?: 0.0
        val real = open.filter { it.rise >= MIN && it.rise >= COUNTS * size }.takeLast(n).ifEmpty { listOfNotNull(finished) }
        val newest = real.lastOrNull() ?: return real
        repeat(open.indexOf(newest) + 1) { open.removeAt(0) }
        counted = newest
        return real
    }

    /** How long the way back after [p] took: known once it is down again. */
    fun lowerMs(p: Pull): Long = when {
        p.loweredMs != NONE -> p.loweredMs
        p === pull && direction < 0 && p.high - low >= DOWN * p.rise -> arrivedLowMs - p.leaveTopMs
        else -> NONE
    }

    /** Whether the cables left [p]'s top again, so the hold there is over. */
    fun hasLeftTop(p: Pull): Boolean = p !== pull || direction < 0

    companion object {
        const val NONE = Long.MIN_VALUE
        /** Readings a speed is taken over: about 0.25 s. */
        private const val WINDOW = 2
        /** The board's readings are about 120 ms apart; a frame can bring one a little early. */
        private const val READING_MS = 80L
        /** With no change for this long the cables stand still. */
        private const val STILL_MS = 200L
        private const val STEP = 1.0
        private const val TURN = 2.5
        private const val MIN = 4.0
        /** Both arms pulling at their fastest (330 units/s each) go about 80 between two readings, 160 if one is lost. */
        private const val JUMP = 170.0
        /** Of a pull's size, and never more than this many units: a smaller dip or shift is part of it. */
        private const val PART = 0.3
        private const val SWAY = 6.0
        /** A pull this far up, against the others, can be the one just counted. */
        private const val COUNTS = 0.4
        const val DOWN = 0.7
        private const val MAX_OPEN = 12
    }
}
