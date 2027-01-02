package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.history.historyWorkoutSets
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.util.PlaintextTestCipher
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SetLogTutDbTest {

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

    @Test
    fun `migrates existing database without time_under_tension_sec and round-trips through engine history and sync`() = runBlocking {
        val dbPath = tempDir.resolve("tut-legacy.db").toFile().absolutePath
        val sessionId: String

        SwonalDatabase(dbPath, PlaintextTestCipher).let { db ->
            db.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
            val engine = LocalWorkoutEngine(db)
            sessionId = db.createSession("u-1", null).id
            engine.logSet(
                sessionId = sessionId,
                userId = "u-1",
                exerciseId = "ex-1",
                setNumber = 1,
                mode = "standard",
                modifierPct = 0,
                weightLb = 50.0,
                repsCompleted = 10,
                rpe = null,
                restSeconds = 0
            )
            db.close()
        }

        // Drop time_under_tension_sec to simulate an older install before this column existed
        BundledSQLiteDriver().open(dbPath).use { c ->
            c.execSQL("ALTER TABLE set_logs DROP COLUMN time_under_tension_sec")
        }

        // Reopen: ensureColumnUnlocked should re-add time_under_tension_sec idempotently
        val db = SwonalDatabase(dbPath, PlaintextTestCipher)
        try {
            val existing = db.getSessionWithLogs(sessionId)!!
            assertEquals(1, existing.setLogs.size)
            assertNull(existing.setLogs[0].timeUnderTensionSec)

            val engine = LocalWorkoutEngine(db)
            val logged = engine.logSet(
                sessionId = sessionId,
                userId = "u-1",
                exerciseId = "ex-1",
                setNumber = 2,
                mode = "standard",
                modifierPct = 0,
                weightLb = 55.0,
                repsCompleted = 8,
                rpe = 8.0,
                restSeconds = 0,
                timeUnderTensionSec = 42
            )
            assertEquals(42, logged.setLog.timeUnderTensionSec)

            // Verify read-back via session logs, recent logs, and history query
            val reloaded = db.getSessionWithLogs(sessionId)!!
            assertEquals(42, reloaded.setLogs.single { it.id == logged.setLog.id }.timeUnderTensionSec)
            val recent = db.getRecentSetLogsForExercise("u-1", "ex-1", limit = 4)
            assertEquals(42, recent.single { it.id == logged.setLog.id }.timeUnderTensionSec)
            val historySets = db.historyWorkoutSets(sessionId, "u-1")
            assertEquals(42, historySets.single { it.id == logged.setLog.id }.timeUnderTensionSec)

            // Verify sync push collection carries timeUnderTensionSec
            val push = db.collectSyncPushRequest(deviceId = "test-kiosk")
            val pushed = push.setLogs.single { it.id == logged.setLog.id }
            assertEquals(42, pushed.timeUnderTensionSec)

            // Verify sync pull merge restores timeUnderTensionSec into a fresh database
            val peerPath = tempDir.resolve("tut-peer.db").toFile().absolutePath
            val peerDb = SwonalDatabase(peerPath, PlaintextTestCipher)
            try {
                peerDb.seedIfEmpty(seed, includeDemoUsersAndRoutines = true)
                peerDb.applyPulledSync(
                    SyncPullResponse(
                        serverTimeMs = System.currentTimeMillis(),
                        sessions = push.sessions,
                        setLogs = push.setLogs
                    )
                )
                val peerSession = peerDb.getSessionWithLogs(sessionId)!!
                assertEquals(42, peerSession.setLogs.single { it.id == logged.setLog.id }.timeUnderTensionSec)
            } finally {
                peerDb.close()
            }
        } finally {
            db.close()
        }
    }
}
