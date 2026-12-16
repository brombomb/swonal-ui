package com.swonal.kiosk.ui.history

import com.swonal.kiosk.model.ColorMath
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

    // The themes' card fills, text inks and screens (SwonalThemeTokens).
    private val darkCard = 0xF50A0F19.toInt()
    private val darkText = 0xFFF8FAFC.toInt()
    private val darkCanvas = 0xFF06090E.toInt()
    private val lightCard = 0xF7FFFFFF.toInt()
    private val lightText = 0xFF0F172A.toInt()
    private val lightCanvas = 0xFFE9EEF5.toInt()
    private val swatches = listOf("#00F0FF", "#FF007A", "#CCFF00", "#FF5500", "#8B5CF6", "#10B981", "#EF4444", "#1D4ED8")
        .map { ColorMath.parseHexColor(it) }
    private val darkBlue = ColorMath.parseHexColor("#1D4ED8")

    private fun inks(accent: Int, dark: Boolean) =
        if (dark) PrCelebration.prInks(accent, true, darkCard, darkText, darkCanvas)
        else PrCelebration.prInks(accent, false, lightCard, lightText, lightCanvas)

    @Test
    fun contrastFollowsWcag() {
        assertEquals(21.0, PrCelebration.contrast(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), 1e-9)
        assertEquals(1.0, PrCelebration.contrast(0xFF777777.toInt(), 0xFF777777.toInt()), 1e-9)
        // Order and alpha don't matter to the ratio (prInks makes the accent opaque before drawing).
        assertEquals(PrCelebration.contrast(0xFF00F0FF.toInt(), 0xFF0A0F19.toInt()), PrCelebration.contrast(0x0A0F19, 0x8000F0FF.toInt()), 1e-9)
        assertEquals(0xFF808080.toInt(), PrCelebration.over(0xFFFFFFFF.toInt(), 0.5f, 0xFF000000.toInt()))
        assertEquals(0xFF000000.toInt(), PrCelebration.over(0xFFFFFFFF.toInt(), 0f, 0xFF000000.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), PrCelebration.over(0xFFFFFFFF.toInt(), 1f, 0xFF000000.toInt()))
    }

    @Test
    fun accentTextFallsBackToTheThemeInkWhenItWouldNotRead() {
        // A black accent on the dark card: the hero, the chip and the trophy are lifted toward the card's
        // text ink (4 tenths) until they read.
        val black = inks(0xFF000000.toInt(), dark = true)
        assertEquals(listOf(0xFF636465.toInt(), 0xFF636465.toInt(), 0xFF636465.toInt()), listOf(black.hero, black.chip, black.trophy))
        // On the light theme black reads, and stays the lifter's (as its light-theme ink).
        val blackLight = ColorMath.mixAccentInkLight(0xFF000000.toInt())
        val onLight = inks(0xFF000000.toInt(), dark = false)
        assertEquals(listOf(blackLight, blackLight, blackLight), listOf(onLight.hero, onLight.chip, onLight.trophy))
        // #AAAAAA reads on the dark card.
        val grey = inks(0xFFAAAAAA.toInt(), dark = true)
        assertEquals(listOf(0xFFAAAAAA.toInt(), 0xFFAAAAAA.toInt()), listOf(grey.hero, grey.chip))
        // The stock accents keep their ink, except Dark Blue on the dark card and screen: a tenth lighter,
        // still blue.
        for (accent in swatches) {
            val light = ColorMath.mixAccentInkLight(accent)
            val l = inks(accent, dark = false)
            assertEquals(listOf(light, light, light), listOf(l.hero, l.chip, l.trophy), "light ${Integer.toHexString(accent)}")
            val dark = if (accent == darkBlue) 0xFF335FDC.toInt() else accent
            val d = inks(accent, dark = true)
            assertEquals(listOf(dark, dark, dark), listOf(d.hero, d.chip, d.trophy), "dark ${Integer.toHexString(accent)}")
        }
        // A white accent on the light theme: its ink is too pale on the screen, so the trophy is darkened
        // toward the text ink until it stands out (not all the way).
        val pale = inks(0xFFFFFFFF.toInt(), dark = false).trophy
        assertTrue(pale != lightText && PrCelebration.contrast(pale, lightCanvas) >= PrCelebration.MIN_GRAPHIC_CONTRAST)
        assertTrue(PrCelebration.contrast(ColorMath.mixAccentInkLight(0xFFFFFFFF.toInt()), lightCanvas) < PrCelebration.MIN_GRAPHIC_CONTRAST)
    }

    @Test
    fun readableInkLiftsTheAccentTowardTheThemeInkOnlyAsFarAsNeeded() {
        val card = darkCard or (0xFF shl 24)
        // Reads already: unchanged.
        assertEquals(0xFF00F0FF.toInt(), PrCelebration.readableInk(0xFF00F0FF.toInt(), card, darkText, 3.0))
        // Lifted until it reads, keeping some of its own colour.
        for (accent in listOf(0xFF000000.toInt(), darkBlue, 0xFF333366.toInt(), 0xFF202020.toInt())) {
            val lifted = PrCelebration.readableInk(accent, card, darkText, 3.0)
            assertTrue(PrCelebration.contrast(lifted, card) >= 3.0, Integer.toHexString(accent))
            assertTrue(lifted != darkText, "lifted, not replaced: ${Integer.toHexString(accent)}")
        }
        // A bar nothing short of the theme ink meets: the theme ink.
        assertEquals(darkText, PrCelebration.readableInk(0xFF000000.toInt(), card, darkText, 18.0))
    }

    @Test
    fun anAccentWithAnAlphaByteIsDrawnOpaque() {
        for (hex in listOf("#00000000", "#1AFFFFFF", "#80FFFFFF", "#2000F0FF", "#1A000000")) {
            val raw = ColorMath.parseHexColor(hex)
            for (dark in listOf(true, false)) {
                val translucent = inks(raw, dark)
                val opaque = inks(raw or (0xFF shl 24), dark)
                assertEquals(opaque, translucent, "$hex dark=$dark")
                for (c in listOf(translucent.accent, translucent.hero, translucent.chip, translucent.onAccent, translucent.trophy)) {
                    assertEquals(0xFF, c ushr 24, "$hex dark=$dark: ${Integer.toHexString(c)} is opaque")
                }
            }
        }
    }

    @Test
    fun whateverTheAccentItsTextAndTrophyReadOrUseTheThemeInk() {
        val accents = swatches + listOf("#000000", "#AAAAAA", "#FFFFFF", "#1A1A1A", "#333366", "#777777", "#80FFFFFF", "#00000000")
            .map { ColorMath.parseHexColor(it) }
        for (accent in accents) for (dark in listOf(true, false)) {
            val card = (if (dark) darkCard else lightCard) or (0xFF shl 24)
            val text = if (dark) darkText else lightText
            val canvas = if (dark) darkCanvas else lightCanvas
            val ink = inks(accent, dark)
            val chip = PrCelebration.over(ink.accent, PrCelebration.PR_CHIP_FILL_ALPHA, card)
            // The theme's own ink always reads well; an accent ink is used only where it reads at 3:1.
            for ((name, pair) in listOf("hero" to (ink.hero to card), "chip" to (ink.chip to chip), "trophy" to (ink.trophy to canvas))) {
                val (c, fill) = pair
                assertTrue(PrCelebration.contrast(text, fill) >= 4.5, "$name theme ink on ${Integer.toHexString(fill)}")
                assertTrue(
                    c == text || PrCelebration.contrast(c, fill) >= 3.0,
                    "${Integer.toHexString(accent)} dark=$dark $name reads at ${PrCelebration.contrast(c, fill)}"
                )
            }
        }
    }

    @Test
    fun theEyebrowInkIsWhicheverReadsBetterOnThePill() {
        val darkInk = PrCelebration.DARK_ON_ACCENT
        val lightInk = PrCelebration.LIGHT_ON_ACCENT
        // #AAAAAA: white would read at about 2.3:1, the dark ink at about 8.6:1.
        assertEquals(darkInk, PrCelebration.betterInk(0xFFAAAAAA.toInt(), darkInk, lightInk))
        assertEquals(lightInk, PrCelebration.betterInk(0xFF000000.toInt(), darkInk, lightInk))
        assertEquals(darkInk, PrCelebration.betterInk(0xFF00F0FF.toInt(), darkInk, lightInk))
        assertEquals(lightInk, PrCelebration.betterInk(0xFF1D4ED8.toInt(), darkInk, lightInk))
        for (accent in swatches + listOf(0xFFAAAAAA.toInt(), 0xFF777777.toInt(), 0xFFFFFFFF.toInt())) {
            val ink = PrCelebration.betterInk(accent, darkInk, lightInk)
            val other = if (ink == darkInk) lightInk else darkInk
            assertTrue(PrCelebration.contrast(ink, accent) >= PrCelebration.contrast(other, accent))
        }
    }
}
