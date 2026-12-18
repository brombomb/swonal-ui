package com.swonal.kiosk.net

import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Smart Bar moves through the repository: what the stepper and the coach send to the motor is per arm, half the
 * bar total the lifter sees; handle moves are unchanged; a suggestion made for one kind of move is never applied
 * to the other.
 */
class BarTotalRepositoryTest {

    private val seed = """
        {
          "users": [
            { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" }
          ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false },
            { "id": "ex-deadlift", "name": "Deadlift", "muscleGroup": "Legs", "accessory": "BAR", "defaultWeight": 45, "unilateral": false }
          ]
        }
    """.trimIndent()

    private suspend fun CoachRepoHarness.select(id: String) {
        val ex = repo.uiStateFlow.value.exercises.first { it.id == id }
        repo.selectFreeExercise(ex)
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (repo.uiStateFlow.value.activeExercise?.id != id) delay(20) }
        settle()
        clear()
    }

    private fun CoachRepoHarness.sentWeights(): List<Double> = commands().filter { "\"set_weight\"" in it }
        .map { SwonalJson.parseToJsonElement(it).jsonObject["weight_lb"]!!.jsonPrimitive.double }

    @Test
    fun `SAFETY the stepper on a bar move moves the total, half a pound per arm per lb`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        assertTrue(repo.uiStateFlow.value.activeBarMove)
        val before = repo.telemetryFlow.value.targetWeightLb
        repo.stepWeight(1.0)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 0.5), sentWeights())
        clear()
        repo.stepWeight(5.0)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 3.0), sentWeights())
    }

    @Test
    fun `the stepper on a handle move is per arm, as before`() = withCoachRepo(seed = seed) {
        select("ex-bench")
        assertFalse(repo.uiStateFlow.value.activeBarMove)
        val before = repo.telemetryFlow.value.targetWeightLb
        repo.stepWeight(1.0)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 1.0), sentWeights())
    }

    @Test
    fun `SAFETY switching between a bar move and a handle move never doubles the weight sent`() = withCoachRepo(seed = seed) {
        select("ex-bench")
        val handles = repo.telemetryFlow.value.targetWeightLb
        select("ex-deadlift")
        select("ex-bench")
        // The dial holds per-arm weights: back on the handle move, nothing was multiplied on the way.
        val back = repo.telemetryFlow.value.targetWeightLb
        assertTrue(back <= handles, "handle move came back at $back, was $handles")
        assertTrue(sentWeights().all { it <= handles }, "sent ${sentWeights()} after $handles")
    }

    @Test
    fun `SAFETY a spoken target on a bar move is a total, and the motor gets half`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        repo.askCoach("set weight to 80 pounds")
        assertEquals("Tap to set 80 LB TOTAL.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(40.0, action.weightLb)
        assertEquals("Set 80 LB TOTAL", action.label)
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        repo.executeCoachAction(action)
        awaitCommand("set_weight")
        assertEquals(listOf(40.0), sentWeights())
    }

    @Test
    fun `SAFETY a spoken step on a bar move moves the total`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        val before = repo.telemetryFlow.value.targetWeightLb
        repo.askCoach("add 10 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(5.0, action.deltaLb)
        assertEquals("Adjust +10 LB TOTAL", action.label)
        repo.executeCoachAction(action)
        awaitCommand("set_weight")
        assertEquals(listOf(before + 5.0), sentWeights())
    }

    @Test
    fun `SAFETY a coach target offered on a bar move is not applied once the move is a handle move`() = withCoachRepo(seed = seed) {
        select("ex-deadlift")
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        select("ex-bench")
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_MOVE_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `SAFETY a coach target offered on a handle move is not applied as a total on a bar move`() = withCoachRepo(seed = seed) {
        select("ex-bench")
        repo.askCoach("set weight to 80 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        assertEquals(80.0, action.weightLb)
        assertEquals("Set 80 LB", action.label)
        select("ex-deadlift")
        repo.executeCoachAction(action)
        awaitMessage(SwonalRepository.COACH_ACTION_MOVE_CHANGED)
        settle()
        assertEquals(emptyList<Double>(), sentWeights())
    }
}
