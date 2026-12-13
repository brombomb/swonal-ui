package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class ExerciseHistoryQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val day = 24 * 60 * min

    /** 2026-12-04T15:00:00Z. */
    private val t0 = 1_796_396_400_000L

    private val alex = runBlocking { db.createUser("Alex").id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("ExHist Press", "Chest").id }
    private val squat = runBlocking { db.createExercise("ExHist Squat", "Legs").id }
    private val pullUp = runBlocking { db.createExercise("ExHist Pull-up", "Back", accessory = "BODYWEIGHT").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, owner: String, startMs: Long, routine: String? = null) {
        if (routine != null) {
            exec("INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) VALUES ('t-$id', '$owner', '$routine', '[]', '', '', 0)")
        }
        val tpl = if (routine != null) "'t-$id'" else "NULL"
        exec("INSERT INTO workout_sessions(id, user_id, template_id, started_at, updated_at_ms) VALUES ('$id', '$owner', $tpl, '${IsoTime.formatUtc(startMs)}', 0)")
    }

    private fun set(
        id: String,
        sessionId: String,
        lifter: String,
        atMs: Long,
        weight: Double = 100.0,
        reps: Int = 10,
        exercise: String = press,
        mode: String = "standard",
        deleted: Boolean = false
    ) {
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, '$mode', $weight, $reps, ${weight * reps}, '${IsoTime.formatUtc(atMs)}', 0, '$lifter', $del)"
        )
    }

    private fun rebuildPrLog() = runBlocking { db.withDb { PrLog.rebuildUnlocked(it) } }

    @Test
    fun `exercise list is the lifter's own live exercises, most recent first`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, exercise = squat)
        set("a2", "w1", alex, t0 + 2 * min)
        set("t1", "w1", taylor, t0 + 3 * min, exercise = pullUp)
        session("w2", alex, t0 + day)
        set("a3", "w2", alex, t0 + day + min, exercise = squat)
        set("a4", "w2", alex, t0 + day + 2 * min, exercise = pullUp, deleted = true)

        val list = db.historyExercises(alex)
        assertEquals(listOf(squat, press), list.map { it.exerciseId })
        assertEquals(listOf(2, 1), list.map { it.timesDone })
        assertEquals(listOf("Legs (squat)", "Chest"), list.map { it.displayGroup })
        assertEquals(t0 + day, list[0].lastDoneMs)
        assertEquals(listOf(pullUp), db.historyExercises(taylor).map { it.exerciseId })
    }

    @Test
    fun `deleted and merged exercises still show under their current name`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min)
        set("a2", "w1", alex, t0 + 2 * min, exercise = squat)
        exec("UPDATE exercises SET deleted_at_ms = 1, name = 'ExHist Press (old)' WHERE id = '$press'")
        // A merge moves the sets onto the surviving exercise.
        val custom = db.createExercise("ExHist Custom Squat", "Glutes").id
        exec("UPDATE set_logs SET exercise_id = '$custom' WHERE exercise_id = '$squat'")

        val list = db.historyExercises(alex).associateBy { it.exerciseId }
        assertEquals(setOf(press, custom), list.keys)
        assertEquals("ExHist Press (old)", list.getValue(press).name)
        assertEquals("Other", list.getValue(custom).displayGroup)
        assertEquals("ExHist Press (old)", db.exerciseHistoryHeader(alex, press).name)
        assertEquals(1, db.exerciseHistoryWorkouts(alex, custom).entries.size)
    }

    @Test
    fun `header shows the PR log record, per-mode bests, times done and first date`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 90.0, reps = 10)
        set("a2", "w1", alex, t0 + 2 * min, weight = 105.0, reps = 6, mode = "eccentric")
        session("w2", alex, t0 + day)
        set("a3", "w2", alex, t0 + day + min, weight = 100.0, reps = 8)
        set("a4", "w2", alex, t0 + day + 2 * min, weight = 100.0, reps = 9, mode = "chains")
        set("a5", "w2", alex, t0 + day + 3 * min, weight = 95.0, reps = 12, mode = "CHAINS")
        // Deleted sets and partners' sets never count.
        set("a6", "w2", alex, t0 + day + 4 * min, weight = 150.0, reps = 5, mode = "spotter", deleted = true)
        set("t1", "w2", taylor, t0 + day + 5 * min, weight = 180.0, reps = 5, mode = "burnout")
        rebuildPrLog()

        val h = db.exerciseHistoryHeader(alex, press)
        assertEquals("ExHist Press", h.name)
        assertFalse(h.bodyweight)
        // The log replays a6 (not yet aware of deletion marks), but its event is skipped: the record is a2.
        assertEquals(PrRule.Best(105.0, 6), h.pr)
        assertEquals(
            listOf(ModeBest("eccentric", PrRule.Best(105.0, 6)), ModeBest("chains", PrRule.Best(100.0, 9))),
            h.modeBests
        )
        assertEquals(2, h.timesDone)
        assertEquals(t0, h.firstDoneMs)
    }

    @Test
    fun `bodyweight exercises compare reps and a fresh exercise has an empty header`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 0.0, reps = 12, exercise = pullUp)
        set("a2", "w1", alex, t0 + 2 * min, weight = 0.0, reps = 15, exercise = pullUp)
        set("a3", "w1", alex, t0 + 3 * min, weight = 0.0, reps = 8, exercise = squat)
        rebuildPrLog()

        val h = db.exerciseHistoryHeader(alex, pullUp)
        assertTrue(h.bodyweight)
        assertEquals(PrRule.Best(0.0, 15), h.pr)
        assertEquals(PrRule.Best(0.0, 15), db.exerciseHistoryWorkouts(alex, pullUp).entries.single().best)
        // Bodyweight is the catalog accessory, as in the PR log: a weighted exercise logged at 0 lb isn't.
        assertFalse(db.exerciseHistoryHeader(alex, squat).bodyweight)
        assertEquals(PrRule.Best(0.0, 8), db.exerciseHistoryWorkouts(alex, squat).entries.single().best)

        val empty = db.exerciseHistoryHeader(taylor, press)
        assertEquals(listOf(null, 0, null), listOf(empty.pr, empty.timesDone, empty.firstDoneMs))
        assertTrue(empty.modeBests.isEmpty())
    }

    @Test
    fun `bodyweight exercises pick the most reps even when sets carry a load`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 25.0, reps = 5, exercise = pullUp)
        set("a2", "w1", alex, t0 + 2 * min, weight = 0.0, reps = 15, exercise = pullUp)
        set("a3", "w1", alex, t0 + 3 * min, weight = 10.0, reps = 8, exercise = pullUp, mode = "eccentric")
        set("a4", "w1", alex, t0 + 4 * min, weight = 5.0, reps = 12, exercise = pullUp, mode = "eccentric")
        session("w2", alex, t0 + day)
        set("a5", "w2", alex, t0 + day + min, weight = 0.0, reps = 20, exercise = pullUp)
        rebuildPrLog()

        val entries = db.exerciseHistoryWorkouts(alex, pullUp).entries
        assertEquals(listOf(PrRule.Best(0.0, 20), PrRule.Best(0.0, 15)), entries.map { it.best })
        val h = db.exerciseHistoryHeader(alex, pullUp)
        assertTrue(h.bodyweight)
        assertEquals(listOf(ModeBest("eccentric", PrRule.Best(5.0, 12))), h.modeBests)
        // The header's PR is the PR log's current record, whatever rule the log uses for bodyweight.
        assertEquals(db.currentPrBest(alex, pullUp), h.pr)
    }

    @Test
    fun `header PR is the PR log's latest record, not the highest-ranked event`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 0.0, reps = 15, exercise = pullUp)
        set("a2", "w1", alex, t0 + 2 * min, weight = 25.0, reps = 5, exercise = pullUp)
        rebuildPrLog()
        assertEquals(db.currentPrBest(alex, pullUp), db.exerciseHistoryHeader(alex, pullUp).pr)

        // A hand-written log where a later event ranks lower by reps still yields the later one.
        exec("DELETE FROM pr_events")
        exec(
            "INSERT INTO pr_events(id, user_id, exercise_id, session_id, set_log_id, kind, weight_lb, reps, mode, modifier_pct, achieved_at, achieved_at_ms) VALUES " +
                "('e1', '$alex', '$pullUp', 'w1', 'a1', 'first', 0, 15, 'standard', 0, '${IsoTime.formatUtc(t0 + min)}', ${t0 + min}), " +
                "('e2', '$alex', '$pullUp', 'w1', 'a2', 'pr', 25, 5, 'standard', 0, '${IsoTime.formatUtc(t0 + 2 * min)}', ${t0 + 2 * min})"
        )
        assertEquals(PrRule.Best(25.0, 5), db.exerciseHistoryHeader(alex, pullUp).pr)
        // Deleting the latest event's set falls back to the one before it.
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = 'a2'")
        assertEquals(PrRule.Best(0.0, 15), db.exerciseHistoryHeader(alex, pullUp).pr)
    }

    @Test
    fun `restored start times in other formats sort by time, and unparseable ones are left out`() = runBlocking {
        // 15:00Z with milliseconds, 15:30Z written with an offset, 15:15Z without milliseconds.
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('w2', '$alex', '2026-12-04T10:30:00-05:00', 0)")
        set("a2", "w2", alex, t0 + 31 * min)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('w3', '$alex', '2026-12-04T15:15:00Z', 0)")
        set("a3", "w3", alex, t0 + 16 * min)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('bad', '$alex', 'not a time', 0)")
        set("a4", "bad", alex, t0 + 40 * min)

        assertEquals(listOf("w2", "w3", "w1"), db.exerciseHistoryWorkouts(alex, press).entries.map { it.sessionId })
        val page1 = db.exerciseHistoryWorkouts(alex, press, limit = 1)
        assertEquals(listOf("w2"), page1.entries.map { it.sessionId })
        assertEquals(t0 + 30 * min, page1.entries.single().startMs)
        assertEquals(listOf("w3"), db.exerciseHistoryWorkouts(alex, press, page1.next, limit = 1).entries.map { it.sessionId })

        val item = db.historyExercises(alex).single()
        assertEquals(t0 + 30 * min, item.lastDoneMs)
        assertEquals(3, item.timesDone)
        val h = db.exerciseHistoryHeader(alex, press)
        assertEquals(3, h.timesDone)
        assertEquals(t0, h.firstDoneMs)
    }

    @Test
    fun `an exercise that becomes bodyweight is replayed before its PR and badges are read`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 50.0, reps = 10)
        session("w2", alex, t0 + day)
        set("a2", "w2", alex, t0 + day + min, weight = 60.0, reps = 5)
        rebuildPrLog()
        assertEquals(PrRule.Best(60.0, 5), db.exerciseHistoryHeader(alex, press).pr)
        assertEquals(listOf(true, false), db.exerciseHistoryWorkouts(alex, press).entries.map { it.hadPr })

        // Now bodyweight: reps only, so 60 × 5 never beat 50 × 10. Nothing else reads the log in between.
        exec("UPDATE exercises SET accessory = 'BODYWEIGHT' WHERE id = '$press'")
        assertEquals(listOf(false, false), db.exerciseHistoryWorkouts(alex, press).entries.map { it.hadPr })
        exec("UPDATE exercises SET accessory = 'HANDLES' WHERE id = '$press'")
        exec("UPDATE exercises SET accessory = 'BODYWEIGHT' WHERE id = '$press'")
        val h = db.exerciseHistoryHeader(alex, press)
        assertTrue(h.bodyweight)
        assertEquals(PrRule.Best(50.0, 10), h.pr)
    }

    @Test
    fun `workouts page 20 at a time, newest first, without repeats`() = runBlocking {
        for (i in 0 until 45) {
            session(String.format(Locale.US, "w%02d", i), alex, t0 + i * day, routine = if (i % 2 == 0) "Push" else null)
            set("a$i", String.format(Locale.US, "w%02d", i), alex, t0 + i * day + min, weight = 50.0 + i)
        }
        // Two workouts starting at the same instant still page in a stable order.
        session("wtie", alex, t0 + 44 * day)
        set("tie", "wtie", alex, t0 + 44 * day + min)

        val seen = ArrayList<String>()
        var page = db.exerciseHistoryWorkouts(alex, press)
        val sizes = ArrayList<Int>()
        while (true) {
            sizes += page.entries.size
            seen += page.entries.map { it.sessionId }
            val next = page.next ?: break
            page = db.exerciseHistoryWorkouts(alex, press, next)
        }
        assertEquals(listOf(20, 20, 6), sizes)
        assertEquals(46, seen.toSet().size)
        assertEquals(listOf("wtie", "w44", "w43"), seen.take(3))
        assertEquals("w00", seen.last())

        val first = db.exerciseHistoryWorkouts(alex, press, limit = 2).entries
        assertEquals("Push", first[1].routineName)
        assertNull(first[0].routineName)
    }

    @Test
    fun `each workout shows its best set, counts and whether it set a PR`() = runBlocking {
        session("w1", alex, t0)
        set("a1", "w1", alex, t0 + min, weight = 100.0, reps = 10)
        session("w2", alex, t0 + day)
        set("a2", "w2", alex, t0 + day + min, weight = 110.0, reps = 5, mode = "eccentric")
        set("a3", "w2", alex, t0 + day + 2 * min, weight = 110.0, reps = 6)
        set("a4", "w2", alex, t0 + day + 3 * min, weight = 140.0, reps = 0)
        set("a5", "w2", alex, t0 + day + 4 * min, weight = 90.0, reps = 12, exercise = squat)
        session("w3", alex, t0 + 2 * day)
        set("a6", "w3", alex, t0 + 2 * day + min, weight = 80.0, reps = 10)
        rebuildPrLog()

        val (w3, w2, w1) = db.exerciseHistoryWorkouts(alex, press).entries
        assertEquals(listOf(3, 11, 110.0 * 11), listOf(w2.sets, w2.reps, w2.volumeLb))
        // Heaviest weight wins, more reps break the tie, a set with no reps never counts.
        assertEquals(PrRule.Best(110.0, 6), w2.best)
        assertEquals("standard", w2.bestMode)
        assertEquals(listOf(false, true, false), listOf(w3.hadPr, w2.hadPr, w1.hadPr))
        assertEquals(PrRule.Best(80.0, 10), w3.best)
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

        assertEquals(listOf("standard", "standard"), db.exerciseHistoryWorkouts(alex, press).entries.map { it.bestMode })
    }

    @Test
    fun `best set and mode labels`() {
        val rows = listOf(
            ExerciseHistoryRules.SetRow(100.0, 5, "standard"),
            ExerciseHistoryRules.SetRow(100.0, 7, "standard"),
            ExerciseHistoryRules.SetRow(200.0, 0, "standard")
        )
        assertEquals(ExerciseHistoryRules.SetRow(100.0, 7, "standard"), ExerciseHistoryRules.bestSet(rows, bodyweight = false))
        assertNull(ExerciseHistoryRules.bestSet(listOf(ExerciseHistoryRules.SetRow(50.0, 0, "standard")), bodyweight = false))
        // Bodyweight: most reps first, then weight; the earliest wins a full tie.
        val loaded = listOf(
            ExerciseHistoryRules.SetRow(5.0, 15, "standard"),
            ExerciseHistoryRules.SetRow(10.0, 8, "standard"),
            ExerciseHistoryRules.SetRow(0.0, 15, "standard"),
            ExerciseHistoryRules.SetRow(5.0, 15, "eccentric")
        )
        assertEquals(loaded[0], ExerciseHistoryRules.bestSet(loaded, bodyweight = true))
        assertEquals(loaded[1], ExerciseHistoryRules.bestSet(loaded, bodyweight = false))
        assertEquals("Eccentric", ExerciseHistoryRules.modeLabel("eccentric"))
        assertEquals("Smart Flex", ExerciseHistoryRules.modeLabel("SMART_FLEX"))
        assertEquals("Chains + Burnout", ExerciseHistoryRules.modeLabel("chains+burnout"))
        assertEquals("Smart Flex + Spotter", ExerciseHistoryRules.modeLabel(" Smart_Flex+Spotter "))
        // Every other mode keeps its words, as before.
        assertEquals("Spotter", ExerciseHistoryRules.modeLabel("spotter"))
        assertEquals("Reverse Chains Eccentric", ExerciseHistoryRules.modeLabel("reverse_chains_eccentric"))
        assertEquals("Perturbation+spotter", ExerciseHistoryRules.modeLabel("perturbation+spotter"))
        assertEquals("Wave Load", ExerciseHistoryRules.modeLabel(" wave load "))
        assertTrue(ExerciseHistoryRules.isStandardMode(" Standard "))
        assertTrue(ExerciseHistoryRules.isBodyweight("bodyweight"))
        assertFalse(ExerciseHistoryRules.isBodyweight("HANDLES"))
        assertFalse(ExerciseHistoryRules.isBodyweight(null))
        assertTrue(ExerciseHistoryRules.isBodyweight(" bodyweight\t\r\n"))
    }
}
