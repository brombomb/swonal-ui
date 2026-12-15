package com.swonal.kiosk.ui.history

import com.swonal.kiosk.ui.history.PrCelebration.Counts
import com.swonal.kiosk.ui.history.PrCelebration.PrCard
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PrCelebrationTest {

    private fun set(
        weightLb: Double = 110.0,
        reps: Int = 8,
        unit: String = "LB",
        newPr: Boolean = true,
        firstTime: Boolean = false,
        prevW: Double? = 100.0,
        prevR: Int? = 8,
        lifter: String? = null
    ) = PrCelebration.LoggedSet(
        exerciseName = "Bench Press",
        weightLb = weightLb,
        reps = reps,
        unit = unit,
        newPr = newPr,
        firstTime = firstTime,
        previousBestWeightLb = prevW,
        previousBestReps = prevR,
        lifterName = lifter,
        accentHex = "#FF007A"
    )

    @Test
    fun heavierPrShowsWeightGain() {
        val ev = PrCelebration.eventFor(set()) as PrCelebration.Celebrate
        assertEquals("New PR!", ev.headline)
        assertEquals("Bench Press · 110 lb × 8 · +10 lb", ev.detail)
        assertEquals("New PR! Bench Press · 110 lb × 8 · +10 lb", ev.announcement)
        assertEquals("#FF007A", ev.accentHex)
    }

    @Test
    fun sameWeightMoreRepsShowsRepGain() {
        val ev = PrCelebration.eventFor(set(weightLb = 100.0, reps = 10, prevW = 100.0, prevR = 8)) as PrCelebration.Celebrate
        assertEquals("Bench Press · 100 lb × 10 · +2 reps", ev.detail)
        val one = PrCelebration.eventFor(set(weightLb = 100.0, reps = 9, prevW = 100.0, prevR = 8)) as PrCelebration.Celebrate
        assertTrue(one.detail.endsWith("+1 rep"))
    }

    @Test
    fun partnerModeNamesTheLifter() {
        val ev = PrCelebration.eventFor(set(lifter = "Alex")) as PrCelebration.Celebrate
        assertEquals("New PR for Alex!", ev.headline)
        val first = PrCelebration.eventFor(set(newPr = false, firstTime = true, lifter = " Alex ")) as PrCelebration.FirstTime
        assertEquals("First time for Alex! Bench Press", first.note)
        val blank = PrCelebration.eventFor(set(lifter = "  ")) as PrCelebration.Celebrate
        assertEquals("New PR!", blank.headline)
    }

    @Test
    fun firstTimeGetsANoteNotACelebration() {
        val ev = PrCelebration.eventFor(set(newPr = false, firstTime = true, prevW = null, prevR = null))
        assertEquals(PrCelebration.FirstTime("First time! Bench Press", "#FF007A"), ev)
    }

    @Test
    fun ordinarySetShowsNothing() {
        assertNull(PrCelebration.eventFor(set(newPr = false, firstTime = false)))
    }

    @Test
    fun prWinsOverFirstFlag() {
        assertTrue(PrCelebration.eventFor(set(newPr = true, firstTime = true)) is PrCelebration.Celebrate)
    }

    @Test
    fun messageNeverNamesTheMode() {
        val ev = PrCelebration.eventFor(set()) as PrCelebration.Celebrate
        listOf("Spotter", "Standard", "Eccentric", "Chains").forEach {
            assertTrue(!ev.announcement.contains(it, ignoreCase = true))
        }
    }

    @Test
    fun noPreviousBestMeansNoGain() {
        val ev = PrCelebration.eventFor(set(prevW = null, prevR = null)) as PrCelebration.Celebrate
        assertEquals("Bench Press · 110 lb × 8", ev.detail)
    }

    @Test
    fun kgUsesDisplayedWeightsForTheGain() {
        // 110 lb ≈ 50 kg, 100 lb ≈ 45.5 kg (kg shown to the nearest 0.5).
        assertEquals("+4.5 kg", PrCelebration.gainText(100.0, 8, 110.0, 8, "KG"))
        assertEquals("50 kg × 8", PrCelebration.liftText(110.0, 8, "KG"))
        // A 0.5 lb gain doesn't show in kg: no "+0 kg".
        assertNull(PrCelebration.gainText(100.0, 8, 100.5, 8, "KG"))
    }

    @Test
    fun fractionalPoundGain() {
        assertEquals("+2.5 lb", PrCelebration.gainText(100.0, 8, 102.5, 5, "LB"))
    }

    @Test
    fun bodyweightShowsReps() {
        val ev = PrCelebration.eventFor(set(weightLb = 0.0, reps = 15, prevW = 0.0, prevR = 12)) as PrCelebration.Celebrate
        assertEquals("Bench Press · 15 reps · +3 reps", ev.detail)
    }

    @Test
    fun fewerRepsAtSameWeightIsNoGain() {
        assertNull(PrCelebration.gainText(100.0, 8, 100.0, 6, "LB"))
    }

    @Test
    fun blankExerciseNameFallsBack() {
        val ev = PrCelebration.eventFor(set().copy(exerciseName = " ")) as PrCelebration.Celebrate
        assertTrue(ev.detail.startsWith("Exercise · "))
    }
    @Test
    fun bodyweightPrIsAboutRepsWhateverTheLoad() {
        // PR log rule: a bodyweight exercise's record is the most reps; a lighter load with more reps is a PR.
        val ev = PrCelebration.eventFor(
            set(weightLb = 20.0, reps = 15, prevW = 40.0, prevR = 12).copy(exerciseName = "Push-Up", bodyweight = true)
        ) as PrCelebration.Celebrate
        assertEquals("Push-Up · 15 reps · +3 reps", ev.detail)
        // Heavier but the same reps would not be a PR; if reported, no weight gain is claimed.
        assertNull(PrCelebration.repGainText(15, 15))
        assertEquals("+1 rep", PrCelebration.repGainText(14, 15))
        assertNull(PrCelebration.repGainText(null, 15))
    }

    @Test
    fun bodyweightIsTheAttachment() {
        assertTrue(PrCelebration.isBodyweight("BODYWEIGHT"))
        assertTrue(PrCelebration.isBodyweight("bodyweight"))
        assertTrue(!PrCelebration.isBodyweight("HANDLES"))
        assertTrue(!PrCelebration.isBodyweight(null))
        // Padded as REST edits and database rows can keep it; the PR log trims the same characters.
        assertTrue(PrCelebration.isBodyweight(" BODYWEIGHT "))
        assertTrue(PrCelebration.isBodyweight("\tBodyweight\r\n"))
        assertTrue(!PrCelebration.isBodyweight("BODY WEIGHT"))
    }

    // The PR card in parts (the pop-up draws these; the announcement above is unchanged).

    private fun card(set: PrCelebration.LoggedSet): PrCard? = (PrCelebration.eventFor(set) as PrCelebration.Celebrate).card

    @Test
    fun heavierPrCountsTheWeightUpFromTheOldBest() {
        assertEquals(
            PrCard("Bench Press", null, 1100, 8, "lb", Counts.WEIGHT, 1000, 10, "+10 lb", "Best was 100 lb × 8"),
            card(set())
        )
        assertEquals(1100, card(set())!!.countToTenths)
        // A fractional pound PR counts in halves.
        assertEquals(
            PrCard("Bench Press", null, 1025, 5, "lb", Counts.WEIGHT, 1000, 5, "+2.5 lb", "Best was 100 lb × 8"),
            card(set(weightLb = 102.5, reps = 5))
        )
    }

    @Test
    fun sameWeightMoreRepsCountsTheReps() {
        val c = card(set(weightLb = 100.0, reps = 10, prevW = 100.0, prevR = 8))
        assertEquals(PrCard("Bench Press", null, 1000, 10, "lb", Counts.REPS, 80, 10, "+2 reps", "Best was 100 lb × 8"), c)
        assertEquals(100, c!!.countToTenths)
    }

    @Test
    fun bodyweightPrIsARepsHero() {
        val c = card(set(weightLb = 20.0, reps = 15, prevW = 40.0, prevR = 12).copy(exerciseName = "Push-Up", bodyweight = true))
        assertEquals(PrCard("Push-Up", null, null, 15, "reps", Counts.REPS, 120, 10, "+3 reps", "Best was 12 reps"), c)
        // An unloaded set is a reps hero too; one rep reads "rep", and no old best means no count.
        assertEquals(
            PrCard("Bench Press", null, null, 1, "rep", Counts.NOTHING, 10, 10, null, null),
            card(set(weightLb = 0.0, reps = 1, prevW = null, prevR = null))
        )
        // More reps on an unloaded (not bodyweight) set counts the reps, and the old best reads as reps too.
        assertEquals(
            PrCard("Bench Press", null, null, 12, "reps", Counts.REPS, 100, 10, "+2 reps", "Best was 10 reps"),
            card(set(weightLb = 0.0, reps = 12, prevW = 0.0, prevR = 10))
        )
    }

    @Test
    fun kgCountsTheDisplayedWeightsInHalves() {
        // 110 lb shows as 50 kg, 100 lb as 45.5 kg (to the nearest 0.5): the count lands on halves.
        assertEquals(
            PrCard("Bench Press", null, 500, 8, "kg", Counts.WEIGHT, 455, 5, "+4.5 kg", "Best was 45.5 kg × 8"),
            card(set(unit = "KG"))
        )
        // Heavier in lb but the same in kg: no count, no chip, and no old best that reads the same.
        assertEquals(
            PrCard("Bench Press", null, 455, 8, "kg", Counts.NOTHING, 455, 5, null, null),
            card(set(weightLb = 100.5, unit = "KG"))
        )
        // The same in kg with more reps (but not the same lb): the old best still tells the story.
        assertEquals("Best was 45.5 kg × 8", card(set(weightLb = 100.5, reps = 10, unit = "KG"))!!.best)
    }

    @Test
    fun partnerEyebrowNamesTheLifterInCapitals() {
        val c = card(set(lifter = " Sam "))!!
        assertEquals("Sam", c.lifterName)
        assertEquals("NEW PR · ", c.eyebrowLead)
        assertEquals("SAM", c.eyebrowName)
        val solo = card(set())!!
        assertEquals("NEW PR", solo.eyebrowLead)
        assertEquals("", solo.eyebrowName)
        assertNull(card(set(lifter = "  "))!!.lifterName)
    }

    @Test
    fun otherGainsCountOnlyWhatGrew() {
        // Heavier with fewer reps: the weight counts.
        assertEquals(Counts.WEIGHT, card(set(weightLb = 120.0, reps = 5))!!.counts)
        // Lighter with more reps (a PR by the log's rule): nothing counts and no chip, the old best shows.
        val lighter = card(set(weightLb = 90.0, reps = 12))!!
        assertEquals(Counts.NOTHING, lighter.counts)
        assertNull(lighter.gain)
        assertEquals("Best was 100 lb × 8", lighter.best)
        // A bodyweight PR with no old best.
        assertEquals(
            PrCard("Push-Up", null, null, 15, "reps", Counts.NOTHING, 150, 10, null, null),
            card(set(weightLb = 0.0, reps = 15, prevW = null, prevR = null).copy(exerciseName = "Push-Up", bodyweight = true))
        )
        // A loaded set over an unloaded old best: no count up from "0 lb", the chip shows the gain.
        val fromUnloaded = card(set(weightLb = 20.0, reps = 8, prevW = 0.0, prevR = 12))!!
        assertEquals(Counts.NOTHING, fromUnloaded.counts)
        assertEquals("+20 lb", fromUnloaded.gain)
        assertEquals("Best was 12 reps", fromUnloaded.best)
    }

    @Test
    fun noPreviousBestMeansNoCountNoChipNoBestLine() {
        assertEquals(
            PrCard("Bench Press", null, 1100, 8, "lb", Counts.NOTHING, 1100, 10, null, null),
            card(set(prevW = null, prevR = null))
        )
    }

    @Test
    fun awardsKeepTheCard() {
        val pr = PrCelebration.eventFor(set()) as PrCelebration.Celebrate
        assertTrue(pr.card != null)
        val withAward = PrCelebration.withAwards(pr, listOf(PrCelebration.AwardLine("Big day", 5)), 0, 5, null, null, "k")
        assertEquals(pr.card, (withAward as PrCelebration.Celebrate).card)
    }

    @Test
    fun writeTenthsDropsAWholeNumbersDecimal() {
        val buf = CharArray(PrCelebration.TENTHS_BUFFER_CHARS)
        fun w(v: Int): String { val start = PrCelebration.writeTenths(v, buf); return String(buf, start, buf.size - start) }
        assertEquals("145", w(1450))
        assertEquals("145.5", w(1455))
        assertEquals("0", w(0))
        assertEquals("0.5", w(5))
        assertEquals("2000", w(20000))
        assertEquals("-2.5", w(-25))
        assertEquals("-214748364.8", w(Int.MIN_VALUE))
    }

    @Test
    fun countedTenthsEasesOnStepsAndEndsOnTheTarget() {
        assertEquals(1450, PrCelebration.countedTenths(1450, 1550, 10, 0f))
        assertEquals(1550, PrCelebration.countedTenths(1450, 1550, 10, 1f))
        assertEquals(1550, PrCelebration.countedTenths(1450, 1550, 10, 2f))
        // Halfway through, an ease-out is most of the way there.
        assertEquals(1540, PrCelebration.countedTenths(1450, 1550, 10, 0.5f))
        for ((from, to, step) in listOf(Triple(1450, 1550, 10), Triple(455, 500, 5), Triple(80, 100, 10), Triple(1001, 1003, 1))) {
            var last = from
            for (i in 0..100) {
                val v = PrCelebration.countedTenths(from, to, step, i / 100f)
                assertTrue(v in from..to, "$v outside $from..$to")
                assertEquals(0, (v - from) % step, "$v is not on a $step step from $from")
                assertTrue(v >= last, "$v went back from $last")
                last = v
            }
            assertEquals(to, last)
        }
    }

    @Test
    fun widestCountCoversEveryNumberTheCountShows() {
        // 99.5 → 101 in halves passes "100.5", wider than either end.
        assertEquals(1015, PrCelebration.widestCount(995, 1010, 5))
        assertEquals(1550, PrCelebration.widestCount(1450, 1550, 10))
        assertEquals(100, PrCelebration.widestCount(80, 100, 10))
        assertEquals(505, PrCelebration.widestCount(455, 500, 5))
        val buf = CharArray(PrCelebration.TENTHS_BUFFER_CHARS)
        for ((from, to, step) in listOf(Triple(995, 1010, 5), Triple(455, 500, 5), Triple(1001, 1003, 1), Triple(80, 100, 10))) {
            val w = PrCelebration.widestCount(from, to, step)
            val widest = buf.size - PrCelebration.writeTenths(w, buf)
            for (i in 0..100) {
                val v = PrCelebration.countedTenths(from, to, step, i / 100f)
                assertTrue(buf.size - PrCelebration.writeTenths(v, buf) <= widest, "$v is wider than $w")
            }
        }
    }

    @Test
    fun countStepIsTheCoarsestStepBothEndsShare() {
        assertEquals(10, PrCelebration.countStep(1450, 1550))
        assertEquals(5, PrCelebration.countStep(455, 500))
        assertEquals(5, PrCelebration.countStep(1000, 1025))
        assertEquals(1, PrCelebration.countStep(1001, 1003))
    }

    @Test
    fun backOutOvershootsALittleAndSettles() {
        assertEquals(0f, PrCelebration.backOut(0f), 1e-6f)
        assertEquals(1f, PrCelebration.backOut(1f), 1e-6f)
        assertEquals(1f, PrCelebration.backOut(3f), 1e-6f)
        val peak = (0..100).maxOf { PrCelebration.backOut(it / 100f) }
        assertTrue(peak > 1.05f && peak < 1.2f, "peak $peak")
    }

    @Test
    fun bandFadeHidesConfettiBeforeItLeavesTheBand() {
        val none = Float.NEGATIVE_INFINITY
        assertEquals(1f, PrCelebration.bandFade(100f, none, 600f, 140f), 1e-6f)
        assertEquals(1f, PrCelebration.bandFade(-50f, none, 600f, 140f), 1e-6f) // Above the screen: no top edge.
        assertEquals(0.5f, PrCelebration.bandFade(530f, none, 600f, 140f), 1e-6f)
        assertEquals(0f, PrCelebration.bandFade(600f, none, 600f, 140f), 1e-6f)
        assertEquals(0f, PrCelebration.bandFade(900f, none, 600f, 140f), 1e-6f)
        // A band below a keep-clear view fades at its top too.
        assertEquals(0f, PrCelebration.bandFade(700f, 700f, 1400f, 140f), 1e-6f)
        assertEquals(0.5f, PrCelebration.bandFade(770f, 700f, 1400f, 140f), 1e-6f)
        assertEquals(1f, PrCelebration.bandFade(1000f, 700f, 1400f, 140f), 1e-6f)
    }
}
