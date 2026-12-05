package com.swonal.kiosk.ui.history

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
}
