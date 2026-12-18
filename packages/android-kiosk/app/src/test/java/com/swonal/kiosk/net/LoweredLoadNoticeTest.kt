package com.swonal.kiosk.net

import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WeightLimits
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * A load that isn't the lifter's own dial change (a step, a remembered weight, a template, a coach or remote weight)
 * and goes out lighter than asked, over the machine's per-cable limit or for a mode's extra load, is said once, not
 * done silently (tonal-dsx.178: a 185 lb setpoint went out as 125 at Eccentric +60 % with nothing on screen).
 */
class LoweredLoadNoticeTest {

    /** The weight, profile and modifier of every `set_weight` the daemon received, in order. */
    private fun CoachRepoHarness.sent(): List<Triple<Double, String, Int>> = commands()
        .map { SwonalJson.parseToJsonElement(it).jsonObject }
        .filter { it["type"]?.jsonPrimitive?.content == "set_weight" }
        .map { Triple(it["weight_lb"]!!.jsonPrimitive.double, it["profile"]!!.jsonPrimitive.content, it["modifier_pct"]!!.jsonPrimitive.int) }

    private suspend fun CoachRepoHarness.awaitSent(count: Int) {
        withTimeoutOrNull(CoachRepoHarness.AWAIT_MS) { while (sent().size < count) delay(10) }
        settle()
        assertEquals(count, sent().size, "set_weights: ${sent()}")
    }

    private suspend fun CoachRepoHarness.start() {
        repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = 50.0))
        settle()
        clear()
    }

    @Test
    fun `a weight over a Tonal 1's 100 lb per cable goes out at 100 and says so once`() = withCoachRepo(legacyWeightRange = false) {
        start()
        val over = "185 LB is over the 100 LB per cable limit. Set to 100 LB."
        repo.setWeight(185.0, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(100.0, "standard", 0), sent().last())
        assertEquals(listOf(over), messages())
        // The same load again (a step loading again): not said again.
        repo.setWeight(185.0, allowWhileEngaged = false)
        awaitSent(2)
        assertEquals(listOf(over), messages())
        // A load inside the limit, then the heavy one again: said again.
        repo.setWeight(60.0, allowWhileEngaged = false)
        repo.setWeight(185.0, allowWhileEngaged = false)
        awaitSent(4)
        assertEquals(listOf(over, over), messages())
    }

    @Test
    fun `the lifter's own dial change in between means the next lowered load is said again`() = withCoachRepo(legacyWeightRange = false) {
        start()
        val over = "185 LB is over the 100 LB per cable limit. Set to 100 LB."
        repo.setWeight(185.0, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(listOf(over), messages())
        // The lifter taps - (their own change, which says nothing here): 95 goes out.
        repo.stepWeight(-5.0)
        awaitSent(2)
        assertEquals(95.0, sent().last().first)
        repo.setWeight(185.0, allowWhileEngaged = false)
        awaitSent(3)
        assertEquals(listOf(over, over), messages())
    }

    @Test
    fun `eccentric at 60 percent and 100 lb goes out at 62_5 and says why`() = withCoachRepo(legacyWeightRange = false) {
        start()
        repo.setWeight(100.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(62.5, "eccentric", 60), sent().last())
        assertEquals(
            listOf("Eccentric adds 60%, so the weight is 62.5 LB to keep the peak within 100 LB per cable."),
            messages()
        )
    }

    @Test
    fun `a Tonal 2's daemon lets 125 lb per cable through without a message`() = withCoachRepo(legacyWeightRange = false) {
        assertEquals(WeightLimits(5.0, 100.0), repo.uiStateFlow.value.weightLimits)
        healthJson.set(
            """{"status":"ok","minimum_resistance_lb":5,"maximum_resistance_lb":125,"machine_model":"tonal2","model_max_per_cable_lb":125}"""
        )
        // The kiosk reads it from the daemon's /health
        repo.refreshDiagnostics()
        withTimeoutOrNull(CoachRepoHarness.AWAIT_MS) { while (repo.uiStateFlow.value.weightLimits.maxLb != 125.0) delay(10) }
        assertEquals(WeightLimits(5.0, 125.0), repo.uiStateFlow.value.weightLimits)
        start()
        repo.setWeight(125.0, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(125.0, "standard", 0), sent().last())
        assertEquals(emptyList<String>(), messages())
    }

    @Test
    fun `nothing is said for a load that goes out as asked`() = withCoachRepo(legacyWeightRange = false) {
        start()
        repo.setWeight(80.0, profileMode = "eccentric", modifierPct = 25, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(80.0, "eccentric", 25), sent().last())
        assertEquals(emptyList<String>(), messages())
    }
}
