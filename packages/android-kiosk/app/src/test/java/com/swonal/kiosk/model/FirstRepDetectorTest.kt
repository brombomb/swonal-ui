package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class FirstRepDetectorTest {

    private class Row(val ms: Long, val left: Double, val right: Double, val board: Int)

    /** One weight-on engagement recorded on a V1 (positions in 0.1 in, the board's raw count). */
    private fun recording(name: String): List<Row> =
        javaClass.getResourceAsStream("/first-rep/$name.csv")!!.bufferedReader().readLines().drop(1).map { line ->
            val (ms, left, right, board) = line.split(",")
            Row(ms.toLong(), left.toDouble(), right.toDouble(), board.toInt())
        }

    /** When the detector sees rep 1 (ms into the engagement), or null; [boardBlind] hides the board's count from it. */
    private fun seenAt(name: String, boardBlind: Boolean = false): Long? {
        val detector = FirstRepDetector()
        detector.onFrame(0, false, false, 0, "set", 0, 0.0, 0.0)
        var seen: Long? = null
        for (row in recording(name)) {
            val board = if (boardBlind) 0 else row.board
            if (detector.onFrame(row.ms + 100, true, false, board, "set", 0, row.left, row.right)) {
                assertNull(seen, "only one rep per engagement")
                seen = row.ms
            }
        }
        return seen
    }

    private fun boardAt(name: String): Long = recording(name).first { it.board > 0 }.ms

    private fun assertEarly(name: String, expectedMs: Long) {
        assertEquals(expectedMs, seenAt(name), name)
        assertEquals(true, expectedMs < boardAt(name), name)
    }

    @Test
    fun `recorded one arm burnout set is seen as the first rep ends`() = assertEarly("burnout_one_arm", 3_830)

    @Test
    fun `recorded set with both arms`() = assertEarly("both_arms", 3_000)

    @Test
    fun `recorded alternating curl`() = assertEarly("alternating_curl", 4_070)

    @Test
    fun `recorded short calf raise counts on the board first`() {
        assertNull(seenAt("calf_preset"))
    }

    @Test
    fun `recorded calf raise with long travel`() = assertEarly("calf_long_travel", 3_250)

    @Test
    fun `recorded set that goes in and back out`() = assertEarly("in_and_back_one_arm", 3_670)

    @Test
    fun `recorded sets whose handles come back to the arm are left to the board`() {
        for (name in listOf("from_arm_standard", "from_arm_offset_zero", "from_arm_one_side")) {
            assertNull(seenAt(name, boardBlind = true), name)
        }
    }

    @Test
    fun `recorded sets done seated close to the machine, the start held near the arm`() {
        // Back at the start and held there
        assertEarly("seated_hold_then_curl", 7_590)
        // Back at the start and straight out again
        assertEarly("seated_two_curls", 5_050)
    }

    @Test
    fun `recorded seated sets pulled soon after the weight comes on, back to under 3 in`() {
        // One rep, which the board never counts
        assertEquals(4_380, seenAt("seated_one_rep"))
        // Pulled from 2.3 in, back to 3.5 in, and out again
        assertEarly("from_arm_five_reps", 3_710)
        assertEarly("seated_three_reps", 3_668)
        assertEarly("seated_one_arm_left", 3_328)
        assertEarly("seated_one_arm_right", 2_701)
    }

    @Test
    fun `a recorded set stepped back from the machine with the weight on counts its first rep, not the step`() {
        assertEarly("stepped_back_from_machine", 5_983)
    }

    @Test
    fun `recorded moves that are no rep`() {
        for (name in listOf("pull_to_start_and_hold", "handles_put_back", "handles_put_back_seated", "slack_only", "slack_then_pull_in")) {
            assertNull(seenAt(name, boardBlind = true), name)
        }
    }

    @Test
    fun `no recorded set ever reads more than the board counted, or 1 before it counts`() {
        for (file in File(javaClass.getResource("/first-rep")!!.toURI()).listFiles()!!) {
            val name = file.name.removeSuffix(".csv")
            val detector = FirstRepDetector()
            detector.onFrame(0, false, false, 0, "set", 0, 0.0, 0.0)
            val tracker = SetRepTracker()
            tracker.onFrame(0, "set", false)
            var last = 0
            for (row in recording(name)) {
                val first = detector.onFrame(row.ms + 100, true, false, row.board, "set", 0, row.left, row.right)
                val reps = tracker.onFrame(row.board, "set", firstRep = first)
                assertTrue(reps <= maxOf(row.board, 1), "$name at ${row.ms}")
                assertTrue(reps >= last, "$name at ${row.ms}")
                last = reps
            }
            // The V1 board reads 0 in the frame that reads the weight off
            assertEquals(last, tracker.onFrame(0, "set", false), name)
        }
    }

    /** The left cable through [points] (position to the ms it takes to get there), a frame every 40 ms. */
    private class Path(start: Double, val detector: FirstRepDetector = FirstRepDetector()) {
        var ms = 0L
        var pos = start
        var reps = 0

        init {
            detector.onFrame(ms, false, false, 0, "set", 0, pos, 0.0)
            frame()
        }

        fun frame(blocked: Boolean = false, board: Int = 0, key: String = "set", generation: Long = 0, on: Boolean = true) {
            ms += 40
            if (detector.onFrame(ms, on, blocked, board, key, generation, pos, 0.0)) reps++
        }

        fun to(target: Double, overMs: Long = 800): Path {
            val from = pos
            val steps = (overMs / 40).toInt()
            for (i in 1..steps) {
                pos = from + (target - from) * i / steps
                frame()
            }
            return this
        }

        fun hold(forMs: Long = 600): Path = to(pos, forMs)
    }

    @Test
    fun `a single rep counts once it stops where it began`() {
        assertEquals(1, Path(200.0).hold().to(420.0).to(202.0).hold().reps)
    }

    @Test
    fun `a squat goes in and back out after the pull to the start`() {
        val path = Path(0.0).to(300.0).hold()
        assertEquals(0, path.reps)
        assertEquals(1, path.to(120.0).to(298.0).hold().reps)
    }

    @Test
    fun `pulling the handles out to the start position is no rep`() {
        assertEquals(0, Path(0.0).to(300.0).hold(3_000).reps)
        assertEquals(0, Path(0.0).to(150.0).hold().to(300.0).hold(3_000).reps)
        assertEquals(0, Path(0.0).to(320.0).to(290.0).hold(3_000).reps)
    }

    @Test
    fun `handles pulled out and put back are no rep`() {
        assertEquals(0, Path(0.0).to(300.0).hold().to(0.0).hold().reps)
        // Nor on the way back past a start position they were already at
        assertEquals(0, Path(200.0).to(320.0).to(0.0).hold().reps)
    }

    @Test
    fun `a twitch or a short move is no rep`() {
        assertEquals(0, Path(200.0).hold().to(212.0, 200).to(200.0, 200).hold().reps)
        assertEquals(0, Path(200.0).to(188.0, 200).to(200.0, 200).hold().reps)
    }

    @Test
    fun `a 3 in sway counts nothing, also after a release and a re-engage`() {
        for (sway in listOf(30.0, -30.0)) {
            val path = Path(200.0).hold(1_200)
            assertEquals(0, path.to(200.0 + sway).to(200.0).hold().to(200.0 + sway).to(200.0).hold().reps, "$sway")
            path.frame(on = false)
            path.frame()
            assertEquals(0, path.hold().to(200.0 + sway).to(200.0).hold().reps, "$sway again")
        }
    }

    @Test
    fun `a move of 4 in is a rep, one that ends well short of its start is not`() {
        // Held past the slack window first
        assertEquals(1, Path(200.0).hold(1_200).to(242.0).to(200.0).hold().reps)
        assertEquals(1, Path(200.0).hold(1_200).to(158.0).to(200.0).hold().reps)
        assertEquals(0, Path(200.0).hold(1_200).to(236.0).to(200.0).hold().reps)
        assertEquals(0, Path(200.0).hold(1_200).to(260.0).to(218.0).hold().reps)
    }

    @Test
    fun `half way back is no rep`() {
        assertEquals(0, Path(200.0).to(400.0).to(300.0).hold().reps)
    }

    @Test
    fun `a rep from a start held near the arm counts once it is held there or pulled out again`() {
        assertEquals(1, Path(40.0).hold(1_500).to(260.0).to(40.0).hold(1_200).reps)
        assertEquals(1, Path(40.0).hold(1_500).to(260.0).to(40.0).to(120.0).reps)
        // Not on the way through: put back to the arm, also with a short stop or a twitch there
        assertEquals(0, Path(40.0).hold(1_500).to(260.0).to(40.0).to(0.0).hold(2_000).reps)
        assertEquals(0, Path(40.0).hold(1_500).to(260.0).to(40.0).hold(600).to(0.0).hold(2_000).reps)
        assertEquals(0, Path(40.0).hold(1_500).to(260.0).to(40.0).to(50.0, 200).to(0.0).hold(2_000).reps)
    }

    @Test
    fun `near the arm the start must be held, clear of the arm, and pulled out from`() {
        assertEquals(0, Path(40.0).to(260.0).to(40.0).hold(2_000).reps)
        assertEquals(1, Path(40.0).hold(400).to(260.0).to(40.0).hold(2_000).reps)
        assertEquals(0, Path(12.0).hold(1_500).to(260.0).to(12.0).hold(2_000).reps)
        assertEquals(1, Path(20.0).hold(1_500).to(260.0).to(20.0).hold(2_000).reps)
        assertEquals(0, Path(20.0).hold(1_500).to(260.0).to(20.0).to(0.0).hold(2_000).reps)
        // Handles let in from a start farther out and back
        assertEquals(0, Path(260.0).hold(1_500).to(40.0).to(260.0).hold(2_000).reps)
    }

    @Test
    fun `adjusting the grip near the arm is no rep, also right before the pull to the start position`() {
        assertEquals(0, Path(30.0).hold(400).to(72.0, 400).to(35.0, 400).to(260.0).hold(2_000).reps)
        assertEquals(0, Path(30.0).hold(400).to(72.0, 400).to(32.0, 400).hold(2_000).reps)
        // The rep after it still counts
        assertEquals(1, Path(30.0).hold(400).to(72.0, 400).to(35.0, 400).to(260.0).to(35.0).hold(1_200).reps)
    }

    @Test
    fun `handles pulled out from near the arm and put back slowly are no rep`() {
        assertEquals(0, Path(33.0).hold(500).to(260.0).to(0.0, 4_000).hold(2_000).reps)
        // Held just above the start first: that time doesn't count for being back at it
        assertEquals(0, Path(20.0).hold(500).to(260.0).to(37.0).hold(1_500).to(0.0, 1_000).hold(2_000).reps)
    }

    @Test
    fun `the slack drawn in moves the start, not the place a rep may end by more than an inch`() {
        // 0.8 in of slack: back to where it was before that is back at the start
        assertEquals(1, Path(33.0).to(25.0, 400).hold(500).to(260.0).to(38.0).hold(1_200).reps)
        assertEquals(0, Path(48.0).to(25.0, 400).hold(500).to(260.0).to(58.0).hold(1_200).reps)
    }

    @Test
    fun `a start just past the 6 in limit may come back to just under it`() {
        assertEquals(1, Path(62.0).hold(1_500).to(260.0).to(57.0).hold(1_200).reps)
        assertEquals(1, Path(74.0).hold(1_500).to(260.0).to(59.5).hold(1_200).reps)
        assertEquals(0, Path(62.0).hold(1_500).to(260.0).to(0.0).hold(2_000).reps)
    }

    @Test
    fun `handles in and out from the arm before the set are no rep`() {
        assertEquals(0, Path(0.0).hold(1_500).to(80.0).to(0.0).hold(1_500).to(150.0).to(0.0).hold(2_000).reps)
    }

    @Test
    fun `handles put back after one rep are no rep on the way`() {
        assertEquals(0, Path(0.0).to(260.0).hold(1_500).to(0.0).hold(2_000).reps)
    }

    @Test
    fun `a slow pull to the start with a hold near the arm is no rep`() {
        assertEquals(0, Path(0.0).hold(1_500).to(40.0, 2_000).hold(2_000).to(260.0, 3_000).hold(3_000).reps)
        assertEquals(0, Path(40.0).hold(1_500).to(260.0, 3_000).hold(3_000).reps)
    }

    @Test
    fun `only the first rep is its business`() {
        assertEquals(1, Path(200.0).to(400.0).to(200.0).to(400.0).to(200.0).hold().reps)
    }

    @Test
    fun `nothing once the board counts, or the set or its positions change, until the weight is off`() {
        val doubts = listOf<Path.() -> Unit>(
            { frame(board = 1) },
            { frame(blocked = true) },
            { frame(key = "other") },
            { frame(generation = 1) },
            { ms += 5_000; frame() }
        )
        for (doubt in doubts) {
            val path = Path(200.0).hold()
            path.doubt()
            assertEquals(0, path.to(400.0).to(200.0).hold().reps)
            path.frame(on = false)
            path.frame()
            assertEquals(1, path.to(400.0).to(200.0).hold().reps)
        }
    }

    @Test
    fun `weight already on at the first frame counts nothing`() {
        val detector = FirstRepDetector()
        var seen = false
        var ms = 0L
        for (pos in (200..400 step 10) + (400 downTo 200 step 10) + List(20) { 200 }) {
            ms += 40
            seen = detector.onFrame(ms, true, false, 0, "set", 0, pos.toDouble(), 0.0) || seen
        }
        assertEquals(false, seen)
    }
}
