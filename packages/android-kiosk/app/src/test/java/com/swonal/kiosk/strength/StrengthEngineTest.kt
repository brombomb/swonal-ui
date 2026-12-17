package com.swonal.kiosk.strength

import com.swonal.kiosk.model.Units
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [StrengthEngine] rules (docs/history-design.md §15) with hand-computed values. Points = 500 × Epley 1RM ÷
 * baseline; a 1-rep set's estimate is its weight.
 */
class StrengthEngineTest {

    companion object {
        private const val DAY_MS = 24L * 60 * 60 * 1000

        private fun ex(id: String, key: String?, group: String?, name: String? = id, accessory: String = "HANDLES",
                       place: String = "tonal", sides: String = "together", tracking: String = "reps") =
            StrengthExercise(id, name, key, group, accessory, place, sides, tracking)

        /** HORIZONTAL_PRESS 120, compound. */
        private val BENCH = ex("bench", "bench-press", "Chest", "Bench Press")

        /** CHEST_FLY 55. */
        private val FLY = ex("fly", "cable-fly", "Chest", "Cable Fly")

        /** ROW 120, compound. */
        private val ROW = ex("row", "seated-cable-row", "Back", "Seated Cable Row")

        /** OVERHEAD_PRESS_SINGLE 40, compound. */
        private val SA_PRESS = ex("sapress", "seated-single-arm-overhead-press", "Shoulders", "Seated Single-Arm Overhead Press")

        /** OVERHEAD_PRESS 80, compound. */
        private val OH_PRESS = ex("ohpress", "standing-overhead-press", "Shoulders", "Standing Overhead Press")

        /** CURL 65, alternating. */
        private val ALT_CURL = ex("altcurl", "alternating-biceps-curl", "Arms", "Alternating Biceps Curl", sides = " Alternating ")

        /** CURL 65, both arms together. */
        private val CURL = ex("curl", "bicep-curl", "Arms", "Bicep Curl")

        /** CORE_CHOP 50. */
        private val CHOP = ex("chop", "standing-woodchopper", "Core", "Standing Woodchopper")

        private val PUSH_UP = ex("pushup", "push-up", "Chest", "Push-Up", accessory = "BODYWEIGHT", place = "off-tonal")
        private val PLANK = ex("plank", null, "Core", "Plank", tracking = "time")
        private val CARRY = ex("carry", null, "Full Body", "Farmer Carry")
        private val WALK = ex("walk", null, "Legs", "Walk", place = "off-tonal")

        private val ALL = listOf(BENCH, FLY, ROW, SA_PRESS, OH_PRESS, ALT_CURL, CURL, CHOP, PUSH_UP, PLANK, CARRY, WALK)
            .associateBy { it.id }

        /** A row in workout [session], which started [day] days in. */
        private fun row(session: String, day: Int, ex: StrengthExercise, reps: Int, weightLb: Double) =
            StrengthSetRow(session, day * DAY_MS, ex.id, reps, weightLb)

        private fun report(vararg rows: StrengthSetRow, exercises: Map<String, StrengthExercise> = ALL) =
            StrengthEngine.report(rows.toList(), exercises)

        private fun overalls(r: StrengthReport) = r.history.map { it.score.overall }
    }

    @Test
    fun `one move scores 500 at its baseline`() {
        // 90 lb × 10 reps → Epley 120 = HORIZONTAL_PRESS baseline.
        val r = report(row("w1", 1, BENCH, 10, 90.0))
        assertEquals(StrengthScore(500, mapOf(StrengthRegion.UPPER to 500), mapOf(StrengthGroup.CHEST to 500)), r.current)
        assertEquals(listOf(StrengthPoint("w1", DAY_MS, r.current!!, setOf(StrengthGroup.CHEST))), r.history)
        assertEquals(listOf(StrengthMoveScore("bench", "Bench Press", StrengthGroup.CHEST, null, 500, 120.0, 1)), r.moves)
    }

    @Test
    fun `a workout's best is its best estimate, and its rows count once`() {
        // Bench 100 × 1 (100) and 90 × 10 (120) → best 120 → 500, weight 2 (one workout, compound);
        // fly 1000, weight 1: (2·500 + 1000) / 3 = 666.7. Heaviest row instead: 833.3 → 611; per row: 600.
        val r = report(
            row("w1", 1, BENCH, 1, 100.0), row("w1", 1, BENCH, 10, 90.0), row("w1", 1, BENCH, 5, 0.0),
            row("w1", 1, FLY, 1, 110.0)
        )
        assertEquals(667, r.current?.overall)
        assertEquals(StrengthMoveScore("bench", "Bench Press", StrengthGroup.CHEST, null, 500, 120.0, 1), r.moves[1])
    }

    @Test
    fun `reps above 12 count as 12`() {
        // 90 × 15 → counted 12 → 126 → 525 (uncapped would be 135 → 563).
        assertEquals(525, report(row("w1", 1, BENCH, 15, 90.0)).current?.overall)
        assertEquals(12, StrengthEngine.countedReps(13, alternating = false))
        assertEquals(12, StrengthEngine.countedReps(12, alternating = false))
    }

    @Test
    fun `alternating reps are halved, rounding up, before the cap`() {
        // 50 × 13 alternating → 7 counted → 61.7 → 474.6 → 475 (not halved: 12 → 70 → 538).
        val r = report(row("w1", 1, ALT_CURL, 13, 50.0))
        assertEquals(475, r.current?.overall)
        assertEquals(61.7, r.moves.single().strengthLb)
        assertEquals(1, StrengthEngine.countedReps(1, alternating = true))
        assertEquals(7, StrengthEngine.countedReps(13, alternating = true))
        assertEquals(12, StrengthEngine.countedReps(26, alternating = true))
        assertEquals(StrengthEngine.MAX_COUNTED_REPS, StrengthEngine.countedReps(Int.MAX_VALUE, alternating = true))
    }

    @Test
    fun `compound moves weigh double in their group`() {
        // Bench 120 → 500 (weight 2), fly 110 → 1000 (weight 1): (2·500 + 1000) / 3 = 666.7 (equal weights: 750).
        val r = report(row("w1", 1, BENCH, 1, 120.0), row("w1", 1, FLY, 1, 110.0))
        assertEquals(mapOf(StrengthGroup.CHEST to 667), r.current?.groups)
        assertEquals(667, r.current?.overall)
    }

    @Test
    fun `moves weigh by their workouts`() {
        // Bench in 3 workouts (weight 3·2), fly in 1: (6·500 + 1000) / 7 = 571.4.
        val r = report(
            row("w1", 1, BENCH, 1, 120.0), row("w1", 1, FLY, 1, 110.0),
            row("w2", 2, BENCH, 1, 120.0), row("w3", 3, BENCH, 1, 120.0)
        )
        assertEquals(listOf(667, 600, 571), overalls(r))
        assertEquals(3, r.moves.first { it.exerciseId == "bench" }.workouts)
    }

    @Test
    fun `the workout weight stops growing at the frequency cap`() {
        // Bench in 12 workouts counts as 10 (weight 20) beside fly's 1: 11000 / 21 = 523.8 (uncapped: 520).
        val rows = (1..12).map { row("w$it", it, BENCH, 1, 120.0) } + row("w1", 1, FLY, 1, 110.0)
        val r = StrengthEngine.report(rows, ALL)
        assertEquals(524, r.current?.overall)
        assertEquals(12, r.moves.first { it.exerciseId == "bench" }.workouts)
    }

    @Test
    fun `a best holds for 3 workouts, then drops, and a new best counts at once`() {
        val r = report(
            row("w1", 1, BENCH, 1, 150.0), // 625
            row("w2", 2, BENCH, 1, 120.0),
            row("w3", 3, BENCH, 1, 120.0),
            row("w4", 4, BENCH, 1, 120.0), // w1 leaves the window → 500
            row("w5", 5, BENCH, 1, 180.0) // 750 at once
        )
        assertEquals(listOf(625, 625, 625, 500, 750), overalls(r))
        assertEquals(180.0, r.moves.single().strengthLb)
        assertEquals(3, StrengthEngine.WINDOW_WORKOUTS)
    }

    @Test
    fun `time off never lowers a move`() {
        val r = report(row("w1", 1, BENCH, 1, 150.0), row("w2", 800, BENCH, 1, 100.0))
        assertEquals(listOf(625, 625), overalls(r))
    }

    @Test
    fun `the window counts only workouts with a counted row of the move`() {
        // w2 has only a 0 lb bench row, so w1's 150 is still one of bench's last 3 counted workouts.
        // Bench 625 (weight 3·2) and fly 500 (weight 1): (6·625 + 500) / 7 = 607.1.
        val r = report(
            row("w1", 1, BENCH, 1, 150.0),
            row("w2", 2, BENCH, 5, 0.0), row("w2", 2, FLY, 1, 55.0),
            row("w3", 3, BENCH, 1, 120.0),
            row("w4", 4, BENCH, 1, 120.0)
        )
        assertEquals(607, r.current?.overall)
        assertEquals(150.0, r.moves.first { it.exerciseId == "bench" }.strengthLb)
        assertEquals(3, r.moves.first { it.exerciseId == "bench" }.workouts)
    }

    @Test
    fun `untrained regions are left out of the overall`() {
        val upperOnly = report(row("w1", 1, BENCH, 1, 120.0))
        assertEquals(mapOf(StrengthRegion.UPPER to 500), upperOnly.current?.regions)
        assertEquals(500, upperOnly.current?.overall)

        // One core set alone gives a score: 30 × 5 → 35 → 350.
        val coreOnly = report(row("w1", 1, CHOP, 5, 30.0))
        assertEquals(StrengthScore(350, mapOf(StrengthRegion.CORE to 350), mapOf(StrengthGroup.CORE to 350)), coreOnly.current)

        // Upper 500 and core 400 → 450 (Lower is not a 0).
        val both = report(row("w1", 1, BENCH, 1, 120.0), row("w1", 1, CHOP, 1, 40.0))
        assertEquals(mapOf(StrengthRegion.UPPER to 500, StrengthRegion.CORE to 400), both.current?.regions)
        assertEquals(450, both.current?.overall)
    }

    @Test
    fun `untrained groups are left out of their region`() {
        // Chest 500 and back 750 → Upper 625 (Shoulders and Arms not counted as 0).
        val r = report(row("w1", 1, BENCH, 1, 120.0), row("w1", 1, ROW, 1, 180.0))
        assertEquals(mapOf(StrengthGroup.CHEST to 500, StrengthGroup.BACK to 750), r.current?.groups)
        assertEquals(mapOf(StrengthRegion.UPPER to 625), r.current?.regions)
        assertEquals(625, r.current?.overall)
    }

    @Test
    fun `rounding is half up and each level uses the unrounded level below`() {
        // 40.2 lb on OVERHEAD_PRESS_SINGLE (40) → exactly 502.5 → 503 (half-even would give 502).
        assertEquals(503, report(row("w1", 1, SA_PRESS, 1, 40.2)).current?.overall)

        // Group from unrounded points: (2·502.5 + 2·500) / 4 = 501.25 → 501 (from rounded points 501.5 → 502).
        val group = report(row("w1", 1, SA_PRESS, 1, 40.2), row("w1", 1, OH_PRESS, 1, 80.0))
        assertEquals(mapOf(StrengthGroup.SHOULDERS to 501), group.current?.groups)
        assertEquals(listOf(503, 500), group.moves.map { it.points })

        // Region from unrounded groups: (502.5 + 500) / 2 = 501.25 → 501 (from rounded groups: 502).
        val region = report(row("w1", 1, SA_PRESS, 1, 40.2), row("w1", 1, BENCH, 1, 120.0))
        assertEquals(mapOf(StrengthGroup.CHEST to 500, StrengthGroup.SHOULDERS to 503), region.current?.groups)
        assertEquals(mapOf(StrengthRegion.UPPER to 501), region.current?.regions)

        // Overall from unrounded regions: (502.5 + 500) / 2 = 501.25 → 501 (from rounded regions: 502).
        val overall = report(row("w1", 1, SA_PRESS, 1, 40.2), row("w1", 1, CHOP, 1, 50.0))
        assertEquals(mapOf(StrengthRegion.UPPER to 503, StrengthRegion.CORE to 500), overall.current?.regions)
        assertEquals(501, overall.current?.overall)
    }

    @Test
    fun `workouts that start together are ordered by session id`() {
        // Ordinal: "B" sorts before "a". B: bench 150 → 625; then a adds fly 55 → (2·625 + 500) / 3 = 583.
        val r = report(row("a", 1, FLY, 1, 55.0), row("B", 1, BENCH, 1, 150.0))
        assertEquals(listOf("B", "a"), r.history.map { it.sessionId })
        assertEquals(listOf(625, 583), overalls(r))
    }

    @Test
    fun `workouts are walked oldest first whatever the row order`() {
        val r = report(row("late", 9, BENCH, 1, 120.0), row("early", 2, BENCH, 1, 150.0))
        assertEquals(listOf("early", "late"), r.history.map { it.sessionId })
        assertEquals(listOf(2 * DAY_MS, 9 * DAY_MS), r.history.map { it.startedMs })
    }

    @Test
    fun `a workout whose rows disagree on start time takes the earliest`() {
        val r = StrengthEngine.report(
            listOf(
                StrengthSetRow("a", 300, "bench", 1, 120.0),
                StrengthSetRow("b", 200, "bench", 1, 120.0),
                StrengthSetRow("a", 100, "fly", 1, 55.0)
            ),
            ALL
        )
        assertEquals(listOf("a" to 100L, "b" to 200L), r.history.map { it.sessionId to it.startedMs })
    }

    @Test
    fun `history has a point only for workouts with a counted scored row`() {
        val r = report(
            row("w1", 1, PUSH_UP, 20, 0.0),
            row("w2", 2, BENCH, 10, 0.0),
            row("w3", 3, BENCH, 1, 120.0),
            row("w4", 4, PLANK, 1, 25.0)
        )
        assertEquals(listOf("w3"), r.history.map { it.sessionId })
        assertEquals(500, r.current?.overall)
        assertEquals(1, r.moves.first { it.exerciseId == "bench" }.workouts)
    }

    @Test
    fun `a point names only the groups its workout had a counted row of`() {
        val r = report(
            row("w1", 1, BENCH, 1, 120.0),
            row("w1", 1, ROW, 1, 100.0),
            row("w2", 2, CHOP, 1, 50.0),
            // Not counted: a 0 lb row of a scored move and a not-scored move.
            row("w2", 2, CURL, 10, 0.0),
            row("w2", 2, PUSH_UP, 20, 0.0),
            row("w3", 3, FLY, 1, 55.0)
        )
        assertEquals(
            listOf(setOf(StrengthGroup.CHEST, StrengthGroup.BACK), setOf(StrengthGroup.CORE), setOf(StrengthGroup.CHEST)),
            r.history.map { it.trained }
        )
        // The score still holds every part trained so far.
        assertEquals(setOf(StrengthGroup.CHEST, StrengthGroup.BACK, StrengthGroup.CORE), r.current!!.groups.keys)
    }

    @Test
    fun `not-scored moves change no number`() {
        val scored = listOf(row("w1", 1, BENCH, 1, 120.0), row("w2", 2, BENCH, 1, 130.0))
        val extra = listOf(
            row("w1", 1, PUSH_UP, 20, 0.0), row("w1", 1, PLANK, 1, 50.0), row("w2", 2, CARRY, 10, 100.0),
            row("w2", 2, WALK, 10, 60.0), row("w2", 2, ex("gone", null, null), 5, 80.0)
        )
        val base = StrengthEngine.report(scored, ALL)
        val mixed = StrengthEngine.report(scored + extra, ALL)
        assertEquals(base.current, mixed.current)
        assertEquals(base.history, mixed.history)
        assertEquals(
            // Bench, then Farmer Carry, Plank, Push-Up, Walk, and the unnamed unknown exercise last.
            listOf(
                null, NotScoredReason.OTHER_GROUP, NotScoredReason.TIMED, NotScoredReason.BODYWEIGHT,
                NotScoredReason.OFF_TONAL, NotScoredReason.UNKNOWN_EXERCISE
            ),
            mixed.moves.map { it.notScored }
        )
    }

    @Test
    fun `a scored move with only 0 lb rows is listed as no weight`() {
        val r = report(row("w1", 1, BENCH, 10, 0.0), row("w2", 2, BENCH, 8, 0.0))
        assertNull(r.current)
        assertTrue(r.history.isEmpty())
        assertEquals(listOf(StrengthMoveScore("bench", "Bench Press", StrengthGroup.CHEST, NotScoredReason.NO_WEIGHT, null, null, 2)), r.moves)
    }

    @Test
    fun `not-scored moves count every workout they appear in`() {
        val r = report(row("w1", 1, PUSH_UP, 20, 0.0), row("w2", 2, PUSH_UP, 15, 0.0), row("w2", 2, PUSH_UP, 12, 0.0))
        assertEquals(listOf(StrengthMoveScore("pushup", "Push-Up", null, NotScoredReason.BODYWEIGHT, null, null, 2)), r.moves)
        assertNull(r.current)
    }

    @Test
    fun `moves list scored ones by group and points, then the rest by name`() {
        val apple = ex("c1", null, "Chest", "apple")
        val alpha = ex("c2", null, "Chest", "Alpha")
        val noName = ex("UC", null, null, name = null)
        val exercises = ALL + listOf(apple, alpha, noName).associateBy { it.id }
        val r = StrengthEngine.report(
            listOf(
                row("w1", 1, CHOP, 1, 40.0), // core 400
                row("w1", 1, ROW, 1, 120.0), // back 500
                row("w1", 1, BENCH, 1, 120.0), // chest 500
                row("w1", 1, apple, 1, 90.0), // chest 500 (GENERIC_CHEST 90)
                row("w1", 1, alpha, 1, 90.0), // chest 500
                row("w1", 1, FLY, 1, 110.0), // chest 1000
                row("w1", 1, PUSH_UP, 10, 0.0),
                row("w1", 1, CURL, 10, 0.0), // no weight
                row("w1", 1, noName, 5, 50.0), // no group and no name → OTHER_GROUP
                StrengthSetRow("w1", DAY_MS, "ub", 5, 50.0) // unknown exercise, no name; ordinal "UC" < "ub"
            ),
            exercises
        )
        assertEquals(
            listOf("fly", "c2", "c1", "bench", "row", "chop", "curl", "pushup", "UC", "ub"),
            r.moves.map { it.exerciseId }
        )
        assertEquals(StrengthGroup.ARMS, r.moves.first { it.exerciseId == "curl" }.group)
        assertNull(r.moves.first { it.exerciseId == "ub" }.group)
    }

    @Test
    fun `moves sort by unrounded points`() {
        // Bench 120.2 → 500.8 and a generic chest move at 90.1 → 500.6: both show 501, bench first.
        val apple = ex("c1", null, "Chest", "apple")
        val r = StrengthEngine.report(listOf(row("w1", 1, apple, 1, 90.1), row("w1", 1, BENCH, 1, 120.2)), ALL + ("c1" to apple))
        assertEquals(listOf("bench", "c1"), r.moves.map { it.exerciseId })
        assertEquals(listOf(501, 501), r.moves.map { it.points })
    }

    @Test
    fun `unreadable rows are ignored`() {
        val bogus = listOf(
            row("w1", 1, BENCH, 1, Double.NaN), row("w1", 1, BENCH, 1, Double.POSITIVE_INFINITY),
            row("w1", 1, BENCH, 1, Units.MAX_WEIGHT_LB + 1.0), row("w1", 1, BENCH, 0, 150.0),
            row("w1", 1, BENCH, -3, 150.0), row("w1", 1, BENCH, 1, -50.0), row("w2", 2, PUSH_UP, 0, 0.0)
        )
        val none = StrengthEngine.report(bogus, ALL)
        assertNull(none.current)
        assertTrue(none.history.isEmpty())
        assertTrue(none.moves.isEmpty())

        // Beside a real set they change nothing; the machine max itself still counts (200 → 833).
        val r = StrengthEngine.report(bogus + row("w1", 1, BENCH, 1, Units.MAX_WEIGHT_LB), ALL)
        assertEquals(833, r.current?.overall)
        assertEquals(1, r.history.size)
    }

    @Test
    fun `no rows give an empty report`() {
        assertEquals(StrengthReport(null, emptyList(), emptyList()), StrengthEngine.report(emptyList(), ALL))
    }
}
