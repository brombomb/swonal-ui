package com.swonal.kiosk.ui.dialogs.summary

import com.swonal.kiosk.model.PrHit
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.SetLogExerciseSummary
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale
import java.util.TimeZone

/** The post-workout summary's numbers and text ([SummaryModel.kt]). */
class SummaryModelTest {

    private fun set(
        exerciseId: String,
        name: String,
        muscle: String,
        weightLb: Double,
        reps: Int,
        volumeLb: Double? = null,
        accessory: String = "HANDLES"
    ) = SetLog(
        id = "$exerciseId-$weightLb-$reps",
        exerciseId = exerciseId,
        weightLb = weightLb,
        repsCompleted = reps,
        volumeLb = volumeLb,
        exercise = SetLogExerciseSummary(name, muscle, accessory)
    )

    private fun <T> withLocale(locale: Locale, block: () -> T): T {
        val saved = Locale.getDefault()
        return try {
            Locale.setDefault(locale)
            block()
        } finally {
            Locale.setDefault(saved)
        }
    }

    @Test
    fun `grouped numbers match US comma grouping, from 0 to the largest Long`() {
        val values = listOf(0L, 7L, 999L, 1_000L, 12_480L, 999_999L, 1_234_567L, 10_000_000_000L, Long.MAX_VALUE)
        values.forEach { assertEquals(String.format(Locale.US, "%,d", it), groupedWhole(it), "value $it") }
        assertEquals("0", groupedWhole(-5L))
    }

    @Test
    fun `grouped numbers write into a reused buffer and return their length`() {
        val buffer = CharArray(GROUPED_MAX_CHARS)
        assertEquals(6, writeGrouped(12_480L, buffer))
        assertEquals("12,480", String(buffer, 0, 6))
        assertEquals(1, writeGrouped(3L, buffer))
        assertEquals("3", String(buffer, 0, 1))
        assertEquals(GROUPED_MAX_CHARS, writeGrouped(Long.MAX_VALUE, buffer))
    }

    @Test
    fun `grouped numbers use ASCII digits whatever the device locale`() {
        assertEquals("12,480", withLocale(Locale.forLanguageTag("ar-EG")) { groupedWhole(12_480L) })
        assertEquals("1,234,567", withLocale(Locale.GERMANY) { groupedWhole(1_234_567L) })
    }

    @Test
    fun `the hero is the total in the lifter's unit, as a whole number`() {
        assertEquals(12_480L, heroValue(12_480.0, "LB"))
        assertEquals(12_481L, heroValue(12_480.6, "LB"))
        // Rounded once: 12,480.45 is 12,480, not 12,480.5 then 12,481.
        assertEquals(12_480L, heroValue(12_480.45, "LB"))
        // 1,000 lb = 453.59 kg.
        assertEquals(454L, heroValue(1_000.0, "KG"))
        // 999.7 lb = 453.455 kg: 453, not 453.5 then 454.
        assertEquals(453L, heroValue(999.7, "KG"))
        assertEquals(0L, heroValue(0.0, "LB"))
        assertEquals(0L, heroValue(-10.0, "LB"))
        assertEquals(0L, heroValue(Double.NaN, "LB"))
    }

    @Test
    fun `the strip's duration is minutes and seconds, with hours from an hour`() {
        assertEquals("0:00", stripDuration(0L))
        assertEquals("0:59", stripDuration(59L))
        assertEquals("42:18", stripDuration(42L * 60 + 18))
        assertEquals("1:05:09", stripDuration(3_600L + 5 * 60 + 9))
        assertEquals("0:00", stripDuration(-30L))
        assertEquals("42:18", withLocale(Locale.forLanguageTag("ar-EG")) { stripDuration(42L * 60 + 18) })
    }

    @Test
    fun `TalkBack hears the duration in words`() {
        assertEquals("42 minutes 18 seconds", spokenDuration(42L * 60 + 18))
        assertEquals("1 hour 5 minutes 9 seconds", spokenDuration(3_600L + 5 * 60 + 9))
        assertEquals("2 hours 1 second", spokenDuration(7_201L))
        assertEquals("1 minute", spokenDuration(60L))
        assertEquals("0 seconds", spokenDuration(0L))
        assertEquals("0 seconds", spokenDuration(-5L))
    }

    @Test
    fun `the header line names the lifter and the day the workout ended, in the device's zone`() {
        val utc = TimeZone.getTimeZone("UTC")
        val end = "2026-12-14T23:30:00.000Z"
        assertEquals("Alex · Mon, Dec 14", headerSubline("Alex", end, "2026-12-14T22:30:00.000Z", utc))
        assertEquals("Alex · Tue, Dec 15", headerSubline("Alex", end, "", TimeZone.getTimeZone("Asia/Tokyo")))
        // No end time: the start's day.
        assertEquals("Alex · Sun, Dec 13", headerSubline("Alex", null, "2026-12-13T10:00:00Z", utc))
    }

    @Test
    fun `a missing name or date is left out, and nothing at all gives no line`() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("Mon, Dec 14", headerSubline(null, "2026-12-14T10:00:00.000Z", "", utc))
        assertEquals("Mon, Dec 14", headerSubline("  ", "2026-12-14T10:00:00.000Z", "", utc))
        assertEquals("Alex", headerSubline("Alex", "not a date", "", utc))
        assertNull(headerSubline(null, null, "", utc))
    }

    @Test
    fun `percentages always sum to 100, the largest remainders getting the extra points`() {
        assertEquals(listOf(34, 33, 33), roundedPercents(listOf(1.0, 1.0, 1.0)))
        assertEquals(listOf(67, 33), roundedPercents(listOf(2.0, 1.0)))
        assertEquals(listOf(38, 31, 18, 13), roundedPercents(listOf(4_740.0, 3_870.0, 2_250.0, 1_620.0)))
        assertEquals(listOf(0, 0), roundedPercents(listOf(0.0, 0.0)))
        val many = roundedPercents(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0))
        assertEquals(100, many.sum())
    }

    @Test
    fun `muscles split by volume, largest first, with stored volume preferred`() {
        val split = muscleSplit(listOf(
            set("bench", "Bench Press", "Chest", 100.0, 10),
            set("row", "Seated Row", "Back", 100.0, 10, volumeLb = 3_000.0),
            set("curl", "Curl", "Arms", 50.0, 10)
        ))!!
        assertFalse(split.bySets)
        assertEquals(listOf("Back", "Chest", "Arms"), split.shares.map { it.name })
        assertEquals(listOf(67, 22, 11), split.shares.map { it.percent })
        assertEquals(100, split.shares.sumOf { it.percent })
    }

    @Test
    fun `a set with no muscle group counts as Other, and a tiny share still gets a visible segment`() {
        val split = muscleSplit(listOf(
            set("a", "A", "Legs", 200.0, 100),
            set("b", "B", "  ", 1.0, 1)
        ))!!
        assertEquals(listOf("Legs", OTHER_MUSCLE), split.shares.map { it.name })
        assertEquals(0, split.shares[1].percent)
        assertEquals("<1%", split.shares[1].label)
        assertEquals("100%", split.shares[0].label)
        assertEquals(MIN_SEGMENT_PERCENT, split.shares[1].weight)
        assertEquals(100f, split.shares[0].weight)
    }

    @Test
    fun `a split by volume leaves out a group with no volume instead of showing it under 1%`() {
        val split = muscleSplit(listOf(
            set("bench", "Bench Press", "Chest", 135.0, 8),
            set("row", "Seated Row", "Back", 100.0, 0),
            set("crunch", "Crunch", "Core", 0.0, 20, accessory = "NONE")
        ))!!
        assertEquals(false, split.bySets)
        assertEquals(listOf("Chest"), split.shares.map { it.name })
        assertEquals(listOf("100%"), split.shares.map { it.label })
    }

    @Test
    fun `past five groups the smallest are merged into Other, listed last`() {
        val sets = listOf("Chest" to 600, "Back" to 500, "Legs" to 400, "Shoulders" to 300, "Arms" to 200, "Core" to 100)
            .map { (muscle, vol) -> set(muscle, muscle, muscle, 1.0, 1, volumeLb = vol.toDouble()) } +
            set("x", "X", "", 1.0, 1, volumeLb = 50.0)
        val split = muscleSplit(sets)!!
        assertEquals(MAX_MUSCLE_SEGMENTS, split.shares.size)
        assertEquals(listOf("Chest", "Back", "Legs", "Shoulders", OTHER_MUSCLE), split.shares.map { it.name })
        // Other = Arms 200 + Core 100 + the unnamed 50 of 2,150.
        assertEquals(listOf(28, 23, 19, 14, 16), split.shares.map { it.percent })
    }

    @Test
    fun `sets without any volume split by set count instead`() {
        val split = muscleSplit(listOf(
            set("pushup", "Push-up", "Chest", 0.0, 15, accessory = "BODYWEIGHT"),
            set("pushup", "Push-up", "Chest", 0.0, 12, accessory = "BODYWEIGHT"),
            set("squat", "Air Squat", "Legs", 0.0, 20, accessory = "BODYWEIGHT")
        ))!!
        assertTrue(split.bySets)
        assertEquals(listOf("Chest" to 67, "Legs" to 33), split.shares.map { it.name to it.percent })
    }

    @Test
    fun `a split by sets counts the two sides of a set once`() {
        val split = muscleSplit(listOf(
            set("pallof", "Pallof Press", "Core", 0.0, 0).copy(side = 1),
            set("pallof", "Pallof Press", "Core", 0.0, 0).copy(side = 2),
            set("bench", "Bench Press", "Chest", 0.0, 0)
        ))!!
        assertTrue(split.bySets)
        assertEquals(listOf("Core" to 50, "Chest" to 50), split.shares.map { it.name to it.percent })
    }

    @Test
    fun `no sets, no split`() {
        assertNull(muscleSplit(emptyList()))
    }

    @Test
    fun `the breakdown groups by exercise in first-appearance order with set counts`() {
        val lines = exerciseBreakdown(listOf(
            set("row", "Seated Row", "Back", 120.0, 8),
            set("bench", "Bench Press", "Chest", 135.0, 8),
            set("row", "Seated Row", "Back", 130.0, 6)
        ), emptyList(), "LB")
        assertEquals(listOf("Seated Row", "Bench Press"), lines.map { it.name })
        assertEquals(listOf("2 sets", "1 set"), lines.map { it.sets })
    }

    @Test
    fun `the best set is ranked as PRs are, heaviest first then most reps`() {
        val lines = exerciseBreakdown(listOf(
            set("bench", "Bench Press", "Chest", 150.0, 8),
            set("bench", "Bench Press", "Chest", 155.0, 3),
            set("bench", "Bench Press", "Chest", 155.0, 5),
            set("bench", "Bench Press", "Chest", 140.0, 12)
        ), emptyList(), "LB")
        // Not the highest volume (140 × 12) nor the most reps: the heaviest, then its best reps.
        assertEquals("155 × 5", lines.single().best)
        assertEquals("Bench Press, 4 sets, best 155 lb for 5 reps", lines.single().spoken)
    }

    @Test
    fun `a bodyweight exercise's best set is its most reps, whatever weight it carries`() {
        val line = exerciseBreakdown(listOf(
            set("pull", "Pull-up", "Back", 20.0, 8, accessory = "BODYWEIGHT"),
            set("pull", "Pull-up", "Back", 0.0, 12, accessory = " bodyweight ")
        ), emptyList(), "LB").single()
        assertEquals("12 reps", line.best)
    }

    @Test
    fun `sets with no counted rep never make the best set`() {
        val line = exerciseBreakdown(listOf(set("fly", "Chest Fly", "Chest", 40.0, 0)), emptyList(), "LB").single()
        assertEquals("—", line.best)
        assertEquals("Chest Fly, 1 set, best no counted set", line.spoken)
    }

    @Test
    fun `an exercise with a new PR is tagged, and weights follow the unit`() {
        val lines = exerciseBreakdown(listOf(
            set("bench", "Bench Press", "Chest", 100.0, 5),
            set("row", "Seated Row", "Back", 100.0, 5)
        ), listOf(PrHit("Bench Press", 116.7, 100.0, 5)), "KG")
        assertEquals(listOf(true, false), lines.map { it.pr })
        assertEquals("45.5 × 5", lines[0].best)
        assertTrue(lines[0].spoken.endsWith(", personal record"))
    }

    @Test
    fun `an exercise without a name still gets a row`() {
        val line = exerciseBreakdown(listOf(SetLog(exerciseId = "e", weightLb = 50.0, repsCompleted = 5)), emptyList(), "LB").single()
        assertEquals("Exercise", line.name)
    }

    @Test
    fun `a PR card headlines the set and keeps the estimated 1RM as a detail`() {
        val hit = PrHit("Bench Press", oneRepMaxEst = 185.8, weightLb = 155.0, reps = 6)
        val card = prCardText(hit, listOf(set("bench", "Bench Press", "Chest", 155.0, 6)), "LB")
        assertEquals(PrCardText(
            "Bench Press", "155 × 6", "lb", "est. 1RM 185.8",
            "Bench Press, new personal record, 155 lb for 6 reps, estimated one rep max 185.8 lb"
        ), card)
        assertEquals("70.5 × 6", prCardText(hit, emptyList(), "KG").headline)
        assertEquals("kg", prCardText(hit, emptyList(), "KG").unitLabel)
    }

    @Test
    fun `a bodyweight PR card shows reps only, with no 1RM`() {
        val hit = PrHit("Push-up", oneRepMaxEst = 0.0, weightLb = 0.0, reps = 15)
        val card = prCardText(hit, listOf(set("pushup", "Push-up", "Chest", 0.0, 15, accessory = "BODYWEIGHT")), "LB")
        assertEquals(PrCardText("Push-up", "15", "reps", null, "Push-up, new personal record, 15 reps"), card)
        assertEquals("rep", prCardText(hit.copy(reps = 1), listOf(set("pushup", "Push-up", "Chest", 0.0, 1, accessory = "BODYWEIGHT")), "LB").unitLabel)
    }

    @Test
    fun `a PR card says the record it beat before the estimated 1RM`() {
        val hit = PrHit("Bench Press", oneRepMaxEst = 185.8, weightLb = 155.0, reps = 6, prevWeightLb = 150.0, prevReps = 6)
        val card = prCardText(hit, listOf(set("bench", "Bench Press", "Chest", 155.0, 6)), "LB")
        assertEquals(PrCardText(
            "Bench Press", "155 × 6", "lb", "was 150 × 6 · est. 1RM 185.8",
            "Bench Press, new personal record, 155 lb for 6 reps, was 150 lb for 6 reps, estimated one rep max 185.8 lb"
        ), card)
        assertEquals("was 68 × 6 · est. 1RM 84.5", prCardText(hit, emptyList(), "KG").detail)
    }

    @Test
    fun `two weights that read the same in 0_5 kg steps are shown to 0_1 kg on that card only`() {
        val bench = listOf(set("bench", "Bench Press", "Chest", 157.0, 5))
        val close = PrHit("Bench Press", oneRepMaxEst = 183.2, weightLb = 157.0, reps = 5, prevWeightLb = 156.0, prevReps = 6)
        assertEquals(PrCardText(
            "Bench Press", "71.2 × 5", "kg", "was 70.8 × 6 · est. 1RM 83",
            "Bench Press, new personal record, 71.2 kg for 5 reps, was 70.8 kg for 6 reps, estimated one rep max 83 kg"
        ), prCardText(close, bench, "KG"))
        // The breakdown keeps 0.5 kg steps.
        assertEquals("71 × 5", exerciseBreakdown(bench, listOf(close), "KG").single().best)
        // Weights that read apart stay in 0.5 kg steps.
        val apart = prCardText(close.copy(weightLb = 154.5, reps = 6, prevWeightLb = 152.0), bench, "KG")
        assertEquals("70 × 6", apart.headline)
        assertEquals("was 69 × 6 · est. 1RM 83", apart.detail)
        // The same weight for more reps reads the same on purpose.
        val moreReps = prCardText(close.copy(reps = 6, prevWeightLb = 157.0, prevReps = 5), bench, "KG")
        assertEquals("71 × 6", moreReps.headline)
        assertEquals("was 71 × 5 · est. 1RM 83", moreReps.detail)
        // lb is unaffected: exact changes nothing there.
        val lb = prCardText(close, bench, "LB")
        assertEquals("157 × 5", lb.headline)
        assertEquals("was 156 × 6 · est. 1RM 183.2", lb.detail)
    }

    @Test
    fun `a bodyweight PR card's record is its reps, whatever weight it carried`() {
        val hit = PrHit("Push-up", oneRepMaxEst = 0.0, weightLb = 0.0, reps = 15, prevWeightLb = 20.0, prevReps = 12)
        val card = prCardText(hit, listOf(set("pushup", "Push-up", "Chest", 0.0, 15, accessory = "BODYWEIGHT")), "LB")
        assertEquals(PrCardText("Push-up", "15", "reps", "was 12 reps", "Push-up, new personal record, 15 reps, was 12 reps"), card)
        val noWeight = prCardText(hit.copy(prevWeightLb = null, prevReps = 1), listOf(set("pushup", "Push-up", "Chest", 0.0, 15, accessory = "BODYWEIGHT")), "LB")
        assertEquals("was 1 rep", noWeight.detail)
    }

    @Test
    fun `a PR with no record before it, or only part of one, has no was`() {
        val bench = listOf(set("bench", "Bench Press", "Chest", 155.0, 6))
        val first = PrHit("Bench Press", oneRepMaxEst = 185.8, weightLb = 155.0, reps = 6)
        assertEquals("est. 1RM 185.8", prCardText(first, bench, "LB").detail)
        assertEquals("est. 1RM 185.8", prCardText(first.copy(prevWeightLb = 150.0), bench, "LB").detail)
        assertEquals("est. 1RM 185.8", prCardText(first.copy(prevReps = 6), bench, "LB").detail)
        assertEquals("Bench Press, new personal record, 155 lb for 6 reps, estimated one rep max 185.8 lb", prCardText(first.copy(prevReps = 6), bench, "LB").spoken)
        val pushUps = listOf(set("pushup", "Push-up", "Chest", 0.0, 15, accessory = "BODYWEIGHT"))
        assertNull(prCardText(PrHit("Push-up", 0.0, 0.0, 15, prevWeightLb = 0.0), pushUps, "LB").detail)
    }

    @Test
    fun `the dominant heart-rate zone is the one with the most time`() {
        assertEquals("Mostly Zone 3 · 37% of the time", dominantZoneText(listOf(9L, 20L, 37L, 26L, 9L)))
        assertEquals("Mostly Zone 2 · 50% of the time", dominantZoneText(listOf(0L, 5L, 5L, 0L, 0L)))
        assertNull(dominantZoneText(listOf(0L, 0L, 0L, 0L, 0L)))
        assertNull(dominantZoneText(emptyList()))
    }

    @Test
    fun `the trend line spans lowest to highest, and a flat trend sits in the middle`() {
        assertArrayEquals(floatArrayOf(0f, 0.5f, 1f), sparklineLevels(listOf(468, 490, 512)))
        assertArrayEquals(floatArrayOf(1f, 0f), sparklineLevels(listOf(520, 500)))
        assertArrayEquals(floatArrayOf(0.5f, 0.5f), sparklineLevels(listOf(500, 500)))
        assertEquals(0, sparklineLevels(emptyList()).size)
    }
}
