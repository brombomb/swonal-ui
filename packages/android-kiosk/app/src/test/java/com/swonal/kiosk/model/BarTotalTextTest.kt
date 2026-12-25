package com.swonal.kiosk.model

import com.swonal.kiosk.db.history.LastTime
import com.swonal.kiosk.db.history.LastTimeSet
import com.swonal.kiosk.engine.LocalAiCoachEngine
import com.swonal.kiosk.net.SwonalRepository
import com.swonal.kiosk.ui.LastTimeFormat
import com.swonal.kiosk.ui.ModeWording
import com.swonal.kiosk.ui.history.PrCelebration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale
import java.util.TimeZone

/** Text the workout screen shows for a Smart Bar move: bar totals, labelled; handle moves as before. */
class BarTotalTextTest {

    private val lastTime = LastTime(
        sessionId = "s", startedAt = "2026-11-28T17:00:00.000Z",
        sets = listOf(LastTimeSet(20.0, 10), LastTimeSet(22.5, 8)), prWeightLb = 25.0, prReps = null
    )

    private fun lastLine(bar: Boolean) = LastTimeFormat.format(
        lastTime, "LB", nowMs = 1_796_000_000_000L, timeZone = TimeZone.getTimeZone("UTC"), locale = Locale.US, barTotal = bar
    )

    @Test
    fun `the Last time line shows bar totals on a bar move`() {
        assertEquals("Last time (Nov 28): 40×10, 45×8 · PR 50 lb total", lastLine(bar = true))
        assertEquals("Last time (Nov 28): 20×10, 22.5×8 · PR 25 lb", lastLine(bar = false))
    }

    @Test
    fun `the AUTO next-set message shows the bar total`() {
        val change = WeightChange.Adjusted(newWeightLb = 21.0, pctChange = 5, repDelta = 2)
        assertTrue(ExerciseSettingsPolicy.changeMessage(change, "LB", null, true, barTotal = true).startsWith("Next set: 42 lb total ("))
        assertTrue(ExerciseSettingsPolicy.changeMessage(change, "LB", null, true).startsWith("Next set: 21 lb ("))
        assertEquals("Maximum weight reached (200 lb total)", ExerciseSettingsPolicy.changeMessage(WeightChange.AtMaximum(100.0), "LB", null, true, barTotal = true))
    }

    @Test
    fun `a PR on a bar move celebrates the bar totals`() {
        val set = PrCelebration.LoggedSet(
            exerciseName = "Deadlift", weightLb = 50.0, reps = 6, unit = "LB",
            newPr = true, firstTime = false, previousBestWeightLb = 45.0, previousBestReps = 6
        )
        val bar = PrCelebration.eventFor(set.copy(barTotal = true)) as PrCelebration.Celebrate
        // Every doubled number says "total" (Decision 6; safety review F5).
        assertEquals("Deadlift · 100 lb total × 6 · +10 lb total", bar.detail)
        assertEquals("lb total", bar.card!!.unitLabel)
        assertEquals("+10 lb total", bar.card!!.gain)
        assertEquals(1000, bar.card!!.weightTenths)
        val handles = PrCelebration.eventFor(set) as PrCelebration.Celebrate
        assertEquals("Deadlift · 50 lb × 6 · +5 lb", handles.detail)
        assertEquals("lb", handles.card!!.unitLabel)
        // Same weight, more reps: the card's "best was" line names the old total.
        val reps = PrCelebration.eventFor(set.copy(previousBestWeightLb = 50.0, previousBestReps = 5, barTotal = true))
            as PrCelebration.Celebrate
        assertEquals("Best was 100 lb total × 5", reps.card!!.best)
    }

    @Test
    fun `the mode row's added load on a bar move is the total, labelled`() {
        // MainActivity: modifierValue(norm, effPct, BarWeight.compact(modifierLb, unit, barTotal), BarWeight.unitLabel(unit, barTotal)).
        assertEquals("+25% (+20 LB TOTAL)", ModeWording.modifierValue("chains", 25, BarWeight.compact(10.0, "LB", true), BarWeight.unitLabel("LB", true)))
        assertEquals("+25% (+10 LB)", ModeWording.modifierValue("chains", 25, BarWeight.compact(10.0, "LB", false), BarWeight.unitLabel("LB", false)))
        val main = java.io.File("src/main/java/com/swonal/kiosk/ui/MainActivity.kt").readText()
        assertTrue(main.contains("ModeWording.modifierValue(norm, effPct, modifierDisp, BarWeight.unitLabel(unit, barTotal))"))
    }

    @Test
    fun `SAFETY a spoken bar total is halved for the motor and labelled as the total`() {
        val target = LocalAiCoachEngine.detectVoiceCommand("set weight to 81 pounds", "LB", barTotal = true)!!
        val t = LocalAiCoachEngine.barTotalCommand(target, "LB")
        assertEquals(40.5, t.targetLb, "81 total: 40.5 per arm")
        assertEquals("Set Weight to 81 lb total", t.label)
        val half = LocalAiCoachEngine.barTotalCommand(LocalAiCoachEngine.detectVoiceCommand("set weight to 81.5", "LB", barTotal = true)!!, "LB")
        assertEquals(40.5, half.targetLb, "81.5 total rounds down to 81")

        // Up to the bar total's range, twice the motor's per-cable top: on a Tonal 1 (200 lb total) 300 said is 100
        // per arm (not 150), and marked as cut down; on a Tonal 2 (250 total) 125 per arm.
        val said300 = LocalAiCoachEngine.detectVoiceCommand("set weight to 300", "LB", barTotal = true)!!
        val big = LocalAiCoachEngine.barTotalCommand(said300, "LB", WeightLimits.MACHINE_DEFAULT)
        assertEquals(100.0, big.targetLb)
        assertTrue(big.capped)
        val big2 = LocalAiCoachEngine.barTotalCommand(said300, "LB", WeightLimits.fromDaemon(5.0, 125.0, 125.0))
        assertEquals(125.0, big2.targetLb)
        assertTrue(big2.capped)
        // 180 said is under that top: 90 per arm, as said.
        val under = LocalAiCoachEngine.barTotalCommand(LocalAiCoachEngine.detectVoiceCommand("set weight to 180", "LB", barTotal = true)!!, "LB", WeightLimits.MACHINE_DEFAULT)
        assertEquals(90.0, under.targetLb)

        val add = LocalAiCoachEngine.barTotalCommand(LocalAiCoachEngine.detectVoiceCommand("add 5 pounds", "LB", barTotal = true)!!, "LB")
        assertEquals(2.5, add.deltaLb)
        assertEquals("Add +5 lb total", add.label)
        val drop = LocalAiCoachEngine.barTotalCommand(LocalAiCoachEngine.detectVoiceCommand("drop 3 pounds", "LB", barTotal = true)!!, "LB")
        assertEquals(-1.5, drop.deltaLb)
        assertEquals("Drop -3 lb total", drop.label)

        // The coach's step cap applies to what was said: "add 30" is capped at 20 total, 10 per arm.
        val capped = LocalAiCoachEngine.barTotalCommand(LocalAiCoachEngine.detectVoiceCommand("add 30 pounds", "LB", barTotal = true)!!, "LB")
        assertEquals(10.0, capped.deltaLb)
        assertTrue(capped.capped)
    }

    @Test
    fun `SAFETY every spoken bar target sends at most half of it`() {
        for (said in 10..400) {
            val cmd = LocalAiCoachEngine.barTotalCommand(
                LocalAiCoachEngine.detectVoiceCommand("set weight to $said", "LB", barTotal = true)!!, "LB"
            )
            assertTrue(cmd.targetLb!! * 2 <= said, "said $said, sent ${cmd.targetLb}")
        }
        for (said in listOf(5, 10, 20, 45, 90, 180)) {
            val cmd = LocalAiCoachEngine.barTotalCommand(
                LocalAiCoachEngine.detectVoiceCommand("set weight to $said kg", "KG", barTotal = true)!!, "KG"
            )
            assertTrue(cmd.targetLb!! * 2 <= said * Units.KG_TO_LB + 1e-6, "said $said kg, sent ${cmd.targetLb} lb")
        }
    }

    @Test
    fun `a handle move's spoken weight is unchanged`() {
        val t = LocalAiCoachEngine.detectVoiceCommand("set weight to 80 pounds", "LB")!!
        assertEquals(80.0, t.targetLb)
        assertEquals("Set Weight to 80 lb", t.label)
    }

    @Test
    fun `the embedded coach route reads barTotal and echoes it, as server-app does`() {
        // The web client keeps a bar move's coach weight action only with the echo (a coach that ignored the flag
        // would send the spoken total per arm). Pinned in the source: the route needs a running server.
        val src = java.io.File("src/main/java/com/swonal/kiosk/server/EmbeddedApiRouter.kt").readText()
        // Only a JSON true or false (CodeRabbit #380): anything else is a 400 (OptionalJsonBooleanTest).
        assertTrue(src.contains("val askedBar = optionalJsonBoolean(b, \"barTotal\") == true"))
        assertTrue(src.contains("barTotal = askedBar"))
        assertTrue(src.contains("if (askedBar) put(\"barTotal\", true)"))
    }

    @Test
    fun `coach buttons on a bar move are labelled with the bar total`() {
        val step = SwonalRepository.sanitizeCoachAction(CoachSuggestedAction("set_weight_delta", deltaLb = 2.5), "LB", barTotal = true)!!
        assertEquals("Adjust +5 LB TOTAL", step.label)
        assertEquals(2.5, step.deltaLb)
        assertTrue(step.barTotal)
        val target = SwonalRepository.sanitizeCoachAction(CoachSuggestedAction("set_weight_target", weightLb = 40.0), "LB", barTotal = true)!!
        assertEquals("Set 80 LB TOTAL", target.label)
        assertEquals(40.0, target.offeredLb)
        val handles = SwonalRepository.sanitizeCoachAction(CoachSuggestedAction("set_weight_target", weightLb = 40.0), "LB")!!
        assertEquals("Set 40 LB", handles.label)
    }
}
