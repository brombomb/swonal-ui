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

class WorkoutDetailQueriesDbTest {

    private val db = SwonalDatabase(":memory:")
    private val min = 60_000L
    private val day = 24 * 60 * min

    /** 2026-12-04T15:00:00Z. */
    private val t0 = 1_796_396_400_000L

    private val alex = runBlocking { db.createUser("Alex").id }
    private val taylor = runBlocking { db.createUser("Taylor").id }
    private val press = runBlocking { db.createExercise("Detail Press", "Chest").id }
    private val row = runBlocking { db.createExercise("Detail Row", "Back").id }
    private val pushup = runBlocking { db.createExercise("Detail Push-up", "Chest", accessory = "BODYWEIGHT").id }

    @AfterEach
    fun close() = db.close()

    private fun exec(sql: String) = runBlocking { db.withDb { it.execSQL(sql) } }

    private fun routine(id: String, name: String) =
        exec("INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) VALUES ('$id', '$alex', '$name', '[]', '', '', 0)")

    private fun session(id: String, startMs: Long, finishMs: Long? = null, template: String? = null, owner: String = alex) {
        val tpl = template?.let { "'$it'" } ?: "NULL"
        val fin = finishMs?.let { "'${IsoTime.formatUtc(it)}'" } ?: "NULL"
        exec("INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms) VALUES ('$id', '$owner', $tpl, '${IsoTime.formatUtc(startMs)}', $fin, 0)")
    }

    private fun set(
        id: String,
        sessionId: String,
        atMs: Long,
        weight: Double,
        reps: Int,
        exercise: String = press,
        lifter: String? = alex,
        mode: String = "standard",
        deleted: Boolean = false
    ) {
        val del = if (deleted) "1" else "NULL"
        val who = lifter?.let { "'$it'" } ?: "NULL"
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id, deleted_at_ms) " +
                "VALUES ('$id', '$sessionId', '$exercise', 1, '$mode', $weight, $reps, ${weight * reps}, '${IsoTime.formatUtc(atMs)}', 0, $who, $del)"
        )
    }

    private fun rebuildPrLog() = runBlocking { db.withDb { PrLog.rebuildUnlocked(it) } }

    private fun detail(sessionId: String, user: String = alex) = runBlocking { db.workoutDetail(sessionId, user) }

    @Test
    fun `header counts the lifter's live sets and cards follow the order done`() {
        session("w1", t0, t0 + 40 * min)
        set("a1", "w1", t0 + 5 * min, 60.0, 10)
        set("a2", "w1", t0 + 10 * min, 50.0, 12, exercise = row)
        set("a3", "w1", t0 + 15 * min, 65.0, 8, mode = "ECCENTRIC")
        set("a4", "w1", t0 + 20 * min, 70.0, 5, deleted = true)
        set("t1", "w1", t0 + 25 * min, 40.0, 10, lifter = taylor)

        val d = detail("w1")!!
        assertTrue(d.isFreeLift)
        assertNull(d.summary.routineName)
        assertEquals(listOf(3, 30, 600.0 + 600.0 + 520.0, 2), d.summary.let { listOf(it.sets, it.reps, it.volumeLb, it.exerciseCount) })
        assertEquals(40 * min to false, d.summary.durationMs to d.summary.approximate)
        assertEquals(listOf(press, row), d.exercises.map { it.exerciseId })
        assertEquals(listOf("a1", "a3"), d.exercises[0].sets.map { it.id })
        // Heaviest wins whatever the mode.
        assertEquals("a3", d.exercises[0].best?.setId)
        assertEquals(listOf("Taylor"), d.partnerNames)
        assertEquals(listOf("Alex"), detail("w1", taylor)!!.partnerNames)
        assertEquals(listOf("t1"), detail("w1", taylor)!!.exercises.single().sets.map { it.id })
    }

    @Test
    fun `a deleted partner profile isn't named, but the lifter's sets still show`() {
        session("w1", t0, t0 + 40 * min)
        set("a1", "w1", t0 + 5 * min, 60.0, 10)
        set("t1", "w1", t0 + 10 * min, 40.0, 10, lifter = taylor)
        assertTrue(runBlocking { db.deleteUser(taylor) })

        val d = detail("w1")!!
        assertEquals(emptyList<String>(), d.partnerNames)
        assertEquals(listOf("a1"), d.exercises.single().sets.map { it.id })
    }

    @Test
    fun `a set deleted while the detail loads is shown with its PR badge or not at all`() {
        session("w0", t0 - day, t0 - day + 30 * min)
        set("p0", "w0", t0 - day + 5 * min, 50.0, 10)
        session("w1", t0, t0 + 40 * min)
        set("a1", "w1", t0 + 5 * min, 60.0, 10)
        set("a2", "w1", t0 + 10 * min, 40.0, 10, exercise = row)
        rebuildPrLog()
        // Another writer deletes the PR set right after the detail reads the lifter's sets.
        var writer: Thread? = null
        var lockedAtHook = false
        var deleted: HistoryEditStatus? = null
        db.afterWorkoutDetailSetsForTest = {
            db.afterWorkoutDetailSetsForTest = null
            // The detail must still hold the lock here, whatever the writer's scheduling.
            lockedAtHook = db.dbMutex.isLocked
            writer = Thread { deleted = runBlocking { db.deleteHistorySet("a1", activeSessionId = null) }.status }
                .apply { start(); join(500) }
        }
        val d = try {
            detail("w1")!!
        } finally {
            db.afterWorkoutDetailSetsForTest = null
        }
        writer!!.join(5_000)
        assertTrue(lockedAtHook)
        assertEquals(HistoryEditStatus.DONE, deleted)
        val shown = d.exercises.flatMap { it.sets }.any { it.id == "a1" }
        assertEquals(shown, d.exercises.any { "a1" in it.prSetIds })
        assertEquals(if (shown) 1 else 0, d.prCount)
    }

    @Test
    fun `missing, deleted and empty workouts have no detail`() {
        assertNull(detail("nope"))
        session("w1", t0)
        assertNull(detail("w1"))
        set("a1", "w1", t0, 60.0, 10, deleted = true)
        assertNull(detail("w1"))
        set("a2", "w1", t0, 60.0, 10)
        exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = 'w1'")
        assertNull(detail("w1"))
    }

    @Test
    fun `duration ends at the last set when the workout was left open`() {
        session("w1", t0, t0 + 5 * 60 * min)
        set("a1", "w1", t0 + 20 * min, 60.0, 10)
        val s = detail("w1")!!.summary
        assertEquals(20 * min to true, s.durationMs to s.approximate)
    }

    @Test
    fun `PR sets and firsts come from the PR log for live sets only`() {
        session("w1", t0)
        set("a1", "w1", t0, 60.0, 10)
        session("w2", t0 + day)
        set("b1", "w2", t0 + day, 65.0, 10)
        set("b2", "w2", t0 + day + min, 70.0, 5, deleted = true)
        set("b3", "w2", t0 + day + 2 * min, 50.0, 10, exercise = row)
        rebuildPrLog()

        val first = detail("w1")!!
        assertEquals(0, first.prCount)
        assertTrue(first.exercises.single().firstTime)

        val d = detail("w2")!!
        assertEquals(1, d.prCount)
        assertEquals(setOf("b1"), d.exercises[0].prSetIds)
        assertFalse(d.exercises[0].firstTime)
        assertTrue(d.exercises[1].firstTime)
    }

    @Test
    fun `a Free Lift compares each exercise with the last time it was done`() {
        session("old", t0)
        set("o1", "old", t0, 60.0, 10)
        set("o2", "old", t0 + min, 45.0, 10, exercise = row)
        session("mid", t0 + day, template = null)
        set("m1", "mid", t0 + day, 55.0, 12, exercise = row)
        set("m2", "mid", t0 + day + min, 80.0, 3, exercise = row, deleted = true)
        session("partner", t0 + 2 * day, owner = taylor)
        set("p1", "partner", t0 + 2 * day, 200.0, 10, lifter = taylor)
        session("now", t0 + 3 * day)
        set("n1", "now", t0 + 3 * day, 65.0, 10)
        set("n2", "now", t0 + 3 * day + min, 55.0, 10, exercise = row)
        set("n3", "now", t0 + 3 * day + 2 * min, 0.0, 15, exercise = pushup)
        // A later workout never counts as "last".
        session("later", t0 + 4 * day)
        set("l1", "later", t0 + 4 * day, 100.0, 10)

        val byEx = detail("now")!!.exercises.associateBy { it.exerciseId }
        val pressCmp = byEx.getValue(press).comparison!!
        assertEquals(listOf("old", "o1", Trend.UP), listOf(pressCmp.lastSessionId, pressCmp.last.setId, pressCmp.trend))
        val rowCmp = byEx.getValue(row).comparison!!
        // 55×12 last time (the deleted 80×3 doesn't count) vs 55×10 today.
        assertEquals(listOf("mid", 55.0, 12, Trend.DOWN), listOf(rowCmp.lastSessionId, rowCmp.last.weightLb, rowCmp.last.reps, rowCmp.trend))
        assertNull(byEx.getValue(pushup).comparison)
        assertTrue(byEx.getValue(pushup).bodyweight)
    }

    @Test
    fun `a weighted exercise logged at 0 lb stays weighted, as the PR log and exercise history see it`() {
        // Bodyweight is the catalog accessory only: an all-0 lb workout of a cable move is a lighter set, not reps-only.
        val squat = runBlocking { db.createExercise("Detail Cable Squat", "Legs", accessory = "HANDLES").id }
        session("old", t0)
        set("o1", "old", t0, 60.0, 8, exercise = squat)
        session("now", t0 + day)
        set("n1", "now", t0 + day, 0.0, 10, exercise = squat)

        val ex = detail("now")!!.exercises.single()
        assertFalse(ex.bodyweight)
        assertEquals(listOf("o1", Trend.DOWN), listOf(ex.comparison!!.last.setId, ex.comparison!!.trend))
    }

    @Test
    fun `a routine compares with the last time that routine was done`() {
        routine("push", "Push Day")
        routine("pull", "Pull Day")
        session("r1", t0, template = "push")
        set("a1", "r1", t0, 60.0, 10)
        session("x", t0 + day, template = "pull")
        set("x1", "x", t0 + day, 62.5, 10)
        set("x2", "x", t0 + day + min, 40.0, 10, exercise = row)
        session("r2", t0 + 2 * day, template = "push")
        set("b1", "r2", t0 + 2 * day, 60.0, 10)
        set("b2", "r2", t0 + 2 * day + min, 40.0, 10, exercise = row)

        val d = detail("r2")!!
        assertFalse(d.isFreeLift)
        assertEquals("Push Day", d.summary.routineName)
        val pressCmp = d.exercises[0].comparison!!
        assertEquals(listOf("r1", 60.0, Trend.SAME), listOf(pressCmp.lastSessionId, pressCmp.last.weightLb, pressCmp.trend))
        // The row wasn't in the last Push Day, so nothing to compare (the Pull Day doesn't count).
        assertNull(d.exercises[1].comparison)
        assertNull(detail("r1")!!.exercises[0].comparison)
    }

    @Test
    fun `a pre-upgrade set without a lifter counts for its workout's owner only`() {
        // Sets logged before sets recorded their lifter have user_id NULL: they belong to the workout's starter.
        session("alexOld", t0)
        set("o1", "alexOld", t0, 60.0, 10, lifter = null)
        session("taylorOld", t0 + day, owner = taylor)
        set("p1", "taylorOld", t0 + day, 150.0, 10, lifter = null)
        session("now", t0 + 2 * day)
        set("n1", "now", t0 + 2 * day, 65.0, 10)

        val cmp = detail("now")!!.exercises.single().comparison!!
        assertEquals(listOf("alexOld", 60.0, Trend.UP), listOf(cmp.lastSessionId, cmp.last.weightLb, cmp.trend))
    }

    @Test
    fun `earlier workouts with the same start pick the same one every time`() {
        routine("push", "Push Day")
        session("a", t0, template = "push")
        set("a1", "a", t0, 50.0, 10)
        session("b", t0, template = "push")
        set("b1", "b", t0, 70.0, 10)
        session("now", t0 + day, template = "push")
        set("n1", "now", t0 + day, 60.0, 10)
        session("free", t0 + 2 * day)
        set("f1", "free", t0 + 2 * day, 60.0, 10)
        exec("UPDATE workout_sessions SET started_at = (SELECT started_at FROM workout_sessions WHERE id = 'now') WHERE id = 'free'")
        session("free2", t0 + 3 * day)
        set("g1", "free2", t0 + 3 * day, 60.0, 10)

        // Same start: the larger id wins ("b" over "a"; "now" over "free"), whichever row came first.
        assertEquals("b", detail("now")!!.exercises.single().comparison!!.lastSessionId)
        assertEquals("now", detail("free2")!!.exercises.single().comparison!!.lastSessionId)
    }
    @Test
    fun `a bodyweight exercise's PR badge lands on its best set`() {
        // Sets of a bodyweight move carry whatever the dial held; only reps count, for the PR log and for BEST.
        session("w1", t0)
        set("a1", "w1", t0, 20.0, 8, exercise = pushup)
        session("w2", t0 + day)
        set("b1", "w2", t0 + day, 5.0, 15, exercise = pushup)
        set("b2", "w2", t0 + day + min, 30.0, 12, exercise = pushup)
        set("b3", "w2", t0 + day + 2 * min, 10.0, 15, exercise = pushup)
        rebuildPrLog()

        val ex = detail("w2")!!.exercises.single()
        assertEquals("b1", ex.best?.setId)
        // Heavier with fewer reps, or the same reps heavier, is neither best nor a PR.
        assertEquals(setOf("b1"), ex.prSetIds)
        assertEquals(Trend.UP, ex.comparison?.trend)
    }

    @Test
    fun `last time follows real time for workouts stored with an offset`() {
        // A JSON restore can keep offsets: compared as text, these two would swap places.
        session("now", t0) // 15:00Z
        set("n1", "now", t0, 65.0, 10)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('earlier', '$alex', '2026-12-04T16:00:00+02:00', 0)") // 14:00Z
        set("e1", "earlier", t0 - 60 * min, 60.0, 10)
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('later', '$alex', '2026-12-04T14:30:00-02:00', 0)") // 16:30Z
        set("l1", "later", t0 + 90 * min, 100.0, 10)

        val cmp = detail("now")!!.exercises.single().comparison!!
        assertEquals(listOf("earlier", 60.0), listOf(cmp.lastSessionId, cmp.last.weightLb))
        assertEquals(t0 - 60 * min, cmp.lastStartMs)
        assertEquals(t0 - 60 * min, detail("earlier")!!.summary.startMs)
    }
}
