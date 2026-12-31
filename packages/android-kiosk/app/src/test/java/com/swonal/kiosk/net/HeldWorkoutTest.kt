package com.swonal.kiosk.net

import androidx.sqlite.execSQL
import com.swonal.kiosk.model.HeldWorkout
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Pausing a routine to finish it later, and ending a workout without saving it. */
class HeldWorkoutTest {

    private val seed = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-blake", "name": "Blake", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false },
            { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false },
            { "id": "ex-raise", "name": "Lateral Raise", "muscleGroup": "Shoulders", "accessory": "HANDLES", "defaultWeight": 10, "unilateral": true }
          ]
        }
    """.trimIndent()

    private fun paused(body: suspend CoachRepoHarness.() -> Unit) =
        withCoachRepo(seed = seed, legacyWeightRange = false, body = body)

    private suspend fun CoachRepoHarness.until(what: String, ready: () -> Boolean) {
        runCatching { withTimeout(CoachRepoHarness.AWAIT_MS) { while (!ready()) delay(10) } }
        assertTrue(ready(), "$what; sent: ${commands()}; shown: ${messages()}")
    }

    private fun CoachRepoHarness.weights(): List<Double> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .map { it["weight_lb"]!!.jsonPrimitive.double }

    private suspend fun CoachRepoHarness.motorAt(lb: Double, accessory: String = "HANDLES") {
        sendLocalFrame(lb, accessory = accessory)
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = lb, accessory = accessory))
        until("the kiosk reads $lb") {
            repo.latestTelemetryFrame().targetWeightLb == lb && repo.localDaemon.lastLocalTelemetry.value?.targetWeightLb == lb
        }
        clear()
    }

    private suspend fun CoachRepoHarness.lift(lb: Double, reps: Int) {
        fun frame(on: Boolean, n: Int) = repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = n, targetWeightLb = lb))
        frame(false, 0)
        frame(true, 0)
        frame(true, reps)
        frame(false, reps)
    }

    private suspend fun CoachRepoHarness.startRoutine() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t", userId = "u-alex", name = "T",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-row", sets = 3, targetReps = 5, targetWeightLb = 40.0))))
            )
        )
        until("routine shown") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
    }

    private suspend fun CoachRepoHarness.doSet(next: Int) {
        lift(40.0, 5)
        repo.logCompletedSet(5)
        until("at set $next") { repo.uiStateFlow.value.currentStepIdx == next }
        motorAt(40.0)
    }

    private suspend fun CoachRepoHarness.heldAfterSet(next: Int): HeldWorkout {
        motorAt(5.0)
        startRoutine()
        doSet(next = next)
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
        settle()
        return repo.heldWorkouts.value.single()
    }

    private suspend fun CoachRepoHarness.logFromPhone(set: Int) {
        val session = repo.localEngine.getSessionState().activeSessionId!!
        repo.logRemoteSet(session, "ex-row", "u-alex", setNumber = set) {
            repo.localEngine.logSet(
                sessionId = session, userId = it!!, exerciseId = "ex-row", setNumber = set,
                weightLb = 40.0, repsCompleted = 5, remote = true
            )
        }.getOrThrow()
    }

    @Test
    fun `a workout ended without saving leaves no sets, records or summary, and ends as a saved one does`() = paused {
        val summaries = mutableListOf<KioskEffect>()
        val watch = CoroutineScope(Dispatchers.Unconfined).launch {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowWorkoutSummary) summaries += it }
        }
        motorAt(5.0)
        suspend fun liftOneSet(): String {
            startRoutine()
            lift(40.0, 5)
            repo.logCompletedSet(5)
            until("set saved") { repo.uiStateFlow.value.currentStepIdx == 1 }
            sendLocalFrame(40.0)
            return repo.localEngine.getSessionState().activeSessionId!!
        }
        val dropped = liftOneSet()
        assertEquals(1, repo.localEngine.getPrs("u-alex").size)
        clear()
        repo.discardWorkout(dropped)
        awaitMessage("Workout ended. Nothing was saved.")
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty())
        assertNull(repo.localEngine.getSessionState().activeSessionId)
        assertTrue(repo.localEngine.listSessions("u-alex").none { it.id == dropped })
        assertTrue(repo.localEngine.getPrs("u-alex").isEmpty(), "its record is gone too")
        settle()
        assertTrue(summaries.isEmpty())
        // The next one, ended the usual way, is kept
        val kept = liftOneSet()
        repo.finishWorkout()
        until("summary") { summaries.isNotEmpty() }
        assertEquals(1, repo.localEngine.listSessions("u-alex").single { it.id == kept }.setLogs.size)
        watch.cancel()
    }

    @Test
    fun `stepping away puts the routine aside, someone else starts clean, and it is resumed at its set`() = paused {
        motorAt(5.0)
        startRoutine()
        doSet(next = 1)
        val session = repo.localEngine.getSessionState().activeSessionId!!

        repo.holdWorkout()
        repo.switchUser("u-blake")
        until("blake in") { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        val held = repo.heldWorkouts.value.single()
        assertEquals(listOf("u-alex", 1, session, "t"), listOf(held.lifterId, held.stepIdx, held.sessionId, held.templateId))
        val ui = repo.uiStateFlow.value
        assertTrue(ui.routineSteps.isEmpty())
        assertNull(ui.sessionState.activeSessionId)
        assertEquals(0, ui.restSecondsRemaining)

        // Blake's own workout, start to end: Alex's isn't touched
        motorAt(5.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "b", userId = "u-blake", name = "B",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-bench", sets = 2, targetReps = 5, targetWeightLb = 25.0))))
            )
        )
        until("blake's routine") { repo.uiStateFlow.value.activeTemplateName == "B" }
        until("its weight") { weights().lastOrNull() == 25.0 }
        lift(25.0, 5)
        repo.logCompletedSet(5)
        until("blake's set") { repo.uiStateFlow.value.currentStepIdx == 1 }
        motorAt(25.0)
        repo.finishWorkout()
        until("blake done") { repo.uiStateFlow.value.routineSteps.isEmpty() }
        assertEquals(1, repo.localEngine.db.getSessionWithLogs(session)!!.setLogs.size)
        assertNull(repo.localEngine.db.getSessionWithLogs(session)!!.completedAt)
        assertEquals(1, repo.localEngine.listSessions("u-blake").single().setLogs.size)

        repo.switchUser("u-alex")
        until("alex back") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
        settle() // the weight suggested for the lifter who came back
        motorAt(5.0)
        repo.resumeHeldWorkout(held)
        until("resumed") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        assertEquals(session, repo.localEngine.getSessionState().activeSessionId)
        until("the programmed weight") { weights().lastOrNull() == 40.0 }
        assertTrue(repo.heldWorkouts.value.isEmpty())
        motorAt(40.0)
        doSet(next = 2)
        assertEquals(2, repo.localEngine.db.getSessionWithLogs(session)!!.setLogs.size)
    }

    @Test
    fun `a workout stepped away from before its first set is picked up at the first set`() = paused {
        motorAt(5.0)
        startRoutine()
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
        settle()
        repo.resumeHeldWorkout(repo.heldWorkouts.value.single())
        until("resumed") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
    }

    @Test
    fun `a paused workout survives a restart, and is ended with or without its sets`() = paused {
        suspend fun pauseOne(): HeldWorkout {
            motorAt(5.0)
            startRoutine()
            doSet(next = 1)
            repo.holdWorkout()
            until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
            settle()
            return repo.heldWorkouts.value.single()
        }
        val first = pauseOne()
        assertEquals(first, HeldWorkout.fromJson(HeldWorkout.toJson(listOf(first))).single())
        assertEquals(listOf(first), repo.prefs.heldWorkouts)
        repo.endHeldWorkout(first, save = false)
        awaitMessage("Workout ended. Nothing was saved.")
        until("off the list") { repo.heldWorkouts.value.isEmpty() }
        assertTrue(repo.localEngine.listSessions("u-alex").isEmpty())
        val second = pauseOne()
        repo.endHeldWorkout(second, save = true)
        until("saved") { runBlocking { repo.localEngine.db.getSessionWithLogs(second.sessionId)?.completedAt != null } }
        until("off the list") { repo.prefs.heldWorkouts.isEmpty() }
    }

    @Test
    fun `ending a paused workout that was picked up meanwhile leaves it running`() = paused {
        val held = heldAfterSet(next = 1)
        motorAt(5.0)
        repo.resumeHeldWorkout(held)
        until("resumed") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        repo.endHeldWorkout(held, save = false)
        repo.endHeldWorkout(held, save = true)
        settle()
        assertEquals(held.sessionId, repo.localEngine.getSessionState().activeSessionId)
        val session = repo.localEngine.db.getSessionWithLogs(held.sessionId)!!
        assertNull(session.completedAt)
        assertEquals(1, session.setLogs.size)
    }

    @Test
    fun `a paused workout that can't be saved stays paused`() = paused {
        val held = heldAfterSet(next = 1)
        repo.localEngine.db.withDb {
            it.execSQL("CREATE TRIGGER no_finish BEFORE UPDATE ON workout_sessions BEGIN SELECT RAISE(ABORT, 'no'); END")
        }
        repo.endHeldWorkout(held, save = true)
        awaitMessage("Couldn't end the workout. It is still paused.")
        assertEquals(listOf(held), repo.heldWorkouts.value)
        repo.localEngine.db.withDb { it.execSQL("DROP TRIGGER no_finish") }
        until("ended") {
            repo.endHeldWorkout(held, save = true)
            repo.heldWorkouts.value.isEmpty()
        }
        assertTrue(repo.localEngine.db.getSessionWithLogs(held.sessionId)!!.completedAt != null)
    }

    @Test
    fun `a set logged but not moved on from isn't due again after a pause`() = paused {
        motorAt(5.0)
        startRoutine()
        logFromPhone(set = 1)
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
        motorAt(40.0)
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 }
        assertEquals(1, repo.heldWorkouts.value.single().stepIdx)
    }

    @Test
    fun `stepping away after the last set saves the workout`() = paused {
        motorAt(5.0)
        startRoutine()
        doSet(next = 1)
        doSet(next = 2)
        val session = repo.localEngine.getSessionState().activeSessionId!!
        logFromPhone(set = 3)
        repo.holdWorkout()
        until("done") { repo.uiStateFlow.value.routineSteps.isEmpty() }
        until("saved") { runBlocking { repo.localEngine.db.getSessionWithLogs(session)?.completedAt != null } }
        assertTrue(repo.heldWorkouts.value.isEmpty())
        assertEquals(3, repo.localEngine.db.getSessionWithLogs(session)!!.setLogs.size)
    }

    @Test
    fun `stepping away twice saves the older one, and an ended one can't be resumed`() = paused {
        motorAt(5.0)
        startRoutine()
        doSet(next = 1)
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
        val older = repo.heldWorkouts.value.single()
        settle()
        startRoutine()
        repo.holdWorkout()
        until("newer held") { repo.heldWorkouts.value.single().sessionId != older.sessionId }
        until("older saved") { runBlocking { repo.localEngine.db.getSessionWithLogs(older.sessionId)?.completedAt != null } }
        until("free") { repo.uiStateFlow.value.routineSteps.isEmpty() }
        settle()
        repo.resumeHeldWorkout(older)
        awaitMessage("That workout was already ended.")
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty())
    }

    @Test
    fun `a Side 2 is picked up at the load and attachment its Side 1 was done with`() = paused {
        motorAt(5.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t", userId = "u-alex", name = "T",
                blocks = listOf(WorkoutBlock(items = listOf(WorkoutBlockItem("ex-raise", sets = 2, targetReps = 5, targetWeightLb = 10.0))))
            )
        )
        until("routine shown") { repo.uiStateFlow.value.routineSteps.size == 4 }
        motorAt(15.0)
        repo.setAccessory("ROPE")
        motorAt(15.0, "ROPE")
        val session = repo.localEngine.getSessionState().activeSessionId!!
        repo.logCompletedSet(5)
        until("Side 1 saved") { runBlocking { repo.localEngine.db.getSessionWithLogs(session)!!.setLogs.size == 1 } }
        motorAt(15.0, "ROPE")
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
        settle()
        motorAt(5.0)
        repo.resumeHeldWorkout(repo.heldWorkouts.value.single())
        until("resumed") { repo.uiStateFlow.value.currentStepIdx == 1 && repo.heldWorkouts.value.isEmpty() }
        assertEquals(listOf(15.0), weights())
        assertEquals("ROPE", repo.uiStateFlow.value.let { it.accessoryFor(it.activeExercise!!, it.currentStep) })
    }

    @Test
    fun `a routine another lifter took over is picked up by them`() = paused {
        motorAt(5.0)
        startRoutine()
        doSet(next = 1)
        repo.switchUser("u-blake")
        until("Blake is up") { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        settle()
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
        settle()
        motorAt(5.0)
        repo.resumeHeldWorkout(repo.heldWorkouts.value.single())
        until("resumed") { repo.uiStateFlow.value.currentStepIdx == 1 && repo.heldWorkouts.value.isEmpty() }
        assertEquals("u-blake", repo.uiStateFlow.value.activeUser?.id)
    }

    @Test
    fun `a choice made about another workout changes nothing`() = paused {
        motorAt(5.0)
        startRoutine()
        repo.finishWorkout("an-older-one")
        repo.holdWorkout("an-older-one")
        settle()
        assertTrue(repo.heldWorkouts.value.isEmpty())
        assertTrue(repo.uiStateFlow.value.routineSteps.isNotEmpty())
        repo.finishWorkout(repo.uiStateFlow.value.sessionState.activeSessionId)
        until("finished") { repo.uiStateFlow.value.routineSteps.isEmpty() }
    }

    @Test
    fun `nothing is put aside under load`() = paused {
        motorAt(5.0)
        startRoutine()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, targetWeightLb = 40.0))
        repo.holdWorkout()
        settle()
        assertTrue(repo.heldWorkouts.value.isEmpty())
        assertTrue(repo.uiStateFlow.value.routineSteps.isNotEmpty())
    }
}
