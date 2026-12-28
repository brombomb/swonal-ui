package com.swonal.kiosk.net

import androidx.sqlite.execSQL
import com.swonal.kiosk.model.ExercisePref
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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** [SwonalPreferences.startsLow]: no weight nobody asked for, and Weight On only while the dial is on screen. */
class StartsLowTest {

    private val seed = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
            { "id": "u-blake", "name": "Blake", "avatarColor": "#10B981", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false },
            { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false }
          ]
        }
    """.trimIndent()

    private fun low(body: suspend CoachRepoHarness.() -> Unit) =
        withCoachRepo(seed = seed, legacyWeightRange = false, startsLow = true, body = body)

    private suspend fun CoachRepoHarness.until(what: String, ready: () -> Boolean) {
        runCatching { withTimeout(CoachRepoHarness.AWAIT_MS) { while (!ready()) delay(10) } }
        assertTrue(ready(), "$what; sent: ${commands()}; shown: ${messages()}")
    }

    private fun CoachRepoHarness.weights(): List<Double> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .map { it["weight_lb"]!!.jsonPrimitive.double }

    private fun CoachRepoHarness.lastHold(): Boolean? = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .lastOrNull { it["type"]?.jsonPrimitive?.content == "hold_button_engage" }
        ?.get("held")?.jsonPrimitive?.boolean

    private suspend fun CoachRepoHarness.remember(user: String, exercise: String, lb: Double) {
        repo.localEngine.saveExercisePref(ExercisePref(user, exercise, lb))
        repo.refreshAppState()
    }

    private suspend fun CoachRepoHarness.motorAt(lb: Double) {
        sendLocalFrame(lb)
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = lb))
        until("the kiosk reads $lb") { repo.latestTelemetryFrame().targetWeightLb == lb }
        clear()
    }

    /** The kiosk running, with the motor at [lb], weight off and reported live. */
    private suspend fun CoachRepoHarness.online(lb: Double = 20.0) {
        repo.start()
        until("the motor's status is live") {
            sendLocalFrame(lb)
            Thread.sleep(20)
            repo.weightOffConfirmedForTest()
        }
    }

    private suspend fun CoachRepoHarness.pick(id: String) {
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first { it.id == id })
        until("$id shown") { repo.uiStateFlow.value.activeExerciseId == id }
    }

    private suspend fun CoachRepoHarness.lift(lb: Double, reps: Int) {
        fun frame(on: Boolean, n: Int) = repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = n, targetWeightLb = lb))
        frame(false, 0)
        frame(true, 0)
        frame(true, reps)
        frame(false, reps)
    }

    @Test
    fun `the app opens at the lowest weight, never at a remembered one`() = low {
        remember("u-alex", "ex-row", 125.0)
        online(20.0)
        until("a weight went out") { weights().isNotEmpty() }
        settle()
        assertEquals(setOf(5.0), weights().toSet())
        assertTrue(repo.uiStateFlow.value.justLift, "no exercise picked by itself")
    }

    @Test
    fun `the app opens at the lowest weight with nothing remembered`() = low {
        online(100.0)
        until("a weight went out") { weights().isNotEmpty() }
        settle()
        assertEquals(setOf(5.0), weights().toSet())
    }

    @Test
    fun `a Free Lift exercise starts at the lowest weight, whatever was lifted on it`() = low {
        remember("u-alex", "ex-row", 60.0)
        motorAt(80.0)
        pick("ex-row")
        until("sent") { weights().isNotEmpty() }
        assertEquals(listOf(5.0), weights())
    }

    @Test
    fun `Just Lift starts at the lowest weight`() = low {
        motorAt(58.0)
        repo.selectJustLift()
        until("just lift shown") { repo.uiStateFlow.value.justLift }
        until("sent") { weights().isNotEmpty() }
        assertEquals(listOf(5.0), weights())
    }

    @Test
    fun `another lifter starts at the lowest weight, not at their last or their records`() = low {
        pick("ex-row")
        remember("u-blake", "ex-row", 90.0)
        motorAt(40.0)
        repo.switchUser("u-blake")
        until("sent") { weights().isNotEmpty() }
        settle()
        assertEquals(setOf(5.0), weights().toSet())
        assertEquals("u-blake", repo.uiStateFlow.value.activeUser?.id)
    }

    @Test
    fun `logging out drops the weight, but not under load or in a routine`() = low {
        motorAt(58.0)
        repo.startLowForNextLifter()
        until("sent") { weights().isNotEmpty() }
        assertEquals(listOf(5.0), weights())
        clear()
        startRoutine()
        until("the step's own weight is sent") { 40.0 in weights() }
        motorAt(40.0)
        repo.startLowForNextLifter()
        settle()
        assertTrue(weights().isEmpty(), "${weights()}")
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

    @Test
    fun `a routine loads its programmed weight, also for the lifter switched to`() = low {
        remember("u-blake", "ex-row", 90.0)
        motorAt(5.0)
        startRoutine()
        until("sent") { weights().isNotEmpty() }
        assertEquals(listOf(40.0), weights())
        motorAt(30.0)
        repo.switchUser("u-blake")
        until("sent") { 40.0 in weights() }
        settle()
        // The lowest as they are shown, then the step's own once their records are read
        assertEquals(listOf(5.0, 40.0), weights())
    }

    @Test
    fun `a workout ended without saving leaves no sets, records or summary, and ends as a saved one does`() = low {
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
        repo.discardWorkout()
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

    /** Lifts and logs the set shown, and waits until the routine is at [next]. */
    private suspend fun CoachRepoHarness.doSet(next: Int) {
        lift(40.0, 5)
        repo.logCompletedSet(5)
        until("at set $next") { repo.uiStateFlow.value.currentStepIdx == next }
        motorAt(40.0)
    }

    @Test
    fun `stepping away puts the routine aside, someone else starts clean, and it is resumed at its set`() = low {
        motorAt(5.0)
        startRoutine()
        doSet(next = 1)
        val session = repo.localEngine.getSessionState().activeSessionId!!

        repo.holdWorkout()
        repo.logInAs("u-blake")
        until("blake in") { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        val held = repo.heldWorkouts.value.single()
        assertEquals(listOf("u-alex", 1, session, "t"), listOf(held.lifterId, held.stepIdx, held.sessionId, held.templateId))
        val ui = repo.uiStateFlow.value
        assertTrue(ui.routineSteps.isEmpty())
        assertNull(ui.sessionState.activeSessionId)
        assertEquals(0, ui.restSecondsRemaining)
        settle()
        assertEquals(5.0, weights().last())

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

        repo.logInAs("u-alex")
        until("alex back") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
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
    fun `a workout stepped away from before its first set is picked up at the first set`() = low {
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
    fun `a paused workout survives a restart, and is ended with or without its sets`() = low {
        suspend fun paused(): HeldWorkout {
            motorAt(5.0)
            startRoutine()
            doSet(next = 1)
            repo.holdWorkout()
            until("held") { repo.heldWorkouts.value.size == 1 && repo.uiStateFlow.value.routineSteps.isEmpty() }
            settle()
            return repo.heldWorkouts.value.single()
        }
        val first = paused()
        assertEquals(first, HeldWorkout.fromJson(HeldWorkout.toJson(listOf(first))).single())
        assertEquals(listOf(first), repo.prefs.heldWorkouts)
        repo.endHeldWorkout(first, save = false)
        awaitMessage("Workout ended. Nothing was saved.")
        until("off the list") { repo.heldWorkouts.value.isEmpty() }
        assertTrue(repo.localEngine.listSessions("u-alex").isEmpty())
        val second = paused()
        repo.endHeldWorkout(second, save = true)
        until("saved") { runBlocking { repo.localEngine.db.getSessionWithLogs(second.sessionId)?.completedAt != null } }
        until("off the list") { repo.prefs.heldWorkouts.isEmpty() }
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

    @Test
    fun `ending a paused workout that was picked up meanwhile leaves it running`() = low {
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
    fun `a paused workout that can't be saved stays paused`() = low {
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

    /** A phone logs the set shown; the kiosk stays on it until its lifter moves on. */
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
    fun `a set logged but not moved on from isn't due again after a pause`() = low {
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
    fun `stepping away after the last set saves the workout`() = low {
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
    fun `of two logins in a row, the last one stands`() = low {
        motorAt(5.0)
        startRoutine()
        repo.holdWorkout()
        repo.logInAs("u-blake")
        repo.logInAs("u-alex")
        until("put aside") { repo.uiStateFlow.value.routineSteps.isEmpty() }
        settle()
        assertEquals("u-alex", repo.localEngine.getSessionState().activeUserId)
        assertEquals("u-alex", repo.uiStateFlow.value.activeUser?.id)
    }

    @Test
    fun `the next lifter's weight is the lowest from the moment they are shown`() = low {
        pick("ex-row")
        motorAt(80.0)
        var atPublish = emptyList<Double>()
        repo.afterSwitchPublishedForTest = {
            // The rest of the switch waits here, so what is sent now went out with the lifter's name
            val end = System.nanoTime() + 2_000_000_000L
            while (weights().isEmpty() && System.nanoTime() < end) Thread.sleep(10)
            atPublish = weights()
        }
        repo.switchUser("u-blake")
        until("published") { atPublish.isNotEmpty() }
        assertEquals(listOf(5.0), atPublish)
    }

    @Test
    fun `stepping away twice saves the older one, and an ended one can't be resumed`() = low {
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
    fun `turns go on with whoever was up`() = low {
        repo.setPartnerMode(true)
        until("turns on") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        motorAt(5.0)
        startRoutine()
        lift(40.0, 5)
        repo.logCompletedSet(5)
        until("blake's turn") { repo.localEngine.getSessionState().activeUserId == "u-blake" }
        settle()
        repo.refreshAppState()
        motorAt(40.0)
        repo.holdWorkout()
        until("held") { repo.heldWorkouts.value.size == 1 && !repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        val held = repo.heldWorkouts.value.single()
        assertEquals("u-blake", held.lifterId)
        assertTrue(held.isFor("u-alex"))
        repo.logInAs("u-alex")
        until("alex in") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
        motorAt(5.0)
        repo.resumeHeldWorkout(held)
        until("resumed") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        val now = repo.localEngine.getSessionState()
        assertEquals(listOf("u-blake", 1, held.turnIds), listOf(now.activeUserId, now.activePartnerIndex, now.partnerUserIds))
        assertEquals(held.sessionId, now.activeSessionId)
    }

    @Test
    fun `a Free Lift left open is saved before someone else logs in`() = low {
        pick("ex-row")
        lift(30.0, 5)
        repo.logCompletedSet(5)
        until("saved in a session") { repo.localEngine.getSessionState().activeSessionId != null }
        motorAt(30.0)
        val session = repo.localEngine.getSessionState().activeSessionId!!
        repo.logInAs("u-blake")
        until("blake in") { repo.uiStateFlow.value.activeUser?.id == "u-blake" }
        assertNull(repo.localEngine.getSessionState().activeSessionId)
        assertTrue(repo.localEngine.db.getSessionWithLogs(session)!!.completedAt != null)
    }

    @Test
    fun `nothing is put aside under load`() = low {
        motorAt(5.0)
        startRoutine()
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = true, targetWeightLb = 40.0))
        repo.holdWorkout()
        settle()
        assertTrue(repo.heldWorkouts.value.isEmpty())
        assertTrue(repo.uiStateFlow.value.routineSteps.isNotEmpty())
    }

    @Test
    fun `taking turns starts each lifter at the lowest, then keeps their own weight`() = low {
        remember("u-blake", "ex-row", 90.0)
        pick("ex-row")
        repo.setPartnerMode(true)
        until("turns on") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        lift(50.0, 5)
        clear()
        repo.logCompletedSet()
        until("blake's turn") { repo.localEngine.getSessionState().activeUserId == "u-blake" && weights().isNotEmpty() }
        settle()
        repo.refreshAppState()
        assertEquals(setOf(5.0), weights().toSet())
        lift(30.0, 5)
        clear()
        repo.logCompletedSet()
        until("alex's turn") { repo.localEngine.getSessionState().activeUserId == "u-alex" && weights().isNotEmpty() }
        settle()
        assertEquals(setOf(50.0), weights().toSet())
    }

    @Test
    fun `a lift with no exercise picked isn't remembered as the first one in the list`() = low {
        assertNull(repo.uiStateFlow.value.activeExercise)
        lift(90.0, 6)
        repo.awaitRememberedSavesForTest()
        assertNull(repo.localEngine.getLatestExercisePref("u-alex"))
        pick("ex-row")
        lift(30.0, 6)
        repo.awaitRememberedSavesForTest()
        assertEquals("ex-row", repo.localEngine.getLatestExercisePref("u-alex")?.exerciseId)
    }

    @Test
    fun `nothing turns the weight on until the dial shows, and WEIGHT OFF always works`() = low {
        repo.markUiHeartbeat(true)
        repo.setDialOnScreen(true)
        until("buttons free") { lastHold() == false }
        repo.setDialOnScreen(false)
        until("buttons held") { lastHold() == true }
        online()
        repo.toggleWeight()
        repo.setWeightEnabled(true)
        awaitMessage(SwonalRepository.WEIGHT_ON_NEEDS_DIAL)
        settle()
        assertFalse("enable_weight" in commandTypes(), "${commandTypes()}")
        repo.disableWeight()
        awaitDisengage()
        clear()
        repo.setDialOnScreen(true)
        until("buttons free") { lastHold() == false }
        online()
        repo.toggleWeight()
        awaitCommand("enable_weight")
    }

    @Test
    fun `a handle press away from the dial is ignored without a word`() = low {
        online()
        repo.setDialOnScreen(true)
        sendHeldPress()
        awaitMessage(STEP_LOAD_SENDING_MESSAGE)
        repo.setDialOnScreen(false)
        val said = messages().size
        delay(1_100)
        sendHeldPress()
        settle()
        assertEquals(said, messages().size, "${messages()}")
        assertNull(repo.uiStateFlow.value.safetyEvent)
    }

    @Test
    fun `the dial going away as the weight is asked for stops it`() = low {
        repo.setDialOnScreen(true)
        online()
        repo.afterEngageAdmissionCheckForTest = { repo.setDialOnScreen(false) }
        repo.toggleWeight()
        awaitMessage(SwonalRepository.WEIGHT_ON_NEEDS_DIAL)
        settle()
        assertFalse("enable_weight" in commandTypes(), "${commandTypes()}")
    }

    @Test
    fun `weight stays blocked from the start until a screen says the dial shows`() = low {
        online()
        repo.toggleWeight()
        awaitMessage(SwonalRepository.WEIGHT_ON_NEEDS_DIAL)
        assertFalse("enable_weight" in commandTypes())
    }

    @Test
    fun `the classic screen keeps its own rules`() = withCoachRepo(seed = seed) {
        remember("u-alex", "ex-row", 60.0)
        motorAt(20.0)
        pick("ex-row")
        until("sent") { weights().isNotEmpty() }
        assertEquals(listOf(60.0), weights())
        repo.setDialOnScreen(false)
        online()
        repo.toggleWeight()
        awaitCommand("enable_weight")
    }
}
