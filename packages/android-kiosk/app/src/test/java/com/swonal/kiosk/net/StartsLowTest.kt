package com.swonal.kiosk.net

import androidx.sqlite.execSQL
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import kotlinx.coroutines.CompletableDeferred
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
    fun `the app opens at the lowest weight, never at a remembered one`() = low {
        remember("u-alex", "ex-row", 125.0)
        online(20.0)
        until("a weight went out") { weights().isNotEmpty() }
        settle()
        assertEquals(setOf(5.0), weights().toSet())
        assertEquals("ex-row", repo.uiStateFlow.value.activeExerciseId, "the exercise is still the last one")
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
    fun `a set saved after the exercise was picked again is none of its turns`() = low {
        pick("ex-row")
        repo.setPartnerMode(true)
        until("turns on") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        lift(50.0, 5)
        val saving = CompletableDeferred<Unit>()
        val picked = CompletableDeferred<Unit>()
        repo.beforeSetSaveForTest = { saving.complete(Unit); picked.await() }
        repo.logCompletedSet()
        saving.await()
        repo.beforeSetSaveForTest = null
        pick("ex-bench")
        pick("ex-row")
        picked.complete(Unit)
        until("blake's turn") { repo.localEngine.getSessionState().activeUserId == "u-blake" }
        settle()
        repo.refreshAppState()
        lift(30.0, 5)
        clear()
        repo.logCompletedSet()
        until("alex's turn") { repo.localEngine.getSessionState().activeUserId == "u-alex" && weights().isNotEmpty() }
        settle()
        assertEquals(setOf(5.0), weights().toSet())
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
    fun `turned on or off, it holds from the next moment`() = low {
        repo.markUiHeartbeat(true)
        assertTrue(repo.setStartsLow(false))
        until("buttons free") { lastHold() == false }
        assertTrue(repo.setStartsLow(true))
        until("buttons held again") { lastHold() == true }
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
    fun `turned off, nothing changes`() = withCoachRepo(seed = seed) {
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
