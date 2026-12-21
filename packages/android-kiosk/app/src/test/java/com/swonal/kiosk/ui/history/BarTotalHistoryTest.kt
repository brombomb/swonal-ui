package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.ExerciseChartPoint
import com.swonal.kiosk.db.history.ExerciseChartRules
import com.swonal.kiosk.db.history.HistorySet
import com.swonal.kiosk.db.history.PrRule
import com.swonal.kiosk.db.history.PrTimelineEntry
import com.swonal.kiosk.db.history.PrTimelineRules
import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SetLogExerciseSummary
import com.swonal.kiosk.model.WeightLimits
import com.swonal.kiosk.strength.StrengthMoveScore
import com.swonal.kiosk.ui.dialogs.summary.exerciseBreakdown
import com.swonal.kiosk.ui.dialogs.summary.prCardText
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** History shows a Smart Bar move's sets, records and 1RMs as bar totals; its edits save per arm. */
class BarTotalHistoryTest {

    @Test
    fun `workout detail rows show the bar total`() {
        assertEquals("80 lb total × 10", WorkoutDetailFormat.full(40.0, 10, false, "LB", bar = true))
        assertEquals("40 lb × 10", WorkoutDetailFormat.full(40.0, 10, false, "LB"))
        assertEquals("81×8", WorkoutDetailFormat.compact(40.5, 8, false, "LB", bar = true))
    }

    @Test
    fun `a bar set with lighter reps reads as the bar total on one line`() {
        val set = HistorySet(
            id = "s", sessionId = "w", exerciseId = "dl", exerciseName = "Deadlift", muscleGroup = "Legs", accessory = "BAR",
            setNumber = 1, mode = "burnout", weightLb = 40.0, reps = 8, volumeLb = 320.0, timestampMs = 0L, assistedReps = 12
        )
        assertEquals("80 lb total × 8 + 12 Burnout", WorkoutDetailFormat.oneLine(set, false, "LB", bar = true))
        assertEquals("40 lb × 8 + 12 Burnout", WorkoutDetailFormat.oneLine(set, false, "LB"))
    }

    @Test
    fun `SAFETY editing a bar set shows the total and saves half of it`() {
        assertEquals(80.0, HistoryEditRules.toDisplay(40.0, "LB", bar = true))
        // Unchanged: nothing is rewritten.
        assertNull(HistoryEditRules.change(40.0, 80.0, 10, 10, "LB", bar = true))
        // 85 total typed: 42.5 per arm stored, which shows as 85 again.
        val (lb, reps) = HistoryEditRules.change(40.0, 85.0, 10, 10, "LB", bar = true)!!
        assertEquals(42.5, lb)
        assertNull(reps)
        assertEquals(85.0, HistoryEditRules.toDisplay(lb!!, "LB", bar = true))
        // The steppers stop at the machine's bar total on a bar move (Kevin 12-20), and stored values never pass the
        // machine's per-cable top: a Tonal 1 (and a model the daemon doesn't report) 200 total, 100 per arm ...
        assertEquals(200.0, HistoryEditRules.stepWeight(198.0, 5.0, "LB", bar = true))
        assertEquals(100.0, HistoryEditRules.toLb(400.0, "LB", bar = true))
        assertEquals(90.7, HistoryEditRules.maxWeight("KG", bar = true))
        val tonal1 = WeightLimits.fromDaemon(5.0, 100.0, 100.0)
        assertEquals(200.0, HistoryEditRules.stepWeight(198.0, 5.0, "LB", bar = true, machine = tonal1))
        assertEquals(100.0, HistoryEditRules.change(40.0, 240.0, 10, 10, "LB", bar = true, machine = tonal1)!!.first)
        // ... a Tonal 2 250 total, 125 per arm.
        val tonal2 = WeightLimits.fromDaemon(5.0, 125.0, 125.0)
        assertEquals(250.0, HistoryEditRules.stepWeight(248.0, 5.0, "LB", bar = true, machine = tonal2))
        assertEquals(125.0, HistoryEditRules.toLb(400.0, "LB", bar = true, machine = tonal2))
        assertEquals(113.3, HistoryEditRules.maxWeight("KG", bar = true, machine = tonal2))
        // A + tap at or above the top changes nothing (Neon 12-20): a set saved above the cap, and a Tonal 2's 250
        // total shown as 113.4 kg (the top in kg is 113.3).
        assertEquals(240.0, HistoryEditRules.stepWeight(240.0, 1.0, "LB", bar = true, machine = tonal1))
        assertEquals(113.4, HistoryEditRules.stepWeight(113.4, 0.5, "KG", bar = true, machine = tonal2))
        assertEquals(200.0, HistoryEditRules.stepWeight(240.0, -1.0, "LB", bar = true, machine = tonal1))
        // A set saved above the cap (240 total on a Tonal 1) is not rewritten while its weight is left as shown.
        assertNull(HistoryEditRules.change(120.0, 240.0, 10, 11, "LB", bar = true, machine = tonal1)!!.first)
        // A handle set is unchanged.
        assertEquals(85.0, HistoryEditRules.change(40.0, 85.0, 10, 10, "LB")!!.first)
        assertEquals(200.0, HistoryEditRules.stepWeight(198.0, 5.0, "LB"))
        assertEquals(200.0, HistoryEditRules.stepWeight(198.0, 5.0, "LB", machine = tonal1))
    }

    @Test
    fun `SAFETY a bar set edit never stores more per arm than half the total, lb and kg`() {
        for (unit in listOf("LB", "KG")) {
            var shown = 1.0
            while (shown <= 400.0) {
                val lb = HistoryEditRules.toLb(shown, unit, bar = true)
                val totalLb = if (unit == "KG") shown * com.swonal.kiosk.model.Units.KG_TO_LB else shown
                assertTrue(lb * 2 <= totalLb + 0.05 + 1e-9, "$shown $unit stored $lb")
                shown += 0.5
            }
        }
    }

    private fun entry(weight: Double, prev: Double?) = PrTimelineEntry(
        eventId = "e", sessionId = "s", exerciseId = "ex", exerciseName = "Deadlift", bodyweight = false,
        isFirst = prev == null, weightLb = weight, reps = 5, mode = "standard", prevWeightLb = prev,
        prevReps = prev?.let { 5 }, achievedAtMs = 0L
    )

    @Test
    fun `PR timeline shows bar totals and their gain`() {
        assertEquals("100 lb total (+10)", PrTimelineRules.recordText(entry(50.0, 45.0), "LB", bar = true))
        assertEquals("50 lb (+5)", PrTimelineRules.recordText(entry(50.0, 45.0), "LB"))
    }

    @Test
    fun `the exercise chart shows bar totals for weights, volume as stored`() {
        val pt = ExerciseChartPoint(
            sessionId = "s", startMs = 0L, best = PrRule.Best(50.0, 6), bestMode = "standard",
            estimated1RmLb = 60.0, estimated1RmSet = PrRule.Best(50.0, 6), estimated1RmMode = "standard",
            maxReps = 6, volumeLb = 900.0, setCount = 3, hadPr = false
        )
        val bar = ExerciseChartMath.barTotals(listOf(pt)).single()
        assertEquals(100.0, bar.best.weightLb)
        assertEquals(120.0, bar.estimated1RmLb)
        assertEquals(100.0, bar.estimated1RmSet.weightLb)
        assertEquals(900.0, bar.volumeLb)
        assertEquals("Nov 28 · 100 lb total × 6", ExerciseChartMath.caption(bar, ExerciseChartRules.Metric.BEST_WEIGHT, "LB", "Nov 28", bar = true))
    }

    @Test
    fun `strength moves show a bar move's 1RM as the bar total`() {
        val move = StrengthMoveScore(exerciseId = "ex", name = "Deadlift", group = null, notScored = null, points = 10, strengthLb = 60.0, workouts = 3)
        // group null: not listed in a region, so check through the region-less line via a grouped copy.
        val grouped = com.swonal.kiosk.strength.StrengthGroup.entries.first()
        val section = StrengthMovesModel.section(listOf(move.copy(group = grouped)), "LB") { it == "ex" }
        assertTrue(section.regions.single().moves.single().detail.startsWith("Est. 1RM 120 lb total"))
        val handles = StrengthMovesModel.section(listOf(move.copy(group = grouped)), "LB")
        assertTrue(handles.regions.single().moves.single().detail.startsWith("Est. 1RM 60 lb ·"))
    }

    private fun set(exId: String, name: String, weight: Double, reps: Int) = SetLog(
        id = "$exId-$weight-$reps", exerciseId = exId, weightLb = weight, repsCompleted = reps,
        exercise = SetLogExerciseSummary(name = name, muscleGroup = "Legs", accessory = if (exId == "dl") "BAR" else "HANDLES")
    )

    @Test
    fun `the workout summary shows a bar move's best set and PR as bar totals`() {
        val sets = listOf(set("dl", "Deadlift", 50.0, 6), set("bp", "Bench Press", 40.0, 8))
        val isBar = { id: String -> id == "dl" }
        val lines = exerciseBreakdown(sets, emptyList(), "LB", isBar)
        // The best set says "total" on a bar move (safety review F5); spoken, "lb total".
        assertEquals("100 total × 6", lines[0].best)
        assertTrue(lines[0].spoken.contains("best 100 lb total for 6 reps"), lines[0].spoken)
        assertEquals("40 × 8", lines[1].best)
        assertTrue(lines[1].spoken.contains("best 40 lb for 8 reps"), lines[1].spoken)
        val card = prCardText(PrHit("Deadlift", oneRepMaxEst = 60.0, weightLb = 50.0, reps = 6), sets, "LB", isBar)
        assertEquals("100 × 6", card.headline)
        assertEquals("lb total", card.unitLabel)
        assertEquals("est. 1RM 120", card.detail)
        assertTrue(card.spoken.contains("100 lb total for 6 reps"), card.spoken) // TalkBack says "total" too
        val bench = prCardText(PrHit("Bench Press", oneRepMaxEst = 50.0, weightLb = 40.0, reps = 8), sets, "LB", isBar)
        assertTrue(bench.spoken.contains("40 lb for 8 reps") && !bench.spoken.contains("total"), bench.spoken)
    }

    @Test
    fun `a bar PR's beaten record is a bar total too`() {
        val sets = listOf(set("dl", "Deadlift", 50.0, 6))
        val isBar = { id: String -> id == "dl" }
        val hit = PrHit("Deadlift", oneRepMaxEst = 60.0, weightLb = 50.0, reps = 6, prevWeightLb = 45.0, prevReps = 8)
        val card = prCardText(hit, sets, "LB", isBar)
        assertEquals("100 × 6", card.headline)
        assertEquals("was 90 × 8 · est. 1RM 120", card.detail)
        assertEquals(
            "Deadlift, new personal record, 100 lb total for 6 reps, was 90 lb total for 8 reps, estimated one rep max 120 lb total",
            card.spoken
        )
        // The same weight for more reps: no extra decimals. Two totals that would read alike in 0.5 kg steps get 0.1 kg.
        assertEquals("45.5 × 6", prCardText(hit.copy(prevWeightLb = 50.0, prevReps = 5), sets, "KG", isBar).headline)
        val close = prCardText(hit.copy(weightLb = 50.2, prevWeightLb = 50.0), sets, "KG", isBar)
        assertEquals("45.5 × 6", close.headline)
        assertEquals("was 45.4 × 8 · est. 1RM 54.5", close.detail)
    }
}
