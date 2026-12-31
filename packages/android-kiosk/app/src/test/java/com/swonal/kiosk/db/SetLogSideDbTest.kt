package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.achievements.awardWorkoutsUnlocked
import com.swonal.kiosk.db.achievements.exercisesUnlocked
import com.swonal.kiosk.db.history.LastTimeQueries
import com.swonal.kiosk.db.history.LastTimeSet
import com.swonal.kiosk.db.history.exerciseChartPoints
import com.swonal.kiosk.db.history.historyMostDoneExercise
import com.swonal.kiosk.db.history.historySetsPerMuscleGroup
import com.swonal.kiosk.db.history.historyTotals
import com.swonal.kiosk.db.history.historyWorkoutSets
import com.swonal.kiosk.db.history.historyWorkouts
import com.swonal.kiosk.db.history.muscleReadiness
import com.swonal.kiosk.db.history.workoutDetail
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.model.SetPlan
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** set_logs.side: which side of a one-side move's set (1 or 2), stored, synced and upgraded in place. */
class SetLogSideDbTest {

    @TempDir
    lateinit var tempDir: Path

    private val seed = """
        {
          "users": [ { "id": "u-1", "name": "Alex", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-pallof", "name": "Pallof Press", "muscleGroup": "Core", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": true, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
            { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
          ]
        }
    """.trimIndent()

    private fun columns(path: String): List<String> = BundledSQLiteDriver().open(path).let { c ->
        val out = mutableListOf<String>()
        c.prepare("PRAGMA table_info(set_logs)").useStmt { s -> while (s.step()) out += s.getText(1) }
        c.close()
        out
    }

    @Test
    fun `a database from before the side column gets it once, and its old sets read as no side`() = runBlocking {
        val path = tempDir.resolve("pre-side.db").toFile().absolutePath
        val sessionId: String
        SwonalDatabase(path, PlaintextTestCipher).let { db ->
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            sessionId = db.createSession("u-1", null).id
            db.close()
        }
        // set_logs as main had it (with the plan columns, without side), with one unsynced set.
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
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, mode, modifier_pct, weight_lb, reps_completed, volume_lb, rpe, timestamp, updated_at_ms, dirty_sync, target_reps, step_index) " +
                    "VALUES ('old-set', '$sessionId', 'ex-pallof', 1, 'standard', 0, 20.0, 10, 200.0, NULL, '2026-11-01T10:00:00Z', 42, 1, 10, 0)"
            )
            close()
        }
        assertTrue("side" !in columns(path))

        SwonalDatabase(path, PlaintextTestCipher).let { db ->
            val old = db.getSessionWithLogs(sessionId)!!.setLogs.single()
            assertEquals(10, old.targetReps)
            assertNull(old.side)
            assertNull(db.collectSyncPushRequest().setLogs.single { it.id == "old-set" }.side)
            val outcome = db.insertSetAndEvaluatePr(
                sessionId, "u-1", "ex-pallof", 1, "standard", 0, 20.0, 10, 200.0, null, 26.7,
                SetPlan(targetReps = 10, targetWeightLb = 20.0, blockIndex = 0, stepIndex = 1, side = 2)
            )!!
            assertEquals(2, outcome.setLog.side)
            db.close()
        }
        assertEquals(1, columns(path).count { it == "side" })

        // Opening it again adds nothing and keeps the values.
        SwonalDatabase(path, PlaintextTestCipher).let { db ->
            val logs = db.getSessionWithLogs(sessionId)!!.setLogs
            assertEquals(listOf(null, 2), logs.sortedBy { it.stepIndex }.map { it.side })
            db.close()
        }
        assertEquals(1, columns(path).count { it == "side" })
    }

    @Test
    fun `a database an earlier per-side build made keeps its sides and gets the columns added since`() = runBlocking {
        val path = tempDir.resolve("old-per-side.db").toFile().absolutePath
        val sessionId: String
        SwonalDatabase(path, PlaintextTestCipher).let { db ->
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            sessionId = db.createSession("u-1", null).id
            for (side in 1..2) db.insertSetAndEvaluatePr(
                sessionId, "u-1", "ex-pallof", 1, "standard", 0, 20.0, 10, 200.0, null, 26.7,
                SetPlan(targetReps = 10, targetWeightLb = 20.0, blockIndex = 0, stepIndex = side - 1, side = side)
            )
            db.close()
        }
        // That build had `side` last, without the lighter reps' columns.
        BundledSQLiteDriver().open(path).apply {
            execSQL("ALTER TABLE set_logs DROP COLUMN assisted_reps")
            execSQL("ALTER TABLE set_logs DROP COLUMN assisted_volume_lb")
            close()
        }
        assertTrue("side" in columns(path) && "assisted_reps" !in columns(path))
        repeat(2) {
            SwonalDatabase(path, PlaintextTestCipher).let { db ->
                val logs = db.getSessionWithLogs(sessionId)!!.setLogs.sortedBy { it.stepIndex }
                assertEquals(listOf(1, 2), logs.map { it.side })
                assertEquals(listOf(10, 10), logs.map { it.repsCompleted })
                assertEquals(listOf(1, 2), db.collectSyncPushRequest().setLogs.sortedBy { it.stepIndex }.map { it.side })
                db.close()
            }
        }
        assertEquals(1, columns(path).count { it == "side" })
        assertTrue("assisted_reps" in columns(path))
    }

    @Test
    fun `side is stored, shown in history and round-trips through push, restore and pull`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            val side1 = engine.logSet(sess.id, "u-1", "ex-pallof", 1, "standard", 0, 20.0, 10, restSeconds = 0,
                plan = SetPlan(10, 20.0, 0, 0, side = 1)).setLog
            val side2 = engine.logSet(sess.id, "u-1", "ex-pallof", 1, "standard", 0, 20.0, 9, restSeconds = 0,
                plan = SetPlan(10, 20.0, 0, 1, side = 2)).setLog
            val row = engine.logSet(sess.id, "u-1", "ex-row", 1, "standard", 0, 40.0, 12, restSeconds = 0).setLog
            // A side other than 1 or 2 is dropped, not the set.
            val odd = engine.logSet(sess.id, "u-1", "ex-pallof", 2, "standard", 0, 20.0, 8, restSeconds = 0,
                plan = SetPlan(side = 3)).setLog
            assertEquals(listOf(1, 2, null, null), listOf(side1.side, side2.side, row.side, odd.side))

            val stored = db.getSessionWithLogs(sess.id)!!.setLogs.associateBy { it.id }
            assertEquals(1, stored.getValue(side1.id).side)
            assertEquals(2, stored.getValue(side2.id).side)
            assertNull(stored.getValue(row.id).side)
            assertEquals(2, db.getRecentSetLogsForExercise("u-1", "ex-pallof").single { it.id == side2.id }.side)
            assertEquals(
                mapOf(side1.id to 1, side2.id to 2, row.id to null, odd.id to null),
                db.historyWorkoutSets(sess.id, "u-1").associate { it.id to it.side }
            )

            // Push: on the wire next to the rest of the plan.
            val push = db.collectSyncPushRequest()
            assertEquals(2, push.setLogs.single { it.id == side2.id }.side)
            val wire = SwonalJson.encodeToString(SyncPushRequest.serializer(), push)
            assertTrue(wire.contains("\"stepIndex\":1,\"side\":2"), wire)

            // Restore bundle into a fresh kiosk.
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
                val back = restored.getSessionWithLogs(sess.id)!!.setLogs.associateBy { it.id }
                assertEquals(1, back.getValue(side1.id).side)
                assertEquals(2, back.getValue(side2.id).side)
                assertNull(back.getValue(row.id).side)
            } finally {
                restored.close()
            }

            // Pull: an older server (no side key), a newer one, and a value that isn't a side.
            val pull = """{"serverTimeMs":20,"setLogs":[
                {"id":"srv-old","sessionId":"${sess.id}","exerciseId":"ex-pallof","setNumber":3,"weightLb":20.0,"repsCompleted":10,"volumeLb":200.0,"timestamp":"2026-11-02T10:00:00Z","updatedAtMs":10},
                {"id":"srv-new","sessionId":"${sess.id}","exerciseId":"ex-pallof","setNumber":3,"weightLb":20.0,"repsCompleted":10,"volumeLb":200.0,"stepIndex":5,"side":2,"timestamp":"2026-11-02T10:01:00Z","updatedAtMs":20},
                {"id":"srv-bad","sessionId":"${sess.id}","exerciseId":"ex-pallof","setNumber":4,"weightLb":20.0,"repsCompleted":10,"volumeLb":200.0,"side":7,"timestamp":"2026-11-02T10:02:00Z","updatedAtMs":20}
            ]}"""
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), pull))
            val pulled = db.getSessionWithLogs(sess.id)!!.setLogs.associateBy { it.id }
            assertNull(pulled.getValue("srv-old").side)
            assertEquals(2, pulled.getValue("srv-new").side)
            assertNull(pulled.getValue("srv-bad").side)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a lone side of one exercise or workout never pairs with another's`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            suspend fun log(session: String, exercise: String, side: Int) {
                engine.logSet(session, "u-1", exercise, 1, "standard", 0, 20.0, 10, restSeconds = 0, plan = SetPlan(side = side))
                delay(5)
            }
            // Side 1 of one move and Side 2 of another: two sets, each with a side skipped.
            val first = engine.createSession("u-1").id
            log(first, "ex-pallof", 1)
            log(first, "ex-row", 2)
            val done = engine.completeSession(first)!!
            val until = Long.MAX_VALUE / 4
            assertEquals(2, db.historyWorkouts("u-1", 0, until).single().sets)
            assertEquals(2, db.historyWorkouts("u-1", 0, until).single().exerciseCount)
            assertEquals(2, db.workoutDetail(first, "u-1")!!.summary.sets)
            assertEquals(2, db.withDb { c -> awardWorkoutsUnlocked(c, "u-1", exercisesUnlocked(c)) }.single().sets)
            assertEquals(2, PerSide.loggedSetCount(done.setLogs))

            // Side 2 of the Pallof alone in a later workout doesn't complete the first one's Side 1.
            val second = engine.createSession("u-1").id
            log(second, "ex-pallof", 2)
            engine.completeSession(second)
            assertEquals(mapOf("Core" to 2, "Back" to 1), db.historySetsPerMuscleGroup("u-1", 0, until))
            assertEquals(2, db.historyMostDoneExercise("u-1")!!.sets)
        } finally {
            db.close()
        }
    }

    @Test
    fun `history, awards, muscle readiness and exports count two sides as one set`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            suspend fun log(exercise: String, n: Int, reps: Int, side: Int?, lighter: Int? = null) = engine.logSet(
                sess.id, "u-1", exercise, n, if (lighter == null) "standard" else "spotter", 0, 20.0, reps, restSeconds = 0,
                assistedReps = lighter, plan = SetPlan(side = side)
            ).setLog.also { delay(5) }
            // Two Pallof sets, both sides each (set 2's Side 2 with 3 lighter reps after its 5 full ones), and one Row set.
            log("ex-pallof", 1, 10, 1)
            log("ex-pallof", 1, 9, 2)
            log("ex-pallof", 2, 8, 1)
            val lighterSide = log("ex-pallof", 2, 5, 2, lighter = 3)
            log("ex-row", 1, 12, null)
            assertEquals(listOf(2, 5, 3), listOf(lighterSide.side, lighterSide.repsCompleted, lighterSide.assistedReps))
            engine.completeSession(sess.id)

            val until = Long.MAX_VALUE / 4
            val summary = db.historyWorkouts("u-1", 0, until).single()
            assertEquals(3, summary.sets)
            assertEquals(10 + 9 + 8 + 5 + 3 + 12, summary.reps) // reps and volume add both sides
            assertEquals(3, db.historyTotals("u-1", 0, until).sets)
            assertEquals(mapOf("Core" to 2, "Back" to 1), db.historySetsPerMuscleGroup("u-1", 0, until))
            assertEquals(3, db.workoutDetail(sess.id, "u-1")!!.summary.sets)
            assertEquals(2, db.exerciseChartPoints("u-1", "ex-pallof").single().setCount)
            val award = db.withDb { c -> awardWorkoutsUnlocked(c, "u-1", exercisesUnlocked(c)) }.single()
            assertEquals(3, award.sets)
            val readiness = db.muscleReadiness("u-1", System.currentTimeMillis() + 60_000)
            assertEquals(2.0, readiness.muscles.single { it.group == "Core" }.weightedSets)

            val last = LastTimeQueries.lastTime(db, "u-1", "ex-pallof", excludeSessionId = null)!!
            assertEquals(listOf(LastTimeSet(20.0, 10, 9), LastTimeSet(20.0, 8, 5)), last.sets)

            val csv = engine.exportSessionsCsv("u-1").trim().lines()
            assertEquals("Side", csv.first().split(',').last())
            assertEquals(listOf("", "1", "1", "2", "2"), csv.drop(1).map { it.split(',').last() }.sorted())
        } finally {
            db.close()
        }
    }

    @Test
    fun `the overload hint reads both sides as one set, at the weaker side`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            suspend fun log(n: Int, reps: Int, side: Int) {
                engine.logSet(sess.id, "u-1", "ex-pallof", n, "standard", 0, 20.0, reps, restSeconds = 0, plan = SetPlan(side = side))
                delay(5) // sets are read newest first by their time
            }
            suspend fun ready() = engine.getOverloadSuggestion("u-1", "ex-pallof")!!.ready
            log(1, 8, 1)
            log(1, 8, 2)
            assertEquals(false, ready(), "one set of 8 + 8 is not two strong sets")
            log(2, 12, 1)
            assertEquals(false, ready(), "Side 2 is still to come")
            log(2, 6, 2)
            assertEquals(false, ready(), "Side 2 managed only 6")
            log(3, 12, 1)
            log(3, 10, 2)
            assertEquals(true, ready())
        } finally {
            db.close()
        }
    }

    @Test
    fun `last time pairs sides lifted Side 2 first, and a 0-rep side never pairs across sets`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            suspend fun log(n: Int, reps: Int, side: Int) {
                engine.logSet(sess.id, "u-1", "ex-pallof", n, "standard", 0, 20.0, reps, restSeconds = 0, plan = SetPlan(side = side))
                delay(5)
            }
            // Side 2 first for two sets, then a set whose Side 1 got no reps and one whose Side 2 got none.
            log(1, 8, 2)
            log(1, 10, 1)
            log(1, 7, 2)
            log(1, 9, 1)
            log(1, 0, 1)
            log(1, 6, 2)
            log(1, 5, 1)
            log(1, 0, 2)
            engine.completeSession(sess.id)
            val last = LastTimeQueries.lastTime(db, "u-1", "ex-pallof", excludeSessionId = null)!!
            assertEquals(
                listOf(LastTimeSet(20.0, 10, 8), LastTimeSet(20.0, 9, 7), LastTimeSet(20.0, 6), LastTimeSet(20.0, 5)),
                last.sets
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `last time pairs a set's own sides even when history edits gave them different weights`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            // Set 1 (20 then 25 lb) and set 2 (25 then 20 lb), as after editing each set's Side 2.
            for ((n, lb, reps, side) in listOf(
                Row(1, 20.0, 10, 1), Row(1, 25.0, 8, 2), Row(2, 25.0, 7, 1), Row(2, 20.0, 9, 2)
            )) {
                engine.logSet(sess.id, "u-1", "ex-pallof", n, "standard", 0, lb, reps, restSeconds = 0, plan = SetPlan(side = side))
                delay(5)
            }
            engine.completeSession(sess.id)
            assertEquals(
                listOf(LastTimeSet(20.0, 10), LastTimeSet(25.0, 8), LastTimeSet(25.0, 7), LastTimeSet(20.0, 9)),
                LastTimeQueries.lastTime(db, "u-1", "ex-pallof", excludeSessionId = null)!!.sets
            )
        } finally {
            db.close()
        }
    }

    private data class Row(val set: Int, val lb: Double, val reps: Int, val side: Int)

    @Test
    fun `the overload hint reads enough sets to pair sides lifted Side 2 first`() = runBlocking {
        val db = SwonalDatabase(":memory:", PlaintextTestCipher)
        val engine = LocalWorkoutEngine(db)
        try {
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val sess = engine.createSession("u-1")
            // Two weak sets (Side 2, then Side 1), then a strong Side 2 whose Side 1 is still to come.
            for ((side, reps) in listOf(2 to 5, 1 to 5, 2 to 5, 1 to 5, 2 to 12)) {
                engine.logSet(sess.id, "u-1", "ex-pallof", 1, "standard", 0, 20.0, reps, restSeconds = 0, plan = SetPlan(side = side))
                delay(5)
            }
            val hint = engine.getOverloadSuggestion("u-1", "ex-pallof")!!
            assertEquals(12, hint.lastReps)
            assertEquals(false, hint.ready)
        } finally {
            db.close()
        }
    }
}
