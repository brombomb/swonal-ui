package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.engine.deleteHistorySet
import com.swonal.kiosk.engine.deleteHistoryWorkout
import com.swonal.kiosk.engine.editHistorySet
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HistoryEditsDbTest {

    private companion object {
        const val FIXTURE_START_MS = 1_767_225_600_000L // 2026-01-01T00:00:00Z
    }

    private class Fixture(val db: SwonalDatabase, val alex: String, val taylor: String, val ex: String, val old: String) {
        var logged = 0
    }

    private fun fixture(db: SwonalDatabase = SwonalDatabase(":memory:")) = runBlocking {
        val alex = db.createUser("Alex").id
        val taylor = db.createUser("Taylor").id
        val ex = db.createExercise("Edit Press", "Chest").id
        Fixture(db, alex, taylor, ex, db.createSession(alex, null).id)
    }

    private fun Fixture.log(lifter: String, weightLb: Double, reps: Int, session: String = old) = runBlocking {
        val id = db.insertSetAndEvaluatePr(session, lifter, ex, 1, "standard", 0, weightLb, reps, weightLb * reps, null, weightLb)!!.setLog.id
        // Ordered timestamps one second apart (the clock can tie), then replay so the PR log follows them.
        val at = IsoTime.formatUtc(FIXTURE_START_MS + 1000L * logged++)
        db.withTx { c ->
            c.execSQL("UPDATE set_logs SET timestamp = '$at' WHERE id = '$id'")
            PrLog.rebuildUnlocked(c, lifter, ex)
        }
        id
    }

    private fun SwonalDatabase.exec(sql: String) = runBlocking { withDb { it.execSQL(sql) } }

    private fun SwonalDatabase.long(sql: String, vararg args: String): Long? = runBlocking {
        withDb { c ->
            c.prepare(sql).useStmt { s ->
                args.forEachIndexed { i, a -> s.bindText(i + 1, a) }
                if (s.step() && !s.isNull(0)) s.getLong(0) else null
            }
        }
    }

    private fun SwonalDatabase.double(sql: String, vararg args: String): Double = runBlocking {
        withDb { c ->
            c.prepare(sql).useStmt { s ->
                args.forEachIndexed { i, a -> s.bindText(i + 1, a) }
                s.step()
                s.getDouble(0)
            }
        }
    }

    private fun SwonalDatabase.text(sql: String, vararg args: String): String = runBlocking {
        withDb { c ->
            c.prepare(sql).useStmt { s ->
                args.forEachIndexed { i, a -> s.bindText(i + 1, a) }
                s.step()
                s.getText(0)
            }
        }
    }

    /** In-progress workouts read when the change runs. */
    private fun readsActive(active: () -> String?) = object : InProgressWorkouts {
        override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T = block(setOfNotNull(active()))
    }

    private fun SwonalDatabase.clean() {
        exec("UPDATE set_logs SET dirty_sync = 0")
        exec("UPDATE workout_sessions SET dirty_sync = 0")
    }

    private fun Fixture.prKinds(lifter: String = alex) = runBlocking {
        db.prEventsForLifter(lifter, 0, Long.MAX_VALUE, includeFirsts = true).map { it.kind to it.weightLb }
    }

    @Test
    fun `editing a set changes its values, marks it dirty, and undo puts them back`() = runBlocking {
        val f = fixture()
        val set = f.log(f.alex, 100.0, 5)
        f.db.clean()

        val result = f.db.editHistorySet(set, 110.0, 6, activeSessionId = null)
        assertEquals(HistoryEditStatus.DONE, result.status)
        assertEquals(110.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        assertEquals(660.0, f.db.double("SELECT volume_lb FROM set_logs WHERE id = ?", set))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", set))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", f.old))
        assertEquals(660.0, f.db.listSessions(f.alex).single().totalVolume)
        assertEquals(PrRule.Best(110.0, 6), f.db.currentPrBest(f.alex, f.ex))

        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(result.undo!!, activeSessionId = null))
        assertEquals(100.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        assertEquals(500.0, f.db.double("SELECT volume_lb FROM set_logs WHERE id = ?", set))
        assertEquals(500.0, f.db.listSessions(f.alex).single().totalVolume)
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `only weight or only reps can change`() = runBlocking {
        val f = fixture()
        val set = f.log(f.alex, 100.0, 5)
        assertEquals(HistoryEditStatus.DONE, f.db.editHistorySet(set, null, 8, null).status)
        assertEquals(100.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        assertEquals(HistoryEditStatus.DONE, f.db.editHistorySet(set, 0.0, null, null).status, "0 lb is bodyweight")
        assertEquals(8L, f.db.long("SELECT reps_completed FROM set_logs WHERE id = ?", set))
        f.db.close()
    }

    @Test
    fun `an edit can't exceed 200 lb with the mode's extra load`() = runBlocking {
        val f = fixture()
        val set = f.db.insertSetAndEvaluatePr(f.old, f.alex, f.ex, 1, "eccentric", 25, 100.0, 5, 500.0, null, 100.0)!!.setLog.id
        assertEquals(HistoryEditStatus.INVALID, f.db.editHistorySet(set, 170.0, null, null).status, "170 + 25% = 212.5 lb")
        assertEquals(HistoryEditStatus.DONE, f.db.editHistorySet(set, 160.0, null, null).status, "160 + 25% = 200 lb")
        assertEquals(HistoryEditStatus.DONE, f.db.editHistorySet(set, null, 8, null).status, "reps alone are always fine")
        val standard = f.log(f.alex, 100.0, 5)
        assertEquals(HistoryEditStatus.DONE, f.db.editHistorySet(standard, 200.0, null, null).status)
        f.db.close()
    }

    @Test
    fun `bad values are refused and change nothing`() = runBlocking {
        val f = fixture()
        val set = f.log(f.alex, 100.0, 5)
        for ((w, r) in listOf(null to null, -1.0 to null, Double.NaN to null, 200.5 to null, null to 0, null to 501)) {
            assertEquals(HistoryEditStatus.INVALID, f.db.editHistorySet(set, w, r, null).status, "$w x $r")
        }
        assertEquals(100.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.editHistorySet("nope", 50.0, null, null).status)
        f.db.close()
    }

    @Test
    fun `deleting a pr set restores the earlier record and undo brings it back`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val pr = f.log(f.alex, 120.0, 5)
        assertEquals(listOf("first" to 100.0, "pr" to 120.0), f.prKinds())
        assertEquals(120.0, f.db.getPrForExercise(f.alex, f.ex)!!.maxWeightLb)
        f.db.clean()

        val result = f.db.deleteHistorySet(pr, activeSessionId = null)
        assertEquals(HistoryEditStatus.DONE, result.status)
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", pr), "marked, not erased")
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", pr))
        assertEquals(listOf("first" to 100.0), f.prKinds())
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        // The older readers (overload hint, partner start weight, PR badge, AI coach) follow too,
        // even though the stored personal_records row still says 120.
        assertEquals(120.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE user_id = ?", f.alex))
        assertEquals(100.0, f.db.getPrForExercise(f.alex, f.ex)!!.maxWeightLb)
        assertEquals(100.0, f.db.listPrs(f.alex).single().maxWeightLb)
        assertEquals(500.0, f.db.listSessions(f.alex).single().totalVolume)
        assertEquals(1, f.db.listSessions(f.alex).single().setLogs.size)
        assertTrue(f.db.bestSetPerMode(f.alex, f.ex).values.all { it.weightLb == 100.0 })

        // A new live set is judged against the restored record.
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(result.undo!!, null))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", pr))
        assertEquals(listOf("first" to 100.0, "pr" to 120.0), f.prKinds())
        assertEquals(120.0, f.db.getPrForExercise(f.alex, f.ex)!!.maxWeightLb)
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.undoHistoryEdit(result.undo!!, null), "undo runs once")
        f.db.close()
    }

    @Test
    fun `deleting the only set leaves no record, not the stale stored one`() = runBlocking {
        val f = fixture()
        val only = f.log(f.alex, 100.0, 5)
        f.db.deleteHistorySet(only, null)
        assertNull(f.db.getPrForExercise(f.alex, f.ex))
        assertTrue(f.db.listPrs(f.alex).isEmpty())
        assertNull(f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `deleting every set of an exercise removes its stored record, and undo puts it back for sync`() = runBlocking {
        val f = fixture()
        val first = f.log(f.alex, 15.0, 2)
        val second = f.log(f.alex, 10.0, 5)
        f.log(f.taylor, 20.0, 5)
        val stored = "SELECT COUNT(*) FROM personal_records WHERE user_id = ? AND exercise_id = ?"
        assertEquals(1L, f.db.long(stored, f.alex, f.ex))
        f.db.exec("UPDATE personal_records SET dirty_sync = 0")

        // One set left: the stored row stays as it was (sync merges it with MAX, so it never goes down).
        f.db.deleteHistorySet(first, null)
        assertEquals(15.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE user_id = ?", f.alex))
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM personal_records WHERE user_id = ?", f.alex))
        val undoLast = f.db.deleteHistorySet(second, null).undo!!
        assertEquals(0L, f.db.long(stored, f.alex, f.ex), "no live set left: removed")
        assertEquals(1L, f.db.long(stored, f.taylor, f.ex), "another lifter's record stays")

        // Undo brings the set back and stores its record again, marked for the server.
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(undoLast, null))
        assertEquals(10.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE user_id = ?", f.alex))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM personal_records WHERE user_id = ?", f.alex))
        assertEquals(10.0, f.db.getPrForExercise(f.alex, f.ex)!!.maxWeightLb)

        // A whole workout: every lifter in it.
        f.db.deleteHistoryWorkout(f.old, null)
        assertEquals(0L, f.db.long("SELECT COUNT(*) FROM personal_records"))
        assertNull(f.db.getPrForExercise(f.taylor, f.ex))
        f.db.close()
    }

    @Test
    fun `a seeded record stays when only a 0-rep set of its exercise is deleted`() = runBlocking {
        val f = fixture()
        f.db.exec(
            "INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) " +
                "VALUES ('seed', '${f.alex}', '${f.ex}', 85.0, 65.0, '2026-01-01T00:00:00.000Z', 1)"
        )
        // A 0-rep set never earned a record, so the seeded one has nothing behind it to lose.
        val zero = f.log(f.alex, 50.0, 0)
        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistorySet(zero, null).status)
        assertEquals(65.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE id = 'seed'"))
        f.db.close()
    }

    @Test
    fun `a set whose lifter is only inferred neither removes nor raises a stored record`() = runBlocking {
        val f = fixture()
        f.db.exec(
            "INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) " +
                "VALUES ('seed', '${f.alex}', '${f.ex}', 120.0, 100.0, '2026-01-01T00:00:00.000Z', 1)"
        )
        // A set back-filled (or pulled without a lifter) as the owner's: it may be a partner's.
        val inferred = f.log(f.alex, 50.0, 5)
        f.db.exec("UPDATE set_logs SET user_id_inferred = 1 WHERE id = '$inferred'")
        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistorySet(inferred, null).status)
        assertEquals(1L, f.db.long("SELECT COUNT(*) FROM personal_records WHERE id = 'seed'"), "seeded record kept")
        assertEquals(100.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE id = 'seed'"))

        // A live inferred set heavier than the stored row doesn't raise it when a recorded set changes.
        f.db.exec("UPDATE set_logs SET deleted_at_ms = NULL WHERE id = '$inferred'")
        f.db.exec("UPDATE set_logs SET weight_lb = 150.0 WHERE id = '$inferred'")
        val own = f.log(f.alex, 60.0, 5)
        f.db.exec("UPDATE personal_records SET dirty_sync = 0")
        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistorySet(own, null).status)
        assertEquals(100.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE id = 'seed'"), "not raised")
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM personal_records WHERE id = 'seed'"))
        f.db.close()
    }

    @Test
    fun `a stored record with no sets behind it is still shown`() = runBlocking {
        val f = fixture()
        f.db.exec(
            "INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) " +
                "VALUES ('seed', '${f.alex}', '${f.ex}', 85.0, 65.0, '2026-01-01T00:00:00.000Z', 1)"
        )
        val seeded = f.db.getPrForExercise(f.alex, f.ex)!!
        assertEquals("seed", seeded.id)
        assertEquals(65.0, seeded.maxWeightLb)
        assertEquals("Edit Press", f.db.listPrs(f.alex).single().exercise?.name)

        f.log(f.alex, 50.0, 5)
        val derived = f.db.getPrForExercise(f.alex, f.ex)!!
        assertEquals("seed", derived.id, "keeps the stored id")
        assertEquals(50.0, derived.maxWeightLb, "real sets replace the seeded value")
        f.db.close()
    }

    @Test
    fun `deleting a workout marks it and its sets, and undo clears only its own marks`() = runBlocking {
        val f = fixture()
        val first = f.log(f.alex, 100.0, 5)
        val partnerSet = f.log(f.taylor, 80.0, 5)
        val earlierDeleted = f.log(f.alex, 90.0, 5)
        f.db.deleteHistorySet(earlierDeleted, null)
        f.db.clean()

        val result = f.db.deleteHistoryWorkout(f.old, activeSessionId = null)
        assertEquals(HistoryEditStatus.DONE, result.status)
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.old))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", first))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", f.old))
        assertEquals(0L, f.db.long("SELECT COUNT(*) FROM set_logs WHERE deleted_at_ms IS NULL"))
        assertTrue(f.db.listSessions(f.alex).isEmpty())
        assertTrue(f.db.historyWorkouts(f.alex, 0, Long.MAX_VALUE).isEmpty())
        assertTrue(f.prKinds(f.alex).isEmpty())
        assertTrue(f.prKinds(f.taylor).isEmpty(), "the partner's record goes too")
        assertNull(f.db.getPrForExercise(f.taylor, f.ex))
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.deleteHistoryWorkout(f.old, null).status)
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.editHistorySet(first, 10.0, null, null).status)

        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(result.undo!!, null))
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.old))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", partnerSet))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", earlierDeleted), "deleted before: stays deleted")
        assertEquals(listOf("first" to 100.0), f.prKinds(f.alex))
        assertEquals(listOf("first" to 80.0), f.prKinds(f.taylor))
        assertEquals(900.0, f.db.listSessions(f.alex).single().totalVolume)
        f.db.close()
    }

    @Test
    fun `an exercise whose sets were all deleted can be deleted, while a live set still blocks it`() = runBlocking {
        val f = fixture()
        val gone = f.log(f.alex, 100.0, 5)
        val other = f.db.createSession(f.alex, null).id
        val kept = f.log(f.alex, 90.0, 5, other)
        f.log(f.alex, 80.0, 5, other)
        assertEquals("Cannot delete exercise with 3 logged sets.", f.db.deleteExerciseIfUnused(f.ex).exceptionOrNull()?.message)

        f.db.deleteHistorySet(gone, null)
        f.db.deleteHistorySet(kept, null)
        // The one live set left blocks it, counted alone.
        assertEquals("Cannot delete exercise with 1 logged sets.", f.db.deleteExerciseIfUnused(f.ex).exceptionOrNull()?.message)

        f.db.deleteHistoryWorkout(other, null)
        assertTrue(f.db.deleteExerciseIfUnused(f.ex).isSuccess)
        // Only marked: the deleted sets still point at a stored row, and sync carries the mark.
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM exercises WHERE id = ?", f.ex))
        assertEquals(3L, f.db.long("SELECT COUNT(*) FROM set_logs WHERE exercise_id = ?", f.ex))
        f.db.close()
    }

    @Test
    fun `the workout in progress is refused`() = runBlocking {
        val f = fixture()
        val oldSet = f.log(f.alex, 100.0, 5)
        val active = f.db.createSession(f.alex, null).id
        val set = f.log(f.alex, 120.0, 5, session = active)

        assertEquals(HistoryEditStatus.IN_PROGRESS, f.db.editHistorySet(set, 50.0, null, active).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.db.deleteHistorySet(set, active).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.db.deleteHistoryWorkout(active, active).status)
        assertEquals(120.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", set))
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", active))

        // A change made before the workout became active can't be undone into it either.
        val undo = f.db.deleteHistorySet(oldSet, null).undo!!
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.db.undoHistoryEdit(undo, activeSessionId = f.old))

        // Other workouts can still be changed while one is in progress.
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(undo, active))
        assertEquals(HistoryEditStatus.DONE, f.db.editHistorySet(oldSet, 95.0, null, active).status)
        f.db.close()
    }

    @Test
    fun `the engine refuses its active workout`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        val engine = LocalWorkoutEngine(db)
        val alex = db.createUser("Alex").id
        val ex = db.createExercise("Engine Press", "Chest").id
        val session = engine.createSession(alex) // becomes the active session
        val set = engine.logSet(session.id, alex, ex, 1, weightLb = 100.0, repsCompleted = 5, restSeconds = 0).setLog.id

        assertEquals(HistoryEditStatus.IN_PROGRESS, engine.editHistorySet(set, 90.0, null).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, engine.deleteHistorySet(set).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, engine.deleteHistoryWorkout(session.id).status)

        engine.completeSession(session.id)
        assertEquals(HistoryEditStatus.DONE, engine.deleteHistorySet(set).status)
        db.close()
    }

    @Test
    fun `undo of an edit is refused once the set changed again`() = runBlocking {
        val f = fixture()
        val set = f.log(f.alex, 100.0, 5)
        val first = f.db.editHistorySet(set, 110.0, null, null).undo!!
        f.db.editHistorySet(set, 120.0, null, null)
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.undoHistoryEdit(first, null))
        assertEquals(120.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        f.db.close()
    }

    @Test
    fun `undo of an edit is refused after a later edit back to the same values`() = runBlocking {
        val f = fixture()
        val set = f.log(f.alex, 100.0, 5)
        val first = f.db.editHistorySet(set, 110.0, null, null).undo!!
        f.db.editHistorySet(set, 120.0, null, null)
        f.db.editHistorySet(set, 110.0, null, null)
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.undoHistoryEdit(first, null))
        assertEquals(110.0, f.db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set))
        f.db.close()
    }

    @Test
    fun `workout undo keeps a set deleted earlier even with the same stamp`() = runBlocking {
        val f = fixture()
        val kept = f.log(f.alex, 100.0, 5)
        val deletedFirst = f.log(f.alex, 90.0, 5)
        f.db.deleteHistorySet(deletedFirst, null)
        val undo = f.db.deleteHistoryWorkout(f.old, null).undo as HistoryUndo.WorkoutDelete
        assertEquals(listOf(kept), undo.setLogIds)
        // Both deletes in the same millisecond: the earlier set mark equals the workout's.
        f.db.exec("UPDATE set_logs SET deleted_at_ms = ${undo.deletedAtMs} WHERE id = '$deletedFirst'")

        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(undo, null))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", kept))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", deletedFirst))
        f.db.close()
    }

    @Test
    fun `changes in the same millisecond get distinct stamps`() = runBlocking {
        val f = fixture()
        val set = f.log(f.alex, 100.0, 5)
        val future = System.currentTimeMillis() + 60_000
        f.db.exec("UPDATE set_logs SET updated_at_ms = $future WHERE id = '$set'")
        val delete = f.db.deleteHistorySet(set, null).undo as HistoryUndo.SetDelete
        assertTrue(delete.deletedAtMs > future)
        f.db.undoHistoryEdit(delete, null)
        val again = f.db.deleteHistorySet(set, null).undo as HistoryUndo.SetDelete
        assertTrue(again.deletedAtMs > delete.deletedAtMs)
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.undoHistoryEdit(delete, null), "an old token can't clear a newer mark")
        f.db.close()
    }

    @Test
    fun `the workout revision never moves back, so a stale workout undo is refused`() = runBlocking {
        val f = fixture()
        val a = f.log(f.alex, 100.0, 5)
        val b = f.log(f.alex, 90.0, 5)
        val future = System.currentTimeMillis() + 60_000
        f.db.exec("UPDATE workout_sessions SET updated_at_ms = $future WHERE id = '${f.old}'")
        val delA = f.db.deleteHistorySet(a, null).undo!!
        assertTrue(f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.old)!! >= future)
        f.db.editHistorySet(b, 95.0, null, null)
        val w1 = f.db.deleteHistoryWorkout(f.old, null).undo as HistoryUndo.WorkoutDelete
        f.db.undoHistoryEdit(w1, null)
        f.db.deleteHistorySet(b, null)
        f.db.undoHistoryEdit(delA, null)
        val w2 = f.db.deleteHistoryWorkout(f.old, null).undo as HistoryUndo.WorkoutDelete
        assertTrue(w2.deletedAtMs > w1.deletedAtMs)
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.undoHistoryEdit(w1, null))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.old))
        f.db.close()
    }

    @Test
    fun `a set can't be undeleted inside a deleted workout`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val set = f.log(f.alex, 90.0, 5)
        val delSet = f.db.deleteHistorySet(set, null).undo!!
        val delWorkout = f.db.deleteHistoryWorkout(f.old, null).undo!!
        assertEquals(HistoryEditStatus.NOT_FOUND, f.db.undoHistoryEdit(delSet, null))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", set))
        // After the workout comes back, the set's own undo works.
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(delWorkout, null))
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(delSet, null))
        f.db.close()
    }

    @Test
    fun `a set pulled into a workout deleted here stays hidden`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        f.db.deleteHistoryWorkout(f.old, null)
        // A pull or restore inserts a never-seen set with no mark of its own.
        f.db.exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                "VALUES ('pulled', '${f.old}', '${f.ex}', 2, 120.0, 5, 600.0, '2026-01-01T00:00:00.000Z', 1, '${f.alex}')"
        )
        assertNull(f.db.getSessionWithLogs(f.old))
        assertTrue(f.db.listSessions(f.alex).isEmpty())
        assertNull(f.db.getPrForExercise(f.alex, f.ex))
        assertTrue(f.db.getRecentSetLogsForExercise(f.alex, f.ex).isEmpty())
        f.db.withTx { c -> PrLog.rebuildUnlocked(c, f.alex, f.ex) }
        assertTrue(f.prKinds().isEmpty())
        f.db.close()
    }

    @Test
    fun `the workout in progress is read when the change runs, not when it was asked for`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val active = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val holding = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        // Another database user holds the lock while the workout becomes active (e.g. a routine switch).
        val holder = launch(kotlinx.coroutines.Dispatchers.Default) {
            f.db.withTx { _ -> holding.complete(Unit); runBlocking { release.await() } }
        }
        holding.await()
        // UNDISPATCHED: the change runs here until it suspends waiting for the lock, so an
        // implementation reading the active workout before taking the lock would see null.
        val change = async(kotlinx.coroutines.Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            f.db.deleteHistoryWorkout(f.old, readsActive { active.get() })
        }
        active.set(f.old)
        release.complete(Unit)
        holder.join()
        assertEquals(HistoryEditStatus.IN_PROGRESS, change.await().status)
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.old))
        f.db.close()
    }

    @Test
    fun `undo stamps after the row's current revision, which a pull can advance while keeping the mark`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val set = f.log(f.alex, 90.0, 5)
        val future = System.currentTimeMillis() + 60_000
        val setUndo = f.db.deleteHistorySet(set, null).undo as HistoryUndo.SetDelete
        f.db.exec("UPDATE set_logs SET updated_at_ms = $future WHERE id = '$set'")
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(setUndo, null))
        assertTrue(f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set)!! > future)

        val later = future + 60_000
        val workoutUndo = f.db.deleteHistoryWorkout(f.old, null).undo as HistoryUndo.WorkoutDelete
        f.db.exec("UPDATE workout_sessions SET updated_at_ms = $later WHERE id = '${f.old}'")
        f.db.exec("UPDATE set_logs SET updated_at_ms = ${later + 5} WHERE id = '$set'")
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(workoutUndo, null))
        assertTrue(f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.old)!! > later + 5)
        assertTrue(f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set)!! > later + 5)
        f.db.close()
    }

    @Test
    fun `a set logged into a workout with a deleted set leaves it out of the total`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 50.0, 5)
        val deleted = f.log(f.alex, 50.0, 5)
        f.db.deleteHistorySet(deleted, null)
        val outcome = f.db.insertSetAndEvaluatePr(f.old, f.alex, f.ex, 3, "standard", 0, 50.0, 5, 250.0, null, 50.0)!!
        assertEquals(500.0, outcome.totalVolume)
        assertEquals(500.0, f.db.double("SELECT total_volume FROM workout_sessions WHERE id = ?", f.old))
        f.db.close()
    }

    @Test
    fun `a deleted workout takes no sets and isn't marked finished`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 50.0, 5)
        f.db.deleteHistoryWorkout(f.old, null)
        assertNull(f.db.insertSetAndEvaluatePr(f.old, f.alex, f.ex, 2, "standard", 0, 50.0, 5, 250.0, null, 50.0))
        // Not stamped finished, and reported as missing (#136); the engine still clears it if active.
        assertNull(f.db.markSessionCompleted(f.old))
        assertNull(f.db.long("SELECT completed_at IS NOT NULL FROM workout_sessions WHERE id = ? AND completed_at IS NOT NULL", f.old))
        assertEquals(1L, f.db.long("SELECT COUNT(*) FROM set_logs WHERE session_id = ?", f.old))
        f.db.close()
    }

    @Test
    fun `logging and completing never move the workout revision back`() = runBlocking {
        val f = fixture()
        val future = System.currentTimeMillis() + 60_000
        f.db.exec("UPDATE workout_sessions SET updated_at_ms = $future WHERE id = '${f.old}'")
        f.db.insertSetAndEvaluatePr(f.old, f.alex, f.ex, 1, "standard", 0, 50.0, 5, 250.0, null, 50.0)
        assertEquals(future + 1, f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.old))
        f.db.markSessionCompleted(f.old)
        assertEquals(future + 2, f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.old))
        f.db.close()
    }

    @Test
    fun `derived records keep the stored rule and date the last raise`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5) // 1RM 116.7
        val heavier = f.log(f.alex, 110.0, 1) // heavier, 1RM 110
        val more = f.log(f.alex, 90.0, 12) // lighter, 1RM 126
        f.log(f.alex, 105.0, 1) // raises nothing
        val record = f.db.getPrForExercise(f.alex, f.ex)!!
        assertEquals(110.0, record.maxWeightLb)
        assertEquals(126.0, record.oneRepMaxEst)
        assertEquals(f.db.text("SELECT timestamp FROM set_logs WHERE id = ?", more), record.updatedAt)
        assertTrue(record.updatedAt > f.db.text("SELECT timestamp FROM set_logs WHERE id = ?", heavier))
        // Matches the stored personal_records the same sets produced.
        assertEquals(f.db.double("SELECT max_weight_lb FROM personal_records WHERE user_id = ?", f.alex), record.maxWeightLb)
        f.db.close()
    }

    @Test
    fun `a derived 1RM is dated when its rounded value was first reached`() = runBlocking {
        val f = fixture()
        val first = f.log(f.alex, 101.0, 10) // 1RM 134.67, shows 134.7
        f.log(f.alex, 94.0, 13) // 1RM 134.73, also 134.7: raises nothing the lifter sees
        val record = f.db.getPrForExercise(f.alex, f.ex)!!
        assertEquals(134.7, record.oneRepMaxEst)
        assertEquals(f.db.text("SELECT timestamp FROM set_logs WHERE id = ?", first), record.updatedAt)
        f.db.close()
    }

    @Test
    fun `a derived record is dated by time, not by the text of an offset timestamp`() = runBlocking {
        val f = fixture()
        val first = f.log(f.alex, 100.0, 5)
        val later = f.log(f.alex, 100.0, 5) // ties the record, so it raises nothing
        // A JSON restore stores timestamps as given: the later set sorts first as text.
        f.db.exec("UPDATE set_logs SET timestamp = '2026-12-04T15:05:00.000Z' WHERE id = '$first'")
        f.db.exec("UPDATE set_logs SET timestamp = '2026-12-04T10:40:00-05:00' WHERE id = '$later'")
        assertEquals("2026-12-04T15:05:00.000Z", f.db.getPrForExercise(f.alex, f.ex)!!.updatedAt)
        f.db.close()
    }

    @Test
    fun `records stay newest first when a stored-only record was restored with an offset`() = runBlocking {
        val f = fixture()
        val rowOnly = f.db.createExercise("Row Only", "Back").id
        // A JSON restore stores a record's updated_at as given: 05:40Z, written in +05:00.
        f.db.exec(
            "INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) " +
                "VALUES ('restored', '${f.alex}', '$rowOnly', 85.0, 65.0, '2026-12-04T10:40:00+05:00', 1)"
        )
        val set = f.log(f.alex, 100.0, 5)
        f.db.exec("UPDATE set_logs SET timestamp = '2026-12-04T10:50:00+05:00' WHERE id = '$set'") // 05:50Z
        val prs = f.db.listPrs(f.alex)
        assertEquals(listOf(f.ex, rowOnly), prs.map { it.exerciseId })
        assertEquals("2026-12-04T05:40:00.000Z", prs.last().updatedAt)
        f.db.close()
    }

    @Test
    fun `a derived 1RM rounds a tie like logging does`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.25, 1) // 1002.5 tenths: ties to even
        assertEquals(com.swonal.kiosk.model.Units.estimateEpley1Rm(100.25, 1), f.db.getPrForExercise(f.alex, f.ex)!!.oneRepMaxEst)
        f.db.close()
    }

    @Test
    fun `recent sets for the overload hint skip deleted sets and workouts`() = runBlocking {
        val f = fixture()
        val live = f.log(f.alex, 80.0, 10)
        val deleted = f.log(f.alex, 100.0, 10)
        f.db.deleteHistorySet(deleted, null)
        val other = f.db.createSession(f.alex, null).id
        f.log(f.alex, 105.0, 10, session = other)
        f.db.deleteHistoryWorkout(other, null)
        assertEquals(listOf(live), f.db.getRecentSetLogsForExercise(f.alex, f.ex).map { it.id })
        f.db.close()
    }

    @Test
    fun `a full rebuild and best set per mode skip a deleted set`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val pr = f.log(f.alex, 120.0, 5)
        // Marked directly (as a 14b sync pull would), so only the readers' own filters apply.
        f.db.exec("UPDATE set_logs SET deleted_at_ms = 1 WHERE id = '$pr'")
        f.db.withTx { c -> PrLog.rebuildUnlocked(c) }
        assertEquals(listOf("first" to 100.0), f.prKinds())
        assertEquals(mapOf("standard" to PrRule.Best(100.0, 5)), f.db.bestSetPerMode(f.alex, f.ex))
        // The deleted set no longer blocks a later PR through the current best.
        val later = f.db.insertSetAndEvaluatePr(f.old, f.alex, f.ex, 3, "standard", 0, 110.0, 5, 550.0, null, 110.0)!!
        assertTrue(later.newPr)
        f.db.close()
    }

    @Test
    fun `a full rebuild and best set per mode skip the sets of a deleted workout`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val other = f.db.createSession(f.alex, null).id
        f.log(f.alex, 120.0, 5, session = other)
        // Only the workout is marked: its sets have no mark of their own.
        f.db.exec("UPDATE workout_sessions SET deleted_at_ms = 1 WHERE id = '$other'")
        f.db.withTx { c -> PrLog.rebuildUnlocked(c) }
        assertEquals(listOf("first" to 100.0), f.prKinds())
        f.db.withTx { c -> PrLog.rebuildUnlocked(c, f.alex, f.ex) }
        assertEquals(listOf("first" to 100.0), f.prKinds())
        assertEquals(mapOf("standard" to PrRule.Best(100.0, 5)), f.db.bestSetPerMode(f.alex, f.ex))
        assertEquals(100.0, f.db.getPrForExercise(f.alex, f.ex)!!.maxWeightLb)
        f.db.close()
    }
}
