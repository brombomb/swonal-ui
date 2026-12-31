package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.StoredPrSyncRecord
import com.swonal.kiosk.db.StoredSessionSyncRecord
import com.swonal.kiosk.db.StoredSetLogSyncRecord
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.exportRestoreBundle
import com.swonal.kiosk.db.markPushedClean
import com.swonal.kiosk.db.rateSet
import com.swonal.kiosk.db.saveCheckIn
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.engine.deleteHistorySet
import com.swonal.kiosk.engine.deleteHistoryWorkout
import com.swonal.kiosk.engine.editHistorySet
import com.swonal.kiosk.engine.undoHistoryEdit
import com.swonal.kiosk.model.CheckIn
import com.swonal.kiosk.model.RepRow
import com.swonal.kiosk.model.SetTiming
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// PR 14b: sync of history edits and deletion marks, kiosk side.
class HistoryEditSyncDbTest {

    private class Fixture(val db: SwonalDatabase, val alex: String, val ex: String, val workout: String)

    private fun fixture() = runBlocking {
        val db = SwonalDatabase(":memory:")
        val alex = db.createUser("Alex").id
        val ex = db.createExercise("Sync Press", "Chest").id
        Fixture(db, alex, ex, db.createSession(alex, null).id)
    }

    private fun Fixture.log(weightLb: Double, reps: Int, session: String = workout) = runBlocking {
        Thread.sleep(2) // distinct millisecond timestamps, so replay order matches logging order
        db.insertSetAndEvaluatePr(session, alex, ex, 1, "standard", 0, weightLb, reps, weightLb * reps, null, weightLb)!!.setLog.id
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

    private fun SwonalDatabase.clean() {
        exec("UPDATE set_logs SET dirty_sync = 0")
        exec("UPDATE workout_sessions SET dirty_sync = 0")
    }

    /** The rows as this kiosk would push them (every row, dirty or not). */
    private fun Fixture.records(): Pair<Map<String, StoredSessionSyncRecord>, Map<String, StoredSetLogSyncRecord>> = runBlocking {
        db.exec("UPDATE set_logs SET dirty_sync = 1")
        db.exec("UPDATE workout_sessions SET dirty_sync = 1")
        val push = db.collectSyncPushRequest()
        db.clean()
        push.sessions.associateBy { it.id } to push.setLogs.associateBy { it.id }
    }

    private fun Fixture.pull(
        sessions: List<StoredSessionSyncRecord> = emptyList(),
        sets: List<StoredSetLogSyncRecord> = emptyList(),
        inProgress: Set<String> = emptySet()
    ) = runBlocking {
        db.applyPulledSync(SyncPullResponse(serverTimeMs = 1, sessions = sessions, setLogs = sets)) { inProgress }
    }

    private fun Fixture.weight(set: String) = db.double("SELECT weight_lb FROM set_logs WHERE id = ?", set)
    private fun Fixture.storedVolume() = db.double("SELECT total_volume FROM workout_sessions WHERE id = ?", workout)

    @Test
    fun `push carries each set's and workout's deletion mark with its revision`() = runBlocking {
        val f = fixture()
        val kept = f.log(100.0, 5)
        val gone = f.log(110.0, 5)
        f.db.editHistorySet(kept, 105.0, null, activeSessionId = null)
        f.db.deleteHistorySet(gone, activeSessionId = null)

        val push = f.db.collectSyncPushRequest()
        val sets = push.setLogs.associateBy { it.id }
        assertEquals(105.0, sets.getValue(kept).weightLb)
        assertNull(sets.getValue(kept).deletedAtMs)
        assertEquals(f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", kept), sets.getValue(kept).revisionMs)
        assertEquals(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", gone), sets.getValue(gone).deletedAtMs)
        assertEquals(sets.getValue(gone).updatedAtMs, sets.getValue(gone).revisionMs)
        val session = push.sessions.single()
        assertEquals(session.updatedAtMs, session.revisionMs)
        assertNull(session.deletedAtMs)

        f.db.deleteHistoryWorkout(f.workout, activeSessionId = null)
        assertNotNull(f.db.collectSyncPushRequest().sessions.single().deletedAtMs)
        f.db.close()
    }

    @Test
    fun `a newer pulled edit applies, rebuilds the pr log and the workout total, and an older one doesn't`() = runBlocking {
        val f = fixture()
        val first = f.log(100.0, 5)
        val pr = f.log(120.0, 5)
        val (_, sets) = f.records()
        val rec = sets.getValue(pr)
        assertEquals(PrRule.Best(120.0, 5), f.db.currentPrBest(f.alex, f.ex))

        // Another kiosk lowered the PR set below the first one.
        f.pull(sets = listOf(rec.copy(weightLb = 90.0, volumeLb = 450.0, revisionMs = rec.updatedAtMs + 1_000)))
        assertEquals(90.0, f.weight(pr))
        assertEquals(rec.updatedAtMs + 1_000, f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", pr))
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", pr))
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        assertEquals(950.0, f.storedVolume())

        // Older and equal revisions are ignored.
        f.pull(sets = listOf(rec.copy(weightLb = 150.0, volumeLb = 750.0, revisionMs = rec.updatedAtMs + 500)))
        f.pull(sets = listOf(rec.copy(weightLb = 150.0, volumeLb = 750.0, revisionMs = rec.updatedAtMs + 1_000)))
        assertEquals(90.0, f.weight(pr))
        assertEquals(100.0, f.weight(first))
        f.db.close()
    }

    @Test
    fun `a pulled set's timing fills one stored without, and never replaces one`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val rec = f.records().second.getValue(set)
        fun work() = f.db.double("SELECT json_extract(timing_json, '$.workSec') FROM set_logs WHERE id = ?", set)
        f.pull(sets = listOf(rec.copy(timingJson = """{"workSec":32.0}""")))
        assertEquals(32.0, work())
        f.pull(sets = listOf(rec.copy(timingJson = """{"workSec":20.0}""")))
        f.pull(sets = listOf(rec.copy(timingJson = null)))
        assertEquals(32.0, work())
        f.db.close()
    }

    @Test
    fun `a set rated after it was synced goes out again without becoming an edit, also when rated during the push`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        fun revision() = f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set)
        fun dirty() = f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", set)
        val logged = revision()
        val push = f.db.collectSyncPushRequest()
        assertTrue(f.db.rateSet(set, 8.0))
        f.db.markPushedClean(push)
        assertEquals(1L, dirty())
        val again = f.db.collectSyncPushRequest()
        assertEquals(8.0, again.setLogs.single().rpe)
        f.db.markPushedClean(again)
        assertEquals(0L, dirty())
        assertEquals(logged, revision())
        // The first answer stays
        assertEquals(false, f.db.rateSet(set, 6.0))
        f.pull(sets = listOf(again.setLogs.single().copy(rpe = 6.0)))
        assertEquals(8.0, f.db.double("SELECT rpe FROM set_logs WHERE id = ?", set))
    }

    @Test
    fun `reps, a rating and the check-in travel with a push, and a pull fills them in`() = runBlocking {
        val f = fixture()
        val rows = listOf(RepRow(1, 0.0, 1.2, 1.5, null, 0.3, 40.0, 60.0, 58.0, 90.0, 88.0))
        val set = f.db.insertSetAndEvaluatePr(f.workout, f.alex, f.ex, 1, "standard", 0, 40.0, 1, 40.0, null, 41.0, timing = SetTiming(workSec = 3.0, reps = rows, trace = "[1,0,1,2,12,30,29]"))!!.setLog.id
        f.db.saveCheckIn(f.workout, CheckIn(sleep = "good"))
        f.db.saveCheckIn(f.workout, CheckIn(sleep = "good", soreness = "some", back = "tight"))
        val push = f.db.collectSyncPushRequest()
        assertEquals(rows, RepRow.parse(push.setLogs.single().repsJson))
        assertEquals("[1,0,1,2,12,30,29]", push.setLogs.single().traceJson)
        assertEquals(CheckIn("good", "some", "tight"), CheckIn.parse(push.sessions.single().checkInJson))
        f.db.exec("UPDATE set_logs SET reps_json = NULL")
        f.db.exec("UPDATE workout_sessions SET check_in_json = '{\"sleep\":\"bad\"}'")
        f.pull(push.sessions, listOf(push.setLogs.single().copy(rpe = 9.0)))
        val (sessions, sets) = f.records()
        assertEquals(rows, RepRow.parse(sets.getValue(set).repsJson))
        assertEquals(9.0, sets.getValue(set).rpe)
        assertEquals(CheckIn("bad", "some", "tight"), CheckIn.parse(sessions.getValue(f.workout).checkInJson))
        // Not sent while the workout is only prepared
        f.db.exec("UPDATE workout_sessions SET prepared = 1, dirty_sync = 0, check_in_json = NULL")
        f.db.saveCheckIn(f.workout, CheckIn(sleep = "ok"))
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", f.workout))
    }

    @Test
    fun `a row from an older server (no revision) never changes an edit or a mark`() = runBlocking {
        val f = fixture()
        val edited = f.log(100.0, 5)
        val deleted = f.log(120.0, 5)
        val (sessions, original) = f.records()
        f.db.editHistorySet(edited, 110.0, null, activeSessionId = null)
        f.db.deleteHistorySet(deleted, activeSessionId = null)
        f.db.clean()

        // An older server echoes the original rows (no marks, no revision) with a later stamp and a
        // MAX-merged total that still counts the deleted set.
        val stamp = System.currentTimeMillis() + 60_000
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(totalVolume = 1100.0, updatedAtMs = stamp, revisionMs = null)),
            sets = original.values.map { it.copy(updatedAtMs = stamp, revisionMs = null, deletedAtMs = null) }
        )
        assertEquals(110.0, f.weight(edited))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", deleted))
        assertEquals(550.0, f.storedVolume())
        assertEquals(PrRule.Best(110.0, 5), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `a pulled workout deletion hides it and drops its records, and a newer undo brings it back`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val (sessions, sets) = f.records()
        val del = System.currentTimeMillis() + 10_000
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = del, revisionMs = del)),
            sets = listOf(sets.getValue(set).copy(deletedAtMs = del, revisionMs = del))
        )
        assertEquals(del, f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertTrue(f.db.listSessions(f.alex).isEmpty())
        assertNull(f.db.currentPrBest(f.alex, f.ex))
        assertNull(f.db.getPrForExercise(f.alex, f.ex))
        assertEquals(0.0, f.storedVolume())

        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = null, revisionMs = del + 1)),
            sets = listOf(sets.getValue(set).copy(deletedAtMs = null, revisionMs = del + 1))
        )
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        assertEquals(500.0, f.storedVolume())
        f.db.close()
    }

    @Test
    fun `a pulled deletion removes the stored record of an exercise left with no live set, and a pulled one for it isn't kept`() = runBlocking {
        val f = fixture()
        val set = f.log(15.0, 2)
        val (sessions, sets) = f.records()
        val prRow = "SELECT COUNT(*) FROM personal_records WHERE user_id = ? AND exercise_id = ?"
        assertEquals(1L, f.db.long(prRow, f.alex, f.ex))
        val del = System.currentTimeMillis() + 10_000
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = del, revisionMs = del)),
            sets = listOf(sets.getValue(set).copy(deletedAtMs = del, revisionMs = del))
        )
        assertEquals(0L, f.db.long(prRow, f.alex, f.ex))

        // A server that kept the row (an older one) hands it back: it isn't stored again, so it never
        // travels back to a server that removed it.
        val stale = StoredPrSyncRecord("stale", f.alex, f.ex, oneRepMaxEst = 16.0, maxWeightLb = 15.0, updatedAtMs = del)
        runBlocking { f.db.applyPulledSync(SyncPullResponse(serverTimeMs = 2, personalRecords = listOf(stale))) }
        assertEquals(0L, f.db.long(prRow, f.alex, f.ex))
        assertTrue(f.db.collectSyncPushRequest().personalRecords.isEmpty())

        // A record for an exercise with no sets here (seeded, or its sets never came) is kept.
        val other = f.db.createExercise("Sync Fly", "Chest").id
        runBlocking { f.db.applyPulledSync(SyncPullResponse(serverTimeMs = 3, personalRecords = listOf(stale.copy(id = "fly", exerciseId = other)))) }
        assertEquals(1L, f.db.long(prRow, f.alex, other))
        f.db.close()
    }

    @Test
    fun `a workout mark alone (sets arriving later) still rebuilds the records`() = runBlocking {
        val f = fixture()
        f.log(100.0, 5)
        val (sessions, _) = f.records()
        val del = System.currentTimeMillis() + 10_000
        f.pull(sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = del, revisionMs = del)))
        assertNull(f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `a never-seen set or workout pulled with a mark is stored deleted`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val (sessions, sets) = f.records()
        val del = System.currentTimeMillis()
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(id = "pulled-workout", deletedAtMs = del, revisionMs = del)),
            sets = listOf(
                sets.getValue(set).copy(id = "pulled-set", sessionId = "pulled-workout", weightLb = 150.0, deletedAtMs = del, revisionMs = del)
            )
        )
        assertEquals(del, f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = 'pulled-workout'"))
        assertEquals(del, f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = 'pulled-set'"))
        assertEquals(del, f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = 'pulled-set'"))
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `a pull never edits or deletes the workout in progress, and sends it back out`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val (sessions, sets) = f.records()
        val del = System.currentTimeMillis() + 10_000
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = del, revisionMs = del)),
            sets = listOf(sets.getValue(set).copy(weightLb = 50.0, volumeLb = 250.0, deletedAtMs = del, revisionMs = del)),
            inProgress = setOf(f.workout)
        )
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", set))
        assertEquals(100.0, f.weight(set))
        // Re-stamped newer and dirty, so the server and other kiosks take the live rows back.
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", set))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", f.workout))
        val push = f.db.collectSyncPushRequest()
        assertTrue(push.setLogs.single().revisionMs!! > del)
        assertNull(push.setLogs.single().deletedAtMs)
        assertTrue(push.sessions.single().revisionMs!! > del)
        f.db.close()
    }

    @Test
    fun `a workout being finished is held from pulls like the active one, and released after`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val engine = com.swonal.kiosk.engine.LocalWorkoutEngine(f.db)
        engine.setActiveSession(f.workout)
        // The finish flow: hold, stop calling it active, (a pull lands here), complete, release.
        engine.holdSession(f.workout)
        engine.clearActiveSessionIf(f.workout)
        assertEquals(setOf(f.workout), engine.inProgressSessionIds())
        val (_, sets) = f.records()
        val edit = System.currentTimeMillis() + 10_000
        val pulledEdit = sets.getValue(set).copy(weightLb = 50.0, volumeLb = 250.0, revisionMs = edit)
        f.db.applyPulledSync(SyncPullResponse(serverTimeMs = 1, setLogs = listOf(pulledEdit))) { engine.inProgressSessionIds() }
        assertEquals(100.0, f.weight(set), "a held workout's set is never overwritten")
        assertTrue(f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set)!! > edit)
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", set))
        engine.completeSession(f.workout, keepLive = true)
        engine.releaseSession(f.workout)
        assertEquals(emptySet<String>(), engine.inProgressSessionIds())

        // Released (and neither active nor held): a newer edit applies again.
        val later = f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set)!! + 1_000
        f.db.applyPulledSync(SyncPullResponse(serverTimeMs = 1, setLogs = listOf(pulledEdit.copy(revisionMs = later)))) {
            engine.inProgressSessionIds()
        }
        assertEquals(50.0, f.weight(set))
        f.db.close()
    }

    @Test
    fun `history can't delete or edit a workout while it is being finished`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val engine = com.swonal.kiosk.engine.LocalWorkoutEngine(f.db)
        engine.setActiveSession(f.workout)
        // The finish flow: hold, stop calling it active, (History acts here), complete, release.
        engine.holdSession(f.workout)
        engine.clearActiveSessionIf(f.workout)
        assertEquals(HistoryEditStatus.IN_PROGRESS, engine.deleteHistoryWorkout(f.workout).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, engine.deleteHistorySet(set).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, engine.editHistorySet(set, 90.0, null).status)
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertNotNull(engine.completeSession(f.workout, keepLive = true))
        engine.releaseSession(f.workout)

        // Finished: History can delete it now, and the delete sticks.
        val deleted = engine.deleteHistoryWorkout(f.workout)
        assertEquals(HistoryEditStatus.DONE, deleted.status)
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertEquals(HistoryEditStatus.DONE, engine.undoHistoryEdit(deleted.undo!!))
        f.db.close()
    }

    @Test
    fun `at the year-9999 ceiling an equal pulled revision applies, below it it doesn't`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val ceiling = HistoryEditSync.MAX_HISTORY_MS
        val (sessions, sets) = f.records()
        // This kiosk holds a saturated deletion (its own repair would stamp past the ceiling).
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = ceiling, revisionMs = ceiling)),
            sets = listOf(sets.getValue(set).copy(deletedAtMs = ceiling, revisionMs = ceiling))
        )
        f.db.exec("UPDATE set_logs SET updated_at_ms = ${ceiling + 1} WHERE id = '$set'")
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        // Another kiosk's repair arrives saturated to the ceiling: equal, and it wins.
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = null, revisionMs = ceiling)),
            sets = listOf(sets.getValue(set).copy(weightLb = 90.0, volumeLb = 450.0, deletedAtMs = null, revisionMs = ceiling))
        )
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", set))
        assertEquals(90.0, f.weight(set))
        assertEquals(ceiling + 1, f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set), "never moves back")

        // Below the ceiling an equal revision changes nothing.
        val other = f.log(120.0, 5)
        val stamp = f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", other)!!
        val (_, sets2) = f.records()
        f.pull(sets = listOf(sets2.getValue(other).copy(weightLb = 10.0, volumeLb = 50.0, revisionMs = stamp)))
        assertEquals(120.0, f.weight(other))
        f.db.close()
    }

    @Test
    fun `a pulled edit under another workout id is ignored`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val (_, sets) = f.records()
        f.pull(sets = listOf(sets.getValue(set).copy(sessionId = "elsewhere", weightLb = 10.0, revisionMs = Long.MAX_VALUE / 2)))
        assertEquals(100.0, f.weight(set))
        f.db.close()
    }

    @Test
    fun `a set edited seconds after it was logged is re-sent too, an unedited one isn't`() = runBlocking {
        val f = fixture()
        val untouched = f.log(100.0, 5)
        val edited = f.log(110.0, 5)
        f.db.editHistorySet(edited, 115.0, null, activeSessionId = null) // right after logging
        f.db.clean()
        assertEquals(1, f.db.noteServerHistoryEditSync(supported = true))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", edited))
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", untouched))
        f.db.close()
    }

    @Test
    fun `the first edit-aware server answer re-sends deleted and edited rows once`() = runBlocking {
        val f = fixture()
        val untouched = f.log(100.0, 5)
        val edited = f.log(110.0, 5)
        val deleted = f.log(120.0, 5)
        // Edits made long after the sets were logged (an older server dropped them).
        f.db.exec("UPDATE set_logs SET timestamp = '2026-01-01T00:00:00.000Z'")
        f.db.editHistorySet(edited, 115.0, null, activeSessionId = null)
        f.db.deleteHistorySet(deleted, activeSessionId = null)
        val other = f.db.createSession(f.alex, null).id
        f.log(90.0, 5, session = other)
        f.db.deleteHistoryWorkout(other, activeSessionId = null)
        f.db.exec("UPDATE set_logs SET updated_at_ms = 1767225600000 WHERE id = '$untouched'") // = its own time
        f.db.clean()

        assertEquals(0, f.db.noteServerHistoryEditSync(supported = false))
        assertEquals(0L, f.db.long("SELECT COUNT(*) FROM set_logs WHERE dirty_sync = 1"))

        // edited + deleted + the deleted workout's set, and the deleted workout.
        assertEquals(4, f.db.noteServerHistoryEditSync(supported = true))
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", untouched))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", edited))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM set_logs WHERE id = ?", deleted))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", other))
        assertEquals(0L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", f.workout))

        f.db.clean()
        assertEquals(0, f.db.noteServerHistoryEditSync(supported = true), "only once")
        // Back on an older server, then an edit-aware one again: re-sent again.
        assertEquals(0, f.db.noteServerHistoryEditSync(supported = false))
        assertEquals(4, f.db.noteServerHistoryEditSync(supported = true))
        f.db.close()
    }

    /** [rec] as JSON with a new revision and no deletedAtMs field, decoded the way a restore or pull is. */
    private fun <T> withoutMark(serializer: KSerializer<T>, rec: T, revisionMs: Long): T {
        val obj = SwonalJson.encodeToJsonElement(serializer, rec).jsonObject
        assertTrue("deletedAtMs" in obj) // the kiosk's own push/export always writes the field
        val stripped = JsonObject(obj - "deletedAtMs" + ("revisionMs" to JsonPrimitive(revisionMs)))
        return SwonalJson.decodeFromString(serializer, stripped.toString())
    }

    @Test
    fun `a newer row that omits deletedAtMs keeps the local mark, and an explicit null clears it`() = runBlocking {
        val f = fixture()
        val kept = f.log(100.0, 5)
        val gone = f.log(120.0, 5)
        f.db.deleteHistorySet(gone, activeSessionId = null)
        f.db.deleteHistoryWorkout(f.workout, activeSessionId = null)
        val (sessions, sets) = f.records()
        val sessionMark = f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout)
        val setMark = f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", gone)
        assertNotNull(sessionMark)
        assertNotNull(setMark)
        val rev = System.currentTimeMillis() + 10_000

        val session = withoutMark(StoredSessionSyncRecord.serializer(), sessions.getValue(f.workout), rev)
        val set = withoutMark(StoredSetLogSyncRecord.serializer(), sets.getValue(gone).copy(weightLb = 125.0, volumeLb = 625.0), rev)
        f.pull(sessions = listOf(session), sets = listOf(set))
        assertEquals(sessionMark, f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertEquals(setMark, f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", gone))
        // The rest of the newer row still applies.
        assertEquals(125.0, f.weight(gone))
        assertEquals(rev, f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", gone))
        assertTrue(f.db.listSessions(f.alex).isEmpty())

        // A never-seen row without the field is stored live.
        val fresh = withoutMark(StoredSetLogSyncRecord.serializer(), sets.getValue(kept).copy(id = "pulled-set"), rev)
        f.pull(sets = listOf(fresh))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = 'pulled-set'"))

        // An explicit null is still an Undo.
        f.pull(
            sessions = listOf(SwonalJson.decodeFromString(StoredSessionSyncRecord.serializer(),
                """{"id":"${f.workout}","userId":"${f.alex}","deletedAtMs":null,"revisionMs":${rev + 1}}""")),
            sets = listOf(sets.getValue(gone).copy(weightLb = 125.0, volumeLb = 625.0, deletedAtMs = null, revisionMs = rev + 1))
        )
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", gone))
        f.db.close()
    }

    @Test
    fun `the restore bundle carries marks and revisions`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        f.db.deleteHistoryWorkout(f.workout, activeSessionId = null)
        val bundle = f.db.exportRestoreBundle()
        assertNotNull(bundle.sessions.single { it.id == f.workout }.deletedAtMs)
        val rec = bundle.setLogs.single { it.id == set }
        assertNotNull(rec.deletedAtMs)
        assertEquals(rec.updatedAtMs, rec.revisionMs)
        f.db.close()
    }

    @Test
    fun `an undo after a pull advanced the row's revision is stamped after it`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val other = f.log(110.0, 5)
        val setUndo = f.db.deleteHistorySet(set, activeSessionId = null).undo!!
        // A pull of the same values from a peer with a later revision keeps the mark, advances the stamp.
        val (_, sets) = f.records()
        val ahead = System.currentTimeMillis() + 3_600_000
        f.pull(sets = listOf(sets.getValue(set).copy(revisionMs = ahead)))
        assertEquals(ahead, f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set))
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(setUndo, activeSessionId = null))
        assertTrue(f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", set)!! > ahead)

        val workoutUndo = f.db.deleteHistoryWorkout(f.workout, activeSessionId = null).undo!!
        val (sessions, _) = f.records()
        val later = ahead + 3_600_000
        f.pull(sessions = listOf(sessions.getValue(f.workout).copy(revisionMs = later)))
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(workoutUndo, activeSessionId = null))
        assertTrue(f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.workout)!! > later)
        assertTrue(f.db.long("SELECT updated_at_ms FROM set_logs WHERE id = ?", other)!! > later)
        f.db.close()
    }

    @Test
    fun `a workout made active again after a pull deleted it is brought back, its own set deletions kept`() = runBlocking {
        val f = fixture()
        val set = f.log(100.0, 5)
        val deletedAlone = f.log(120.0, 5)
        f.db.deleteHistorySet(deletedAlone, activeSessionId = null)
        val (sessions, sets) = f.records()
        val del = System.currentTimeMillis() + 10_000
        // The pull saw another workout active (a routine switch in flight) and applied the deletion.
        f.pull(
            sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = del, revisionMs = del)),
            sets = listOf(sets.getValue(set).copy(deletedAtMs = del, revisionMs = del)),
            inProgress = setOf("the-new-routine")
        )
        assertNull(f.db.currentPrBest(f.alex, f.ex))
        val prRow = "SELECT COUNT(*) FROM personal_records WHERE user_id = ? AND exercise_id = ?"
        assertEquals(0L, f.db.long(prRow, f.alex, f.ex), "the pulled deletion removed the stored record")

        assertTrue(f.db.keepWorkoutLive(f.workout))
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", set))
        assertNotNull(f.db.long("SELECT deleted_at_ms FROM set_logs WHERE id = ?", deletedAlone))
        assertTrue(f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.workout)!! > del)
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM workout_sessions WHERE id = ?", f.workout))
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        // Its stored record is back too (from the live set, not the deleted 120), marked for the server.
        assertEquals(100.0, f.db.double("SELECT max_weight_lb FROM personal_records WHERE user_id = ?", f.alex))
        assertEquals(1L, f.db.long("SELECT dirty_sync FROM personal_records WHERE user_id = ?", f.alex))
        assertEquals(500.0, f.storedVolume())
        assertEquals(false, f.db.keepWorkoutLive(f.workout), "already live")
        f.db.close()
    }

    @Test
    fun `a deleted workout takes no sets and can't be completed`() = runBlocking {
        val f = fixture()
        f.log(100.0, 5)
        f.db.deleteHistoryWorkout(f.workout, activeSessionId = null)
        assertNull(f.db.insertSetAndEvaluatePr(f.workout, f.alex, f.ex, 2, "standard", 0, 50.0, 5, 250.0, null, 50.0))
        assertNull(f.db.markSessionCompleted(f.workout))
        assertNull(f.db.long("SELECT completed_at FROM workout_sessions WHERE id = ?", f.workout))
        f.db.close()
    }

    @Test
    fun `logging a set totals only live sets and never moves the workout revision back`() = runBlocking {
        val f = fixture()
        f.log(100.0, 5)
        val gone = f.log(200.0, 5)
        f.db.deleteHistorySet(gone, activeSessionId = null)
        // A refused pulled deletion of the workout in progress left a stamp ahead of this clock.
        val (sessions, _) = f.records()
        val ahead = System.currentTimeMillis() + 3_600_000
        f.pull(sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = ahead, revisionMs = ahead)), inProgress = setOf(f.workout))
        val restamped = f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.workout)!!
        assertTrue(restamped > ahead)

        f.log(50.0, 4)
        assertEquals(700.0, f.storedVolume())
        val afterLog = f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.workout)!!
        assertTrue(afterLog > restamped)
        assertNotNull(f.db.markSessionCompleted(f.workout))
        assertTrue(f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.workout)!! > afterLog)
        f.db.close()
    }

    @Test
    fun `finishing the workout in progress brings it back if a pull deleted it after it stopped being active`() = runBlocking {
        val f = fixture()
        f.log(100.0, 5)
        val (sessions, _) = f.records()
        val del = System.currentTimeMillis() + 10_000
        // The finish flow cleared the active workout first; a pull then saw no workout in progress.
        f.pull(sessions = listOf(sessions.getValue(f.workout).copy(deletedAtMs = del, revisionMs = del)))
        assertNull(f.db.markSessionCompleted(f.workout), "a plain completion refuses a deleted workout")

        val done = f.db.markSessionCompleted(f.workout, keepLive = true)
        assertNotNull(done)
        assertNull(f.db.long("SELECT deleted_at_ms FROM workout_sessions WHERE id = ?", f.workout))
        assertEquals(1L, f.db.long("SELECT completed_at IS NOT NULL FROM workout_sessions WHERE id = ?", f.workout), "completed")
        assertTrue(f.db.long("SELECT updated_at_ms FROM workout_sessions WHERE id = ?", f.workout)!! > del)
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }
}
