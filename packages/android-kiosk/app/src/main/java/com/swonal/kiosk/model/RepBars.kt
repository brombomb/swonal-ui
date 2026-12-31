package com.swonal.kiosk.model

import com.swonal.kiosk.theme.ThemeContrast
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One counted rep: each cable's peak lifting power in watts (null: no data for it), and whether an assist made it lighter. */
data class RepBar(val leftWatts: Double?, val rightWatts: Double?, val lighter: Boolean) {
    /** Both cables together, or null with no data. */
    val totalWatts: Double? get() = if (leftWatts == null && rightWatts == null) null else (leftWatts ?: 0.0) + (rightWatts ?: 0.0)
}

/** What one arm's half of a rep's slot shows: its bar, the "no reading" outline, or nothing (that arm didn't do the rep). */
enum class RepHalf { BAR, NO_READING, EMPTY }

/** What the card draws: the set's reps so far and its rep [goal] (null: none). */
data class RepBarsState(
    val reps: List<RepBar>,
    val goal: Int?,
    val lighterReps: Int = 0,
    val assist: String? = null,
    /** The arms take turns, so the goal is both arms' reps together. */
    val alternating: Boolean = false
) {
    /** Most reps with data used both cables, so one without a reading is missing, not the other arm's turn. */
    private val bothArms = reps.count { it.leftWatts != null && it.rightWatts != null } >
        reps.count { (it.leftWatts == null) != (it.rightWatts == null) }

    /** The left ([left]) or right half of [rep]'s slot. */
    fun half(rep: RepBar, left: Boolean): RepHalf = when {
        (if (left) rep.leftWatts else rep.rightWatts) != null -> RepHalf.BAR
        bothArms || rep.totalWatts == null -> RepHalf.NO_READING
        else -> RepHalf.EMPTY
    }

    /** The one arm that did [rep] ("left" / "right"), or null for both, neither, or a reading that went missing. */
    fun soloArm(rep: RepBar): String? = when {
        half(rep, true) == RepHalf.EMPTY -> "right"
        half(rep, false) == RepHalf.EMPTY -> "left"
        else -> null
    }

    /**
     * Which slot each of [reps] is drawn in: its number on its own arm, so a slot holds the same rep of the left
     * and the right arm. A rep of both arms takes the next slot free on both.
     */
    val slotOf: List<Int> = run {
        var left = 0
        var right = 0
        reps.map { rep ->
            when (soloArm(rep)) {
                "left" -> left++
                "right" -> right++
                else -> maxOf(left, right).also {
                    left = it + 1
                    right = it + 1
                }
            }
        }
    }

    /** Slots for the reps so far, and for the whole [goal]: an [alternating] move's counts both arms' reps. */
    fun slots(default: Int): Int {
        val planned = goal?.let { if (alternating) (it + 1) / 2 else it } ?: default
        return maxOf(planned, (slotOf.maxOrNull() ?: -1) + 1)
    }

    val lastRep: RepBar? get() = reps.lastOrNull()

    /** The newest rep's watts, or null with no data or a cable's reading missing: half a rep's isn't its power. */
    val shownWatts: Double?
        get() = lastRep?.takeIf { half(it, true) != RepHalf.NO_READING && half(it, false) != RepHalf.NO_READING }?.totalWatts

    /** The tallest single bar: the shared scale of both arms. */
    val scaleWatts: Double get() = reps.maxOfOrNull { max(it.leftWatts ?: 0.0, it.rightWatts ?: 0.0) } ?: 0.0

    /**
     * How far the newest rep is under the set's best by the same arm(s), in %, so alternating arms aren't fatigue.
     * Null without data, for a lighter rep, or for a rep missing a cable.
     */
    val dropPct: Int?
        get() {
            val rep = lastRep?.takeIf { !it.lighter } ?: return null
            val last = shownWatts ?: return null
            val best = reps
                .filter { (it.leftWatts == null) == (rep.leftWatts == null) && (it.rightWatts == null) == (rep.rightWatts == null) }
                .mapNotNull { it.totalWatts }.maxOrNull()?.takeIf { it > 0.0 } ?: return null
            return ((1.0 - last / best) * 100.0).roundToInt().coerceAtLeast(0)
        }

    val isEmpty: Boolean get() = reps.isEmpty()

    /** The card in words, for TalkBack. */
    fun description(): String {
        if (isEmpty) return "Rep power. Ready."
        val arm = lastRep?.let { soloArm(it) }?.let { ", $it arm," }.orEmpty()
        val last = shownWatts?.let { "last rep$arm ${it.roundToInt()} watts" } ?: "no power reading for the last rep"
        val drop = dropPct?.let { ", $it percent under the best" }.orEmpty()
        val noun = if (reps.size == 1 && goal == null) "rep" else "reps"
        val count = "${reps.size}" + goal?.let { " of $it" }.orEmpty() + " $noun"
        return "Rep power, $last$drop. $count."
    }

    companion object {
        val EMPTY = RepBarsState(emptyList(), null)
    }
}

/** The two arms' bar colours, from the theme's own. */
object RepBarColors {
    private fun shows(color: Int, surfaces: IntArray) = surfaces.all { ThemeContrast.ratio(color, it) >= 3.0 }

    /** [color], mixed towards [text] just far enough to show on [surfaces] (3:1): Dark Blue doesn't on a dark canvas. */
    fun first(color: Int, surfaces: IntArray, text: Int): Int = (0..10)
        .map { ThemeContrast.mixUnpremultiplied(color, text, it / 10.0) }
        .firstOrNull { shows(it, surfaces) } ?: text

    /**
     * Of [candidates], the one that shows on [surfaces] (3:1, for bars and markers) and looks least like [first];
     * with none showing, the most visible one. Both arms are also named in words, so colour is never the only
     * difference.
     */
    fun second(first: Int, surfaces: IntArray, candidates: IntArray): Int {
        val readable = candidates.filter { shows(it, surfaces) }
        return readable.maxByOrNull { distance(first, it) }
            ?: candidates.maxByOrNull { color -> surfaces.minOf { ThemeContrast.ratio(color, it) } } ?: first
    }

    /** CIE76 colour difference. */
    fun distance(a: Int, b: Int): Double {
        val x = lab(a)
        val y = lab(b)
        return sqrt((x[0] - y[0]).pow(2) + (x[1] - y[1]).pow(2) + (x[2] - y[2]).pow(2))
    }

    private fun lab(color: Int): DoubleArray {
        fun lin(shift: Int): Double {
            val s = ((color shr shift) and 0xFF) / 255.0
            return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = lin(16)
        val g = lin(8)
        val b = lin(0)
        fun f(t: Double) = if (t > 0.008856) t.pow(1.0 / 3.0) else 7.787 * t + 16.0 / 116.0
        val fx = f((0.4124 * r + 0.3576 * g + 0.1805 * b) / 0.95047)
        val fy = f(0.2126 * r + 0.7152 * g + 0.0722 * b)
        val fz = f((0.0193 * r + 0.1192 * g + 0.9505 * b) / 1.08883)
        return doubleArrayOf(116.0 * fy - 16.0, 500.0 * (fx - fy), 200.0 * (fy - fz))
    }
}

/**
 * Per-rep peak lifting power for the "Rep bars" card. Display only: it reads telemetry and the rep counter and
 * changes neither.
 *
 * - Power = the load the board says it applies on a cable (lb, `applied_resistance_lb`: per cable, never a total
 *   of both) x that cable's lifting speed (in/s) x [WATTS_PER_LB_IN_PER_S]. The board reports no force per cable,
 *   so watts are worked out, not measured.
 * - Lifting speed comes from the cable position (measured, [INCHES_PER_POSITION_UNIT]), between positions that
 *   changed at least [SPEED_WINDOW_MS] apart: the board's position changes only about every [BOARD_UPDATE_MS],
 *   and a longer hold is not lifting time. Only a frame that shows the cable further out reads a speed. The
 *   frame's `velocity` isn't used: the daemon puts a half-scale, smoothed, unsigned stand-in there when the
 *   board's own speed reads 0.
 * - A lifting stroke is a rise of at least [MIN_STROKE]. Only the rep counter makes reps: when it counts n,
 *   the last n lifts since the previous count are theirs, in time order (short strokes next to the reps' are
 *   twitches). A lift is a left and a right stroke that rose together, or one arm's stroke.
 * - The pull out to the start position is no rep: before an engagement's first count, a stop part way ends a
 *   stroke, and a stroke that began a rep's length or more below the newest one is dropped.
 *   A rep counted part way up keeps reading its stroke. Reps with no stroke, and reps added by hand, have no data.
 * - The list follows the counter's held count: a new set or a new count starts it again, a −1 drops the newest.
 *   Whether a new count goes on from the held one is the counter's call ([SetRepTracker.pausedReps] > 0, today a
 *   paused routine set): then the bars stay, and whatever it continues later does the same here.
 *
 * Pure Kotlin, so it runs in JVM unit tests. Not thread-safe: SwonalRepository calls it under its telemetry lock.
 */
class RepBarsModel {
    private class Stroke(val bottom: Double, val startMs: Long) {
        /** When it last rose. */
        var peakMs = startMs
        var travel = 0.0
        var peakWatts = 0.0
        var credited = false
    }

    private class Cable {
        /** When each new position was first shown. */
        private val times = LongArray(HISTORY)
        private val positions = DoubleArray(HISTORY)
        private var size = 0
        private var next = 0
        private var lastFrameMs = 0L
        /** After a hiccup, the position found then: when it was first shown is unknown, so speed starts after it. */
        private var skip = Double.NaN
        private var bottom = 0.0
        private var top = 0.0
        var stroke: Stroke? = null
        /** Where and when the stroke last rose, to see it stop part way. */
        private var risenTo = 0.0
        private var risenAtMs = 0L
        /** Finished strokes no rep has taken yet, oldest first. */
        val pending = ArrayList<Stroke>(MAX_PENDING + 1)

        /** Forgets the positions read so far (a gap, a jump, the weight off); finished strokes stay. */
        fun restart() {
            finish()
            size = 0
            skip = Double.NaN
        }

        /** A new set: nothing lifted so far is its. */
        fun clear() {
            pending.clear()
            stroke = null
            if (size > 0) bottom = positions[(next + HISTORY - 1) % HISTORY] else if (!skip.isNaN()) bottom = skip
        }

        /**
         * Returns true when a credited rep's reading changed. [splitAtPause]: no rep counted yet, so a stop part
         * way ends the pull out to the start position.
         */
        fun sample(timeMs: Long, position: Double, loadLb: Double, splitAtPause: Boolean): Boolean {
            if (size > 0 || !skip.isNaN()) {
                val gap = timeMs - lastFrameMs
                val before = if (size > 0) positions[(next + HISTORY - 1) % HISTORY] else skip
                if (gap !in 0L..MAX_STROKE_GAP_MS || kotlin.math.abs(position - before) > MAX_STEP) {
                    restart()
                } else if (gap > MAX_GAP_MS) {
                    // The stroke goes on; only the speed reading starts again
                    size = 0
                    skip = position
                }
            }
            lastFrameMs = timeMs
            if (size == 0 && skip.isNaN()) {
                bottom = position
                top = position
            }
            var speed = 0.0
            var movedOut = false
            // A position the board hasn't updated says nothing about speed
            if (position != skip && (size == 0 || position != positions[(next + HISTORY - 1) % HISTORY])) {
                skip = Double.NaN
                val held = (next + HISTORY - 1) % HISTORY
                // After a hold, the old position was there until the board's last update: nothing before counts
                if (size > 0 && timeMs - times[held] > HOLD_MS) {
                    positions[0] = positions[held]
                    times[0] = timeMs - BOARD_UPDATE_MS
                    size = 1
                    next = 1
                }
                movedOut = size > 0 && position > positions[(next + HISTORY - 1) % HISTORY]
                speed = unitsPerSec(timeMs, position)
                times[next] = timeMs
                positions[next] = position
                next = (next + 1) % HISTORY
                if (size < HISTORY) size++
            }

            var current = stroke
            if (current == null) {
                if (position < bottom) bottom = position
                if (position - bottom < STROKE_START) return false
                current = Stroke(bottom, timeMs)
                stroke = current
                top = position
                risenTo = position
                risenAtMs = timeMs
            } else if (position > risenTo + RISE) {
                if (splitAtPause && timeMs - risenAtMs >= SPLIT_PAUSE_MS) {
                    bottom = risenTo
                    finish()
                    current = Stroke(bottom, timeMs)
                    stroke = current
                    top = position
                }
                risenTo = position
                risenAtMs = timeMs
                current.peakMs = timeMs
            }
            if (position > top) top = position
            current.travel = top - bottom
            var changed = false
            // Not on the way back: the speed still reads positive just past the top, under an eccentric load
            if (movedOut && speed > 0.0 && loadLb > 0.0) {
                val watts = loadLb * (speed * INCHES_PER_POSITION_UNIT) * WATTS_PER_LB_IN_PER_S
                if (watts > current.peakWatts) {
                    current.peakWatts = watts
                    changed = current.credited
                }
            }
            if (position < top - STROKE_END) {
                finish()
                bottom = position
                top = position
            }
            return changed
        }

        /** Speed against the newest position at least [SPEED_WINDOW_MS] old; 0 without one. */
        private fun unitsPerSec(timeMs: Long, position: Double): Double {
            for (back in 1..size) {
                val i = (next + HISTORY - back) % HISTORY
                val age = timeMs - times[i]
                if (age >= SPEED_WINDOW_MS) return (position - positions[i]) * 1000.0 / age
            }
            return 0.0
        }

        /**
         * The strokes no rep has taken, the one under way included, oldest first. [leadingIn] drops the way out to
         * the start position: a stroke that began a rep's length or more below the newest one.
         */
        fun open(leadingIn: Boolean): ArrayList<Stroke> {
            val strokes = ArrayList<Stroke>(pending)
            // Not yet a rep's length, it says nothing about which stroke was the way out
            stroke?.takeIf { !it.credited && it.travel >= MIN_STROKE }?.let { strokes.add(it) }
            val newest = strokes.lastOrNull()
            if (leadingIn && newest != null) strokes.removeAll { it.bottom < newest.bottom - max(newest.travel, MIN_STROKE) }
            return strokes
        }

        private fun finish() {
            val done = stroke ?: return
            stroke = null
            if (done.credited || done.travel < MIN_STROKE) return
            pending.add(done)
            if (pending.size > MAX_PENDING) pending.removeAt(0)
        }
    }

    private class Rep(var left: Stroke?, var right: Stroke?, val lighter: Boolean)

    private val left = Cable()
    private val right = Cable()
    private val reps = ArrayList<Rep>()
    private var goal: Int? = null
    private var generation = Long.MIN_VALUE
    private var countId = Long.MIN_VALUE
    private var lastCounted = 0
    private var lighterSeen = 0
    /** No rep counted since the weight came on or the set changed: the pull to the start may be among the strokes. */
    private var leadingIn = true
    private var assist: String? = null
    private var takingTurns = false
    private var dirty = true
    private var cached = RepBarsState.EMPTY

    /**
     * One telemetry frame at [timeMs] (monotonic). [stale]: not evidence of where the cables are now (replayed,
     * link lost, the start point moved), ignored like the weight off. [loadLb] is the load on each cable.
     */
    fun onSample(timeMs: Long, weightOn: Boolean, stale: Boolean, loadLb: Double, leftPosition: Double, rightPosition: Double) {
        if (!weightOn || stale) {
            restart()
            return
        }
        if (left.sample(timeMs, leftPosition, loadLb, leadingIn)) dirty = true
        if (right.sample(timeMs, rightPosition, loadLb, leadingIn)) dirty = true
    }

    /** The weight went off, or the positions aren't continuous (another telemetry source). */
    fun restart() {
        left.restart()
        right.restart()
        left.pending.clear()
        right.pending.clear()
        leadingIn = true
    }

    /**
     * The rep counter after it took a frame or a tap (SetRepTracker's and AssistedRepTracker's values), and the
     * routine step ([step], null in Free Lift). [alternating]: the arms take turns, one handle each.
     */
    fun sync(
        setReps: Int, countedReps: Int, setGeneration: Long, setCountId: Long, lighterReps: Int, lighterAssist: String?,
        step: RoutineStep?, carriedReps: Int, pausedReps: Int, alternating: Boolean = false
    ) {
        val stepGoal = step?.targetReps?.takeIf { step.targetSeconds == null || it > 1 }?.takeIf { it > 0 }

        // A paused set counting on ([SetRepTracker.pausedReps]): its bars stay, only reps after [carriedReps] are new
        val continued = setGeneration == generation && setCountId != countId && pausedReps > 0
        if (continued) {
            countId = setCountId
            lastCounted = carriedReps
        } else if (setGeneration != generation || setCountId != countId) {
            if (setGeneration != generation) {
                // Strokes of the set before are never the next one's, one under way included
                if (generation != Long.MIN_VALUE) {
                    left.clear()
                    right.clear()
                }
                generation = setGeneration
            }
            countId = setCountId
            reps.clear()
            lastCounted = 0
            lighterSeen = 0
            leadingIn = true
            dirty = true
        }
        if (stepGoal != goal || alternating != takingTurns) {
            goal = stepGoal
            takingTurns = alternating
            dirty = true
        }

        val counted = (countedReps - lastCounted).coerceAtLeast(0)
        lastCounted = countedReps
        val total = setReps.coerceAtLeast(0)
        while (reps.size > total) {
            reps.removeAt(reps.lastIndex)
            dirty = true
        }
        if (reps.size < total) {
            val added = total - reps.size
            val lighter = (lighterReps - lighterSeen).coerceIn(0, added)
            for (i in 0 until added) reps.add(Rep(null, null, i >= added - lighter))
            credit(minOf(counted, added))
            if (counted > 0) leadingIn = false
            dirty = true
        }
        if (lighterSeen != lighterReps) {
            lighterSeen = lighterReps
            dirty = true
        }
        if (assist != lighterAssist) {
            assist = lighterAssist
            dirty = true
        }
    }

    fun state(): RepBarsState {
        if (!dirty) return cached
        dirty = false
        // The counter's lighter count is what gets logged: after a −1 took the lighter rep's bar, the newest show it
        var unmarked = minOf(lighterSeen, reps.size) - reps.count { it.lighter }
        val bars = reps.asReversed().map { RepBar(watts(it.left), watts(it.right), it.lighter || unmarked-- > 0) }.asReversed()
        cached = RepBarsState(bars, goal, minOf(lighterSeen, bars.size), assist, takingTurns)
        return cached
    }

    private fun watts(stroke: Stroke?): Double? = stroke?.peakWatts?.takeIf { it > 0.0 }

    /** Gives the newest [count] reps each cable's strokes since the previous count. */
    private fun credit(count: Int) {
        if (count <= 0) return
        // What a rep's stroke measures here: the shortest of the [count] longest. Not the longest of all, which
        // can be the pull out to the start position, far longer than a calf raise.
        var repTravel = 0.0
        for (cable in arrayOf(left, right)) {
            val travels = cable.open(leadingIn).map { it.travel }.sortedDescending()
            if (travels.isNotEmpty()) repTravel = max(repTravel, travels[minOf(count, travels.size) - 1])
        }
        val shortest = max(MIN_STROKE, repTravel * TWITCH_FRACTION)
        var lefts = left.open(leadingIn).filter { it.travel >= shortest }
        var rights = right.open(leadingIn).filter { it.travel >= shortest }
        // Counted before it rose a rep's length, with nothing else to take: the stroke under way is the rep's
        if (lefts.isEmpty() && rights.isEmpty()) {
            lefts = listOfNotNull(left.stroke?.takeUnless { it.credited })
            rights = listOfNotNull(right.stroke?.takeUnless { it.credited })
        }
        // One entry per lift, in time order: a left and a right that rose together, or one arm's stroke
        val lifts = ArrayList<Pair<Stroke?, Stroke?>>(lefts.size + rights.size)
        var l = 0
        var r = 0
        while (l < lefts.size || r < rights.size) {
            val a = lefts.getOrNull(l)
            val b = rights.getOrNull(r)
            val pair = a != null && b != null && together(a, b)
            val takeLeft = pair || b == null || (a != null && a.peakMs <= b.peakMs)
            val takeRight = pair || !takeLeft
            lifts.add((if (takeLeft) lefts[l++] else null) to (if (takeRight) rights[r++] else null))
        }
        // More lifts than reps: the other arm, still on its way up, is the next rep's. A first rep counted alone may
        // be counted that late: the kiosk can show it from the cables, where the board counts nothing yet.
        while (lifts.size > count && isNextLift(lifts[lifts.lastIndex - 1], lifts.last(), repTravel, count)) {
            lifts.removeAt(lifts.lastIndex)
        }
        val taken = lifts.takeLast(count)
        taken.forEachIndexed { i, (a, b) ->
            val rep = reps[reps.size - taken.size + i]
            a?.let {
                it.credited = true
                rep.left = it
            }
            b?.let {
                it.credited = true
                rep.right = it
            }
        }
        left.pending.clear()
        right.pending.clear()
    }

    /**
     * Whether two cables' strokes are one lift: they were rising together for half of the longer rise or more. Not
     * the shorter: the other arm's stroke just begun has no length yet.
     */
    private fun together(a: Stroke, b: Stroke): Boolean =
        2 * (minOf(a.peakMs, b.peakMs) - maxOf(a.startMs, b.startMs)) >= maxOf(a.peakMs - a.startMs, b.peakMs - b.startMs)

    private fun isNextLift(before: Pair<Stroke?, Stroke?>, last: Pair<Stroke?, Stroke?>, repTravel: Double, count: Int): Boolean {
        val (a, b) = last
        val rising = if (b == null) a?.takeIf { it === left.stroke && before.first == null }
        else b.takeIf { a == null && it === right.stroke && before.second == null }
        if (rising == null) return false
        if (rising.travel < repTravel * NEXT_REP_FRACTION) return true
        // The engagement's first rep alone, with a whole rep of the other arm already back: that one was it
        val done = before.first?.takeIf { it !== left.stroke } ?: before.second?.takeIf { it !== right.stroke }
        return leadingIn && count == 1 && done != null && done.travel >= repTravel * NEXT_REP_FRACTION
    }

    companion object {
        const val WATTS_PER_LB_IN_PER_S = 0.112984829
        /**
         * A telemetry position unit is 0.1 in: the board counts 1/100 in and swolectl divides by 10. The kiosk's
         * other code reads it as cm (the Velocity panel, rest zones); that is left as it is.
         */
        const val INCHES_PER_POSITION_UNIT = 0.1
        private const val PER_INCH = 1.0 / INCHES_PER_POSITION_UNIT

        /** Speed is read between positions at least this far apart: two board updates, so one's timing matters less. */
        const val SPEED_WINDOW_MS = 200L
        /** How often the board updates a position; unchanged for longer than [HOLD_MS], the cable was held. */
        const val BOARD_UPDATE_MS = 120L
        const val HOLD_MS = 180L
        /**
         * A longer pause between frames starts the speed reading again, a much longer one (or a 12 in step) the
         * stroke too.
         */
        const val MAX_GAP_MS = 150L
        const val MAX_STROKE_GAP_MS = 500L
        const val MAX_STEP = 12.0 * PER_INCH
        /** A stroke starts 0.8 in (2 cm) above its lowest point and ends 1.2 in (3 cm) under its highest. */
        const val STROKE_START = 0.8 * PER_INCH
        const val STROKE_END = 1.2 * PER_INCH
        /** The shortest move that can be a rep's: 1.5 in (3.8 cm), stock's least for calf raises and shrugs. */
        const val MIN_STROKE = 1.5 * PER_INCH
        /** A rise under 0.4 in (1 cm) is a hold; this long a hold before the first rep ends the stroke. */
        const val RISE = 0.4 * PER_INCH
        const val SPLIT_PAUSE_MS = 400L
        /** A stroke this much shorter than a rep's beside it is a twitch. */
        const val TWITCH_FRACTION = 0.4
        /** The other arm's stroke under way counts as the rep just counted only from this much of a rep's travel. */
        const val NEXT_REP_FRACTION = 0.75
        private const val HISTORY = 24
        private const val MAX_PENDING = 8
    }
}
