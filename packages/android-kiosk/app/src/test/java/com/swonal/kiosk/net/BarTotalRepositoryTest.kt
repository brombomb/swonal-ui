package com.swonal.kiosk.net

import com.swonal.kiosk.model.BarWeight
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

    /** Picks the move in Free Lift and waits for it, keeping what was recorded so far. */
    private suspend fun CoachRepoHarness.pick(id: String) {
        val ex = repo.uiStateFlow.value.exercises.first { it.id == id }
        repo.selectFreeExercise(ex)
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (repo.uiStateFlow.value.activeExercise?.id != id) delay(20) }
        settle()
    }

    /** [pick], then forgets what was recorded, so the test sees only what follows. */
    private suspend fun CoachRepoHarness.select(id: String) {
        pick(id)
        clear()
    }

    private fun CoachRepoHarness.sentWeights(): List<Double> = commands().filter { "\"set_weight\"" in it }
        .map { SwonalJson.parseToJsonElement(it).jsonObject["weight_lb"]!!.jsonPrimitive.double }

    /** Waits for the [count]th `set_weight` since the last [clear]. */
    private suspend fun CoachRepoHarness.awaitSetWeights(count: Int) {
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (sentWeights().size < count) delay(10) }
    }

    /** The per-arm target the dial holds and the number it shows ([BarWeight.shownLb]: the total on a bar move). */
    private fun CoachRepoHarness.dial(): Pair<Double, Double> {
        val perArm = repo.telemetryFlow.value.targetWeightLb
        return perArm to BarWeight.shownLb(perArm, repo.uiStateFlow.value.activeBarMove)
    }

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
        // Nothing is cleared after the start: every set_weight the daemon gets across the switches is checked.
        select("ex-bench")
        val start = repo.telemetryFlow.value.targetWeightLb
        val expected = mutableListOf<Double>()

        /** A weight change on the move now picked: the motor gets exactly [perArm], and the dial shows it. */
        suspend fun sends(perArm: Double, shown: Double, act: suspend () -> Unit) {
            act()
            expected += perArm
            awaitSetWeights(expected.size)
            settle()
            assertEquals(expected, sentWeights(), "every set_weight so far")
            assertEquals(perArm to shown, dial())
        }

        // Handle move: per arm, as before.
        sends(start + 1.0, start + 1.0) { repo.stepWeight(1.0) }
        val handles = start + 1.0

        // To the bar move: the switch itself sends no weight, the dial shows the same per-arm weight doubled.
        pick("ex-deadlift")
        assertTrue(repo.uiStateFlow.value.activeBarMove)
        assertEquals(expected, sentWeights(), "the switch to the bar move sent a weight")
        assertEquals(handles to handles * 2, dial())
        // A step moves the total by 1 lb (0.5 per arm), a typed or spoken total sends half.
        sends(handles + 0.5, handles * 2 + 1.0) { repo.stepWeight(1.0) }
        repo.askCoach("set weight to 61 pounds")
        awaitCoachReply()
        val target = repo.uiStateFlow.value.coachAction!!
        sends(30.5, 61.0) { repo.executeCoachAction(target) }

        // Back to the handle move: nothing sent on the switch, and the per-arm weight is not the 61 shown before.
        pick("ex-bench")
        assertFalse(repo.uiStateFlow.value.activeBarMove)
        assertEquals(expected, sentWeights(), "the switch to the handle move sent a weight")
        assertEquals(30.5 to 30.5, dial())
        sends(31.5, 31.5) { repo.stepWeight(1.0) }

        // And to the bar move once more: a step down moves the total down by 5 (2.5 per arm).
        pick("ex-deadlift")
        assertEquals(expected, sentWeights(), "the second switch to the bar move sent a weight")
        sends(29.0, 58.0) { repo.stepWeight(-5.0) }

        // On every bar-move send the motor got half the total the dial showed; nothing ever reached the 61 shown.
        assertEquals(listOf(start + 1.0, start + 1.5, 30.5, 31.5, 29.0), sentWeights())
        assertTrue(sentWeights().all { it <= 31.5 }, "sent ${sentWeights()}")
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
