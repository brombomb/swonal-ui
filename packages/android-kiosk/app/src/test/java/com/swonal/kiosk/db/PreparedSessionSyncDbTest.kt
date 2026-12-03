package com.swonal.kiosk.db

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** A prepared session (a workout start that may still be refused) and sync. */
class PreparedSessionSyncDbTest {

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
}
