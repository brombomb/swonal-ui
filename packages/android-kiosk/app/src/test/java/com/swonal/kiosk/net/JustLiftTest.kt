package com.swonal.kiosk.net

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Just Lift: no exercise, so nothing is saved, and picking it changes no weight on the motor. */
class JustLiftTest {

    private val seed = """
        {
          "users": [ { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" } ],
          "exercises": [
            { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Chest", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false }
          ]
        }
    """.trimIndent()

    private suspend fun CoachRepoHarness.justLift() {
        clear()
        repo.selectJustLift()
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (!repo.uiStateFlow.value.justLift) delay(20) }
        settle()
    }

    @Test
    fun `picking Just Lift shows no exercise and sends no weight and no weight on`() = withCoachRepo(seed = seed) {
        justLift()
        assertNull(repo.uiStateFlow.value.activeExercise)
        assertNull(repo.uiStateFlow.value.missingExerciseId, "not an exercise gone missing")
        assertTrue(commands().none { "set_weight" in it || "enable_weight" in it }, commands().toString())
    }

    @Test
    fun `a set is never saved while just lifting`() = withCoachRepo(seed = seed) {
        justLift()
        val before = repo.setsLoggedFlow.value
        repo.logCompletedSet(repsOverride = 8)
        settle()
        assertEquals(before, repo.setsLoggedFlow.value)
        assertNull(repo.uiStateFlow.value.sessionState.activeSessionId)
    }

    @Test
    fun `a weight turned to on the dial goes out only for a weight that is off`() = withCoachRepo(seed = seed) {
        justLift()
        clear()
        repo.enterWeight(20.0, offOnly = true)
        settle()
        val sent = commands().filter { "set_weight" in it }
        assertEquals(1, sent.size, commands().toString())
        assertTrue("require_disengaged" in sent.single(), "the daemon refuses it if the weight came on meanwhile")
        clear()
        repo.enterWeight(25.0)
        settle()
        assertTrue(commands().filter { "set_weight" in it }.none { "require_disengaged" in it }, "the keypad works under load")
    }

    @Test
    fun `picking an exercise ends Just Lift`() = withCoachRepo(seed = seed) {
        justLift()
        repo.selectFreeExercise(repo.uiStateFlow.value.exercises.first())
        withTimeout(CoachRepoHarness.AWAIT_MS) { while (repo.uiStateFlow.value.activeExercise == null) delay(20) }
        assertFalse(repo.uiStateFlow.value.justLift)
    }
}
