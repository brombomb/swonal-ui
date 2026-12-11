package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExerciseChartQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val day = 24 * 60 * min

    /** 2026-12-04T15:00:00Z. */
    private val t0 = 1_796_396_400_000L

    private val alex = runBlocking { db.createUser("Alex").id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("Chart Press", "Chest").id }
    private val squat = runBlocking { db.createExercise("Chart Squat", "Legs").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, owner: String, startMs: Long, deleted: Boolean = false) {
        exec(
            "INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms, deleted_at_ms) " +
                "VALUES ('$id', '$owner', '${IsoTime.formatUtc(startMs)}', 0, ${if (deleted) "1" else "NULL"})"
        )
    }

    private fun set(
        id: String,
        sessionId: String,
        lifter: String?,
        atMs: Long,
        weight: Double,
        reps: Int,
        exercise: String = press,
        mode: String = "standard",
        deleted: Boolean = false,
        volume: Double = weight * reps
    ) {
        val who = if (lifter == null) "NULL" else "'$lifter'"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, '$mode', $weight, $reps, $volume, '${IsoTime.formatUtc(atMs)}', 0, $who, ${if (deleted) "1" else "NULL"})"
        )
    }

    private fun rebuildPrLog() = runBlocking { db.withDb { PrLog.rebuildUnlocked(it) } }

    @Test
    fun `one point per workout from the lifter's live sets, oldest first, with the best set and estimated 1RM`() = runBlocking {
        session("w2", alex, t0 + day)
        set("b1", "w2", alex, t0 + day + min, weight = 110.0, reps = 5)
        set("b2", "w2", alex, t0 + day + 2 * min, weight = 110.0, reps = 6, mode = "eccentric")
        set("b3", "w2", alex, t0 + day + 3 * min, weight = 90.0, reps = 15)
        session("w1", alex, t0)
        set("a1", "w1", null, t0 + min, weight = 100.0, reps = 8) // no recorded lifter: the workout's owner
        set("a2", "w1", alex, t0 + 2 * min, weight = 200.0, reps = 0) // no rep: never counts
        // Never charted: a partner's set, a deleted set, another exercise, a deleted workout.
        set("t1", "w1", taylor, t0 + 3 * min, weight = 150.0, reps = 5)
        set("a3", "w1", alex, t0 + 4 * min, weight = 140.0, reps = 5, deleted = true)
        set("a4", "w1", alex, t0 + 5 * min, weight = 160.0, reps = 5, exercise = squat)
        session("w3", alex, t0 + 2 * day, deleted = true)
        set("c1", "w3", alex, t0 + 2 * day + min, weight = 170.0, reps = 5)

        val points = db.exerciseChartPoints(alex, press)
        assertEquals(listOf("w1", "w2"), points.map { it.sessionId })
        assertEquals(listOf(t0, t0 + day), points.map { it.startMs })
        assertEquals(PrRule.Best(100.0, 8), points[0].best)
        assertEquals(PrRule.Best(110.0, 6), points[1].best)
        assertEquals("eccentric", points[1].bestMode)
        // 90 × 15 estimates 135, above the best set's 110 × 6 (132).
        assertEquals(135.0, points[1].estimated1RmLb, 1e-9)
        assertEquals("standard", points[1].estimated1RmMode)
        assertEquals(15, points[1].maxReps)
        assertEquals(listOf(PrRule.Best(150.0, 5)), db.exerciseChartPoints(taylor, press).map { it.best })
    }

    @Test
    fun `PR marks come from the PR log, never from a first or a deleted set`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 100.0, reps = 8) // first
        session("w2", alex, t0 + day)
        set("b1", "w2", alex, t0 + day + min, weight = 95.0, reps = 8) // not a new best
        session("w3", alex, t0 + 2 * day)
        set("c1", "w3", alex, t0 + 2 * day + min, weight = 105.0, reps = 8) // PR
        session("w4", alex, t0 + 3 * day)
        set("d1", "w4", alex, t0 + 3 * day + min, weight = 100.0, reps = 5)
        set("d2", "w4", alex, t0 + 3 * day + 2 * min, weight = 120.0, reps = 5)
        rebuildPrLog()
        // The log still has d2's PR until it is rebuilt; a deleted set's event never marks the chart.
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = 'd2'")

        val points = db.exerciseChartPoints(alex, press)
        assertEquals(listOf(false, false, true, false), points.map { it.hadPr })
        assertEquals(PrRule.Best(100.0, 5), points[3].best)
    }

    @Test
    fun `bodyweight PR marks follow the most-reps rule, not the heaviest set`() = runBlocking {
        val pullUp = db.createExercise("Chart Pull-up", "Back", accessory = "BODYWEIGHT").id
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 10.0, reps = 5, exercise = pullUp) // first
        session("w2", alex, t0 + day)
        set("b1", "w2", alex, t0 + day + min, weight = 0.0, reps = 20, exercise = pullUp) // more reps: a PR
        session("w3", alex, t0 + 2 * day)
        set("c1", "w3", alex, t0 + 2 * day + min, weight = 25.0, reps = 8, exercise = pullUp) // heavier, fewer reps
        rebuildPrLog()

        val points = db.exerciseChartPoints(alex, pullUp)
        assertEquals(listOf(false, true, false), points.map { it.hadPr })
        assertEquals(listOf(5, 20, 8), points.map { it.maxReps })
    }

    @Test
    fun `restored start times with an offset sort by time, and unparseable ones are left out`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 100.0, reps = 5)
        // 1 hour after t0, written with an offset and no milliseconds: sorts after w1, not by its text.
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('w2', '$alex', '2026-12-04T10:00:00-06:00', 0)")
        set("b1", "w2", alex, t0 + 61 * min, weight = 105.0, reps = 5)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('w3', '$alex', 'not a time', 0)")
        set("c1", "w3", alex, t0 + 2 * day, weight = 110.0, reps = 5)

        val points = db.exerciseChartPoints(alex, press)
        assertEquals(listOf("w1", "w2"), points.map { it.sessionId })
        assertEquals(t0 + 60 * min, points[1].startMs)
    }

    @Test
    fun `PR marks follow an accessory change to bodyweight without waiting for another write`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 50.0, reps = 10) // first
        session("w2", alex, t0 + day)
        set("b1", "w2", alex, t0 + day + min, weight = 60.0, reps = 5) // heavier: a PR by weight
        rebuildPrLog()
        assertEquals(listOf(false, true), db.exerciseChartPoints(alex, press).map { it.hadPr })

        // Now a bodyweight exercise: 5 reps is not more than 10, so w2 is no longer a PR.
        exec("UPDATE exercises SET accessory = 'BODYWEIGHT' WHERE id = '$press'")
        assertEquals(listOf(false, false), db.exerciseChartPoints(alex, press).map { it.hadPr })
    }

    @Test
    fun `an accessory stored with stray spaces still charts as bodyweight, like the PR log`() = runBlocking {
        exec("UPDATE exercises SET accessory = ' bodyweight	' WHERE id = '$press'")
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 25.0, reps = 5)
        set("a2", "w1", alex, t0 + 2 * min, weight = 0.0, reps = 15)
        assertEquals(PrRule.Best(0.0, 15), db.exerciseChartPoints(alex, press).single().best)
    }

    @Test
    fun `a tied best set keeps the earlier set's mode, whatever order the rows were stored in`() = runBlocking {
        // w1: the later Eccentric 100 × 5 is stored first.
        session("w1", alex, t0)
        set("b-late", "w1", alex, t0 + 2 * min, weight = 100.0, reps = 5, mode = "eccentric")
        set("a-early", "w1", alex, t0 + min, weight = 100.0, reps = 5)
        // w2: the earlier set (15:01Z) was restored with an offset, so its text sorts after the later one's.
        session("w2", alex, t0 + day)
        set("c-late", "w2", alex, t0 + day + 2 * min, weight = 100.0, reps = 5, mode = "eccentric")
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                "VALUES ('d-early', 'w2', '$press', 1, 'standard', 100, 5, 500, '2026-12-05T16:01:00+01:00', 0, '$alex')"
        )

        val points = db.exerciseChartPoints(alex, press)
        assertEquals(listOf("standard", "standard"), points.map { it.bestMode })
        assertEquals(listOf("standard", "standard"), points.map { it.estimated1RmMode })
    }

    @Test
    fun `volume sums the lifter's live sets with a rep, never a partner's, deleted or rep-less set`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", null, t0 + min, weight = 100.0, reps = 8) // no recorded lifter: the workout's owner
        set("a2", "w1", alex, t0 + 2 * min, weight = 100.0, reps = 6, mode = "chains", volume = 642.5) // stored volume
        set("a3", "w1", alex, t0 + 3 * min, weight = 200.0, reps = 0, volume = 999.0) // no rep
        set("t1", "w1", taylor, t0 + 4 * min, weight = 150.0, reps = 5) // partner
        set("a4", "w1", alex, t0 + 5 * min, weight = 140.0, reps = 5, deleted = true) // deleted
        set("a5", "w1", alex, t0 + 6 * min, weight = 160.0, reps = 5, exercise = squat) // another exercise
        session("w2", alex, t0 + day, deleted = true)
        set("b1", "w2", alex, t0 + day + min, weight = 170.0, reps = 5) // deleted workout

        val p = db.exerciseChartPoints(alex, press).single()
        assertEquals(1442.5, p.volumeLb, 1e-9)
        assertEquals(2, p.setCount)
        assertEquals(1442.5, ExerciseChartRules.value(p, ExerciseChartRules.Metric.VOLUME), 1e-9)
        // The partner's set is charted for the partner only.
        val partner = db.exerciseChartPoints(taylor, press).single()
        assertEquals(750.0, partner.volumeLb, 1e-9)
        assertEquals(1, partner.setCount)
    }

    @Test
    fun `an exercise the lifter never did charts nothing`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 100.0, reps = 8)
        assertTrue(db.exerciseChartPoints(alex, squat).isEmpty())
        assertTrue(db.exerciseChartPoints(taylor, press).isEmpty())
    }
}
