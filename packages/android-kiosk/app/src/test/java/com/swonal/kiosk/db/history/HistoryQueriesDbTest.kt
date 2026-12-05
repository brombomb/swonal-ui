package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

class HistoryQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val utc = TimeZone.getTimeZone("UTC")
    private val ny = TimeZone.getTimeZone("America/New_York")

    /** 2026-12-04T15:00:00Z (10:00 in New York). */
    private val t0 = 1_796_396_400_000L
    private val day = 24 * 60 * min

    private val alex = runBlocking { db.createUser("Alex", weekStart = Calendar.MONDAY).id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("History Press", "Chest").id }
    private val squat = runBlocking { db.createExercise("History Squat", "Legs").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun session(id: String, owner: String, startMs: Long, finishMs: Long? = null, routine: String? = null) {
        if (routine != null) {
            exec("INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) VALUES ('t-$id', '$owner', '$routine', '[]', '', '', 0)")
        }
        val tpl = if (routine != null) "'t-$id'" else "NULL"
        val fin = finishMs?.let { "'${IsoTime.formatUtc(it)}'" } ?: "NULL"
        exec("INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms) VALUES ('$id', '$owner', $tpl, '${IsoTime.formatUtc(startMs)}', $fin, 0)")
    }

    /** A set of [reps] at 100 lb; a null [lifter] is a pre-upgrade row (it belongs to the session's owner). */
    private fun set(id: String, sessionId: String, lifter: String?, atMs: Long, reps: Int = 10, exercise: String = press, deleted: Boolean = false) {
        val who = lifter?.let { "'$it'" } ?: "NULL"
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, 100, $reps, ${reps * 100}, '${IsoTime.formatUtc(atMs)}', 0, $who, $del)"
        )
    }

    private fun workouts(user: String) = runBlocking { db.historyWorkouts(user, 0, Long.MAX_VALUE) }

    @Test
    fun `partner sets count only for their own lifter`() = runBlocking {
        // Unfinished, so it ends at its last live set: Taylor's at 20 min, for both lifters.
        session("w1", alex, t0, routine = "Push Day")
        set("a1", "w1", alex, t0 + 5 * min)
        set("a2", "w1", null, t0 + 10 * min, exercise = squat)
        set("t1", "w1", taylor, t0 + 20 * min, reps = 5)
        session("w2", alex, t0 + day)
        set("a3", "w2", alex, t0 + day + 5 * min)

        val mine = workouts(alex)
        assertEquals(listOf("w2", "w1"), mine.map { it.sessionId })
        val w1 = mine[1]
        assertEquals(listOf("Push Day", 2, 20, 2000.0, 2), listOf(w1.routineName, w1.sets, w1.reps, w1.volumeLb, w1.exerciseCount))

        val theirs = workouts(taylor).single()
        assertEquals(listOf("w1", 1, 5, 500.0), listOf(theirs.sessionId, theirs.sets, theirs.reps, theirs.volumeLb))
        // Partners share the workout's clock (a per-lifter clock would give Alex 10 min).
        assertEquals(20 * min, w1.durationMs)
        assertEquals(20 * min, theirs.durationMs)

        val sets = db.historyWorkoutSets("w1", alex)
        assertEquals(listOf("a1", "a2"), sets.map { it.id })
        assertEquals(listOf("History Squat", "Legs", "HANDLES"), listOf(sets[1].exerciseName, sets[1].muscleGroup, sets[1].accessory))
        assertEquals(listOf("t1"), db.historyWorkoutSets("w1", taylor).map { it.id })
        assertEquals(mapOf("Chest" to 2, "Legs (squat)" to 1), db.historySetsPerMuscleGroup(alex, 0, Long.MAX_VALUE))
    }

    @Test
    fun `deleted sets and workouts never count`() = runBlocking {
        session("w1", alex, t0, t0 + 40 * min)
        set("a1", "w1", alex, t0 + 5 * min)
        set("a2", "w1", alex, t0 + 25 * min, deleted = true)
        session("w2", alex, t0 + day)
        set("a3", "w2", alex, t0 + day, deleted = true)
        session("w3", alex, t0 + 2 * day)
        set("a4", "w3", alex, t0 + 2 * day)
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'w3'")

        val w1 = workouts(alex).single()
        assertEquals(listOf("w1", 1), listOf(w1.sessionId, w1.sets))
        // The deleted set doesn't count as the last set: the finish is 35 min after the last live one,
        // so the workout ends there (counting the deleted set would keep the 40-min finish).
        assertEquals(5 * min to true, w1.durationMs to w1.approximate)
        assertEquals(listOf("a1"), db.historyWorkoutSets("w1", alex).map { it.id })
        assertEquals(mapOf("Chest" to 1), db.historySetsPerMuscleGroup(alex, 0, Long.MAX_VALUE))
        assertEquals(listOf(20261204), db.historyWorkoutDayKeys(alex, utc))
    }

    @Test
    fun `duration follows the finish only when it came soon after the last set`() = runBlocking {
        session("prompt", alex, t0, t0 + 50 * min)
        set("a1", "prompt", alex, t0 + 40 * min)
        session("late", alex, t0 + day, t0 + day + 3 * 60 * min)
        set("a2", "late", alex, t0 + day + 40 * min)
        session("open", alex, t0 + 2 * day)
        set("a3", "open", alex, t0 + 2 * day + 40 * min)

        val byId = workouts(alex).associateBy { it.sessionId }
        assertEquals(50 * min to false, byId.getValue("prompt").let { it.durationMs to it.approximate })
        assertEquals(40 * min to true, byId.getValue("late").let { it.durationMs to it.approximate })
        assertEquals(40 * min to true, byId.getValue("open").let { it.durationMs to it.approximate })
        assertEquals(t0 + 2 * day + 40 * min, byId.getValue("open").endMs)

        assertEquals(HistoryTotals(3, 3, 30, 3000.0, 130 * min), db.historyTotals(alex, 0, Long.MAX_VALUE))
        // Range is on the start: [t0 + 1 day, t0 + 2 days) holds only "late".
        assertEquals(listOf("late"), db.historyWorkouts(alex, t0 + day, t0 + 2 * day).map { it.sessionId })
    }

    @Test
    fun `days group in local time and a workout past midnight stays on its start day`() = runBlocking {
        // 23:30 New York on Dec 4 is 04:30 UTC on Dec 5; its set lands after local midnight.
        val lateDec4 = t0 + 13 * 60 * min + 30 * min
        session("late", alex, lateDec4, lateDec4 + 60 * min)
        set("a1", "late", alex, lateDec4 + 45 * min)
        session("morning", alex, t0)
        set("a2", "morning", alex, t0 + 10 * min)

        val days = db.historyDailyTotals(alex, 0, Long.MAX_VALUE, ny)
        assertEquals(listOf(20261204), days.map { it.dayKey })
        assertEquals(2, days.single().totals.workouts)
        assertEquals(listOf(20261204, 20261205), db.historyDailyTotals(alex, 0, Long.MAX_VALUE, utc).map { it.dayKey })
    }

    @Test
    fun `weekly streak uses the lifter's week start and only their own workouts`() = runBlocking {
        // Sun Nov 22, Mon Nov 23 (Monday weeks: two different weeks), Tue Dec 1 (Dec 4 is a Friday).
        listOf(-12, -11, -3).forEachIndexed { i, d ->
            session("w$i", alex, t0 + d * day)
            set("a$i", "w$i", alex, t0 + d * day)
        }
        // A workout synced from a device whose clock runs ahead (starts after now) doesn't count yet.
        session("future", alex, t0 + 8 * day)
        set("af", "future", alex, t0 + 8 * day)
        // Taylor lifts in Alex's workout this week; that doesn't count for Alex.
        session("tw", taylor, t0)
        set("t1", "tw", taylor, t0)

        assertEquals(listOf(20261122, 20261123, 20261201), db.historyWorkoutDayKeys(alex, ny, t0))
        assertEquals(20261212, db.historyWorkoutDayKeys(alex, ny).last())
        // One starting exactly now counts.
        assertEquals(listOf(20261204), db.historyWorkoutDayKeys(taylor, ny, t0))
        assertEquals(HistoryCalendar.Streak(3, 3), db.historyWeeklyStreak(alex, t0, ny))
        // With a Sunday start, Nov 22 and 23 fall in one week.
        db.updateUser(alex, weekStart = Calendar.SUNDAY)
        assertEquals(HistoryCalendar.Streak(2, 2), db.historyWeeklyStreak(alex, t0, ny))
        assertEquals(HistoryCalendar.Streak(1, 1), db.historyWeeklyStreak(taylor, t0, ny))
    }

    @Test
    fun `a restored start without milliseconds or in an offset still meets the cutoffs`() = runBlocking {
        // 15:00:00Z, written as a JSON restore might: no millis, and 10:00 New York time.
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('r1', '$alex', '2026-12-04T15:00:00Z', 0)")
        exec("INSERT INTO workout_sessions(id, user_id, started_at, completed_at, updated_at_ms) VALUES ('r2', '$taylor', '2026-12-04T10:00:00-05:00', '2026-12-04T10:10:00-05:00', 0)")
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('bad', '$alex', 'not a time', 0)")
        set("s1", "r1", alex, t0 + 5 * min)
        set("s2", "r2", taylor, t0 + 5 * min)
        set("s3", "bad", alex, t0 + 5 * min)

        assertEquals(listOf(20261204), db.historyWorkoutDayKeys(alex, ny, t0))
        assertEquals(listOf(20261204), db.historyWorkoutDayKeys(taylor, ny, t0))
        assertEquals(HistoryCalendar.Streak(1, 1), db.historyWeeklyStreak(alex, t0, ny))
        assertEquals(emptyList<Int>(), db.historyWorkoutDayKeys(alex, ny, t0 - 1))
        assertEquals(listOf("r1"), db.historyWorkouts(alex, t0, t0 + 1).map { it.sessionId })
        val r2 = db.historyWorkouts(taylor, t0, t0 + 1).single()
        assertEquals(listOf("r2", 10 * min, false), listOf(r2.sessionId, r2.durationMs, r2.approximate))
        assertTrue(db.historyWorkouts(alex, t0 - day, t0).isEmpty())
        assertEquals(mapOf("Chest" to 1), db.historySetsPerMuscleGroup(alex, t0, t0 + 1))
    }

    @Test
    fun `set times in an offset count by instant for the duration and the order`() = runBlocking {
        session("w1", alex, t0)
        set("early", "w1", alex, t0 + 5 * min)
        // 10:40 New York = 15:40Z, the later set, though its text sorts first.
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                "VALUES ('late', 'w1', '$press', 2, 100, 10, 1000, '2026-12-04T10:40:00-05:00', 0, '$alex')"
        )
        val w = workouts(alex).single()
        assertEquals(listOf(40 * min, true), listOf(w.durationMs, w.approximate))
        val sets = db.historyWorkoutSets("w1", alex)
        assertEquals(listOf("early" to t0 + 5 * min, "late" to t0 + 40 * min), sets.map { it.id to it.timestampMs })
    }

    @Test
    fun `a deleted workout takes no new sets`() = runBlocking {
        session("live", alex, t0)
        session("gone", alex, t0)
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'gone'")
        fun log(sessionId: String) = runBlocking {
            db.insertSetAndEvaluatePr(sessionId, alex, press, 1, "standard", 0, 100.0, 5, 500.0, null, 115.0)
        }
        fun setCount(sessionId: String) = runBlocking {
            db.withDb { c -> c.prepare("SELECT COUNT(*) FROM set_logs WHERE session_id = ?").useStmt { s -> s.bindText(1, sessionId); s.step(); s.getLong(0) } }
        }
        assertEquals(null, log("gone"))
        assertEquals(0L, setCount("gone"))
        // Whether a live set is a PR is the PR log's rule; here it only has to be logged.
        assertTrue(log("live") != null)
        assertEquals(1L, setCount("live"))
    }

    @Test
    fun `a deleted workout is not marked finished`() = runBlocking {
        session("live", alex, t0)
        session("gone", alex, t0)
        exec("UPDATE workout_sessions SET deleted_at_ms = 1, dirty_sync = 0 WHERE id = 'gone'")
        // Returned as missing, and neither stamped nor queued for sync.
        assertEquals(null, db.markSessionCompleted("gone"))
        val stamped = db.withDb { c -> c.prepare("SELECT completed_at FROM workout_sessions WHERE id = 'gone'").useStmt { s -> s.step(); s.isNull(0) } }
        assertTrue(stamped)
        val dirty = db.withDb { c -> c.prepare("SELECT dirty_sync FROM workout_sessions WHERE id = 'gone'").useStmt { s -> s.step(); s.getInt(0) } }
        assertEquals(0, dirty)
        assertTrue(db.markSessionCompleted("live")!!.completedAt != null)
    }

    @Test
    fun `deletion columns and history index exist`() = runBlocking {
        fun columns(table: String) = runBlocking {
            db.withDb { c -> c.prepare("PRAGMA table_info($table)").useStmt { s -> buildList { while (s.step()) add(s.getText(1)) } } }
        }
        assertTrue("deleted_at_ms" in columns("set_logs"))
        assertTrue("deleted_at_ms" in columns("workout_sessions"))
        val indexes = db.withDb { c -> c.prepare("PRAGMA index_list(set_logs)").useStmt { s -> buildList { while (s.step()) add(s.getText(1)) } } }
        assertTrue("idx_setlogs_user_ex_time" in indexes)
        assertFalse(workouts(alex).any())
    }
}
