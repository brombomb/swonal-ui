package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path

/** A prepared session (a workout start that may still be refused) and sync. */
class PreparedSessionSyncDbTest {

    @TempDir
    lateinit var tempDir: Path

    private fun dbPath() = tempDir.resolve("kiosk.db").toFile().absolutePath

    /** Counts the session's row in the table itself, whatever its prepared state. */
    private suspend fun SwonalDatabase.rowCount(sessionId: String): Long = withDb { c ->
        c.prepare("SELECT COUNT(*) FROM workout_sessions WHERE id = ?").useStmt { s ->
            s.bindText(1, sessionId)
            if (s.step()) s.getLong(0) else 0L
        }
    }

    private suspend fun SwonalDatabase.logSet(sessionId: String, userId: String, exerciseId: String) =
        assertNotNull(
            insertSetAndEvaluatePr(
                sessionId = sessionId, effectiveUserId = userId, exerciseId = exerciseId,
                setNumber = 1, mode = "STANDARD", modifierPct = 0, weightLb = 20.0,
                repsCompleted = 10, volumeLb = 200.0, rpe = null, oneRepMaxEst = 26.0
            )
        )

    private suspend fun SwonalDatabase.pushedSessionIds() = collectSyncPushRequest().sessions.map { it.id }

    private suspend fun SwonalDatabase.sessionIds(userId: String) = listSessions(userId).map { it.id }

    @Test
    fun `a session saved clean isn't pushed until it is marked dirty`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val prepared = db.createSession(user.id, null, dirty = false)
            assertFalse(prepared.id in db.pushedSessionIds(), "a prepared session was pushed")
            db.markSessionDirty(prepared.id)
            assertTrue(prepared.id in db.pushedSessionIds(), "a marked session isn't pushed")
            // The default still saves a session as needing sync.
            val normal = db.createSession(user.id, null)
            assertTrue(normal.id in db.pushedSessionIds())
        } finally {
            db.close()
        }
    }

    @Test
    fun `discardPreparedSession drops only a clean session with no sets`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val exercise = db.createExercise(name = "Test Curl", muscleGroup = "Arms")

            val unused = db.createSession(user.id, null, dirty = false)
            db.discardPreparedSession(unused.id)
            assertFalse(unused.id in db.sessionIds(user.id), "the unused prepared session stayed")

            val marked = db.createSession(user.id, null, dirty = false)
            db.markSessionDirty(marked.id)
            db.discardPreparedSession(marked.id)
            assertTrue(marked.id in db.sessionIds(user.id), "a session marked for sync was dropped")

            val withSet = db.createSession(user.id, null, dirty = false)
            assertNotNull(
                db.insertSetAndEvaluatePr(
                    sessionId = withSet.id, effectiveUserId = user.id, exerciseId = exercise.id,
                    setNumber = 1, mode = "STANDARD", modifierPct = 0, weightLb = 20.0,
                    repsCompleted = 10, volumeLb = 200.0, rpe = null, oneRepMaxEst = 26.0
                )
            )
            // A set marks the session dirty; clear that to check the set guard on its own.
            db.markPushedClean(db.collectSyncPushRequest())
            db.discardPreparedSession(withSet.id)
            assertTrue(withSet.id in db.sessionIds(user.id), "a session with a set was dropped")
        } finally {
            db.close()
        }
    }

    @Test
    fun `discardUnusedSession keeps a session a finish completed`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            // Control: an empty session not yet synced is dropped.
            val unused = db.createSession(user.id, null)
            db.discardUnusedSession(unused.id)
            assertEquals(0L, db.rowCount(unused.id), "an unused session stayed")

            // A Finish completed it before the log that made it rolled back.
            val finished = db.createSession(user.id, null)
            assertNotNull(db.markSessionCompleted(finished.id))
            db.discardUnusedSession(finished.id)
            assertEquals(1L, db.rowCount(finished.id), "the completed session was dropped")
            assertNotNull(db.getSessionWithLogs(finished.id)!!.completedAt)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a prepared session is left out of listSessions until it is marked dirty or dropped`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val exercise = db.createExercise(name = "Test Curl", muscleGroup = "Arms")
            val normal = db.createSession(user.id, null)

            val marked = db.createSession(user.id, null, dirty = false)
            assertFalse(marked.id in db.sessionIds(user.id), "a prepared session was listed")
            assertFalse(marked.id in db.listSessions(null).map { it.id }, "a prepared session was listed for all lifters")
            assertTrue(normal.id in db.sessionIds(user.id))
            db.markSessionDirty(marked.id)
            assertTrue(marked.id in db.sessionIds(user.id), "a marked session isn't listed")

            val dropped = db.createSession(user.id, null, dirty = false)
            db.discardPreparedSession(dropped.id)
            assertFalse(dropped.id in db.sessionIds(user.id))
            assertNull(db.getSessionWithLogs(dropped.id), "the refused session's row stayed")

            // A set reached it, so discarding keeps the row: it is listed again.
            val kept = db.createSession(user.id, null, dirty = false)
            assertNotNull(
                db.insertSetAndEvaluatePr(
                    sessionId = kept.id, effectiveUserId = user.id, exerciseId = exercise.id,
                    setNumber = 1, mode = "STANDARD", modifierPct = 0, weightLb = 20.0,
                    repsCompleted = 10, volumeLb = 200.0, rpe = null, oneRepMaxEst = 26.0
                )
            )
            db.markPushedClean(db.collectSyncPushRequest())
            db.discardPreparedSession(kept.id)
            assertTrue(kept.id in db.sessionIds(user.id), "a kept session isn't listed")
        } finally {
            db.close()
        }
    }

    @Test
    fun `a prepared session is filtered before LIMIT so a page still fills`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val normal = db.createSession(user.id, null)
            // Make the prepared session strictly newer, so without the filter it would take the one slot.
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() <= t0) Thread.sleep(1)
            db.createSession(user.id, null, dirty = false)
            assertEquals(listOf(normal.id), db.listSessions(user.id, limit = 1).map { it.id })
        } finally {
            db.close()
        }
    }

    @Test
    fun `a prepared session left by a stopped run is dropped on the next open`() = runBlocking {
        val path = dbPath()
        val first = SwonalDatabase(path)
        val user = first.createUser("Bea")
        val orphan = first.createSession(user.id, null, dirty = false)
        first.close()

        val db = SwonalDatabase(path)
        try {
            assertFalse(orphan.id in db.sessionIds(user.id), "the orphan was listed after a restart")
            assertEquals(0L, db.rowCount(orphan.id), "the orphan's row stayed")
            assertFalse(orphan.id in db.pushedSessionIds(), "the orphan was pushed")
        } finally {
            db.close()
        }
    }

    @Test
    fun `a prepared session holding a set is admitted on the next open`() = runBlocking {
        val path = dbPath()
        val first = SwonalDatabase(path)
        val user = first.createUser("Bea")
        val exercise = first.createExercise(name = "Test Curl", muscleGroup = "Arms")
        // The set write admits it at once.
        val admitted = first.createSession(user.id, null, dirty = false)
        first.logSet(admitted.id, user.id, exercise.id)
        assertTrue(admitted.id in first.sessionIds(user.id), "a set didn't admit the prepared session")
        // A set that reached a still-prepared row (written directly, as the sweep's own case).
        val withRawSet = first.createSession(user.id, null, dirty = false)
        first.logSet(withRawSet.id, user.id, exercise.id)
        first.withDb { c -> c.execSQL("UPDATE workout_sessions SET prepared = 1, dirty_sync = 0 WHERE id = '${withRawSet.id}'") }
        assertFalse(withRawSet.id in first.sessionIds(user.id))
        first.close()

        val db = SwonalDatabase(path)
        try {
            for (id in listOf(admitted.id, withRawSet.id)) {
                assertTrue(id in db.sessionIds(user.id), "a session with a set isn't listed after a restart")
                assertTrue(id in db.pushedSessionIds(), "a session with a set isn't pushed after a restart")
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun `an admitted session already synced survives the next open`() = runBlocking {
        val path = dbPath()
        val first = SwonalDatabase(path)
        val user = first.createUser("Bea")
        val session = first.createSession(user.id, null, dirty = false)
        first.markSessionDirty(session.id)
        first.markPushedClean(first.collectSyncPushRequest())
        assertFalse(session.id in first.pushedSessionIds())
        first.close()

        val db = SwonalDatabase(path)
        try {
            assertTrue(session.id in db.sessionIds(user.id), "a synced empty session was swept")
            assertFalse(session.id in db.pushedSessionIds(), "a synced session was marked dirty again")
        } finally {
            db.close()
        }
    }

    @Test
    fun `an install without the prepared column keeps its sessions`() = runBlocking {
        val path = dbPath()
        val first = SwonalDatabase(path)
        val user = first.createUser("Bea")
        val session = first.createSession(user.id, null)
        first.markPushedClean(first.collectSyncPushRequest())
        first.close()
        BundledSQLiteDriver().open(path).apply {
            execSQL("ALTER TABLE workout_sessions DROP COLUMN prepared;")
            close()
        }

        val db = SwonalDatabase(path)
        try {
            assertEquals(listOf(session.id), db.sessionIds(user.id))
            assertFalse(session.id in db.pushedSessionIds())
        } finally {
            db.close()
        }
    }

    @Test
    fun `a failed discard keeps the session hidden until the next open drops it`() = runBlocking {
        val path = dbPath()
        val first = SwonalDatabase(path)
        val user = first.createUser("Bea")
        val prepared = first.createSession(user.id, null, dirty = false)
        first.beforePreparedDiscardForTest = { throw IOException("disk") }
        assertThrows<IOException> { runBlocking { first.discardPreparedSession(prepared.id) } }
        first.beforePreparedDiscardForTest = null
        assertFalse(prepared.id in first.sessionIds(user.id), "a session whose discard failed was listed")
        assertFalse(prepared.id in first.pushedSessionIds(), "a session whose discard failed was pushed")
        assertEquals(1L, first.rowCount(prepared.id))
        first.close()

        val db = SwonalDatabase(path)
        try {
            assertEquals(0L, db.rowCount(prepared.id), "the next open didn't drop it")
        } finally {
            db.close()
        }
    }

    @Test
    fun `a session whose mark failed is admitted by its first set or its finish`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val exercise = db.createExercise(name = "Test Curl", muscleGroup = "Arms")
            db.beforeMarkSessionDirtyForTest = { throw IOException("disk") }
            val bySet = db.createSession(user.id, null, dirty = false)
            val byFinish = db.createSession(user.id, null, dirty = false)
            assertThrows<IOException> { runBlocking { db.markSessionDirty(bySet.id) } }
            assertThrows<IOException> { runBlocking { db.markSessionDirty(byFinish.id) } }
            db.beforeMarkSessionDirtyForTest = null
            for (id in listOf(bySet.id, byFinish.id)) {
                assertFalse(id in db.sessionIds(user.id), "a session whose mark failed was listed")
                assertFalse(id in db.pushedSessionIds(), "a session whose mark failed was pushed")
            }

            db.logSet(bySet.id, user.id, exercise.id)
            assertTrue(bySet.id in db.sessionIds(user.id), "its first set didn't admit it")
            assertTrue(bySet.id in db.pushedSessionIds(), "its first set didn't mark it for sync")

            assertNotNull(db.markSessionCompleted(byFinish.id))
            assertTrue(byFinish.id in db.sessionIds(user.id), "its finish didn't admit it")
            assertTrue(byFinish.id in db.pushedSessionIds(), "its finish didn't mark it for sync")
        } finally {
            db.close()
        }
    }

    @Test
    fun `a prepared session is left out of the restore bundle`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val normal = db.createSession(user.id, null)
            val prepared = db.createSession(user.id, null, dirty = false)
            val ids = db.exportRestoreBundle().sessions.map { it.id }
            assertTrue(normal.id in ids)
            assertFalse(prepared.id in ids, "a prepared session was in the restore bundle")
            db.markSessionDirty(prepared.id)
            assertTrue(prepared.id in db.exportRestoreBundle().sessions.map { it.id })
        } finally {
            db.close()
        }
    }

    @Test
    fun `listing sessions while prepared sessions are marked and dropped never fails`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Bea")
            val kept = db.createSession(user.id, null)
            val churn = async(Dispatchers.IO) {
                repeat(100) { i ->
                    val p = db.createSession(user.id, null, dirty = false)
                    if (i % 2 == 0) db.markSessionDirty(p.id) else db.discardPreparedSession(p.id)
                }
            }
            val lister = async(Dispatchers.IO) {
                while (!churn.isCompleted) {
                    assertTrue(kept.id in db.listSessions(user.id, limit = 500).map { it.id })
                }
            }
            churn.await()
            lister.await()
            assertEquals(51, db.listSessions(user.id, limit = 500).size)
        } finally {
            db.close()
        }
    }
}
