package com.swonal.kiosk.model

import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.theme.ThemeContrast
import com.swonal.kiosk.theme.ThemePacks
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The "Rep bars" card's numbers: watts per rep and cable, and which rep they belong to. */
class RepBarsTest {

    /** Drives a model as SwonalRepository does: the sample of a frame, then the rep counter. */
    private class Rig(val model: RepBarsModel = RepBarsModel(), val tracker: SetRepTracker = SetRepTracker()) {
        var timeMs = 1_000L
        var left = 0.0
        var right = 0.0
        var loadLb = 20.0
        var weightOn = true
        var stale = false
        var board = 0
        var lighter = 0
        var assist: String? = null
        var exercise = "curl"
        var step: RoutineStep? = null
        var stepIdx = 0
        private var frames = 0

        fun frame() {
            timeMs += FRAME_MS
            tracker.onFrame(
                board, SetRepTracker.setKeyOf("u", stepIdx, exercise), weightOn, step?.targetReps, loadLb, "standard", 0
            )
            model.onSample(timeMs, weightOn, stale, loadLb, left, right)
            sync()
        }

        fun sync() = model.sync(
            tracker.setReps, tracker.countedReps, tracker.generation, tracker.countId, lighter, assist,
            step, tracker.carriedReps, tracker.pausedReps
        )

        fun still(frames: Int = 8) = repeat(frames) { frame() }

        /**
         * Moves the cables to [toLeft] / [toRight] (tenths of an inch) at a steady [perSec] (of the longer move).
         * As on the V1, a frame comes every 39 ms and the position in it changes every third.
         */
        fun move(toLeft: Double = left, toRight: Double = right, perSec: Double = 100.0) {
            val longest = max(abs(toLeft - left), abs(toRight - right))
            if (longest == 0.0) return
            val fromLeft = left
            val fromRight = right
            var moved = 0.0
            frames = 0
            while (moved < longest) {
                moved = min(moved + perSec * FRAME_MS / 1000.0, longest)
                if (++frames % 3 == 0 || moved >= longest) {
                    left = fromLeft + (toLeft - fromLeft) * (moved / longest)
                    right = fromRight + (toRight - fromRight) * (moved / longest)
                }
                frame()
            }
        }

        /** Out at [up] tenths of an inch a second, the counter counts at the top, back at a slower pace. */
        fun rep(leftBy: Double = 50.0, rightBy: Double = 50.0, up: Double = 100.0, down: Double = 40.0, count: Boolean = true, isLighter: Boolean = false) {
            val l = left
            val r = right
            still(2)
            move(l + leftBy, r + rightBy, up)
            if (count) board++
            // AssistedRepTracker marks a rep on the frame that counts it
            if (isLighter) {
                lighter++
                assist = "burnout"
            }
            frame()
            move(l, r, down)
            still(6)
        }

        val state get() = model.state()
        val reps get() = state.reps
    }

    private fun watts(loadLb: Double, perSec: Double) = loadLb * (perSec * 0.1) * 0.112984829

    private fun assertWatts(expected: Double, actual: Double?) {
        assertTrue(actual != null && abs(actual - expected) <= expected * 0.03, "expected about $expected W, got $actual")
    }

    private fun step(reps: Int = 10) = RoutineStep(
        blockIndex = 0, blockType = "STRAIGHT", itemIndex = 0, exerciseId = "curl", setNumber = 1, totalSetsInItem = 3,
        targetReps = reps, targetWeightLb = 20.0, mode = "standard", modifierPct = 0, restSeconds = 30
    )

    @Test
    fun `watts are pounds on one cable times inches per second`() {
        val rig = Rig()
        rig.still()
        rig.rep(leftBy = 230.0, rightBy = 230.0, up = 250.0, down = 150.0) // a curl at 25 in/s: 56.5 W a cable at 20 lb
        val rep = rig.reps.single()
        assertWatts(56.49, rep.leftWatts)
        assertWatts(56.49, rep.rightWatts)
        // The load is each cable's: the two bars add up to the rep, neither is halved
        assertWatts(112.98, rep.totalWatts)
    }

    /**
     * A 15 lb curl as the V1 reported it (hold-40s, 12-21): the frame that first showed each position, left and
     * right, in tenths of an inch. Frames came about every 39 ms; the position changed about every 118 ms.
     */
    @Test
    fun `a recorded 15 lb curl reads about 47 W a side`() {
        val changes = """
            1177 208.7 203.0
            1257 209.2 202.9
            1371 210.1 204.2
            1487 214.9 210.3
            1606 227.5 223.8
            1723 245.4 242.0
            1841 278.2 275.9
            1956 303.8 304.1
            2075 337.2 336.4
            2191 369.1 367.6
            2309 399.0 397.5
            2427 425.1 422.8
            2545 444.4 441.7
            2665 453.6 446.4
            2781 449.8 443.0
            2896 436.7 431.9
            3017 417.9 414.2
            3130 394.7 392.9
            3249 372.0 365.3
            3366 346.4 336.4
            3482 320.3 307.7
            3600 293.2 281.2
            3718 272.0 260.4
            3831 251.2 237.5
            3947 231.4 221.9
            4063 217.8 210.6
            4179 210.1 205.0
            4295 209.2 204.4
        """.trimIndent().lines().map { line -> line.trim().split(" ").map { it.toDouble() } }
        val rig = Rig()
        rig.loadLb = 15.0
        rig.timeMs = changes.first()[0].toLong() - FRAME_MS
        changes.forEachIndexed { i, (at, left, right) ->
            rig.left = left
            rig.right = right
            val until = changes.getOrNull(i + 1)?.get(0)?.toLong() ?: (at.toLong() + 200)
            var time = at.toLong()
            while (time < until - 20) {
                rig.timeMs = time - FRAME_MS
                rig.frame()
                time += 39
            }
        }
        rig.board = 1
        rig.frame()
        // The fastest two updates: left 303.8 -> 369.1 (65.3 units = 6.53 in) in 235 ms = 27.8 in/s,
        // right 304.1 -> 367.6 in the same time = 27.0 in/s. Times 15 lb times 0.11298 W per lb·in/s.
        val rep = rig.reps.single()
        assertEquals(47.1, rep.leftWatts!!, 0.5)
        assertEquals(45.8, rep.rightWatts!!, 0.5)
    }

    @Test
    fun `the lowering phase does not count, however fast`() {
        val rig = Rig()
        rig.still()
        rig.rep(up = 50.0, down = 200.0)
        assertWatts(watts(20.0, 50.0), rig.reps.single().leftWatts)
    }

    @Test
    fun `the load at each moment counts, not the setting`() {
        val rig = Rig()
        rig.still()
        rig.loadLb = 20.0
        rig.move(25.0, 25.0, 100.0)
        rig.loadLb = 30.0 // eccentric, chains
        rig.move(50.0, 50.0, 100.0)
        rig.board = 1
        rig.frame()
        assertWatts(watts(30.0, 100.0), rig.reps.single().leftWatts)
    }

    @Test
    fun `the board's late first rep gives both its strokes, not the pull to the start`() {
        val rig = Rig()
        rig.still()
        rig.move(30.0, 30.0, 300.0) // taking the handles out to the start position
        rig.still(16)
        rig.rep(up = 60.0, count = false)
        rig.rep(up = 80.0, count = false)
        rig.board = 2
        rig.frame()
        assertEquals(2, rig.reps.size)
        assertWatts(watts(20.0, 60.0), rig.reps[0].leftWatts)
        assertWatts(watts(20.0, 80.0), rig.reps[1].leftWatts)
    }

    @Test
    fun `a rep counted part way up keeps reading its stroke`() {
        val rig = Rig()
        rig.still()
        rig.move(20.0, 20.0, 50.0)
        rig.board = 1
        rig.frame()
        rig.move(90.0, 90.0, 120.0)
        assertWatts(watts(20.0, 120.0), rig.reps.single().leftWatts)
        rig.move(0.0, 0.0, 100.0)
        rig.still()
        rig.rep(up = 70.0)
        assertWatts(watts(20.0, 70.0), rig.reps[1].leftWatts)
    }

    @Test
    fun `a twitch between reps is no rep and does not take a rep's reading`() {
        val rig = Rig()
        rig.still()
        rig.rep(up = 80.0)
        rig.rep(leftBy = 18.0, rightBy = 18.0, up = 45.0, down = 45.0, count = false)
        assertEquals(1, rig.reps.size)
        rig.move(50.0, 50.0, 60.0)
        rig.move(0.0, 0.0, 60.0)
        rig.move(18.0, 18.0, 45.0) // a jerk after the rep, before the counter counts it
        rig.board = 2
        rig.frame()
        assertEquals(2, rig.reps.size)
        assertWatts(watts(20.0, 60.0), rig.reps[1].leftWatts)
    }

    @Test
    fun `a short calf raise reads its own speed`() {
        val rig = Rig()
        rig.still()
        rig.rep(leftBy = 27.0, rightBy = 27.0, up = 30.0, down = 30.0) // 2.7 in at 3 in/s: 6.8 W
        assertWatts(6.78, rig.reps.single().leftWatts)
    }

    /** A pull of [pull] at 50 in/s, [settle] back, then [count] calf raises of 2.7 in at 3 in/s, counted at once. */
    private fun calfRaisesAfterPull(pull: Double, settle: Double, count: Int): Rig {
        val rig = Rig()
        rig.still()
        rig.move(pull, pull, 500.0)
        rig.still(16)
        if (settle > 0.0) {
            rig.move(pull - settle, pull - settle, 60.0)
            rig.still(16)
        }
        repeat(count) { rig.rep(leftBy = 27.0, rightBy = 27.0, up = 30.0, down = 30.0, count = count == 1) }
        if (count > 1) {
            rig.board = count
            rig.frame()
        }
        return rig
    }

    @Test
    fun `the pull to the start position is never a rep`() {
        for (pull in listOf(60.0, 400.0)) for (settle in listOf(0.0, 30.0)) for (count in 1..2) {
            val reps = calfRaisesAfterPull(pull, settle, count).reps
            assertEquals(count, reps.size)
            reps.forEach {
                assertTrue(it.leftWatts != null && abs(it.leftWatts!! - 6.78) < 0.3, "pull $pull, settle $settle, count $count: $reps")
            }
        }
        // A pull shorter than the rep: 1.5 in out, then a 23 in curl
        val rig = Rig()
        rig.still()
        rig.move(15.0, 15.0, 300.0)
        rig.still(16)
        rig.rep(leftBy = 230.0, rightBy = 230.0, up = 150.0)
        assertWatts(watts(20.0, 150.0), rig.reps.single().leftWatts)
    }

    @Test
    fun `the pull to the start is no rep after the weight was off mid-set`() {
        val rig = Rig()
        rig.still()
        rig.rep(up = 60.0)
        rig.rep(up = 60.0)
        rig.weightOn = false
        rig.board = 0
        rig.still()
        rig.weightOn = true
        rig.still()
        rig.move(60.0, 60.0, 500.0)
        rig.still(16)
        rig.rep(leftBy = 27.0, rightBy = 27.0, up = 30.0, down = 30.0)
        assertWatts(6.78, rig.reps.single().leftWatts)
    }

    @Test
    fun `the extra load on the way down never counts`() {
        val rig = Rig()
        rig.still()
        rig.move(230.0, 230.0, 150.0)
        rig.board = 1
        rig.frame()
        rig.loadLb = 40.0 // eccentric, from the turn
        rig.move(0.0, 0.0, 150.0)
        rig.still()
        assertWatts(watts(20.0, 150.0), rig.reps.single().leftWatts)
    }

    @Test
    fun `a hold before the lift is not lifting time`() {
        for (distance in listOf(30.0, 60.0)) {
            val rig = Rig()
            rig.still(50) // 2 s at the bottom
            rig.move(distance, distance, 125.0) // 12.5 in/s
            rig.board = 1
            rig.frame()
            assertWatts(watts(20.0, 125.0), rig.reps.single().leftWatts)
        }
    }

    @Test
    fun `a stroke under way at a reset is not the new set's`() {
        val rig = Rig()
        rig.still()
        rig.move(150.0, 150.0, 250.0)
        rig.tracker.reset()
        rig.sync()
        rig.move(230.0, 230.0, 50.0)
        rig.board = 1
        rig.frame()
        assertWatts(watts(20.0, 50.0), rig.reps.single().leftWatts)
    }

    @Test
    fun `the hollow bars match the counter's lighter reps after a -1`() {
        val rig = Rig()
        rig.still()
        rig.rep()
        rig.rep(isLighter = true)
        assertTrue(rig.tracker.adjust(-1))
        rig.sync() // the counter still says one of the set's reps was lighter
        assertEquals(listOf(true), rig.reps.map { it.lighter })
        assertEquals(1, rig.state.lighterReps)
    }

    @Test
    fun `one arm working leaves the other cable without a bar`() {
        val rig = Rig()
        rig.still()
        rig.rep(leftBy = 50.0, rightBy = 0.0)
        val rep = rig.reps.single()
        assertTrue(rep.leftWatts != null)
        assertNull(rep.rightWatts)
        assertEquals(rep.leftWatts, rep.totalWatts)
    }

    private fun halves(s: RepBarsState) = s.reps.map { s.half(it, true) to s.half(it, false) }
    private fun state(vararg reps: Pair<Double?, Double?>) =
        RepBarsState(reps.map { RepBar(it.first, it.second, false) }, 10)

    @Test
    fun `alternating arms show each rep in its own arm's half`() {
        val rig = Rig()
        rig.still()
        rig.rep(leftBy = 50.0, rightBy = 0.0, up = 80.0)
        rig.rep(leftBy = 0.0, rightBy = 50.0, up = 100.0)
        rig.rep(leftBy = 50.0, rightBy = 0.0, up = 60.0)
        val g = rig.state
        assertEquals(
            listOf(RepHalf.BAR to RepHalf.EMPTY, RepHalf.EMPTY to RepHalf.BAR, RepHalf.BAR to RepHalf.EMPTY), halves(g)
        )
        // Against the left arm's best (80), not the right arm's (100); one scale for both
        assertTrue(rig.state.dropPct!! in 23..27, "${rig.state.dropPct}")
        assertEquals(g.reps[1].rightWatts, rig.state.scaleWatts)
        assertTrue(rig.state.description().contains("last rep, left arm, "), rig.state.description())
    }

    @Test
    fun `one arm only, both arms, and a reading missing from a both-arms move`() {
        val one = state(20.0 to null, 18.0 to null)
        assertEquals(List(2) { RepHalf.BAR to RepHalf.EMPTY }, halves(one))
        assertEquals(10, one.dropPct)

        val both = state(20.0 to 30.0, 18.0 to 27.0)
        assertEquals(List(2) { RepHalf.BAR to RepHalf.BAR }, halves(both))
        assertEquals(10, both.dropPct)
        assertTrue(!both.description().contains("arm"), both.description())

        val missing = state(20.0 to 30.0, 20.0 to 30.0, 19.0 to null)
        assertEquals(RepHalf.BAR to RepHalf.NO_READING, halves(missing).last())
        assertNull(missing.dropPct, "half a reading is no fatigue drop")
        assertTrue(!missing.description().contains("arm"), missing.description())

        val none = state(20.0 to null, null to null)
        assertEquals(RepHalf.NO_READING to RepHalf.NO_READING, halves(none).last())
        assertNull(none.dropPct)
    }

    @Test
    fun `mixed reps compare with their own kind`() {
        val mixed = state(20.0 to 30.0, null to 40.0, 10.0 to null, 25.0 to null)
        assertEquals(
            listOf(RepHalf.BAR to RepHalf.BAR, RepHalf.EMPTY to RepHalf.BAR, RepHalf.BAR to RepHalf.EMPTY, RepHalf.BAR to RepHalf.EMPTY),
            halves(mixed)
        )
        assertEquals(0, mixed.dropPct)
    }

    /** An alternating curl as the V1 reported it (12-29): L R L R, the board counting the first two together. */
    @Test
    fun `a recorded alternating curl is one rep per arm`() {
        val rows = javaClass.getResource("/alternating-curl-12-29.csv")!!.readText().trim().lines().drop(1)
            .map { line -> line.split(",").map { it.toDouble() } }
        val rig = Rig()
        rows.forEach { (at, load, left, right, board) ->
            rig.timeMs = 1_000L + at.toLong() - FRAME_MS
            rig.loadLb = load
            rig.left = left
            rig.right = right
            rig.board = board.toInt()
            rig.frame()
        }
        val g = rig.state
        val l = RepHalf.BAR to RepHalf.EMPTY
        val r = RepHalf.EMPTY to RepHalf.BAR
        assertEquals(listOf(l, r, l, r), halves(g), "${g.reps}")
        assertTrue(rig.state.dropPct!! < 15, "${rig.state.dropPct} ${g.reps}")
        assertEquals(listOf(0, 0, 1, 1), g.slotOf)
    }

    /**
     * An alternating curl as the V1 reported it (12-30): L R L R, a pause, L R. The board stayed at 0 until the top
     * of rep 2, then counted 2, while the kiosk showed rep 1 from the cables once the left arm was back down and the
     * right one nearly up: a count of 1 at [FIRST_REP_SEEN_MS].
     */
    @Test
    fun `a first rep counted while the other arm is on its way up keeps its own bar`() {
        val rows = javaClass.getResource("/alternating-curl-12-30.csv")!!.readText().trim().lines().drop(1)
            .map { line -> line.split(",").map { it.toDouble() } }
        val rig = Rig()
        rows.forEach { row ->
            val (at, on, load, left, right) = row
            val board = row[5]
            rig.timeMs = 1_000L + at.toLong() - FRAME_MS
            rig.weightOn = on > 0
            rig.loadLb = load
            rig.left = left
            rig.right = right
            rig.board = if (on > 0 && board == 0.0 && at >= FIRST_REP_SEEN_MS) 1 else board.toInt()
            rig.frame()
        }
        val g = rig.state
        val l = RepHalf.BAR to RepHalf.EMPTY
        val r = RepHalf.EMPTY to RepHalf.BAR
        assertEquals(listOf(l, r, l, r, l, r), halves(g), "${g.reps}")
        assertEquals(listOf(0, 0, 1, 1, 2, 2), g.slotOf)
    }

    @Test
    fun `a short move of the other arm before the first counted rep is not that rep`() {
        val rig = Rig()
        rig.still()
        rig.move(toLeft = 100.0)
        rig.move(toLeft = 0.0)
        rig.still(2)
        rig.move(toRight = 200.0)
        rig.board = 1
        rig.still(2)
        assertEquals(listOf(RepHalf.EMPTY to RepHalf.BAR), halves(rig.state), "${rig.reps}")
    }

    @Test
    fun `a slot holds the same rep number of both arms`() {
        val l = 20.0 to null
        val r = null to 20.0
        val both = 20.0 to 20.0
        assertEquals(listOf(0, 0, 1, 1, 2, 3), state(l, r, l, r, l, l).slotOf)
        assertEquals(listOf(0, 1, 0), state(r, r, l).slotOf)
        assertEquals(listOf(0, 1, 2), state(both, both, both).slotOf)
        // A rep of both arms after more of one: never on top of an earlier bar
        assertEquals(listOf(0, 1, 2, 3, 3), state(l, l, both, l, r).slotOf)
        // Most reps used both arms: a missing reading is still a rep of both
        assertEquals(listOf(0, 1, 2), state(both, both, l).slotOf)
    }

    @Test
    fun `an alternating goal is split over the arms`() {
        val reps = List(6) { if (it % 2 == 0) RepBar(20.0, null, false) else RepBar(null, 20.0, false) }
        fun slots(goal: Int?, alternating: Boolean, count: Int = 0) =
            RepBarsState(reps.take(count), goal, alternating = alternating).slots(10)
        assertEquals(6, slots(12, true))
        assertEquals(6, slots(12, true, 6))
        assertEquals(6, slots(11, true))
        assertEquals(12, slots(12, false))
        assertEquals(10, slots(null, true))
        assertEquals(3, slots(4, true, 6)) // more reps than planned: room for all of them
    }

    /** Triangles of 50 units up and down, each a second long each way, starting at these frames. */
    private fun Rig.lifts(left: List<Int>, right: List<Int>, frames: Int, countAt: Map<Int, Int>) {
        fun at(starts: List<Int>, f: Int) = starts.sumOf { max(0, 25 - abs(f - it - 25)) * 2.0 }
        still()
        for (f in 0..frames) {
            if (f % 3 == 0) {
                this.left = at(left, f)
                this.right = at(right, f)
            }
            countAt[f]?.let { board = it }
            frame()
        }
    }

    private fun Rig.sides() = state.reps.map { (it.leftWatts != null) to (it.rightWatts != null) }

    @Test
    fun `a count step of two is split by the strokes`() {
        val l = true to false
        val r = false to true
        val both = true to true
        // Alternating with a small overlap
        Rig().let {
            it.lifts(listOf(0), listOf(40), 100, mapOf(66 to 2))
            assertEquals(listOf(l, r), it.sides())
        }
        // Both arms, counted late
        Rig().let {
            it.lifts(listOf(0, 60), listOf(0, 60), 120, mapOf(87 to 2))
            assertEquals(listOf(both, both), it.sides())
        }
        // Both arms, one a little later, counted one at a time and two at once
        Rig().let {
            it.lifts(listOf(0, 60), listOf(8, 68), 130, mapOf(27 to 1, 87 to 2))
            assertEquals(listOf(both, both), it.sides())
        }
        Rig().let {
            it.lifts(listOf(0, 60), listOf(8, 68), 130, mapOf(100 to 2))
            assertEquals(listOf(both, both), it.sides())
        }
        // Three strokes for two reps: the newest two
        Rig().let {
            it.lifts(listOf(0, 80), listOf(40), 140, mapOf(108 to 2))
            assertEquals(listOf(r, l), it.sides())
        }
        // The other arm is on its way up when the rep is counted: that is the next one's
        Rig().let {
            it.lifts(listOf(0), listOf(20), 100, mapOf(30 to 1, 48 to 2))
            assertEquals(listOf(l, r), it.sides())
        }
    }

    @Test
    fun `a short wobble after the rep does not delete it`() {
        // A shift up after a pause at the top, and a bounce on the way down
        listOf<Rig.() -> Unit>(
            { still(16); move(205.0, 205.0, 100.0) },
            { move(185.0, 185.0, 100.0); move(194.0, 194.0, 100.0) }
        ).forEach { wobble ->
            val rig = Rig()
            rig.still()
            rig.move(200.0, 200.0, 200.0)
            rig.wobble()
            rig.board = 1
            rig.frame()
            assertWatts(watts(20.0, 200.0), rig.reps.single().leftWatts)
        }
    }

    @Test
    fun `a rep counted before it has risen a rep's length still reads`() {
        val rig = Rig()
        rig.still()
        rig.move(12.0, 12.0, 50.0)
        rig.board = 1
        rig.frame()
        rig.move(90.0, 90.0, 120.0)
        assertWatts(watts(20.0, 120.0), rig.reps.single().leftWatts)
    }

    @Test
    fun `the other arm's early start is not part of this rep`() {
        // One update before the count (a stroke of no length yet), and three
        listOf<Rig.() -> Unit>(
            {
                move(60.0, 0.0, 100.0)
                left = 65.0
                right = 35.0
                frame()
                left = 70.0
                frame()
            },
            {
                move(50.0, 0.0, 100.0)
                move(70.0, 30.0, 170.0)
            }
        ).forEach { overlap ->
            val rig = Rig()
            rig.still()
            rig.overlap()
            rig.board = 1
            rig.frame()
            rig.move(70.0, 70.0, 100.0)
            rig.board = 2
            rig.frame()
            assertEquals(listOf(true to false, false to true), rig.sides())
        }
    }

    @Test
    fun `both arms counted part way up are one rep`() {
        for (late in listOf(0, 3)) Rig().let {
            it.lifts(listOf(0), listOf(late), 100, mapOf(18 to 1))
            assertEquals(listOf(true to true), it.sides(), "$late frames late")
        }
        // 30% late, counted at the first arm's top
        Rig().let {
            it.lifts(listOf(0), listOf(8), 100, mapOf(27 to 1))
            assertEquals(listOf(true to true), it.sides())
        }
    }

    @Test
    fun `a lighter mark on a rep already counted shows`() {
        val rig = Rig()
        rig.assist = "burnout"
        rig.still()
        rig.rep()
        assertEquals(0, rig.state.lighterReps)
        rig.lighter = 1
        rig.sync()
        assertEquals(1, rig.state.lighterReps)
        assertTrue(rig.reps.single().lighter)
    }

    @Test
    fun `half a reading shows no watts`() {
        val missing = state(20.0 to 30.0, 20.0 to 30.0, 19.0 to null)
        assertNull(missing.shownWatts)
        assertTrue(missing.description().contains("no power reading"), missing.description())
        assertEquals(50.0, state(20.0 to 30.0).shownWatts)
        assertEquals(19.0, state(19.0 to null).shownWatts)
    }

    @Test
    fun `a short hiccup in the frames keeps the stroke, and reads no speed across it`() {
        val rig = Rig()
        rig.still()
        rig.move(150.0, 150.0, 150.0)
        rig.timeMs += 160
        rig.move(170.0, 170.0, 100.0)
        rig.board = 1
        rig.frame()
        assertWatts(watts(20.0, 150.0), rig.reps.single().leftWatts)

        // The speed read after it starts again from a fresh position, never too high
        val after = Rig()
        after.still()
        after.move(20.0, 20.0, 100.0)
        after.timeMs += 160
        after.move(200.0, 200.0, 100.0)
        after.board = 1
        after.frame()
        assertWatts(watts(20.0, 100.0), after.reps.single().leftWatts)
    }

    @Test
    fun `weight off, a lost link and replayed frames give nothing`() {
        listOf<Rig.() -> Unit>({ weightOn = false }, { stale = true }).forEach { spoil ->
            val rig = Rig()
            rig.still()
            rig.spoil()
            rig.move(50.0, 50.0, 200.0)
            rig.move(0.0, 0.0, 200.0)
            rig.weightOn = true
            rig.stale = false
            rig.board = 1
            rig.still()
            assertNull(rig.reps.single().totalWatts)
        }
    }

    @Test
    fun `a jump or a gap in the positions is not speed`() {
        val rig = Rig()
        rig.still()
        rig.left = 200.0
        rig.right = 200.0
        rig.frame()
        rig.still()
        rig.board = 1
        rig.frame()
        assertNull(rig.reps.single().totalWatts)

        val gap = Rig()
        gap.still()
        gap.timeMs += 5_000
        gap.left = 50.0
        gap.right = 50.0
        gap.still()
        gap.board = 1
        gap.frame()
        assertNull(gap.reps.single().totalWatts)
    }

    @Test
    fun `a rep with no samples and a rep added by hand have no value`() {
        val rig = Rig()
        rig.still()
        rig.board = 1
        rig.frame()
        rig.rep(up = 80.0)
        assertTrue(rig.tracker.adjust(1))
        rig.sync()
        assertEquals(3, rig.reps.size)
        assertNull(rig.reps[0].totalWatts)
        assertTrue(rig.reps[1].totalWatts != null)
        assertNull(rig.reps[2].totalWatts)
    }

    @Test
    fun `minus one drops the newest and the counter goes on`() {
        val rig = Rig()
        rig.still()
        rig.rep(up = 60.0)
        rig.rep(up = 80.0)
        assertTrue(rig.tracker.adjust(-1))
        rig.sync()
        assertEquals(1, rig.reps.size)
        assertWatts(watts(20.0, 60.0), rig.reps[0].leftWatts)
        rig.rep(up = 100.0)
        assertEquals(2, rig.reps.size)
        assertWatts(watts(20.0, 100.0), rig.reps[1].leftWatts)
    }

    @Test
    fun `weight off holds the bars and the next engagement's first rep replaces them`() {
        val rig = Rig()
        rig.still()
        rig.rep(up = 60.0)
        rig.rep(up = 60.0)
        rig.weightOn = false
        rig.board = 0
        rig.still()
        assertEquals(2, rig.reps.size)
        rig.weightOn = true
        rig.still()
        assertEquals(2, rig.reps.size)
        rig.rep(up = 90.0)
        assertEquals(1, rig.reps.size)
        assertWatts(watts(20.0, 90.0), rig.reps[0].leftWatts)
    }

    /** Weight off (the board zeroes its count), then on again. */
    private fun Rig.pause(whileOff: Rig.() -> Unit = {}) {
        weightOn = false
        board = 0
        still()
        whileOff()
        weightOn = true
        still()
    }

    @Test
    fun `a paused set keeps its bars and goes on`() {
        val rig = Rig()
        rig.step = step()
        rig.still()
        rig.rep(up = 60.0)
        rig.rep(up = 80.0)
        val before = rig.reps
        rig.pause()
        rig.rep(up = 100.0)
        assertEquals(3, rig.reps.size)
        assertEquals(before, rig.reps.take(2))
        assertWatts(watts(20.0, 100.0), rig.reps[2].leftWatts)
    }

    @Test
    fun `two pauses, and the pull back to the start after one is no rep`() {
        val rig = Rig()
        rig.step = step()
        rig.still()
        rig.rep(up = 60.0)
        rig.pause()
        rig.rep(up = 80.0)
        rig.pause()
        rig.move(60.0, 60.0, 500.0)
        rig.still(16)
        rig.rep(leftBy = 27.0, rightBy = 27.0, up = 30.0, down = 30.0)
        assertEquals(3, rig.reps.size)
        assertWatts(watts(20.0, 60.0), rig.reps[0].leftWatts)
        assertWatts(watts(20.0, 80.0), rig.reps[1].leftWatts)
        assertWatts(6.78, rig.reps[2].leftWatts)
    }

    @Test
    fun `a -1 or +1 during the pause keeps the right bars`() {
        for (delta in listOf(-1, 1)) {
            val rig = Rig()
            rig.step = step()
            rig.still()
            rig.rep(up = 60.0)
            rig.rep(up = 80.0)
            val before = rig.reps
            rig.pause {
                assertTrue(tracker.adjust(delta))
                sync()
            }
            rig.rep(up = 100.0)
            assertEquals(3 + delta, rig.reps.size)
            val kept = minOf(2, 2 + delta)
            assertEquals(before.take(kept), rig.reps.take(kept))
            if (delta > 0) assertNull(rig.reps[2].totalWatts)
            assertWatts(watts(20.0, 100.0), rig.reps.last().leftWatts)
        }
    }

    @Test
    fun `lighter reps before the pause stay lighter`() {
        val rig = Rig()
        rig.step = step()
        rig.still()
        rig.rep()
        rig.rep(isLighter = true)
        rig.pause()
        rig.rep()
        assertEquals(listOf(false, true, false), rig.reps.map { it.lighter })
        assertTrue(rig.reps.all { it.totalWatts != null })
    }

    @Test
    fun `a replaced count after a pause starts the bars again`() {
        listOf<Pair<RoutineStep?, Rig.() -> Unit>>(
            null to {}, // Free Lift
            step(reps = 2) to {}, // target reached
            step() to { loadLb = 25.0 } // another load
        ).forEach { (step, change) ->
            val rig = Rig()
            rig.step = step
            rig.still()
            rig.rep()
            rig.rep()
            rig.pause(change)
            rig.rep()
            assertEquals(1, rig.reps.size, "$step")
        }
    }

    @Test
    fun `a reset, a log, a new step and a new exercise start the bars again`() {
        listOf<Rig.() -> Unit>(
            { tracker.reset(); sync() },
            { stepIdx = 1; frame() },
            { exercise = "row"; frame() }
        ).forEach { end ->
            val rig = Rig()
            rig.still()
            rig.rep()
            rig.end()
            assertTrue(rig.state.isEmpty)
        }
    }

    @Test
    fun `lighter reps are marked as the counter marks them`() {
        val rig = Rig()
        rig.still()
        rig.rep()
        rig.rep(up = 60.0, isLighter = true)
        assertEquals(listOf(false, true), rig.reps.map { it.lighter })
        assertEquals(1, rig.state.lighterReps)
        assertNull(rig.state.dropPct)
    }

    @Test
    fun `the drop is against the set's best rep`() {
        val rig = Rig()
        rig.still()
        rig.rep(up = 100.0)
        rig.rep(up = 75.0)
        assertTrue(rig.state.dropPct!! in 23..27, "${rig.state.dropPct}")
        assertEquals(rig.reps[0].leftWatts, rig.state.scaleWatts)
    }

    @Test
    fun `a timed step has no rep goal`() {
        val rig = Rig()
        rig.step = step(reps = 1).copy(targetSeconds = 30)
        rig.still()
        assertNull(rig.state.goal)
    }

    @Test
    fun `the state is the same object until something changes`() {
        val rig = Rig()
        rig.still()
        val before = rig.state
        rig.still()
        assertTrue(before === rig.state)
        rig.rep()
        assertNotEquals(before, rig.state)
        assertTrue(rig.state.description().startsWith("Rep power, last rep "), rig.state.description())
    }

    @Test
    fun `rep bars takes the symmetry and velocity row's place only while shown`() {
        val default = WorkoutLayout.DEFAULT
        val bars = default.with(WorkoutCard.REP_BARS, CardMode.SHOWN)
        val none = default.with(WorkoutCard.SYMMETRY, CardMode.HIDDEN).with(WorkoutCard.VELOCITY, CardMode.HIDDEN)
        assertEquals(TelemetryRow.SYMMETRY_VELOCITY, TelemetryRow.of(default, telemetryOn = true))
        assertEquals(TelemetryRow.NONE, TelemetryRow.of(default, telemetryOn = false))
        assertEquals(TelemetryRow.NONE, TelemetryRow.of(none, telemetryOn = true))
        assertEquals(TelemetryRow.REP_BARS, TelemetryRow.of(bars, telemetryOn = true))
        assertEquals(TelemetryRow.REP_BARS, TelemetryRow.of(bars, telemetryOn = false))
        // Hiding it again brings back the row as the lifter had it
        val half = default.with(WorkoutCard.VELOCITY, CardMode.HIDDEN)
        val again = half.with(WorkoutCard.REP_BARS, CardMode.SHOWN).with(WorkoutCard.REP_BARS, CardMode.HIDDEN)
        assertEquals(half, again)
    }

    @Test
    fun `the card's text reads and the two arms show apart, in every built-in theme`() {
        for (pack in ThemePacks.BUILT_IN) for (isDark in listOf(true, false)) for (swatch in SwonalThemeTokens.ACCENT_SWATCHES) {
            val p = SwonalThemeTokens.resolveVariant(isDark, swatch.hex, pack)
            val name = "${pack.id} dark=$isDark ${swatch.name}"
            val strip = intArrayOf(p.bgCanvas, p.bgCanvasCenter).map { ThemeContrast.composite(p.recessedStripFill, it) }.toIntArray()
            val first = RepBarColors.first(p.accentInk, strip, p.textPrimary)
            val second = RepBarColors.second(first, strip, intArrayOf(p.historyLoadLevel(2), p.historyLoadLevel(4), p.textPrimary))
            // The strip is see-through: over either end of the canvas gradient
            for (fill in strip) {
                for (text in listOf(p.textPrimary, p.textMuted, p.warningText)) {
                    assertTrue(ThemeContrast.textRatio(text, fill) >= 4.5, "$name: text ${ThemeContrast.textRatio(text, fill)}")
                }
                // Bars and marker dots
                assertTrue(ThemeContrast.ratio(first, fill) >= 3.0, "$name: first faint")
                assertTrue(ThemeContrast.ratio(second, fill) >= 3.0, "$name: second faint")
            }
            assertTrue(RepBarColors.distance(first, second) >= 25.0, "$name: ${RepBarColors.distance(first, second)}")
        }
    }

    private companion object {
        const val FRAME_MS = 39L
        /** In alternating-curl-12-30.csv. */
        const val FIRST_REP_SEEN_MS = 3806L
    }
}
