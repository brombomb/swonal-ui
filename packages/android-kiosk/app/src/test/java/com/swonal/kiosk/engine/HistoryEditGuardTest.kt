package com.swonal.kiosk.engine

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.InProgressWorkouts
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.db.history.undoHistoryEdit
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** History edits vs changes of the engine's active workout (design §13, PR 15). */
class HistoryEditGuardTest {

    private class Fixture(val engine: LocalWorkoutEngine, val alex: String, val ex: String) {
        val db: SwonalDatabase get() = engine.db
    }

    private fun fixture(): Fixture = runBlocking {
        val engine = LocalWorkoutEngine(SwonalDatabase(":memory:"))
        val alex = engine.db.createUser("Alex").id
        val ex = engine.db.createExercise("Guard Press", "Chest").id
        Fixture(engine, alex, ex)
    }

    /** A workout with one set, made active (as a workout start does). */
    private fun Fixture.startWorkout(): String = runBlocking {
        val session = engine.createSession(alex)
        engine.logSet(session.id, alex, ex, 1, weightLb = 100.0, repsCompleted = 5, restSeconds = 0)
        session.id
    }

    @Test
    fun `an activation waits for a History change in progress, which saw the workout before it`() = runBlocking {
        val f = fixture()
        val old = f.startWorkout()
        val current = f.startWorkout() // old is a past workout now
        val asked = CountDownLatch(1)
        // Fires as the activation asks for the guard: it really goes through the guard.
        f.engine.activeWorkoutGuard.beforeActivatingForTest = { asked.countDown() }
        var activator: Thread? = null
        // The engine's own guard, with a pause inside it: another thread makes the old workout active.
        val paused = object : InProgressWorkouts {
            override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T =
                f.engine.inProgressWorkouts.whileHeld { ids ->
                    activator = Thread { f.engine.setActiveSession(old) }.apply { start() }
                    assertTrue(asked.await(5, TimeUnit.SECONDS), "the activation must ask for the guard")
                    // Waiting on the guard's monitor (BLOCKED), not merely not scheduled yet.
                    val deadline = System.currentTimeMillis() + 5_000
                    while (activator!!.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) Thread.yield()
                    assertEquals(Thread.State.BLOCKED, activator!!.state, "the activation must wait for the History change")
                    assertEquals(current, f.engine.getSessionState().activeSessionId, "the activation must wait for the History change")
                    assertEquals(setOf(current), ids)
                    block(ids)
                }
        }

        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistoryWorkout(old, paused).status)
        activator!!.join(5_000)
        assertFalse(activator!!.isAlive)
        // The raw setter only publishes; every caller that names an existing workout goes through
        // activateSessionIfLive or restoreActiveSessionIfStill, which check it (tests below).
        assertEquals(old, f.engine.getSessionState().activeSessionId)
    }

    @Test
    fun `a workout deleted while its activation waits is not made active`() = runBlocking {
        val f = fixture()
        val old = f.startWorkout()
        val current = f.startWorkout()
        var activated: Boolean? = null
        var activator: Thread? = null
        val paused = object : InProgressWorkouts {
            override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T =
                f.engine.inProgressWorkouts.whileHeld { ids ->
                    // Asked for inside the History change: it can't run until the change is done, and
                    // whenever it runs after it, it sees the deletion.
                    activator = Thread { activated = runBlocking { f.engine.activateSessionIfLive(old) } }.apply { start() }
                    block(ids)
                }
        }

        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistoryWorkout(old, paused).status)
        activator!!.join(5_000)
        assertEquals(false, activated)
        assertEquals(current, f.engine.getSessionState().activeSessionId)
    }

    @Test
    fun `a new workout deleted before it is activated is not made active`() = runBlocking {
        val f = fixture()
        val current = f.startWorkout()
        val created = f.db.createSession(f.alex, null).id
        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistoryWorkout(created, activeSessionId = current).status)

        assertFalse(f.engine.activateSessionIfLive(created))
        assertEquals(current, f.engine.getSessionState().activeSessionId)
        assertTrue(f.engine.activateSessionIfLive(current))
    }

    @Test
    fun `the held workout is the one in the state a start puts back`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val (hold, before) = f.engine.holdActiveWorkout()
        assertEquals(shown, before.activeSessionId)
        assertEquals(setOf(shown), f.engine.activeWorkoutGuard.heldIds())
        hold.release()
    }

    @Test
    fun `a finishing workout stays held after it stops being active`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val (hold, _) = f.engine.holdActiveWorkout() // as Finish does, before leaving the workout
        f.engine.clearActiveSessionIf(shown)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistoryWorkout(shown).status)
        f.engine.completeSession(shown)
        hold.release()
        assertEquals(HistoryEditStatus.DONE, f.engine.deleteHistoryWorkout(shown).status)
    }

    @Test
    fun `a History change after an activation sees the new active workout`() = runBlocking {
        val f = fixture()
        val old = f.startWorkout()
        f.startWorkout()
        f.engine.setActiveSession(old)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistoryWorkout(old).status)
    }

    @Test
    fun `a workout start holds the workout it may put back, then restores it`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val (hold, _) = f.engine.holdActiveWorkout()
        val created = f.engine.createSession(f.alex).id // the start made a new workout active

        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistoryWorkout(shown).status)
        assertTrue(f.engine.restoreActiveSessionIfStill(created, shown))
        assertEquals(shown, f.engine.getSessionState().activeSessionId)
        hold.release()
        assertEquals(emptySet<String>(), f.engine.activeWorkoutGuard.heldIds())
    }

    @Test
    fun `a released hold lets History change the old workout`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val (hold, _) = f.engine.holdActiveWorkout()
        f.engine.createSession(f.alex) // the start applied
        hold.release()
        hold.release() // a second release does nothing
        assertEquals(HistoryEditStatus.DONE, f.engine.deleteHistoryWorkout(shown).status)
    }

    @Test
    fun `restoring a workout deleted meanwhile brings it back, in progress`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val created = f.engine.createSession(f.alex).id // shown is not active (and not held, as a pull ignores holds)
        assertEquals(HistoryEditStatus.DONE, f.engine.deleteHistoryWorkout(shown).status)

        assertTrue(f.engine.restoreActiveSessionIfStill(created, shown))
        assertEquals(shown, f.engine.getSessionState().activeSessionId)
        // Live again: History treats it as in progress, not as deleted.
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistoryWorkout(shown).status)
    }

    @Test
    fun `a restore whose commit fails publishes nothing, and a retry restores`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val blair = f.db.createUser("Blair").id
        val created = f.engine.createSession(blair).id
        assertEquals(HistoryEditStatus.DONE, f.engine.deleteHistoryWorkout(shown).status) // as a pull would
        f.engine.activeWorkoutGuard.beforeActivationCommitForTest = { throw IllegalStateException("disk full") }

        assertTrue(runCatching { f.engine.restoreActiveSessionIfStill(created, shown, f.alex) }.isFailure)
        // Rolled back in SQLite and never published by the engine.
        assertEquals(created, f.engine.getSessionState().activeSessionId)
        assertEquals(blair, f.engine.getSessionState().activeUserId)
        assertEquals(blair, f.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
        assertEquals(HistoryEditStatus.NOT_FOUND, f.engine.deleteHistoryWorkout(shown).status) // still deleted

        f.engine.activeWorkoutGuard.beforeActivationCommitForTest = null
        assertTrue(f.engine.restoreActiveSessionIfStill(created, shown, f.alex))
        assertEquals(shown, f.engine.getSessionState().activeSessionId)
        assertEquals(f.alex, f.engine.getSessionState().activeUserId)
    }

    @Test
    fun `an activation whose commit fails publishes nothing`() = runBlocking {
        val f = fixture()
        val current = f.startWorkout()
        val blair = f.db.createUser("Blair").id
        f.engine.activeWorkoutGuard.beforeActivationCommitForTest = { throw IllegalStateException("disk full") }
        assertTrue(runCatching { f.engine.createSession(blair) }.isFailure)
        f.engine.activeWorkoutGuard.beforeActivationCommitForTest = null
        assertEquals(current, f.engine.getSessionState().activeSessionId)
        assertEquals(f.alex, f.engine.getSessionState().activeUserId)
        assertEquals(f.alex, f.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
    }

    @Test
    fun `restoring a workout that doesn't exist leaves no active workout`() = runBlocking {
        val f = fixture()
        f.startWorkout()
        val created = f.engine.createSession(f.alex).id
        assertTrue(f.engine.restoreActiveSessionIfStill(created, "no-such-workout"))
        assertNull(f.engine.getSessionState().activeSessionId)
    }

    @Test
    fun `a restore after the deletion was undone puts the workout back`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val created = f.engine.createSession(f.alex).id
        val deleted = f.engine.deleteHistoryWorkout(shown)
        assertEquals(HistoryEditStatus.DONE, f.db.undoHistoryEdit(deleted.undo!!, activeSessionId = created))

        assertTrue(f.engine.restoreActiveSessionIfStill(created, shown))
        assertEquals(shown, f.engine.getSessionState().activeSessionId)
    }

    @Test
    fun `a restore does nothing once another workout became active`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val created = f.engine.createSession(f.alex).id
        val other = f.engine.createSession(f.alex).id
        assertFalse(f.engine.restoreActiveSessionIfStill(created, shown))
        assertEquals(other, f.engine.getSessionState().activeSessionId)
    }

    @Test
    fun `a workout held by id is refused until released`() = runBlocking {
        val f = fixture()
        val old = f.startWorkout()
        f.startWorkout()
        val hold = f.engine.holdWorkout(old)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistoryWorkout(old).status)
        hold.release()
        assertEquals(HistoryEditStatus.DONE, f.engine.deleteHistoryWorkout(old).status)
        f.engine.holdWorkout(null).release() // no workout: holds nothing
    }

    @Test
    fun `createSession fails, without activating or switching lifter, when its workout is deleted first`() = runBlocking {
        val f = fixture()
        val current = f.startWorkout()
        val blair = f.db.createUser("Blair").id
        f.engine.afterSessionCreatedForTest = { id -> f.db.deleteHistoryWorkout(id, activeSessionId = current) }
        val thrown = runCatching { f.engine.createSession(blair) }.exceptionOrNull()
        assertTrue(thrown is WorkoutDeletedException)
        assertEquals(current, f.engine.getSessionState().activeSessionId)
        assertEquals(f.alex, f.engine.getSessionState().activeUserId)
        assertEquals(f.alex, f.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
    }

    @Test
    fun `a started workout and its lifter become active together`() = runBlocking {
        val f = fixture()
        f.startWorkout()
        val blair = f.db.createUser("Blair").id
        val seen = mutableListOf<Pair<String, String?>>()
        f.engine.beforeSessionStatePublishForTest = {
            val s = f.engine.getSessionState()
            seen += s.activeUserId to s.activeSessionId
        }
        val created = f.engine.createSession(blair).id
        f.engine.beforeSessionStatePublishForTest = null
        // One state change: never Blair with the old workout.
        assertEquals(listOf(blair to created), seen)
        assertEquals(blair, f.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
    }

    @Test
    fun `a restore puts the lifter back with the workout, never over a newer start`() = runBlocking {
        val f = fixture()
        val shown = f.startWorkout()
        val blair = f.db.createUser("Blair").id
        val created = f.engine.createSession(blair).id
        assertTrue(f.engine.restoreActiveSessionIfStill(created, shown, f.alex))
        assertEquals(shown, f.engine.getSessionState().activeSessionId)
        assertEquals(f.alex, f.engine.getSessionState().activeUserId)
        assertEquals(f.alex, f.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))

        // A stale restore (another start took over) changes neither the workout nor the lifter.
        val stale = f.engine.createSession(blair).id
        val newer = f.engine.createSession(blair).id
        assertFalse(f.engine.restoreActiveSessionIfStill(stale, shown, f.alex))
        assertEquals(newer, f.engine.getSessionState().activeSessionId)
        assertEquals(blair, f.engine.getSessionState().activeUserId)
        assertEquals(blair, f.db.getSetting(LocalWorkoutEngine.SETTING_ACTIVE_USER_ID))
    }

    @Test
    fun `a hold never waits for a History change in progress`() = runBlocking {
        val f = fixture()
        val old = f.startWorkout()
        f.startWorkout()
        var holder: Thread? = null
        val paused = object : InProgressWorkouts {
            override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T =
                f.engine.inProgressWorkouts.whileHeld { ids ->
                    // As Finish does under telemetryLock, while History is writing.
                    holder = Thread { f.engine.holdWorkout("finishing").release() }.apply { start() }
                    holder!!.join(5_000)
                    assertFalse(holder!!.isAlive, "the hold must not wait for the History change")
                    block(ids)
                }
        }
        assertEquals(HistoryEditStatus.DONE, f.db.deleteHistoryWorkout(old, paused).status)
    }

    @Test
    fun `a workout being finished (14b hold) is refused for edits, deletes and undo until released`() = runBlocking {
        val f = fixture()
        val finishing = f.startWorkout()
        val setId = f.db.withDb { c -> f.db.listSetLogsForSessionUnlocked(c, finishing) }.single().id
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistorySet(setId).status) // active
        // As Finish does: hold, then stop being active, until the completion is written.
        f.engine.holdSession(finishing)
        f.engine.clearActiveSessionIf(finishing)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.editHistorySet(setId, 110.0, null).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistorySet(setId).status)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.deleteHistoryWorkout(finishing).status)
        f.engine.releaseSession(finishing)
        val deleted = f.engine.deleteHistorySet(setId)
        assertEquals(HistoryEditStatus.DONE, deleted.status)
        // Undo is refused too while a finish holds the workout again.
        f.engine.holdSession(finishing)
        assertEquals(HistoryEditStatus.IN_PROGRESS, f.engine.undoHistoryEdit(deleted.undo!!))
        f.engine.releaseSession(finishing)
        assertEquals(HistoryEditStatus.DONE, f.engine.undoHistoryEdit(deleted.undo!!))
    }

    @Test
    fun `holds count per workout and a hold of no workout holds nothing`() {
        val guard = ActiveWorkoutGuard()
        val none = guard.hold(null)
        val a1 = guard.hold("a")
        val a2 = guard.hold("a")
        assertEquals(setOf("a", "b"), guard.whileHeld({ "b" }) { it })
        a1.release()
        assertEquals(setOf("a"), guard.heldIds())
        a2.release()
        none.release()
        assertEquals(emptySet<String>(), guard.whileHeld({ null }) { it })
    }
}
