package com.swonal.kiosk.net

import com.swonal.kiosk.model.CoachSuggestedAction
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WeightLimits
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the coach offers to do is what a tap does: "set weight to 50" offers a button that sets
 * 50, labels are in the lifter's unit, a tap applies only the suggestion it was for, and nothing
 * reaches the motor before the tap.
 */
class CoachSuggestionTest {

    @Test
    fun `set weight to X offers a button that sets X, and sends nothing before the tap`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        assertEquals("Tap to set 50 LB.", awaitCoachReply())
        val action = repo.uiStateFlow.value.coachAction
        assertNotNull(action)
        assertEquals("set_weight_target", action!!.type)
        assertEquals(50.0, action.weightLb)
        assertEquals("Set 50 LB", action.label)
        settle()
        assertEquals(emptyList<String>(), motorCommands())

        repo.executeCoachAction(action)
        val sent = SwonalJson.parseToJsonElement(awaitCommand("set_weight")).jsonObject
        assertEquals(50.0, sent["weight_lb"]!!.jsonPrimitive.double)
        assertNull(repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a weight target is refused while the weight is on, and the button stays`() = withCoachRepo {
        repo.askCoach("set weight to 50 pounds")
        awaitCoachReply()
        val action = repo.uiStateFlow.value.coachAction!!
        reportWeightOn()
        clear()

        repo.executeCoachAction(action)
        awaitMessage("Disengage weight before applying Coach load change")
        settle()
        assertEquals(emptyList<String>(), motorCommands())
        // Not applied, so still offered: the lifter can tap it once the weight is off.
        assertSame(action, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `a kg lifter's suggestions are labeled in kg`() = withCoachRepo(unit = "KG") {
        repo.askCoach("add 2.5")
        assertEquals("Tap to add 2.5 KG.", awaitCoachReply())
        assertEquals("Adjust +2.5 KG", repo.uiStateFlow.value.coachAction?.label)

        repo.askCoach("set weight to 20")
        assertEquals("Tap to set 20 KG.", awaitCoachReply())
        assertEquals("Set 20 KG", repo.uiStateFlow.value.coachAction?.label)
    }

    @Test
    fun `a capped step says it was capped`() = withCoachRepo {
        repo.askCoach("add 50 pounds")
        val reply = awaitCoachReply()
        assertTrue(reply.contains("capped at 20 LB"), reply)
        assertEquals("Tap to add 20 LB.", reply.substringAfter("LB. "))
        assertEquals(20.0, repo.uiStateFlow.value.coachAction?.deltaLb)
    }

    @Test
    fun `an Apply tap for an older suggestion leaves a newer one on screen`() = withCoachRepo {
        repo.askCoach("add 5 pounds")
        awaitCoachReply()
        val older = repo.uiStateFlow.value.coachAction!!
        repo.askCoach("drop 5 pounds")
        withTimeoutUntil { repo.uiStateFlow.value.coachAction?.deltaLb == -5.0 }
        val newer = repo.uiStateFlow.value.coachAction!!

        // The tap was for the older button, which a newer answer had already replaced.
        repo.executeCoachAction(older)
        awaitCommand("set_weight")
        assertSame(newer, repo.uiStateFlow.value.coachAction)
    }

    @Test
    fun `mode, log and exercise commands say which control to tap and change nothing`() = withCoachRepo {
        val expected = mapOf(
            "switch to eccentric mode" to "Tap Eccentric in the mode row to switch to eccentric mode.",
            "smart flex mode" to "Tap Smart Flex in the mode row to switch to smart flex mode.",
            "next exercise" to "Tap Next Exercise to move on.",
            "previous exercise" to "Tap Prev Exercise to go back.",
            "complete set" to "Tap Complete & Log Set to log it.",
            "switch to bench press" to "Tap Routines & Exercises to pick bench press.",
            "weight on" to "Tap the weight dial to engage.",
            "toggle weight" to "Tap the weight dial to engage or release."
        )
        for ((prompt, reply) in expected) {
            repo.askCoach(prompt)
            withTimeoutUntil { repo.uiStateFlow.value.let { !it.coachLoading && it.coachReply == reply } }
            assertNull(repo.uiStateFlow.value.coachAction, prompt)
        }
        settle()
        assertEquals(emptyList<String>(), motorCommands())
    }

    @Test
    fun `skip rest offers its button instead of saying it was skipped`() = withCoachRepo {
        repo.askCoach("skip rest")
        assertEquals("Tap Skip Rest Timer to start your set.", awaitCoachReply())
        assertEquals("skip_rest", repo.uiStateFlow.value.coachAction?.type)
    }

    @Test
    fun `the dialog's save shows the coach row without a restart`() = withCoachRepo {
        assertNotEquals("ollama", repo.uiStateFlow.value.coachConfig?.provider)
        repo.saveCoachConfig(provider = "ollama", model = "", apiKey = null, baseUrl = "http://127.0.0.1:11434")
        assertEquals("ollama", repo.uiStateFlow.value.coachConfig?.provider)
    }

    @Test
    fun `a locked kiosk saves no coach settings`() = withCoachRepo {
        lock()
        val refused = runCatching {
            repo.saveCoachConfig(provider = "ollama", model = "", apiKey = null, baseUrl = "http://127.0.0.1:11434")
        }
        assertTrue(refused.isFailure)
        assertEquals("local", repo.localAiCoach.getPublicConfig().provider)
    }

    @Test
    fun `sanitizing keeps a weight target inside the daemon's range, in the lifter's unit`() {
        val limits = WeightLimits(minLb = 5.0, maxLb = 60.0)
        val clamped = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_target", weightLb = 150.0, label = "Set 150 LB"),
            unit = "LB",
            limits = limits
        )
        assertEquals(60.0, clamped?.weightLb)
        assertEquals("Set 60 LB", clamped?.label)

        val kg = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_target", weightLb = 44.0, label = "spoofed"),
            unit = "KG"
        )
        assertEquals("Set 20 KG", kg?.label)

        val kgDelta = SwonalRepository.sanitizeCoachAction(
            CoachSuggestedAction(type = "set_weight_delta", deltaLb = -11.0, label = "spoofed"),
            unit = "KG"
        )
        assertEquals("Adjust -5 KG", kgDelta?.label)

        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_weight_target", weightLb = bad)))
            assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_weight_delta", deltaLb = bad)))
        }
        assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_weight_target")))
        assertNull(SwonalRepository.sanitizeCoachAction(CoachSuggestedAction(type = "set_mode", label = "Eccentric")))
    }

    private suspend fun withTimeoutUntil(condition: () -> Boolean) {
        withTimeout(CoachRepoHarness.AWAIT_MS) {
            while (!condition()) delay(10)
        }
    }
}
