package com.swonal.kiosk.db.history

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.StoredSetLogSyncRecord
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.SyncPullResponse
import com.swonal.kiosk.db.applyPulledSync
import com.swonal.kiosk.db.markPushedClean
import com.swonal.kiosk.db.collectSyncPushRequest
import com.swonal.kiosk.db.useStmt
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class PrLogDbTest {

    @TempDir
    lateinit var tempDir: Path

    private class Fixture(val db: SwonalDatabase, val alex: String, val taylor: String, val ex: String, val session: String)

    /** Each logged set is stamped one second after the last, so replay order is logging order. */
    private fun SwonalDatabase.tickingClock(): SwonalDatabase = apply {
        var nowMs = START_MS
        setLogClockMs = { nowMs += 1_000L; nowMs }
    }

    private fun fixture(db: SwonalDatabase = SwonalDatabase(":memory:").tickingClock()) = runBlocking {
        val alex = db.createUser("Alex").id
        val taylor = db.createUser("Taylor").id
        val ex = db.createExercise("PR Log Press", "Chest").id
        Fixture(db, alex, taylor, ex, db.createSession(alex, null).id)
    }

    private fun Fixture.log(lifter: String, weightLb: Double, reps: Int, mode: String = "standard") = runBlocking {
        db.insertSetAndEvaluatePr(session, lifter, ex, 1, mode, 0, weightLb, reps, weightLb * reps, null, weightLb)!!
    }

    private fun SwonalDatabase.exec(sql: String) = runBlocking { withDb { it.execSQL(sql) } }

    /** (set id, kind, weight, reps, prev weight, prev reps, mode) of every event, comparable across rebuilds. */
    private fun SwonalDatabase.events(): List<List<Any?>> = runBlocking {
        withDb { c ->
            c.prepare(
                "SELECT set_log_id, user_id, exercise_id, kind, weight_lb, reps, prev_weight_lb, prev_reps, mode FROM pr_events ORDER BY achieved_at_ms, set_log_id"
            ).useStmt { s ->
                val out = mutableListOf<List<Any?>>()
                while (s.step()) out += (0 until 9).map { i -> if (s.isNull(i)) null else s.getText(i) }
                out
            }
        }
    }

    private fun SwonalDatabase.rebuild(userId: String? = null, exerciseId: String? = null) =
        runBlocking { withTx { c -> PrLog.rebuildUnlocked(c, userId, exerciseId) } }

    @Test
    fun `live logging writes firsts and prs with the previous best`() = runBlocking {
        val f = fixture()
        val first = f.log(f.alex, 100.0, 5)
        assertTrue(first.firstTime)
        assertFalse(first.newPr)

        assertFalse(f.log(f.alex, 100.0, 5).newPr, "a tie is not a pr")
        assertFalse(f.log(f.alex, 90.0, 12).newPr, "lighter is not a pr")
        val more = f.log(f.alex, 100.0, 6)
        assertTrue(more.newPr)
        assertFalse(more.firstTime)
        assertEquals(PrRule.Best(100.0, 5), more.previousBest)

        val events = f.db.prEventsForSession(f.session)
        assertEquals(listOf(PrLog.KIND_FIRST, PrLog.KIND_PR), events.map { it.kind })
        assertNull(events[0].prevWeightLb)
        assertEquals(5, events[1].prevReps)
        assertEquals(PrRule.Best(100.0, 6), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `events in the same millisecond list in replay order`() = runBlocking {
        val f = fixture()
        val ts = com.swonal.kiosk.util.IsoTime.formatUtc(1_000L)
        fun set(id: String, weightLb: Double) = StoredSetLogSyncRecord(
            id = id, sessionId = f.session, exerciseId = f.ex, weightLb = weightLb, repsCompleted = 5,
            volumeLb = weightLb * 5, timestamp = ts, updatedAtMs = 1, userId = f.alex
        )
        f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(set("set-a", 40.0), set("set-b", 50.0))))
        // Event ids are random: make the pr's sort before the first's, so only set_log_id orders them.
        f.db.exec("UPDATE pr_events SET id = 'z' WHERE set_log_id = 'set-a'")
        f.db.exec("UPDATE pr_events SET id = '0' WHERE set_log_id = 'set-b'")
        val expected = listOf("set-a" to PrLog.KIND_FIRST, "set-b" to PrLog.KIND_PR)
        assertEquals(expected, f.db.prEventsForSession(f.session).map { it.setLogId to it.kind })
        assertEquals(expected, f.db.prEventsForLifter(f.alex, 0L, Long.MAX_VALUE, includeFirsts = true).map { it.setLogId to it.kind })
        f.db.close()
    }

    @Test
    fun `replay orders restored sets by time, not by the text of their timestamps`() = runBlocking {
        val f = fixture()
        fun set(id: String, weightLb: Double, ts: String) = StoredSetLogSyncRecord(
            id = id, sessionId = f.session, exerciseId = f.ex, weightLb = weightLb, repsCompleted = 5,
            volumeLb = weightLb * 5, timestamp = ts, updatedAtMs = 1, userId = f.alex
        )
        // A JSON restore stores timestamps as given. As text, each later set sorts first:
        // "...00.500Z" < "...00Z", and "10:40:00-05:00" (15:40Z) < "15:05:00.000Z".
        f.db.applyPulledSync(
            SyncPullResponse(
                setLogs = listOf(
                    set("set-a", 100.0, "2026-01-01T00:00:00Z"),
                    set("set-b", 110.0, "2026-01-01T00:00:00.500Z"),
                    set("set-c", 120.0, "2026-12-04T15:05:00.000Z"),
                    set("set-d", 130.0, "2026-12-04T10:40:00-05:00")
                )
            ),
            rebuildWholePrLog = true
        )
        val expected = listOf(
            "set-a" to PrLog.KIND_FIRST, "set-b" to PrLog.KIND_PR, "set-c" to PrLog.KIND_PR, "set-d" to PrLog.KIND_PR
        )
        assertEquals(expected, f.db.events().map { it[0] to it[3] })
        assertEquals(PrRule.Best(130.0, 5), f.db.currentPrBest(f.alex, f.ex))
        // A live set dated between them (as text, after all of them) still replays the pair.
        val ts = "2026-12-04T15:20:00.000Z"
        val outcome = f.db.withTx { c ->
            c.execSQL(
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                    "VALUES ('set-e', '${f.session}', '${f.ex}', 5, 125.0, 5, 625.0, '$ts', 1, '${f.alex}')"
            )
            PrLog.recordUnlocked(c, PrLog.LoggedSet("set-e", f.session, f.alex, f.ex, "standard", 0, 125.0, 5, ts))
        }
        assertEquals(PrLog.KIND_PR, outcome.kind)
        assertEquals(PrRule.Best(120.0, 5), outcome.previous)
        val live = f.db.events()
        f.db.rebuild()
        assertEquals(live, f.db.events())
        f.db.close()
    }

    @Test
    fun `a live set in the same millisecond with a lower id gives the rebuild's result`() = runBlocking {
        val f = fixture()
        val ts = com.swonal.kiosk.util.IsoTime.formatUtc(1_000L)
        // Logged first: 50 x 5, id "set-z".
        f.db.applyPulledSync(
            SyncPullResponse(
                setLogs = listOf(
                    StoredSetLogSyncRecord(
                        id = "set-z", sessionId = f.session, exerciseId = f.ex, weightLb = 50.0, repsCompleted = 5,
                        volumeLb = 250.0, timestamp = ts, updatedAtMs = 1, userId = f.alex
                    )
                )
            )
        )
        // Logged second, same millisecond, lower id: replay puts it first, so it is the "first"
        // and the 50 lb set becomes a pr over it, live as after a rebuild.
        val outcome = f.db.withTx { c ->
            c.execSQL(
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms, user_id) " +
                    "VALUES ('set-a', '${f.session}', '${f.ex}', 2, 40.0, 5, 200.0, '$ts', 1, '${f.alex}')"
            )
            PrLog.recordUnlocked(c, PrLog.LoggedSet("set-a", f.session, f.alex, f.ex, "standard", 0, 40.0, 5, ts))
        }
        assertEquals(PrLog.KIND_FIRST, outcome.kind)
        val live = f.db.events()
        assertEquals(listOf("set-a" to PrLog.KIND_FIRST, "set-z" to PrLog.KIND_PR), live.map { it[0] to it[3] })
        f.db.rebuild()
        assertEquals(live, f.db.events())
        f.db.close()
    }

    @Test
    fun `each lifter has their own record in a partner workout`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        val partner = f.log(f.taylor, 60.0, 5)
        assertTrue(partner.firstTime, "a partner's first set is their first, not a pr against the starter")
        assertTrue(f.log(f.taylor, 65.0, 5).newPr)
        assertEquals(PrRule.Best(100.0, 5), f.db.currentPrBest(f.alex, f.ex))
        assertEquals(PrRule.Best(65.0, 5), f.db.currentPrBest(f.taylor, f.ex))
        f.db.close()
    }

    @Test
    fun `any mode counts with its base weight and is stored on the event`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        assertTrue(f.log(f.alex, 105.0, 3, mode = "eccentric").newPr)
        assertFalse(f.log(f.alex, 100.0, 8, mode = "chains").newPr)
        val pr = f.db.prEventsForLifter(f.alex, 0L, Long.MAX_VALUE)
        assertEquals(listOf("eccentric"), pr.map { it.mode })
        assertEquals(2, f.db.prEventsForLifter(f.alex, 0L, Long.MAX_VALUE, includeFirsts = true).size)
        assertEquals(
            mapOf("eccentric" to PrRule.Best(105.0, 3), "standard" to PrRule.Best(100.0, 5), "chains" to PrRule.Best(100.0, 8)),
            f.db.bestSetPerMode(f.alex, f.ex)
        )
        f.db.close()
    }

    @Test
    fun `bodyweight sets record most reps`() = runBlocking {
        val f = fixture()
        assertTrue(f.log(f.alex, 0.0, 10).firstTime)
        assertFalse(f.log(f.alex, 0.0, 9).newPr)
        assertTrue(f.log(f.alex, 0.0, 11).newPr)
        f.db.close()
    }

    @Test
    fun `a bodyweight exercise compares reps whatever weight its sets carry`() = runBlocking {
        val f = fixture()
        val pullUps = f.db.createExercise("PR Log Pull-Up", "Back", accessory = "BODYWEIGHT").id
        suspend fun log(weightLb: Double, reps: Int) =
            f.db.insertSetAndEvaluatePr(f.session, f.alex, pullUps, 1, "standard", 0, weightLb, reps, weightLb * reps, null, weightLb)!!
        assertTrue(log(100.0, 5).firstTime)
        assertTrue(log(95.0, 20).newPr, "lighter but more reps")
        assertFalse(log(110.0, 8).newPr, "heavier but fewer reps")
        assertEquals(PrRule.Best(95.0, 20), f.db.currentPrBest(f.alex, pullUps))
        assertEquals(mapOf("standard" to PrRule.Best(95.0, 20)), f.db.bestSetPerMode(f.alex, pullUps))
        val live = f.db.events()
        f.db.rebuild()
        assertEquals(live, f.db.events())
        f.db.close()
    }

    @Test
    fun `a set logged while its exercise awaits a replay reports the replay's result`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 50.0, 10)
        f.db.updateExercise(f.ex, accessory = "BODYWEIGHT")
        // No PR-log read in between: the replay runs inside the logging of the next set.
        val next = f.log(f.alex, 50.0, 11)
        assertTrue(next.newPr)
        assertEquals(PrRule.Best(50.0, 10), next.previousBest)
        assertEquals(listOf(PrLog.KIND_FIRST, PrLog.KIND_PR), f.db.prEventsForSession(f.session).map { it.kind })
        f.db.close()
    }

    @Test
    fun `an exercise that becomes bodyweight replays before the log is next read`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 50.0, 10)
        f.log(f.alex, 60.0, 5)
        assertEquals(listOf(PrLog.KIND_FIRST, PrLog.KIND_PR), f.db.prEventsForSession(f.session).map { it.kind })

        f.db.updateExercise(f.ex, accessory = "BODYWEIGHT")
        assertEquals(listOf(PrLog.KIND_FIRST), f.db.prEventsForSession(f.session).map { it.kind }, "5 reps doesn't beat 10")
        assertEquals(PrRule.Best(50.0, 10), f.db.currentPrBest(f.alex, f.ex))

        f.db.updateExercise(f.ex, accessory = "HANDLES")
        assertEquals(listOf(PrLog.KIND_FIRST, PrLog.KIND_PR), f.db.prEventsForSession(f.session).map { it.kind })
        f.db.close()
    }

    @Test
    fun `a padded bodyweight accessory counts as bodyweight everywhere`() = runBlocking {
        val f = fixture()
        val dips = f.db.createExercise("PR Log Dip", "Chest", accessory = " BODYWEIGHT ").id
        suspend fun log(weightLb: Double, reps: Int) =
            f.db.insertSetAndEvaluatePr(f.session, f.alex, dips, 1, "standard", 0, weightLb, reps, weightLb * reps, null, weightLb)!!
        assertTrue(log(100.0, 5).firstTime)
        assertTrue(log(95.0, 20).newPr, "live logging compares reps")
        assertFalse(log(110.0, 8).newPr)
        assertEquals(mapOf("standard" to PrRule.Best(95.0, 20)), f.db.bestSetPerMode(f.alex, dips))
        val live = f.db.events()
        f.db.rebuild()
        assertEquals(live, f.db.events(), "the replay compares reps too")

        // A change to a padded value marks the exercise like a plain one.
        f.log(f.alex, 50.0, 10)
        f.log(f.alex, 60.0, 5)
        f.db.updateExercise(f.ex, accessory = "\tbodyweight \n")
        assertEquals(PrRule.Best(50.0, 10), f.db.currentPrBest(f.alex, f.ex), "5 reps doesn't beat 10")
        f.db.updateExercise(f.ex, accessory = "BODYWEIGHT")
        f.db.updateExercise(f.ex, accessory = " HANDLES")
        assertEquals(PrRule.Best(60.0, 5), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `the untrimmed bodyweight trigger is replaced`() = runBlocking {
        val f = fixture()
        val triggers = f.db.withDb { c ->
            c.prepare("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'trg_pr_log_%'").useStmt { s ->
                val out = mutableListOf<String>()
                while (s.step()) out += s.getText(0)
                out
            }
        }
        assertEquals(listOf("trg_pr_log_bodyweight_v2"), triggers)
        f.db.close()
    }

    @Test
    fun `personal_records keeps its own rule`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        // Lighter for many reps: not a pr in the log, but it raises the estimated 1RM as before.
        assertFalse(f.db.insertSetAndEvaluatePr(f.session, f.alex, f.ex, 2, "standard", 0, 90.0, 15, 1350.0, null, 135.0)!!.newPr)
        val record = f.db.getPrForExercise(f.alex, f.ex)!!
        assertEquals(135.0, record.oneRepMaxEst)
        assertEquals(100.0, record.maxWeightLb)
        f.db.close()
    }

    @Test
    fun `rebuild equals live logging`() = runBlocking {
        val f = fixture()
        listOf(80.0 to 8, 80.0 to 10, 90.0 to 5, 85.0 to 12, 90.0 to 6, 0.0 to 20).forEach { (w, r) -> f.log(f.alex, w, r) }
        listOf(40.0 to 10, 45.0 to 8).forEach { (w, r) -> f.log(f.taylor, w, r) }
        val live = f.db.events()
        assertEquals(6, live.size)
        f.db.rebuild()
        assertEquals(live, f.db.events())
        f.db.rebuild(f.alex, f.ex)
        assertEquals(live, f.db.events())
        f.db.close()
    }

    @Test
    fun `pulled sets rebuild the affected lifter and exercise`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        f.log(f.alex, 110.0, 5)
        // Another device logged a heavier set for Alex earlier, between the two local ones.
        val local = f.db.events()
        val earlierTs = f.db.prEventsForSession(f.session)[1].achievedAtMs - 1
        f.db.applyPulledSync(
            SyncPullResponse(
                setLogs = listOf(
                    StoredSetLogSyncRecord(
                        id = "remote-1", sessionId = f.session, exerciseId = f.ex, weightLb = 120.0, repsCompleted = 3,
                        volumeLb = 360.0, timestamp = com.swonal.kiosk.util.IsoTime.formatUtc(earlierTs), updatedAtMs = 1, userId = f.alex
                    )
                )
            )
        )
        val after = f.db.events()
        assertEquals(local[0], after[0])
        assertEquals(listOf("remote-1", PrLog.KIND_PR, "120.0"), after[1].let { listOf(it[0], it[3], it[4]) })
        assertEquals(2, after.size, "the later 110 lb set is no longer a pr")
        f.db.close()
    }

    @Test
    fun `a repeated pull replays nothing and a pull that sets a lifter replays`() = runBlocking {
        val f = fixture()
        fun remote(userId: String?) = SyncPullResponse(
            setLogs = listOf(
                StoredSetLogSyncRecord(
                    id = "remote-1", sessionId = f.session, exerciseId = f.ex, weightLb = 60.0, repsCompleted = 5,
                    volumeLb = 300.0, timestamp = com.swonal.kiosk.util.IsoTime.formatUtc(1_000L), updatedAtMs = 1, userId = userId
                )
            )
        )
        f.db.applyPulledSync(remote(f.alex))
        assertEquals(1, f.db.events().size)
        // Marker: if the same pull replayed the pair again, the deleted event would come back.
        f.db.exec("DELETE FROM pr_events")
        f.db.applyPulledSync(remote(f.alex))
        assertEquals(emptyList<List<Any?>>(), f.db.events())

        // A set stored without a lifter gets one from a later pull: that pair replays.
        f.db.exec("UPDATE set_logs SET user_id = NULL WHERE id = 'remote-1'")
        f.db.applyPulledSync(remote(f.taylor))
        assertEquals(listOf("remote-1" to f.taylor), f.db.events().map { it[0] to it[1] })
        f.db.close()
    }

    @Test
    fun `current best agrees with the rule's weight tolerance`() = runBlocking {
        val f = fixture()
        // A synced set a hair over 50 lb, then two live 50 lb x 10 sets: only the first one is a pr.
        f.db.applyPulledSync(
            SyncPullResponse(
                setLogs = listOf(
                    StoredSetLogSyncRecord(
                        id = "remote-1", sessionId = f.session, exerciseId = f.ex, weightLb = 50.0000005, repsCompleted = 5,
                        volumeLb = 250.0, timestamp = com.swonal.kiosk.util.IsoTime.formatUtc(1_000L), updatedAtMs = 1, userId = f.alex
                    )
                )
            )
        )
        assertTrue(f.log(f.alex, 50.0, 10).newPr)
        assertFalse(f.log(f.alex, 50.0, 10).newPr)
        assertEquals(PrRule.Best(50.0, 10), f.db.currentPrBest(f.alex, f.ex))
        f.db.close()
    }

    @Test
    fun `a synced set dated ahead of live sets still gives the rebuild's result`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 40.0, 5)
        // Another device's clock is a day ahead: its 50.0000005 x 5 set sorts after today's live sets.
        f.db.applyPulledSync(
            SyncPullResponse(
                setLogs = listOf(
                    StoredSetLogSyncRecord(
                        id = "remote-ahead", sessionId = f.session, exerciseId = f.ex, weightLb = 50.0000005, repsCompleted = 5,
                        volumeLb = 250.0, timestamp = com.swonal.kiosk.util.IsoTime.formatUtc(START_MS + 86_400_000L),
                        updatedAtMs = 1, userId = f.alex
                    )
                )
            )
        )
        val first = f.log(f.alex, 50.0, 10)
        assertTrue(first.newPr)
        assertEquals(PrRule.Best(40.0, 5), first.previousBest)
        assertFalse(f.log(f.alex, 50.0, 10).newPr)
        val live = f.db.events()
        f.db.rebuild()
        assertEquals(live, f.db.events())
        f.db.close()
    }

    @Test
    fun `exercise merge replays both exercises as one`() = runBlocking {
        val f = fixture()
        val other = f.db.createExercise("PR Log Press Dupe", "Chest").id
        f.log(f.alex, 100.0, 5)
        f.db.insertSetAndEvaluatePr(f.session, f.alex, other, 1, "standard", 0, 90.0, 5, 450.0, null, 90.0)
        f.log(f.alex, 95.0, 5)
        assertEquals(2, f.db.events().count { it[3] == PrLog.KIND_FIRST })

        f.db.markPushedClean(f.db.collectSyncPushRequest(), exerciseIdRemap = mapOf(other to f.ex))
        val merged = f.db.events()
        assertEquals(listOf(PrLog.KIND_FIRST), merged.map { it[3] }, "the 90 and 95 lb sets don't beat 100 lb")
        assertTrue(merged.all { it[2] == f.ex })
        f.db.close()
    }

    @Test
    fun `restore rebuilds the whole log`() = runBlocking {
        val f = fixture()
        f.log(f.alex, 100.0, 5)
        f.log(f.taylor, 50.0, 5)
        val live = f.db.events()
        f.db.exec("DELETE FROM pr_events")
        f.db.applyPulledSync(SyncPullResponse(), rebuildWholePrLog = true)
        assertEquals(live, f.db.events())
        f.db.close()
    }

    @Test
    fun `a log built before time-ordered replay is replayed again`() {
        val path = tempDir.resolve("swonal.db").toString()
        val f = fixture(SwonalDatabase(path).tickingClock())
        f.log(f.alex, 100.0, 5)
        f.log(f.alex, 105.0, 5)
        val live = f.db.events()
        // A log built by version 3 ordered sets by timestamp text; this build orders them by time.
        f.db.exec("DELETE FROM pr_events")
        f.db.exec("UPDATE app_settings SET value_json = '3' WHERE key = '${PrLog.VERSION_SETTING_KEY}'")
        f.db.close()

        val upgraded = SwonalDatabase(path)
        assertEquals(live, upgraded.events())
        upgraded.close()
    }

    @Test
    fun `upgrade replays existing sets once`() {
        val path = tempDir.resolve("swonal.db").toString()
        val f = fixture(SwonalDatabase(path).tickingClock())
        f.log(f.alex, 100.0, 5)
        f.log(f.alex, 105.0, 5)
        val live = f.db.events()
        // An install from before the PR log: no events, no version key.
        f.db.exec("DELETE FROM pr_events")
        f.db.exec("DELETE FROM app_settings WHERE key = '${PrLog.VERSION_SETTING_KEY}'")
        f.db.close()

        val upgraded = SwonalDatabase(path)
        assertEquals(live, upgraded.events())
        assertEquals(PrLog.VERSION.toString(), runBlocking { upgraded.getSetting(PrLog.VERSION_SETTING_KEY) })
        upgraded.exec("DELETE FROM pr_events")
        upgraded.close()

        val reopened = SwonalDatabase(path)
        assertEquals(emptyList<List<Any?>>(), reopened.events(), "the replay doesn't run again")
        reopened.close()
    }

    private companion object {
        /** 2023-11-14T22:13:20Z: a fixed start for the fake clock. */
        const val START_MS = 1_700_000_000_000L
    }
}
