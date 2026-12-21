package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** The summary's "vs last time" read: the lifter's own volume in their last earlier workout of the routine. */
class PreviousSessionQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val day = 24 * 60 * min

    /** 2026-12-04T15:00:00Z. */
    private val t0 = 1_796_396_400_000L

    private val alex = runBlocking { db.createUser("Alex").id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("Prev Press", "Chest").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun routine(id: String, owner: String = alex) = exec(
        "INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) " +
            "VALUES ('$id', '$owner', 'Routine $id', '[]', '', '', 0)"
    )

    /** A workout started at [startMs]; completed 30 min later unless [completed] is false. */
    private fun session(
        id: String,
        startMs: Long,
        owner: String = alex,
        routine: String? = "push",
        completed: Boolean = true,
        deleted: Boolean = false,
        prepared: Boolean = false,
        startedAt: String = IsoTime.formatUtc(startMs)
    ) {
        val tpl = if (routine != null) "'$routine'" else "NULL"
        val done = if (completed) "'${IsoTime.formatUtc(startMs + 30 * min)}'" else "NULL"
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms, deleted_at_ms, prepared) " +
                "VALUES ('$id', '$owner', $tpl, '$startedAt', $done, 0, $del, ${if (prepared) 1 else 0})"
        )
    }

    /** A set of [weight] × [reps], its stored volume [volume] (default weight × reps); [lifter] "" = no lifter stored. */
    private fun set(
        id: String,
        sessionId: String,
        weight: Double = 100.0,
        reps: Int = 10,
        volume: Double = weight * reps,
        lifter: String = alex,
        deleted: Boolean = false
    ) {
        val who = if (lifter.isEmpty()) "NULL" else "'$lifter'"
        val del = if (deleted) "1" else "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$press', 1, $weight, $reps, $volume, '${IsoTime.formatUtc(t0)}', 0, $who, $del)"
        )
    }

    private fun previous(current: String = "now", templateId: String? = "push", userId: String = alex) =
        runBlocking { db.previousRoutineVolume(userId, templateId, current) }

    @Test
    fun `the last earlier workout of the routine counts, with only the lifter's own live sets`() {
        routine("push")
        session("older", t0 - 3 * day); set("o1", "older", weight = 50.0)
        session("last", t0 - day)
        set("l1", "last", weight = 100.0, reps = 10)
        set("l2", "last", weight = 80.0, reps = 5, volume = 300.0) // stored volume wins (e.g. a lighter rep)
        set("l3", "last", weight = 200.0, lifter = taylor) // partner's set
        set("l4", "last", weight = 300.0, deleted = true)
        set("l5", "last", weight = 10.0, reps = 10, lifter = "") // no lifter stored: the owner's
        session("now", t0); set("n1", "now", weight = 500.0)
        assertEquals(1000.0 + 300.0 + 100.0, previous())
    }

    @Test
    fun `other routines, other lifters' workouts, deleted, prepared and unfinished workouts don't count`() {
        routine("push"); routine("pull")
        session("base", t0 - 10 * day); set("b1", "base", weight = 40.0)
        session("pull", t0 - 2 * day, routine = "pull"); set("p1", "pull")
        session("free", t0 - 2 * day, routine = null); set("f1", "free")
        session("theirs", t0 - 2 * day, owner = taylor); set("t1", "theirs", lifter = taylor)
        session("deleted", t0 - 2 * day, deleted = true); set("d1", "deleted")
        session("prepared", t0 - 2 * day, prepared = true); set("r1", "prepared")
        session("open", t0 - 2 * day, completed = false); set("u1", "open")
        session("now", t0)
        assertEquals(400.0, previous())
    }

    @Test
    fun `the current workout and workouts that started after it don't count`() {
        routine("push")
        session("base", t0 - day); set("b1", "base", weight = 40.0)
        session("now", t0); set("n1", "now", weight = 500.0)
        session("later", t0 + day); set("x1", "later", weight = 900.0)
        assertEquals(400.0, previous())
        // Seen from the earliest workout, there is none before it.
        assertNull(previous(current = "base"))
    }

    @Test
    fun `starts compare as times, whatever offset they were stored with`() {
        routine("push")
        // 14:30Z stored with a +09:00 offset: before the current 15:00Z start, though it sorts after it as text.
        session("base", t0 - 30 * min, startedAt = "2026-12-04T23:30:00.000+09:00"); set("b1", "base", weight = 40.0)
        session("now", t0)
        assertEquals(400.0, previous())
        // 15:30Z stored with a -05:00 offset: after the current start, though it sorts before it as text.
        session("later", t0 + 30 * min, startedAt = "2026-12-04T10:30:00.000-05:00"); set("x1", "later", weight = 90.0)
        assertEquals(400.0, previous())
    }

    @Test
    fun `the latest earlier workout is picked by time, whatever offset it was stored with`() {
        routine("push")
        // 14:30Z stored with a +09:00 offset sorts after 14:45Z as text, but started first.
        session("first", t0 - 30 * min, startedAt = "2026-12-04T23:30:00.000+09:00"); set("f1", "first", weight = 40.0)
        session("second", t0 - 15 * min, startedAt = "2026-12-04T14:45:00.000Z"); set("s1", "second", weight = 70.0)
        session("now", t0)
        assertEquals(700.0, previous())
    }

    @Test
    fun `nothing to compare with`() {
        routine("push")
        session("now", t0, routine = null)
        // Free Lift: no routine.
        assertNull(previous(templateId = null))
        assertNull(previous(templateId = ""))
        // No earlier workout of the routine.
        assertNull(previous())
        // A current workout that isn't saved.
        session("base", t0 - day); set("b1", "base")
        assertNull(previous(current = "missing"))
    }

    @Test
    fun `an earlier workout with no volume of the lifter's own is skipped for the one before it`() {
        routine("push")
        session("older", t0 - 3 * day); set("o1", "older")
        // Only a partner's set and a deleted one; finished with no sets; only 0 lb sets.
        session("partnerOnly", t0 - 2 * day); set("e1", "partnerOnly", lifter = taylor); set("e2", "partnerOnly", deleted = true)
        session("noSets", t0 - day)
        session("zero", t0 - 12 * 60 * min); set("z1", "zero", weight = 0.0, reps = 10)
        session("now", t0)
        assertEquals(1000.0, previous())
    }

    @Test
    fun `a workout of the routine the lifter joined as a partner counts, with only their own sets`() {
        routine("push")
        session("own", t0 - 3 * day); set("o1", "own", weight = 40.0)
        // Taylor started it; Alex worked in. Taylor's sets, and a set with no lifter (Taylor's, as
        // the owner's), are not Alex's.
        session("joined", t0 - day, owner = taylor)
        set("j1", "joined", weight = 60.0)
        set("j2", "joined", weight = 200.0, lifter = taylor)
        set("j3", "joined", weight = 30.0, lifter = "")
        set("j4", "joined", weight = 500.0, deleted = true)
        session("now", t0)
        assertEquals(600.0, previous())
    }

    @Test
    fun `two earlier workouts that started at the same time are ordered by id`() {
        routine("push")
        session("tie-a", t0 - day); set("a1", "tie-a", weight = 40.0)
        session("tie-b", t0 - day); set("b1", "tie-b", weight = 70.0)
        session("now", t0)
        assertEquals(700.0, previous())
    }

    @Test
    fun `the current workout's own start compares as a time, whatever offset it was stored with`() {
        routine("push")
        // 14:30Z: before the current 15:00Z start, which is stored as 10:00 at -05:00 and so sorts
        // before 14:30Z as text.
        session("base", t0 - 30 * min); set("b1", "base", weight = 40.0)
        session("now", t0, startedAt = "2026-12-04T10:00:00.000-05:00")
        assertEquals(400.0, previous())
    }

    @Test
    fun `unparseable start times are excluded from the comparison`() {
        routine("push")
        session("valid", t0 - 30 * min, startedAt = "2026-12-04T14:30:00.000Z"); set("v1", "valid", weight = 100.0, reps = 10)
        session("malformed", t0 - min, startedAt = "2026-12-04T14:59:BAD"); set("m1", "malformed", weight = 200.0, reps = 10)
        session("now", t0, startedAt = "2026-12-04T15:00:00.000Z")
        assertEquals(1000.0, previous())
        session("badNow", t0 + min, startedAt = "2026-12-04T15:01:BAD")
        assertNull(previous(current = "badNow"))
    }
}
