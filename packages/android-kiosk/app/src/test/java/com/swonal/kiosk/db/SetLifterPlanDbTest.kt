package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A set carries both its own lifter (set_logs.user_id) and the routine's plan (target_reps,
 * target_weight_lb, block_index, step_index). The two arrived in separate changes, so a kiosk can
 * hold either set of columns, both or neither when it updates.
 */
class SetLifterPlanDbTest {

    @TempDir
    lateinit var tempDir: Path

    private val plan = SetPlan(targetReps = 10, targetWeightLb = 55.0, blockIndex = 1, stepIndex = 4)

    private class Ids(val alex: String, val taylor: String, val exerciseId: String, val sessionId: String)

    private fun SwonalDatabase.ids(): Ids = runBlocking {
        val alex = createUser("Alex").id
        val taylor = createUser("Taylor").id
        val ex = createExercise("Lifter Plan Press", "Chest").id
        Ids(alex, taylor, ex, createSession(alex, null).id)
    }

    /** set id -> (user_id, user_id_inferred) as stored. */
    private fun SwonalDatabase.storedLifters(): Map<String, Pair<String?, Int>> = runBlocking {
        withDb { c ->
            c.prepare("SELECT id, user_id, user_id_inferred FROM set_logs").useStmt { s ->
                val out = mutableMapOf<String, Pair<String?, Int>>()
                while (s.step()) out[s.getText(0)] = (if (s.isNull(1)) null else s.getText(1)) to s.getInt(2)
                out
            }
        }
    }

    private fun SwonalDatabase.setLogColumns(): Set<String> = runBlocking {
        withDb { c -> c.prepare("PRAGMA table_info(set_logs)").useStmt { s -> buildSet { while (s.step()) add(s.getText(1)) } } }
    }

    private fun planOf(l: SetLog) = SetPlan(l.targetReps, l.targetWeightLb, l.blockIndex, l.stepIndex)
    private fun planOf(l: StoredSetLogSyncRecord) = SetPlan(l.targetReps, l.targetWeightLb, l.blockIndex, l.stepIndex)

    private val allColumns = setOf("user_id", "user_id_inferred", "target_reps", "target_weight_lb", "block_index", "step_index")

    /**
     * Rebuilds set_logs as an older kiosk had it: the columns from before both changes, plus
     * [extraColumns], with [rows] inserted as given.
     */
    private fun rebuildSetLogs(path: String, extraColumns: String, rows: List<String>) {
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
                    dirty_sync INTEGER NOT NULL DEFAULT 0$extraColumns
                );
                """.trimIndent()
            )
            rows.forEach { execSQL(it) }
            close()
        }
    }

    @Test
    fun `a kiosk with the plan columns but no lifter column upgrades - plans kept, owner inferred`() = runBlocking {
        val path = tempDir.resolve("plan-only.db").toFile().absolutePath
        val ids = SwonalDatabase(path).let { db -> db.ids().also { db.close() } }
        // set_logs as the plan change (without the lifter change) created it: one synced routine set,
        // one unsynced free-lift set.
        val cols = "id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync, target_reps, target_weight_lb, block_index, step_index"
        rebuildSetLogs(
            path,
            ",\n    target_reps INTEGER,\n    target_weight_lb REAL,\n    block_index INTEGER,\n    step_index INTEGER",
            listOf(
                "INSERT INTO set_logs($cols) VALUES ('routine-set', '${ids.sessionId}', '${ids.exerciseId}', 1, 'standard', 0, 50.0, 9, 450.0, NULL, '2026-11-30T10:00:00.000Z', 10, 0, 10, 55.0, 1, 4)",
                "INSERT INTO set_logs($cols) VALUES ('free-set', '${ids.sessionId}', '${ids.exerciseId}', 2, 'standard', 0, 40.0, 12, 480.0, NULL, '2026-11-30T10:01:00.000Z', 11, 1, NULL, NULL, NULL, NULL)"
            )
        )

        val db = SwonalDatabase(path)
        try {
            assertTrue(db.setLogColumns().containsAll(allColumns), db.setLogColumns().toString())
            // The lifter is back-filled from the session owner and marked inferred; the plan is untouched.
            assertEquals(ids.alex to 1, db.storedLifters()["routine-set"])
            assertEquals(ids.alex to 1, db.storedLifters()["free-set"])
            val listed = db.getSessionWithLogs(ids.sessionId)!!.setLogs.associateBy { it.id }
            assertEquals(plan, planOf(listed.getValue("routine-set")))
            assertEquals(SetPlan.NONE, planOf(listed.getValue("free-set")))
            assertEquals(ids.alex, listed.getValue("routine-set").userId)
            // The back-fill doesn't mark the synced set dirty; the unsynced one goes out with no lifter.
            val pushed = db.collectSyncPushRequest().setLogs
            assertEquals(listOf("free-set"), pushed.map { it.id })
            assertEquals(null, pushed.single().userId)
            // A later pull carrying the real lifter replaces the inferred owner and keeps the plan.
            db.applyPulledSync(
                SyncPullResponse(
                    setLogs = listOf(
                        StoredSetLogSyncRecord(
                            id = "routine-set", sessionId = ids.sessionId, exerciseId = ids.exerciseId, setNumber = 1,
                            weightLb = 50.0, repsCompleted = 9, volumeLb = 450.0, timestamp = "2026-11-30T10:00:00.000Z",
                            updatedAtMs = 10, userId = ids.taylor
                        )
                    )
                )
            )
            assertEquals(ids.taylor to 0, db.storedLifters()["routine-set"])
            assertEquals(plan, planOf(db.getSessionWithLogs(ids.sessionId)!!.setLogs.single { it.id == "routine-set" }))
        } finally {
            db.close()
        }

        // Re-opening the upgraded database changes nothing.
        val again = SwonalDatabase(path)
        try {
            assertEquals(ids.taylor to 0, again.storedLifters()["routine-set"])
            assertEquals(ids.alex to 1, again.storedLifters()["free-set"])
            assertEquals(plan, planOf(again.getSessionWithLogs(ids.sessionId)!!.setLogs.single { it.id == "routine-set" }))
        } finally {
            again.close()
        }
    }

    @Test
    fun `a kiosk with the lifter column but no plan columns upgrades - lifters kept, no plan`() = runBlocking {
        val path = tempDir.resolve("lifter-only.db").toFile().absolutePath
        val ids = SwonalDatabase(path).let { db -> db.ids().also { db.close() } }
        // set_logs as the lifter change (without the plan change) left it: a partner's recorded set
        // and a back-filled (inferred) one.
        val cols = "id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync, user_id, user_id_inferred"
        rebuildSetLogs(
            path,
            ",\n    user_id TEXT,\n    user_id_inferred INTEGER NOT NULL DEFAULT 0",
            listOf(
                "INSERT INTO set_logs($cols) VALUES ('partner-set', '${ids.sessionId}', '${ids.exerciseId}', 1, 'standard', 0, 40.0, 8, 320.0, NULL, '2026-11-30T10:00:00.000Z', 10, 1, '${ids.taylor}', 0)",
                "INSERT INTO set_logs($cols) VALUES ('owner-set', '${ids.sessionId}', '${ids.exerciseId}', 2, 'standard', 0, 60.0, 5, 300.0, NULL, '2026-11-30T10:01:00.000Z', 11, 0, '${ids.alex}', 1)"
            )
        )

        val db = SwonalDatabase(path)
        try {
            assertTrue(db.setLogColumns().containsAll(allColumns), db.setLogColumns().toString())
            assertEquals(ids.taylor to 0, db.storedLifters()["partner-set"])
            assertEquals(ids.alex to 1, db.storedLifters()["owner-set"])
            val listed = db.getSessionWithLogs(ids.sessionId)!!.setLogs.associateBy { it.id }
            assertEquals(ids.taylor, listed.getValue("partner-set").userId)
            assertEquals(SetPlan.NONE, planOf(listed.getValue("partner-set")))
            val pushed = db.collectSyncPushRequest().setLogs.single()
            assertEquals("partner-set" to ids.taylor, pushed.id to pushed.userId)
            assertEquals(SetPlan.NONE, planOf(pushed))
            // New sets in the upgraded database store both.
            val logged = db.insertSetAndEvaluatePr(
                ids.sessionId, ids.taylor, ids.exerciseId, 3, "standard", 0, 50.0, 9, 450.0, null, 65.0, plan
            )!!.setLog
            assertEquals(ids.taylor, logged.userId)
            assertEquals(plan, planOf(logged))
        } finally {
            db.close()
        }
    }

    @Test
    fun `a partner's routine set keeps its lifter and plan through push, restore and pull`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        val engine = LocalWorkoutEngine(db)
        try {
            val ids = db.ids()
            // Taylor works in on Alex's routine.
            val partnerSet = engine.logSet(
                ids.sessionId, ids.taylor, ids.exerciseId, 1, "standard", 0, 50.0, 9, restSeconds = 0, plan = plan
            ).setLog
            assertEquals(ids.taylor, partnerSet.userId)
            assertEquals(plan, planOf(partnerSet))
            val listed = db.getSessionWithLogs(ids.sessionId)!!.setLogs.single()
            assertEquals(ids.taylor to plan, listed.userId to planOf(listed))
            val recent = db.getRecentSetLogsForExercise(ids.taylor, ids.exerciseId).single()
            assertEquals(ids.taylor to plan, recent.userId to planOf(recent))

            // Push: both on the wire.
            val push = db.collectSyncPushRequest()
            val pushed = push.setLogs.single()
            assertEquals(ids.taylor to plan, pushed.userId to planOf(pushed))
            val wire = SwonalJson.encodeToString(SyncPushRequest.serializer(), push)
            assertTrue(wire.contains("\"targetReps\":10,\"targetWeightLb\":55.0,\"blockIndex\":1,\"stepIndex\":4"), wire)
            assertTrue(wire.contains("\"userId\":\"${ids.taylor}\""), wire)

            // Restore bundle -> JSON -> a fresh kiosk: both come back, the lifter as recorded.
            val bundle = SwonalJson.decodeFromString(
                RestoreBundleDto.serializer(),
                SwonalJson.encodeToString(RestoreBundleDto.serializer(), db.exportRestoreBundle())
            )
            assertEquals(ids.taylor to plan, bundle.setLogs.single().let { it.userId to planOf(it) })
            val restored = SwonalDatabase(":memory:")
            try {
                restored.applyPulledSync(
                    SyncPullResponse(
                        serverTimeMs = 1, users = bundle.users, exercises = bundle.exercises, templates = bundle.templates,
                        sessions = bundle.sessions, setLogs = bundle.setLogs, personalRecords = bundle.personalRecords
                    )
                )
                assertEquals(ids.taylor to 0, restored.storedLifters()[partnerSet.id])
                assertEquals(plan, planOf(restored.getSessionWithLogs(ids.sessionId)!!.setLogs.single()))
            } finally {
                restored.close()
            }

            // Pulls: a current server sends both; a server with only the plan sends no lifter (owner
            // inferred), and a later pull from one with only the lifter fills it without losing the plan.
            fun pulled(id: String, extra: String) =
                """{"id":"$id","sessionId":"${ids.sessionId}","exerciseId":"${ids.exerciseId}","setNumber":2,"weightLb":45.0,"repsCompleted":8,"volumeLb":360.0,"timestamp":"2026-12-01T10:00:00.000Z","updatedAtMs":20$extra}"""
            val both = ""","userId":"${ids.taylor}","targetReps":8,"targetWeightLb":47.5,"blockIndex":2,"stepIndex":7"""
            val planOnly = ""","targetReps":6,"targetWeightLb":null,"blockIndex":0,"stepIndex":1"""
            val lifterOnly = ""","userId":"${ids.taylor}""""
            db.applyPulledSync(
                SwonalJson.decodeFromString(
                    SyncPullResponse.serializer(),
                    """{"serverTimeMs":30,"setLogs":[${pulled("srv-both", both)},${pulled("srv-plan", planOnly)}]}"""
                )
            )
            var sets = db.getSessionWithLogs(ids.sessionId)!!.setLogs.associateBy { it.id }
            assertEquals(ids.taylor to SetPlan(8, 47.5, 2, 7), sets.getValue("srv-both").let { it.userId to planOf(it) })
            assertEquals(ids.alex to SetPlan(6, null, 0, 1), sets.getValue("srv-plan").let { it.userId to planOf(it) })
            assertEquals(ids.alex to 1, db.storedLifters()["srv-plan"])

            db.applyPulledSync(
                SwonalJson.decodeFromString(
                    SyncPullResponse.serializer(),
                    """{"serverTimeMs":40,"setLogs":[${pulled("srv-plan", lifterOnly)}]}"""
                )
            )
            sets = db.getSessionWithLogs(ids.sessionId)!!.setLogs.associateBy { it.id }
            assertEquals(ids.taylor to SetPlan(6, null, 0, 1), sets.getValue("srv-plan").let { it.userId to planOf(it) })
            assertEquals(ids.taylor to 0, db.storedLifters()["srv-plan"])
        } finally {
            db.close()
        }
    }
}
