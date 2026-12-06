package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** The in-workout "Last time" line's query (design §10). */
class LastTimeQueriesTest {

    private lateinit var db: SwonalDatabase
    private lateinit var alex: String
    private lateinit var taylor: String
    private lateinit var press: String

    @BeforeEach
    fun setUp() = runBlocking {
        db = SwonalDatabase(":memory:")
        alex = db.createUser("Alex").id
        taylor = db.createUser("Taylor").id
        press = db.createExercise("Last Time Press", "Chest").id
    }

    @AfterEach
    fun tearDown() = db.close()

    /** A workout owned by [owner], started on Nov [day] 2026 (UTC). */
    private suspend fun workout(owner: String, day: Int): String {
        val id = db.createSession(owner, null).id
        exec("UPDATE workout_sessions SET started_at = '2026-11-${pad(day)}T15:00:00.000Z' WHERE id = '$id'")
        return id
    }

    private var minute = 0

    /** Logs a set by [lifter] in [sessionId], timed after every earlier one. */
    private suspend fun set(sessionId: String, lifter: String, weightLb: Double, reps: Int, exerciseId: String = press): String {
        val id = db.insertSetAndEvaluatePr(
            sessionId, lifter, exerciseId, 1, "standard", 0, weightLb, reps, weightLb * reps, null, weightLb
        )!!.setLog.id
        // Distinct, ordered timestamps (several sets can land in the same millisecond in a test).
        val day = query("SELECT substr(started_at, 1, 10) FROM workout_sessions WHERE id = '$sessionId'")
        minute++
        // 16:00 plus one minute per set, valid for any number of sets in a day.
        exec("UPDATE set_logs SET timestamp = '${day}T${pad(16 + minute / 60)}:${pad(minute % 60)}:00.000Z' WHERE id = '$id'")
        return id
    }

    private fun pad(n: Int) = n.toString().padStart(2, '0')

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun query(sql: String): String = runBlocking {
        db.withDb { c -> c.prepare(sql).useStmt { s -> s.step(); s.getText(0) } }
    }

    private fun lastTime(user: String, current: String?) = runBlocking { LastTimeQueries.lastTime(db, user, press, current) }

    private fun LastTime?.pairs() = this?.sets?.map { it.weightLb to it.reps }

    @Test
    fun `lists only the asked lifter's sets from a partner workout`() = runBlocking {
        val shared = workout(alex, 20)
        set(shared, alex, 60.0, 10)
        set(shared, taylor, 40.0, 12)
        set(shared, alex, 65.0, 8)
        set(shared, taylor, 45.0, 10)

        assertEquals(listOf(60.0 to 10, 65.0 to 8), lastTime(alex, null).pairs())
        // Taylor's sets count as Taylor's though Alex started the workout.
        val t = lastTime(taylor, null)!!
        assertEquals(shared, t.sessionId)
        assertEquals(listOf(40.0 to 12, 45.0 to 10), t.pairs())
        assertEquals("2026-11-20T15:00:00.000Z", t.startedAt)
    }

    @Test
    fun `a partner's turn in someone else's later workout is their last time`() = runBlocking {
        val own = workout(taylor, 10)
        set(own, taylor, 30.0, 10)
        val alexs = workout(alex, 20)
        set(alexs, alex, 60.0, 10)
        set(alexs, taylor, 35.0, 8)

        assertEquals(listOf(35.0 to 8), lastTime(taylor, null).pairs())
    }

    @Test
    fun `skips the workout in progress`() = runBlocking {
        val before = workout(alex, 20)
        set(before, alex, 60.0, 10)
        set(before, alex, 65.0, 8)
        val now = workout(alex, 28)
        set(now, alex, 70.0, 5)

        val lt = lastTime(alex, now)!!
        assertEquals(before, lt.sessionId)
        assertEquals(listOf(60.0 to 10, 65.0 to 8), lt.pairs())
        // The record includes today's heavier set.
        assertEquals(70.0, lt.prWeightLb)
        // With no workout in progress, the newest one is last time.
        assertEquals(now, lastTime(alex, null)!!.sessionId)
    }

    @Test
    fun `no earlier workout means no line`() = runBlocking {
        val now = workout(alex, 28)
        set(now, alex, 70.0, 5)
        assertNull(lastTime(alex, now))
        assertNull(lastTime(taylor, null))
    }

    @Test
    fun `ignores other exercises and sets with no reps`() = runBlocking {
        val row = db.createExercise("Last Time Row", "Back").id
        val w = workout(alex, 20)
        set(w, alex, 60.0, 10)
        set(w, alex, 90.0, 8, exerciseId = row)
        set(w, alex, 65.0, 0)
        val later = workout(alex, 22)
        set(later, alex, 95.0, 8, exerciseId = row)
        set(later, alex, 70.0, 0)

        assertEquals(listOf(60.0 to 10), lastTime(alex, null).pairs())
    }

    @Test
    fun `bodyweight sets show reps and the most reps as the record`() = runBlocking {
        val first = workout(alex, 10)
        set(first, alex, 0.0, 15)
        val second = workout(alex, 20)
        set(second, alex, 0.0, 10)
        set(second, alex, 0.0, 12)
        val now = workout(alex, 28)
        set(now, alex, 0.0, 9)

        val lt = lastTime(alex, now)!!
        assertTrue(lt.bodyweight)
        assertEquals(listOf(0.0 to 10, 0.0 to 12), lt.pairs())
        assertEquals(15, lt.prReps)
        assertNull(lt.prWeightLb)
    }

    @Test
    fun `a set with no lifter belongs to its workout's owner`() = runBlocking {
        val w = workout(alex, 20)
        val s = set(w, alex, 60.0, 10)
        exec("UPDATE set_logs SET user_id = NULL WHERE id = '$s'")

        assertEquals(listOf(60.0 to 10), lastTime(alex, null).pairs())
        assertNull(lastTime(taylor, null))
    }

    @Test
    fun `skips deleted sets and workouts`() = runBlocking {
        val older = workout(alex, 10)
        set(older, alex, 50.0, 10)
        val w = workout(alex, 20)
        set(w, alex, 60.0, 10)
        val gone = set(w, alex, 65.0, 8)
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = '$gone'")
        assertEquals(listOf(60.0 to 10), lastTime(alex, null).pairs())

        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = '$w'")
        assertEquals(listOf(50.0 to 10), lastTime(alex, null).pairs())
    }

    @Test
    fun `the record comes from the lifter's live sets, not personal_records`() = runBlocking {
        val w = workout(alex, 20)
        set(w, alex, 60.0, 10)
        val heavy = set(w, alex, 80.0, 3)
        // A partner's heavier set in the same workout is not Alex's record
        set(w, taylor, 120.0, 5)
        assertEquals(80.0, lastTime(alex, null)!!.prWeightLb)

        // A deleted set no longer counts, though personal_records (merged with MAX) still says 80
        exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = '$heavy'")
        assertEquals(80.0, query("SELECT max_weight_lb FROM personal_records WHERE user_id = '$alex'").toDouble())
        assertEquals(60.0, lastTime(alex, null)!!.prWeightLb)

        // ...nor does a record with no set behind it (seeded or synced)
        exec("UPDATE personal_records SET max_weight_lb = 150 WHERE user_id = '$alex'")
        assertEquals(60.0, lastTime(alex, null)!!.prWeightLb)
    }

    @Test
    fun `the last workout is the one that started last, not the one with the newest set`() = runBlocking {
        val earlier = workout(alex, 20)
        val late = set(earlier, alex, 60.0, 10)
        val later = workout(alex, 21)
        set(later, alex, 65.0, 8)
        // A set of the earlier workout timed after the later one began (overlapping workouts on
        // two kiosks, say): the later workout is still last time, as its date says.
        exec("UPDATE set_logs SET timestamp = '2026-11-22T09:00:00.000Z' WHERE id = '$late'")

        val lt = lastTime(alex, null)!!
        assertEquals(later, lt.sessionId)
        assertEquals(listOf(65.0 to 8), lt.pairs())
    }

    @Test
    fun `compares workout starts as times, whatever their stored format`() = runBlocking {
        val first = workout(alex, 20)
        val a = set(first, alex, 60.0, 10)
        val second = workout(alex, 20)
        val b = set(second, alex, 65.0, 8)
        // As a sync pull or restore can store them: 15:05 UTC, then 15:40 UTC written with an offset
        exec("UPDATE workout_sessions SET started_at = '2026-12-04T15:05:00.000Z' WHERE id = '$first'")
        exec("UPDATE set_logs SET timestamp = '2026-12-04T15:10:00.000Z' WHERE id = '$a'")
        exec("UPDATE workout_sessions SET started_at = '2026-12-04T10:40:00-05:00' WHERE id = '$second'")
        exec("UPDATE set_logs SET timestamp = '2026-12-04T10:45:00-05:00' WHERE id = '$b'")

        val lt = lastTime(alex, null)!!
        assertEquals(second, lt.sessionId)
        assertEquals("2026-12-04T15:40:00.000Z", lt.startedAt)
    }

    @Test
    fun `lists the sets in time order, whatever their stored format`() = runBlocking {
        val w = workout(alex, 20)
        val a = set(w, alex, 60.0, 10)
        val b = set(w, alex, 65.0, 8)
        // 15:20 UTC, then 15:30 UTC written with an offset
        exec("UPDATE set_logs SET timestamp = '2026-11-20T15:20:00.000Z' WHERE id = '$a'")
        exec("UPDATE set_logs SET timestamp = '2026-11-20T10:30:00-05:00' WHERE id = '$b'")

        assertEquals(listOf(60.0 to 10, 65.0 to 8), lastTime(alex, null).pairs())
    }

    @Test
    fun `finds the last workout through the lifter and exercise index, in both lifter branches`() = runBlocking {
        val sql = LastTimeQueries.lastWorkoutSql()
        val plan = db.withDb { c ->
            c.prepare("EXPLAIN QUERY PLAN $sql").useStmt { s ->
                val out = mutableListOf<String>()
                while (s.step()) out += s.getText(3)
                out
            }
        }
        val setScans = plan.filter { it.contains(" sl") }
        assertEquals(2, setScans.size, plan.toString())
        assertTrue(setScans.all { it.contains("idx_setlogs_user_ex_time") }, plan.toString())
    }
}
