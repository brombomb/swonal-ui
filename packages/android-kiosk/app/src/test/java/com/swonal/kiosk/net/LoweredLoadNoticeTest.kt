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
 * and goes out lighter than asked, over the machine's per-cable limit (the base) or with a mode's extra trimmed so the
 * peak fits (the base is kept, as Tonal's own app does), is said once, not done silently (tonal-dsx.178: a 185 lb setpoint went out as 125 at Eccentric +60 % with nothing on screen).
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
    fun `eccentric at 60 percent keeps the lifter's base and trims the extra, and says so`() = withCoachRepo(legacyWeightRange = false) {
        start()
        // 100 at +60% on a Tonal 1: the base stays 100, no extra fits
        repo.setWeight(100.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(100.0, "eccentric", 0), sent().last())
        // 80 at +60%: 80, the extra trimmed to 25%
        repo.setWeight(80.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
        awaitSent(2)
        assertEquals(Triple(80.0, "eccentric", 25), sent().last())
        assertEquals(
            listOf(
                "Eccentric trimmed to 0% to keep the peak within 100 LB per cable.",
                "Eccentric trimmed to 25% to keep the peak within 100 LB per cable."
            ),
            messages()
        )
        // The dial shows the lifter's base and the % sent
        assertEquals(80.0, repo.latestTelemetryFrame().targetWeightLb)
        assertEquals(25, repo.latestTelemetryFrame().modifierPct)
    }

    @Test
    fun `dialing the base down after a trim gives the mode's extra back, as Tonal's app does`() = withCoachRepo(legacyWeightRange = false) {
        start()
        repo.setWeight(100.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(100.0, "eccentric", 0), sent().last())
        // The lifter taps -5: from the 60% asked, not the 0% the trim made of it: 95 x 1.05 = 99.75
        repo.stepWeight(-5.0)
        awaitSent(2)
        assertEquals(Triple(95.0, "eccentric", 5), sent().last())
        assertEquals(
            listOf(
                "Eccentric trimmed to 0% to keep the peak within 100 LB per cable.",
                "Eccentric trimmed to 5% to keep the peak within 100 LB per cable."
            ),
            messages()
        )
    }

    @Test
    fun `a weight-only change after a trim, a coach target say, gets the extra back, even with a stale frame shown`() =
        withCoachRepo(legacyWeightRange = false) {
            start()
            repo.setWeight(100.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
            awaitSent(1)
            assertEquals(Triple(100.0, "eccentric", 0), sent().last())
            // No mode or % given (a coach target, the overload pill): the 60% asked for the load shown.
            repo.setWeight(95.0, allowWhileEngaged = false)
            awaitSent(2)
            assertEquals(Triple(95.0, "eccentric", 5), sent().last())
            // A frame built before that send shows 100 lb at 0% again: the % asked for it is still known.
            repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = 100.0, profileMode = "eccentric", modifierPct = 0))
            settle()
            repo.setWeight(80.0, allowWhileEngaged = false)
            awaitSent(3)
            assertEquals(Triple(80.0, "eccentric", 25), sent().last())
        }

    @Test
    fun `a load owed while the board link is down is not said while it is only owed`() =
        withCoachRepo(legacyWeightRange = false) {
            start()
            reportBoardLinkLost()
            clear()
            repo.setWeight(185.0, allowWhileEngaged = false)
            settle()
            // Owed at the 100 lb it will go out at; nothing went out, so nothing is said yet (a newer weight can still
            // replace it). Delivery goes through setWeight / carryOwedWeight with the weight asked, and says it then.
            assertEquals(100.0, repo.owedWeightForTest())
            assertEquals(0, sent().size)
            assertEquals(emptyList<String>(), messages().filter { "per cable" in it })
        }

    @Test
    fun `a hand change put back for no link keeps the % asked for the load still shown`() =
        withCoachRepo(legacyWeightRange = false) {
            start()
            repo.setWeight(80.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
            awaitSent(1)
            assertEquals(Triple(80.0, "eccentric", 25), sent().last())
            // The link drops while a motor is expected: a modifier change of 30% is put back (80 lb at 25% still shown).
            repo.localDaemon.stop()
            withTimeoutOrNull(CoachRepoHarness.AWAIT_MS) { while (repo.localDaemon.connected.value) delay(10) }
            repo.motorLinkGraceMs = 60_000L
            repo.noteMotorLinkSeenForTest()
            repo.setModifierPct(30)
            assertEquals(80.0, repo.latestTelemetryFrame().targetWeightLb)
            assertEquals(25, repo.latestTelemetryFrame().modifierPct)
            // Back: entering 60 lb starts from the 60% asked, not the 30% put back.
            repo.localDaemon.start()
            withTimeoutOrNull(15_000) { while (!repo.localDaemon.connected.value) delay(20) }
            settle()
            val before = sent().size
            repo.enterWeight(60.0)
            awaitSent(before + 1)
            assertEquals(Triple(60.0, "eccentric", 60), sent().last())
        }

    @Test
    fun `a command worked out before (a Work-In partner's 170 lb) is said with the weight it asked`() =
        withCoachRepo(legacyWeightRange = false) {
            start()
            // As the partner, owed and routine-advance paths pass it: the 100 lb command and the 170 asked.
            repo.setWeight(100.0, "standard", 0, allowWhileEngaged = false, askedWeightLb = 170.0)
            awaitSent(1)
            assertEquals(Triple(100.0, "standard", 0), sent().last())
            assertEquals(listOf("170 LB is over the 100 LB per cable limit. Set to 100 LB."), messages())
        }

    @Test
    fun `the % asked is still known for a load shown after three newer sends not echoed yet (four kept)`() =
        withCoachRepo(legacyWeightRange = false) {
            start()
            repo.setWeight(100.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
            repo.setWeight(95.0, allowWhileEngaged = false)
            repo.setWeight(90.0, allowWhileEngaged = false)
            repo.setWeight(85.0, allowWhileEngaged = false)
            awaitSent(4)
            // 85 x 1.17 = 99.45
            assertEquals(Triple(85.0, "eccentric", 17), sent().last())
            // Frames built before those sends still show 100 lb at 0%.
            repo.handleLocalTelemetryFrame(TelemetryFrame(targetWeightLb = 100.0, profileMode = "eccentric", modifierPct = 0))
            settle()
            repo.setWeight(80.0, allowWhileEngaged = false)
            awaitSent(5)
            assertEquals(Triple(80.0, "eccentric", 25), sent().last())
        }

    @Test
    fun `a weight over the limit in a mode says both`() = withCoachRepo(legacyWeightRange = false) {
        start()
        repo.setWeight(185.0, profileMode = "eccentric", modifierPct = 60, allowWhileEngaged = false)
        awaitSent(1)
        assertEquals(Triple(100.0, "eccentric", 0), sent().last())
        assertEquals(
            listOf(
                "185 LB is over the 100 LB per cable limit. Set to 100 LB. " +
                    "Eccentric trimmed to 0% to keep the peak within 100 LB per cable."
            ),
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
