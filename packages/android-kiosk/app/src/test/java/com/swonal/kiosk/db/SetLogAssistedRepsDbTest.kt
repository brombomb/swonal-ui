package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.InProgressWorkouts
import com.swonal.kiosk.db.history.editHistorySet
import com.swonal.kiosk.db.history.undoHistoryEdit
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Lighter reps an assist gave a set, saved apart from its full-weight reps (set_logs.assisted_reps, assisted_volume_lb). */
class SetLogAssistedRepsDbTest {

    @TempDir
    lateinit var tempDir: Path

    private val seed = """
        {
          "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-1", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" }
          ]
        }
    """.trimIndent()

    private fun SwonalDatabase.storedSet(id: String): SetLog = runBlocking {
        val sessionId = withDb { c ->
            c.prepare("SELECT session_id FROM set_logs WHERE id = ?").useStmt { s -> s.bindText(1, id); s.step(); s.getText(0) }
        }
        getSessionWithLogs(sessionId)!!.setLogs.single { it.id == id }
    }

    private fun SwonalDatabase.assistedColumns(id: String): List<Any?> = runBlocking {
        withDb { c ->
            c.prepare("SELECT assisted_reps, assisted_volume_lb FROM set_logs WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                s.step()
                listOf(if (s.isNull(0)) null else s.getInt(0), if (s.isNull(1)) null else s.getDouble(1))
            }
        }
    }

    @Test
    fun `existing install without the columns is upgraded in place - old sets read as not measured`() = runBlocking {
        val path = tempDir.resolve("legacy.db").toFile().absolutePath
        val sessionId: String
        SwonalDatabase(path, PlaintextTestCipher).let { db ->
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            sessionId = db.createSession("u-1", null).id
            db.close()
        }
        // set_logs as it was before this change (plan columns, no lighter-rep columns), one set not yet synced.
        BundledSQLiteDriver().open(path).apply {
            execSQL("DROP TABLE set_logs;")
            execSQL(
                """
                CREATE TABLE set_logs (
                    id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL REFERENCES workout_sessions(id) ON DELETE CASCADE,
                    exercise_id TEXT NOT NULL REFERENCES exercises(id),
                    set_number INTEGER NOT NULL,
                    mode TEXT NOT NULL DEFAULT 'standard',
                    modifier_pct INTEGER NOT NULL DEFAULT 0,
                    weight_lb REAL NOT NULL,
                    reps_completed INTEGER NOT NULL,
                    volume_lb REAL NOT NULL,
                    rpe REAL,
                    timestamp TEXT NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    dirty_sync INTEGER NOT NULL DEFAULT 0,
                    target_reps INTEGER,
                    target_weight_lb REAL,
                    block_index INTEGER,
                    step_index INTEGER
                );
                """.trimIndent()
            )
            execSQL(
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync) " +
                    "VALUES ('old-set', '$sessionId', 'ex-1', 1, 'burnout', 0, 100.0, 20, 2000.0, null, '2026-11-01T10:00:00Z', 42, 1)"
            )
            close()
        }

        val db = SwonalDatabase(path, PlaintextTestCipher)
        try {
            // An old set stays as it was (user decision): its reps and volume are untouched, no split.
            val old = db.storedSet("old-set")
            assertEquals(listOf<Any?>(20, 2000.0, null, null), listOf(old.repsCompleted, old.volumeLb, old.assistedReps, old.assistedVolumeLb))
            val pushed = db.collectSyncPushRequest().setLogs.single { it.id == "old-set" }
            assertEquals(listOf<Any?>(null, null), listOf(pushed.assistedReps, pushed.assistedVolumeLb))

            val outcome = db.insertSetAndEvaluatePr(
                sessionId, "u-1", "ex-1", 2, "burnout", 0, 100.0, 8, 1760.0, null, 126.7,
                assistedReps = 12, assistedVolumeLb = 960.0
            )!!
            assertEquals(listOf<Any?>(12, 960.0), listOf(outcome.setLog.assistedReps, outcome.setLog.assistedVolumeLb))
            assertEquals(listOf<Any?>(12, 960.0), db.assistedColumns(outcome.setLog.id))
        } finally {
            db.close()
        }

        // Re-opening an already-upgraded database changes nothing.
        val reopened = SwonalDatabase(path, PlaintextTestCipher)
        try {
            val logs = reopened.getSessionWithLogs(sessionId)!!.setLogs
            assertEquals(2, logs.size)
            assertEquals(listOf<Any?>(null, null), reopened.assistedColumns("old-set"))
            assertEquals(12, logs.single { it.id != "old-set" }.assistedReps)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `logSet saves lighter reps apart, counts their volume, and keeps records on full reps`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val events = mutableListOf<JsonObject>()
        val engine = LocalWorkoutEngine(db, onSessionEvent = { type, payload -> if (type == "set_logged") events += payload })
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            // 8 full reps at 100 lb + 12 Burnout reps whose lowest weights add up to 960 lb.
            val burnout = engine.logSet(
                sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 8, restSeconds = 0,
                assistedReps = 12, assistedVolumeLb = 960.0
            ).setLog
            assertEquals(listOf<Any?>(8, 12, 960.0, 1760.0), listOf(burnout.repsCompleted, burnout.assistedReps, burnout.assistedVolumeLb, burnout.volumeLb))
            val stored = db.storedSet(burnout.id)
            assertEquals(listOf<Any?>(8, 12, 960.0, 1760.0), listOf(stored.repsCompleted, stored.assistedReps, stored.assistedVolumeLb, stored.volumeLb))
            assertEquals(12, db.getRecentSetLogsForExercise("u-1", "ex-1").single().assistedReps)
            // The record is the 8 full reps' 1RM, never 20 reps at 100 lb.
            assertEquals(Units.estimateEpley1Rm(100.0, 8), engine.getPrs("u-1").single().oneRepMaxEst)
            assertEquals(1760.0, events.single()["volumeLb"]!!.jsonPrimitive.double)
            assertEquals(8, events.single()["repsCompleted"]!!.jsonPrimitive.int)

            // Without the split (today's callers): nothing changes.
            val plain = engine.logSet(sess.id, "u-1", "ex-1", 2, "standard", 0, 100.0, 8, restSeconds = 0).setLog
            assertEquals(listOf<Any?>(null, null, 800.0), listOf(plain.assistedReps, plain.assistedVolumeLb, plain.volumeLb))
            assertEquals(2560.0, db.getSessionWithLogs(sess.id)!!.totalVolume)

            // A lighter rep at a quarter pound: the workout's stored total and its summed read agree.
            val quarter = engine.createSession("u-1")
            val logged = engine.logSet(quarter.id, "u-1", "ex-1", 1, "burnout", 0, 20.0, 1, restSeconds = 0, assistedReps = 1, assistedVolumeLb = 14.25)
            assertEquals(listOf(34.3, 34.3), listOf(logged.totalVolume, db.getSessionWithLogs(quarter.id)!!.totalVolume))
        } finally {
            db.close()
        }
    }

    @Test
    fun `logSet clamps lighter reps to the rep cap and their volume to reps x weight`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            fun log(reps: Int, assistedReps: Int?, assistedVolumeLb: Double?) = runBlocking {
                engine.logSet(
                    sess.id, "u-1", "ex-1", 1, "spotter", 0, 100.0, reps, restSeconds = 0,
                    assistedReps = assistedReps, assistedVolumeLb = assistedVolumeLb
                ).setLog.let { listOf<Any?>(it.assistedReps, it.assistedVolumeLb, it.volumeLb) }
            }
            // 495 full reps leave room for 5 lighter ones; their volume is at most 5 x 100 lb.
            assertEquals(listOf<Any?>(5, 500.0, 50_000.0), log(495, 12, 1200.0))
            assertEquals(listOf<Any?>(0, 0.0, 800.0), log(8, -3, -50.0))
            assertEquals(listOf<Any?>(4, null, 800.0), log(8, 4, Double.NaN))
            // A volume without a count can't be checked: dropped.
            assertEquals(listOf<Any?>(null, null, 800.0), log(8, null, 300.0))
        } finally {
            db.close()
        }
    }

    @Test
    fun `lighter reps round-trip through push, restore and pull, and an older server's rows have none`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val set = engine.logSet(
                sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 8, restSeconds = 0,
                assistedReps = 12, assistedVolumeLb = 960.0
            ).setLog

            val wire = SwonalJson.encodeToString(SyncPushRequest.serializer(), db.collectSyncPushRequest())
            assertTrue(wire.contains("\"assistedReps\":12,\"assistedVolumeLb\":960.0"), wire)

            val bundle = db.exportRestoreBundle()
            val restored = SwonalDatabase(":memory:", PlaintextTestCipher)
            try {
                val decoded = SwonalJson.decodeFromString(
                    RestoreBundleDto.serializer(), SwonalJson.encodeToString(RestoreBundleDto.serializer(), bundle)
                )
                restored.applyPulledSync(
                    SyncPullResponse(
                        serverTimeMs = 1, users = decoded.users, exercises = decoded.exercises, templates = decoded.templates,
                        sessions = decoded.sessions, setLogs = decoded.setLogs, personalRecords = decoded.personalRecords
                    )
                )
                val back = restored.storedSet(set.id)
                assertEquals(listOf<Any?>(8, 12, 960.0, 1760.0), listOf(back.repsCompleted, back.assistedReps, back.assistedVolumeLb, back.volumeLb))
            } finally {
                restored.close()
            }

            fun row(id: String, extra: String) =
                """{"id":"$id","sessionId":"${sess.id}","exerciseId":"ex-1","setNumber":2,"weightLb":50.0,"repsCompleted":10,"volumeLb":500.0,"timestamp":"2026-11-02T10:00:00Z","updatedAtMs":10$extra}"""
            val pull = """{"serverTimeMs":10,"setLogs":[${row("srv-old", "")},${row("srv-new", ",\"assistedReps\":600,\"assistedVolumeLb\":99999.0")}]}"""
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), pull))
            assertEquals(listOf<Any?>(null, null), db.assistedColumns("srv-old"))
            // Stored as sent, each bounded alone (at most 500 reps, 500 x 200 lb): a peer may have edited the
            // set since, and the volume and exports count only what the 500-rep cap leaves.
            assertEquals(listOf<Any?>(500, 99_999.0), db.assistedColumns("srv-new"))

            // An existing set's columns aren't changed by a later row of the same set (only an insert
            // writes them; filling them would also need the set's volume recomputed on every peer).
            val fill = """{"serverTimeMs":11,"setLogs":[${row("srv-old", ",\"assistedReps\":4,\"assistedVolumeLb\":160.0")},${row("srv-new", ",\"assistedReps\":2,\"assistedVolumeLb\":80.0")}]}"""
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), fill))
            assertEquals(listOf<Any?>(null, null), db.assistedColumns("srv-old"))
            assertEquals(listOf<Any?>(500, 99_999.0), db.assistedColumns("srv-new"))
            assertEquals(500.0, db.storedSet("srv-old").volumeLb)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a History edit keeps the lighter reps' volume and its undo restores the set's volume`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val set = engine.logSet(
                sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 8, restSeconds = 0,
                assistedReps = 12, assistedVolumeLb = 960.0
            ).setLog
            val none = InProgressWorkouts.of()

            // Reps only: 9 x 100 + 960.
            val repsEdit = db.editHistorySet(set.id, null, 9, none)
            assertEquals(1860.0, db.storedSet(set.id).volumeLb)
            // A lower weight caps the lighter reps' volume at 12 x 50 lb; the stored value stays.
            db.editHistorySet(set.id, 50.0, null, none)
            assertEquals(listOf<Any?>(450.0 + 600.0, 12, 960.0), db.storedSet(set.id).let { listOf(it.volumeLb, it.assistedReps, it.assistedVolumeLb) })
            assertEquals(1050.0, db.getSessionWithLogs(sess.id)!!.totalVolume)
            // Back up: the stored 960 lb counts again.
            val raise = db.editHistorySet(set.id, 100.0, null, none)
            assertEquals(1860.0, db.storedSet(set.id).volumeLb)

            db.undoHistoryEdit(raise.undo!!, none)
            assertEquals(1050.0, db.storedSet(set.id).volumeLb)
            assertEquals(listOf<Any?>(12, 960.0), db.assistedColumns(set.id))
            assertEquals(HistoryEditStatus.DONE, repsEdit.status)

            // Full plus lighter reps stay within the 500-rep cap: 489 + 12 is refused, 488 + 12 is saved.
            assertEquals(HistoryEditStatus.INVALID, db.editHistorySet(set.id, null, 489, none).status)
            assertEquals(listOf<Any?>(9, 1050.0), db.storedSet(set.id).let { listOf(it.repsCompleted, it.volumeLb) })
            assertEquals(HistoryEditStatus.DONE, db.editHistorySet(set.id, null, 488, none).status)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a set edited to a lower weight keeps the same stored lighter volume on a peer that receives it later`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        val peer = SwonalDatabase(":memory:", PlaintextTestCipher)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val set = engine.logSet(
                sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 8, restSeconds = 0,
                assistedReps = 12, assistedVolumeLb = 960.0
            ).setLog
            db.editHistorySet(set.id, 50.0, null, InProgressWorkouts.of())

            val bundle = db.exportRestoreBundle()
            peer.applyPulledSync(
                SyncPullResponse(
                    serverTimeMs = 1, users = bundle.users, exercises = bundle.exercises, templates = bundle.templates,
                    sessions = bundle.sessions, setLogs = bundle.setLogs, personalRecords = bundle.personalRecords
                )
            )
            // Both hold 960 lb, so an edit back to 100 lb gives both 800 + 960.
            assertEquals(listOf<Any?>(12, 960.0), peer.assistedColumns(set.id))
            assertEquals(400.0 + 600.0, peer.storedSet(set.id).volumeLb)
            db.editHistorySet(set.id, 100.0, null, InProgressWorkouts.of())
            val edited = db.collectSyncPushRequest().setLogs.single { it.id == set.id }
            peer.applyPulledSync(SyncPullResponse(serverTimeMs = 2, setLogs = listOf(edited)))
            assertEquals(1760.0, db.storedSet(set.id).volumeLb)
            assertEquals(1760.0, peer.storedSet(set.id).volumeLb)
        } finally {
            peer.close()
            db.close()
        }
    }

    @Test
    fun `a set with no full reps saves its lighter reps and volume and sets no record`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val res = engine.logSet(
                sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 0, restSeconds = 0,
                assistedReps = 5, assistedVolumeLb = 400.0
            )
            assertEquals(listOf<Any?>(0, 5, 400.0, 400.0), res.setLog.let { listOf(it.repsCompleted, it.assistedReps, it.assistedVolumeLb, it.volumeLb) })
            assertEquals(false, res.newPr)
            assertTrue(engine.getPrs("u-1").isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `a pulled edit from a peer without the columns keeps the lighter reps' volume`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val set = engine.logSet(
                sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 8, restSeconds = 0,
                assistedReps = 12, assistedVolumeLb = 960.0
            ).setLog
            val mine = db.collectSyncPushRequest().setLogs.single { it.id == set.id }
            // An older peer edited the weight to 90 lb and recomputed the volume as weight x reps only.
            val edited = mine.copy(weightLb = 90.0, volumeLb = 720.0, assistedReps = null, assistedVolumeLb = null, revisionMs = mine.updatedAtMs + 1_000)
            db.applyPulledSync(SyncPullResponse(serverTimeMs = 1, setLogs = listOf(edited))) { emptySet() }

            val after = db.storedSet(set.id)
            assertEquals(listOf<Any?>(90.0, 720.0 + 960.0, 12, 960.0), listOf(after.weightLb, after.volumeLb, after.assistedReps, after.assistedVolumeLb))
            assertEquals(1680.0, db.getSessionWithLogs(sess.id)!!.totalVolume)

            // The older peer then raised the reps to 495: only 5 lighter reps still fit under the 500-rep
            // cap, so the volume counts at most 5 x 90 lb of them (the stored columns stay).
            val raised = edited.copy(repsCompleted = 495, volumeLb = 44_550.0, revisionMs = mine.updatedAtMs + 1_500)
            db.applyPulledSync(SyncPullResponse(serverTimeMs = 1, setLogs = listOf(raised))) { emptySet() }
            assertEquals(listOf<Any?>(44_550.0 + 450.0, 12, 960.0), db.storedSet(set.id).let { listOf(it.volumeLb, it.assistedReps, it.assistedVolumeLb) })
            // Exports show the lighter reps the volume counts.
            assertTrue(engine.exportSessionsCsv("u-1").trim().lines()[1].endsWith(",5,450,"))
            // Lowering the reps of such a set is always allowed: 490 x 90 + 10 lighter reps at most 90 lb.
            assertEquals(HistoryEditStatus.DONE, db.editHistorySet(set.id, null, 490, InProgressWorkouts.of()).status)
            assertEquals(44_100.0 + 900.0, db.storedSet(set.id).volumeLb)

            // A peer that knows the columns sends the volume it counted with them: kept as sent.
            // Newer than the local edit just made (stamped from the clock), however long the test took.
            val localRevision = db.collectSyncPushRequest().setLogs.single { it.id == set.id }.updatedAtMs
            val l1Edit = mine.copy(weightLb = 100.0, volumeLb = 1759.9, revisionMs = localRevision + 1_000)
            db.applyPulledSync(SyncPullResponse(serverTimeMs = 2, setLogs = listOf(l1Edit))) { emptySet() }
            assertEquals(listOf<Any?>(100.0, 1759.9), db.storedSet(set.id).let { listOf(it.weightLb, it.volumeLb) })
        } finally {
            db.close()
        }
    }

    @Test
    fun `exports add the lighter reps after the columns each set had before`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            engine.logSet(sess.id, "u-1", "ex-1", 1, "burnout", 0, 100.0, 8, restSeconds = 0, assistedReps = 12, assistedVolumeLb = 960.0)
            engine.logSet(sess.id, "u-1", "ex-1", 2, "standard", 0, 100.0, 8, restSeconds = 0)

            val csv = engine.exportSessionsCsv("u-1").trim().lines()
            assertTrue(csv[0].endsWith(",Timestamp,AssistedReps,AssistedVolume(LB),Side"), csv[0])
            assertTrue(csv[1].endsWith(",12,960,"), csv[1])
            assertTrue(csv[2].endsWith("\",,,"), csv[2])

            val sets = SwonalJson.parseToJsonElement(engine.exportSessionsJson("u-1")).jsonObject["sessions"]!!
                .jsonArray.single().jsonObject["sets"]!!.jsonArray.map { it.jsonObject }
            assertEquals(listOf("assistedReps", "assistedVolume"), sets[0].keys.toList().takeLast(2))
            assertEquals(12, sets[0]["assistedReps"]!!.jsonPrimitive.int)
            assertEquals(960.0, sets[0]["assistedVolume"]!!.jsonPrimitive.double)
            assertEquals(1760.0, sets[0]["volume"]!!.jsonPrimitive.double)
            assertEquals(JsonNull, sets[1]["assistedReps"])

            // After an edit to 50 lb the export shows the lighter volume the set's volume counts (12 x 50).
            val burnoutId = db.getSessionWithLogs(sess.id)!!.setLogs.first().id
            db.editHistorySet(burnoutId, 50.0, null, InProgressWorkouts.of())
            assertTrue(engine.exportSessionsCsv("u-1").trim().lines()[1].endsWith(",12,600,"))
            val edited = SwonalJson.parseToJsonElement(engine.exportSessionsJson("u-1")).jsonObject["sessions"]!!
                .jsonArray.single().jsonObject["sets"]!!.jsonArray.first().jsonObject
            assertEquals(600.0, edited["assistedVolume"]!!.jsonPrimitive.double)
        } finally {
            db.close()
        }
    }
}
