package com.swonal.kiosk.ui.look

import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.RoutineProgress
import com.swonal.kiosk.model.SidesLabel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/** Whether left and right should match, so the dial shows the balance: any lift on the bar, or both arms together. */
internal fun showsBalance(ex: Exercise?): Boolean =
    ex == null || ex.accessory.equals("BAR", ignoreCase = true) || SidesLabel.sidesOf(ex) == ExerciseFields.SIDES_TOGETHER

/** The new look's screens. [LIFT] is the only one with the load dial. */
internal enum class LookScreen { WHO, HOME, FREE, SHARE, LIFT }

/**
 * Which screen of the new look shows. Kiosk-local: logging out only puts "Who's lifting?" in front, the lifter and an
 * open workout stay as they are underneath.
 */
internal class LookPlace(private var workoutOpen: Boolean = false) {
    var chosen: LookScreen = LookScreen.WHO
        private set
    private var weightOn = false
    private var dialUp = false
    private var seenOff = false
    private var notOffSince = -1L

    /** What was chosen, or the dial's screen while the weight is (or may be) on for more than a refused press. */
    val shown: LookScreen get() = if (weightOn && dialUp) LookScreen.LIFT else chosen

    /** The weight is on beside another screen, for now: [onWeightStays] follows if it is still on after [BLIP_MS]. */
    val waiting: Boolean get() = weightOn && !dialUp

    /**
     * Away from the dial a handle press is refused, but the motor board turns the weight on by itself until the daemon
     * turns it off again. That moment changes no screen (see [offButton]). A weight already on
     * as this look opens brings the dial up at once.
     */
    fun onWeight(on: Boolean) {
        weightOn = on
        dialUp = on && (chosen == LookScreen.LIFT || !seenOff)
    }

    /** The motor itself read off: from here on a weight coming on is a new one. */
    fun onConfirmedOff() {
        seenOff = true
    }

    /**
     * Whether "Weight off" shows, at [nowMs] of a clock that never goes back: away from the dial, once the motor hasn't
     * been [confirmedOff] for [OFF_BUTTON_MS]. A refused press is over sooner, and would only flash it.
     */
    fun offButton(confirmedOff: Boolean, nowMs: Long): Boolean {
        if (confirmedOff) notOffSince = -1L else if (notOffSince < 0) notOffSince = nowMs
        return !confirmedOff && shown != LookScreen.LIFT && nowMs - notOffSince >= OFF_BUTTON_MS
    }

    /** It wasn't a refused press: the dial until the weight is off, then back to what was chosen. */
    fun onWeightStays() {
        if (weightOn) dialUp = true
    }

    /** A workout that opens (here or from a phone) goes to the dial; one that ends goes Home. Logged out, neither shows. */
    fun onWorkout(open: Boolean) {
        if (open == workoutOpen) return
        workoutOpen = open
        if (chosen == LookScreen.WHO) return
        chosen = if (open) LookScreen.LIFT else LookScreen.HOME
    }

    fun logOut() {
        if (!weightOn) chosen = LookScreen.WHO
    }

    fun logIn() {
        chosen = if (workoutOpen) LookScreen.LIFT else LookScreen.HOME
    }

    fun go(screen: LookScreen) {
        chosen = screen
    }

    fun home() {
        chosen = if (workoutOpen) LookScreen.LIFT else LookScreen.HOME
    }

    companion object {
        /** The daemon turns a refused press off, and confirms it, within 3 s. */
        const val BLIP_MS = 4_000L

        /** Longer than the motor board's moment on after a refused press, short for a weight that does stay on. */
        const val OFF_BUTTON_MS = 1_000L
    }
}

/** Where a touch on the dial lands, in design units from its centre. */
internal enum class DialZone { CENTER, GAP, RING, OUTSIDE }

internal object DialTouch {
    /** Weight on: a touch anywhere out to here turns it off. */
    const val OFF_R = 130f
    private const val CENTER_R = 80f
    private const val RING_IN_R = 90f

    fun zone(dist: Float): DialZone = when {
        dist <= CENTER_R -> DialZone.CENTER
        dist < RING_IN_R -> DialZone.GAP
        dist <= OFF_R -> DialZone.RING
        else -> DialZone.OUTSIDE
    }

    /** What a finger going down does at once: only ever WEIGHT OFF. Turning it on waits for the finger to lift. */
    fun offOnTouch(dist: Float, weightOn: Boolean, statusUnknown: Boolean): Boolean =
        dist <= OFF_R && (weightOn || statusUnknown)

    /**
     * Whether a finished press turns the weight on: it began and ended on the centre with the weight off and its
     * status known, and not right after the weight went off (a second tap of a quick double tap).
     */
    fun engages(beganOnCenter: Boolean, endDist: Float, statusUnknown: Boolean, msSinceOff: Long): Boolean =
        beganOnCenter && !statusUnknown && endDist <= RING_IN_R && msSinceOff > REENGAGE_WAIT_MS

    const val REENGAGE_WAIT_MS = 700L
}

/** Turning the ring: the weight follows the finger's turn, never jumps to where it touched. */
internal class RingDrag(startShown: Double, private val min: Double, private val max: Double, private val step: Double, startAngle: Float) {
    private var raw = startShown
    private var last = startAngle
    private var turned = 0f
    var value: Double = startShown
        private set
    val moved: Boolean get() = turned > START_DEG

    /** [angle] in degrees; true when the snapped weight changed. */
    fun moveTo(angle: Float): Boolean {
        var d = angle - last
        while (d > 180f) d -= 360f
        while (d < -180f) d += 360f
        last = angle
        turned = max(turned, 0f) + kotlin.math.abs(d)
        raw = (raw + d / 360.0 * max).coerceIn(min, max)
        val next = ((raw / step).roundToInt() * step).coerceIn(min, max)
        if (!moved || next == value) return false
        value = next
        return true
    }

    companion object {
        const val START_DEG = 3f
        fun angleOf(dx: Float, dy: Float): Float = (atan2(dy, dx) * 180.0 / PI).toFloat()
    }
}

/**
 * How far and how fast each arm pulled through the set, for the two graphs. Fixed size: it holds the whole set by
 * halving its detail when full, so a frame never allocates. On screen only, never saved.
 */
internal class SetTrace {
    val leftRange = FloatArray(CAP)
    val rightRange = FloatArray(CAP)
    val leftSpeed = FloatArray(CAP)
    val rightSpeed = FloatArray(CAP)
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

    /** Each arm's fastest pull in the last finished rep, cm/s. */
    var lastRepLeft = 0f
        private set
    var lastRepRight = 0f
        private set

    /** Points the graph's full width stands for: ten seconds at least, so the first rep isn't stretched across it. */
    val span: Int get() = max(size, FRAMES_MIN / perPoint)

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
        baseL = minOf(baseL, l)
        baseR = minOf(baseR, r)
        // The pull only: the way back is left at zero, so a rep is one hump.
        // Which way is taken from the last [STILL] of movement, however many frames that took: a slow pull counts too.
        if (kotlin.math.abs(l - prevL) > STILL) {
            pullL = l > prevL
            prevL = l
        }
        if (kotlin.math.abs(r - prevR) > STILL) {
            pullR = r > prevR
            prevR = r
        }
        // The way back stops counting at once, before it is far enough to turn [pullL] off.
        val vl = if (pullL && l >= lastL) kotlin.math.abs(leftVel).toFloat() else 0f
        val vr = if (pullR && r >= lastR) kotlin.math.abs(rightVel).toFloat() else 0f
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
        private const val STILL = 0.15f
    }
}

/**
 * One arm's line as it is drawn: [SetTrace]'s points without the steps the motor's readings come in. For the picture
 * only: every number shown or saved comes from the readings themselves. Nothing is allocated once it is made.
 */
internal class LookCurve {
    /** The line, as many points as were given to [draw]. */
    var line = FloatArray(SetTrace.CAP)
        private set
    private var spare = FloatArray(SetTrace.CAP)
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

/** Free Lift's left column: movements first, then body parts. */
internal object LiftFilter {
    val MOVEMENTS = listOf("Push", "Pull", "Legs", "Core")

    /** A move belongs to a movement by its main body part; an arm move by what its name says it trains. */
    fun movementOf(ex: Exercise): String {
        val name = ex.name.lowercase()
        return when (ex.muscleGroup) {
            "Chest", "Shoulders" -> if ("rear delt" in name || "face pull" in name || "reverse fly" in name) "Pull" else "Push"
            "Back" -> "Pull"
            "Core" -> "Core"
            "Legs", "Legs / Posterior" -> "Legs"
            "Arms" -> if ("curl" in name || "bicep" in name) "Pull" else "Push"
            else -> ""
        }
    }

    fun bodyParts(all: List<Exercise>): List<String> =
        all.map { it.muscleGroup }.filter { it.isNotBlank() }.distinct().sorted()

    /** [movement], [part] and [query] narrow the list together; null or blank leaves that one open. */
    fun pick(all: List<Exercise>, movement: String?, part: String?, query: String): List<Exercise> {
        val words = query.trim().lowercase().split(' ').filter { it.isNotEmpty() }
        return all.filter { ex ->
            (movement == null || movementOf(ex) == movement) &&
                (part == null || ex.muscleGroup == part || part in ex.muscleGroups) &&
                words.all { it in ex.name.lowercase() }
        }.sortedBy { it.name }
    }
}

/** The rest clock past zero: how long over the planned rest it is, until the next lift. A rest skipped early has no "over". */
class RestOver {
    private var left = 0
    private var sinceMs: Long? = null

    /** Seconds over, or -1 while resting or with no rest behind it. [remaining] is the rest left now. */
    fun see(remaining: Int, nowMs: Long): Int {
        if (remaining > 0) {
            sinceMs = null
        } else if (left in 1..LAST_SECONDS) {
            sinceMs = nowMs
        }
        left = remaining
        val since = sinceMs ?: return -1
        return ((nowMs - since) / 1000L).toInt()
    }

    /** The next lift, "Done" or a skip: the rest is over with. */
    fun end() {
        left = 0
        sinceMs = null
    }

    private companion object {
        /** A countdown seen this close to zero ran out; one that vanished from higher up was skipped. */
        const val LAST_SECONDS = 2
    }
}

/** "Block 2 of 3 · Superset · Round 2 of 3" */
internal val RoutineProgress.lookLine: String
    get() {
        val type = RoutineProgress.blockTypeLabel(blockType).lowercase(java.util.Locale.US).replaceFirstChar { it.uppercase(java.util.Locale.US) }
        return "Block $blockNumber of $blockCount · $type · ${if (roundIsSet) "Set" else "Round"} $roundNumber of $roundCount"
    }
