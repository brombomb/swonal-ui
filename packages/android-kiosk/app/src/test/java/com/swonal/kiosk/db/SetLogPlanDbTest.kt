package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** The routine's plan on each logged set (set_logs.target_reps, target_weight_lb, block_index, step_index). */
class SetLogPlanDbTest {

    @TempDir
    lateinit var tempDir: Path

    private val seed = """
        {
          "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-1", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-2", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
          ]
        }
    """.trimIndent()

    private val plan = SetPlan(targetReps = 10, targetWeightLb = 55.0, blockIndex = 1, stepIndex = 4)

    @Test
    fun `existing install without plan columns is upgraded in place - old sets keep their values with no plan`() = runBlocking {
        val path = tempDir.resolve("legacy.db").toFile().absolutePath
        val sessionId: String
        SwonalDatabase(path, PlaintextTestCipher).let { db ->
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            sessionId = db.createSession("u-1", null).id
            db.close()
        }
        // set_logs exactly as before this change, with one set logged and not yet synced.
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
                    dirty_sync INTEGER NOT NULL DEFAULT 0
                );
                """.trimIndent()
            )
            execSQL(
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync) " +
                    "VALUES ('old-set', '$sessionId', 'ex-1', 2, 'eccentric', 0, 80.0, 10, 800.0, 8.0, '2026-11-01T10:00:00Z', 42, 1)"
            )
            close()
        }

        val db = SwonalDatabase(path, PlaintextTestCipher)
        try {
            val old = db.getSessionWithLogs(sessionId)!!.setLogs.single()
            assertEquals(listOf<Any?>("old-set", 2, "eccentric", 80.0, 10, 800.0, 8.0, "2026-11-01T10:00:00Z"),
                listOf(old.id, old.setNumber, old.mode, old.weightLb, old.repsCompleted, old.volumeLb, old.rpe, old.timestamp))
            assertNull(old.targetReps); assertNull(old.targetWeightLb); assertNull(old.blockIndex); assertNull(old.stepIndex)

            // Still pushed (it was dirty), with no plan.
            val pushed = db.collectSyncPushRequest().setLogs.single { it.id == "old-set" }
            assertEquals(42L, pushed.updatedAtMs)
            assertNull(pushed.targetReps)

            // New sets in the upgraded database store their plan.
            val outcome = db.insertSetAndEvaluatePr(
                sessionId, "u-1", "ex-1", 3, "standard", 0, 50.0, 8, 400.0, null, 63.3, plan
            )!!
            assertEquals(plan, SetPlan(outcome.setLog.targetReps, outcome.setLog.targetWeightLb, outcome.setLog.blockIndex, outcome.setLog.stepIndex))
        } finally {
            db.close()
        }

        // Re-opening an already-upgraded database changes nothing.
        val reopened = SwonalDatabase(path, PlaintextTestCipher)
        try {
            val logs = reopened.getSessionWithLogs(sessionId)!!.setLogs
            assertEquals(2, logs.size)
            assertNull(logs.single { it.id == "old-set" }.targetReps)
            assertEquals(4, logs.single { it.id != "old-set" }.stepIndex)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `plan is stored with a routine set, null for a free lift, and round-trips through push, pull and restore`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val routineSet = engine.logSet(sess.id, "u-1", "ex-1", 1, "standard", 0, 50.0, 9, restSeconds = 0, plan = plan).setLog
            val freeSet = engine.logSet(sess.id, "u-1", "ex-2", 1, "standard", 0, 40.0, 12, restSeconds = 0).setLog
            // A bad plan value is dropped, not the set.
            val badPlan = engine.logSet(
                sess.id, "u-1", "ex-1", 2, "standard", 0, 50.0, 8, restSeconds = 0,
                plan = SetPlan(targetReps = -1, targetWeightLb = Double.NaN, blockIndex = 0, stepIndex = 5)
            ).setLog
            assertEquals(SetPlan(null, null, 0, 5), planOf(badPlan))

            val stored = db.getSessionWithLogs(sess.id)!!.setLogs
            assertEquals(plan, planOf(stored.single { it.id == routineSet.id }))
            assertEquals(SetPlan.NONE, planOf(stored.single { it.id == freeSet.id }))
            assertEquals(plan, planOf(db.getRecentSetLogsForExercise("u-1", "ex-1").single { it.id == routineSet.id }))

            // Push: the plan goes on the wire, a free-lift set sends nulls.
            val push = db.collectSyncPushRequest()
            assertEquals(10, push.setLogs.single { it.id == routineSet.id }.targetReps)
            val wire = SwonalJson.encodeToString(SyncPushRequest.serializer(), push)
            assertTrue(wire.contains("\"targetReps\":10,\"targetWeightLb\":55.0,\"blockIndex\":1,\"stepIndex\":4"), wire)
            assertTrue(wire.contains("\"targetReps\":null"), wire)

            // Restore bundle keeps it, and restoring it into a fresh kiosk brings it back.
            val bundle = db.exportRestoreBundle()
            assertEquals(4, bundle.setLogs.single { it.id == routineSet.id }.stepIndex)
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
                val back = restored.getSessionWithLogs(sess.id)!!.setLogs
                assertEquals(plan, planOf(back.single { it.id == routineSet.id }))
                assertEquals(SetPlan.NONE, planOf(back.single { it.id == freeSet.id }))
            } finally {
                restored.close()
            }

            // Pull from an older server (no plan keys) and from a newer one.
            val oldServer = """{"serverTimeMs":10,"setLogs":[{"id":"srv-old","sessionId":"${sess.id}","exerciseId":"ex-1","setNumber":1,"weightLb":45.0,"repsCompleted":10,"volumeLb":450.0,"timestamp":"2026-11-02T10:00:00Z","updatedAtMs":10}]}"""
            val newServer = """{"serverTimeMs":20,"setLogs":[{"id":"srv-new","sessionId":"${sess.id}","exerciseId":"ex-2","setNumber":2,"weightLb":45.0,"repsCompleted":8,"volumeLb":360.0,"targetReps":8,"targetWeightLb":47.5,"blockIndex":2,"stepIndex":7,"timestamp":"2026-11-02T10:01:00Z","updatedAtMs":20}]}"""
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), oldServer))
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), newServer))
            val pulled = db.getSessionWithLogs(sess.id)!!.setLogs
            assertEquals(SetPlan.NONE, planOf(pulled.single { it.id == "srv-old" }))
            assertEquals(SetPlan(8, 47.5, 2, 7), planOf(pulled.single { it.id == "srv-new" }))
        } finally {
            db.close()
        }
    }

    @Test
    fun `forStep takes the step's target and its place in the flattened routine`() {
        val steps = Units.flattenTemplateBlocks(
            listOf(
                WorkoutBlock(items = listOf(WorkoutBlockItem("ex-1", sets = 2, targetReps = 10, targetWeightLb = 40.0))),
                WorkoutBlock(
                    blockType = "SUPERSET",
                    items = listOf(
                        WorkoutBlockItem("ex-2", sets = 2, targetReps = 8, targetWeightLb = 55.0),
                        WorkoutBlockItem("ex-1", sets = 2, targetReps = 12, targetWeightLb = 30.0)
                    )
                )
            )
        )
        // ex-1 ex-1 | ex-2 ex-1 ex-2 ex-1: index 3 is the superset's first ex-1 (same as the web's stepIndex).
        assertEquals(SetPlan(12, 30.0, 1, 3), SetPlan.forStep(steps[3], 3, "ex-1"))
        assertEquals(SetPlan(10, 40.0, 0, 0), SetPlan.forStep(steps[0], 0, "ex-1"))
        // Free lift, or a set of another exercise than the step's: no plan.
        assertEquals(SetPlan.NONE, SetPlan.forStep(null, 0, "ex-1"))
        assertEquals(SetPlan.NONE, SetPlan.forStep(steps[0], 0, "ex-2"))
    }

    @Test
    fun `forStep has no planned weight for an AUTO step`() {
        val steps = Units.flattenTemplateBlocks(
            listOf(
                WorkoutBlock(
                    items = listOf(
                        WorkoutBlockItem("ex-1", sets = 1, targetReps = 10, targetWeightLb = 45.0, autoWeight = true),
                        WorkoutBlockItem("ex-2", sets = 1, targetReps = 8, targetWeightLb = 50.0)
                    )
                )
            )
        )
        // The stored 45 lb is not a fixed plan for an AUTO step; the weight lifted is the set's own weightLb.
        assertEquals(SetPlan(10, null, 0, 0), SetPlan.forStep(steps[0], 0, "ex-1"))
        assertEquals(SetPlan(8, 50.0, 0, 1), SetPlan.forStep(steps[1], 1, "ex-2"))
    }

    @Test
    fun `sanitized drops only out-of-range values`() {
        assertEquals(plan, plan.sanitized())
        assertEquals(
            SetPlan(null, null, null, 3),
            SetPlan(targetReps = 5000, targetWeightLb = -1.0, blockIndex = -2, stepIndex = 3).sanitized()
        )
        assertEquals(SetPlan(0, 0.0, 0, 0), SetPlan(0, 0.0, 0, 0).sanitized())
    }

    private fun planOf(l: com.swonal.kiosk.model.SetLog) = SetPlan(l.targetReps, l.targetWeightLb, l.blockIndex, l.stepIndex)
}
