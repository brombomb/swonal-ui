package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.ExerciseChartPoint
import com.swonal.kiosk.db.history.ExerciseChartRules
import com.swonal.kiosk.db.history.ExerciseChartRules.Metric
import com.swonal.kiosk.db.history.PrRule
import com.swonal.kiosk.model.Units
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.TimeZone

class ExerciseChartMathTest {

    @Test
    fun `nice steps are 1, 2, 2_5 or 5 times a power of ten`() {
        assertEquals(10.0, ExerciseChartMath.niceStep(40.0, 4), 1e-9)
        assertEquals(5.0, ExerciseChartMath.niceStep(17.0, 4), 1e-9)
        assertEquals(2.5, ExerciseChartMath.niceStep(9.0, 4), 1e-9)
        assertEquals(20.0, ExerciseChartMath.niceStep(61.0, 4), 1e-9)
        assertEquals(0.5, ExerciseChartMath.niceStep(1.6, 4), 1e-9)
        assertEquals(1.0, ExerciseChartMath.niceStep(0.0, 4), 1e-9)
    }

    @Test
    fun `scale covers the data on step boundaries`() {
        val s = ExerciseChartMath.scale(92.5, 127.0)
        assertEquals(ExerciseChartMath.Scale(90.0, 130.0, 10.0), s)
        assertEquals(listOf(90.0, 100.0, 110.0, 120.0, 130.0), s.ticks)
    }

    @Test
    fun `a flat series gets room on both sides and never goes below zero`() {
        val s = ExerciseChartMath.scale(100.0, 100.0)
        assertTrue(s.lo < 100.0 && s.hi > 100.0)
        assertEquals(0.5f, ExerciseChartMath.yFraction(100.0, s), 1e-6f)
        val zero = ExerciseChartMath.scale(0.0, 0.0)
        assertEquals(0.0, zero.lo, 1e-9)
        assertTrue(zero.hi > 0.0)
    }

    @Test
    fun `whole-number data never gets a fractional step`() {
        val s = ExerciseChartMath.scale(8.0, 10.0, wholeNumbers = true)
        assertEquals(1.0, s.step, 1e-9)
        assertTrue(s.ticks.all { it == Math.floor(it) })
    }

    @Test
    fun `fractions place values and times on the axes`() {
        val s = ExerciseChartMath.Scale(100.0, 200.0, 25.0)
        assertEquals(0f, ExerciseChartMath.yFraction(100.0, s), 1e-6f)
        assertEquals(0.75f, ExerciseChartMath.yFraction(175.0, s), 1e-6f)
        assertEquals(0.25f, ExerciseChartMath.xFraction(25, 0, 100), 1e-6f)
        assertEquals(0f, ExerciseChartMath.xFraction(-5, 0, 100), 1e-6f)
        assertEquals(0.5f, ExerciseChartMath.xFraction(42, 42, 42), 1e-6f)
    }

    @Test
    fun `nearest index picks the closest x and ignores unused slots`() {
        val xs = floatArrayOf(10f, 50f, 90f, 0f)
        assertEquals(1, ExerciseChartMath.nearestIndex(xs, 3, 60f))
        assertEquals(2, ExerciseChartMath.nearestIndex(xs, 3, 85f))
        assertEquals(0, ExerciseChartMath.nearestIndex(xs, 3, 1f))
        assertEquals(-1, ExerciseChartMath.nearestIndex(xs, 0, 1f))
    }

    @Test
    fun `tick labels carry as many decimals as the step needs`() {
        assertEquals("105", ExerciseChartMath.tickLabel(105.0, 5.0))
        assertEquals("47.5", ExerciseChartMath.tickLabel(47.5, 2.5))
        assertEquals("100.0", ExerciseChartMath.tickLabel(100.0, 2.5))
        assertEquals("0.25", ExerciseChartMath.tickLabel(0.25, 0.25))
        assertEquals(3, ExerciseChartMath.decimalsFor(0.001))
    }

    @Test
    fun `two close weights never make a sub-half-unit axis or repeated labels`() {
        val s = ExerciseChartMath.scale(99.0, 99.08)
        assertEquals(0.5, s.step, 1e-9)
        assertTrue(s.lo <= 99.0 && s.hi >= 99.08)
        val labels = s.ticks.map { ExerciseChartMath.tickLabel(it, s.step) }
        assertEquals(labels.size, labels.toSet().size)
        // With no floor on the step, labels still follow it and stay distinct.
        val fine = ExerciseChartMath.scale(99.0, 99.08, minStep = 0.0)
        val fineLabels = fine.ticks.map { ExerciseChartMath.tickLabel(it, fine.step) }
        assertEquals(fineLabels.size, fineLabels.toSet().size)
    }

    private val point = ExerciseChartPoint(
        sessionId = "w1",
        startMs = 0L,
        best = PrRule.Best(110.0, 6),
        bestMode = "eccentric",
        estimated1RmLb = 135.0,
        estimated1RmSet = PrRule.Best(90.0, 15),
        estimated1RmMode = "standard",
        maxReps = 15,
        volumeLb = 3450.0,
        setCount = 4,
        hadPr = true
    )

    @Test
    fun `caption names the value, the mode of the set it came from, and a PR`() {
        assertEquals("Nov 28 · 110 lb × 6 · Eccentric · PR", ExerciseChartMath.caption(point, Metric.BEST_WEIGHT, "LB", "Nov 28"))
        assertEquals("Nov 28 · Est. 1RM 135 lb (90 × 15) · PR", ExerciseChartMath.caption(point, Metric.ESTIMATED_1RM, "LB", "Nov 28"))
        val chains = point.copy(estimated1RmMode = "chains", hadPr = false)
        assertEquals("Nov 28 · Est. 1RM 135 lb (90 × 15) · Chains", ExerciseChartMath.caption(chains, Metric.ESTIMATED_1RM, "LB", "Nov 28"))
    }

    @Test
    fun `caption converts to kg and bodyweight shows reps without a mode`() {
        assertEquals("Nov 28 · 49.9 kg × 6 · Eccentric · PR", ExerciseChartMath.caption(point, Metric.BEST_WEIGHT, "KG", "Nov 28"))
        assertEquals("Nov 28 · 15 reps · PR", ExerciseChartMath.caption(point, Metric.REPS, "LB", "Nov 28"))
    }

    @Test
    fun `volume caption groups thousands in lb and kg, counts sets and never names a mode`() {
        val plain = point.copy(hadPr = false)
        assertEquals("Nov 28, 2026 · 3,450 lb · 4 sets", ExerciseChartMath.caption(plain, Metric.VOLUME, "LB", "Nov 28, 2026"))
        // 3,450 lb is 1,564.9 kg.
        assertEquals("Nov 28, 2026 · 1,565 kg · 4 sets", ExerciseChartMath.caption(plain, Metric.VOLUME, "KG", "Nov 28, 2026"))
        assertEquals(
            "Nov 28 · 800 lb · 1 set · PR",
            ExerciseChartMath.caption(point.copy(volumeLb = 800.0, setCount = 1), Metric.VOLUME, "LB", "Nov 28")
        )
    }

    @Test
    fun `volume axes from 1k to 50k have grouped, whole, distinct labels in lb and kg`() {
        val series = listOf(
            1000.0 to 1200.0, 1000.0 to 5000.0, 3200.0 to 3450.0, 3450.0 to 3450.0,
            8000.0 to 12500.0, 12000.0 to 50000.0, 1000.0 to 50000.0, 49000.0 to 50000.0
        )
        for ((lo, hi) in series) {
            for (factor in listOf(1.0, Units.LB_TO_KG)) {
                val s = ExerciseChartMath.scale(lo * factor, hi * factor, wholeNumbers = true)
                assertTrue(s.lo <= lo * factor && s.hi >= hi * factor, "covers $lo..$hi × $factor: $s")
                val labels = s.ticks.map { ExerciseChartMath.tickLabel(it, s.step) }
                assertEquals(labels.size, labels.toSet().size, "distinct: $labels")
                labels.forEach { label ->
                    assertTrue(Regex("""\d{1,3}(,\d{3})*""").matches(label), "whole and grouped: $label in $labels")
                }
            }
        }
        val s = ExerciseChartMath.scale(1000.0, 50000.0, wholeNumbers = true)
        assertEquals(listOf("0", "20,000", "40,000", "60,000"), s.ticks.map { ExerciseChartMath.tickLabel(it, s.step) })
        val close = ExerciseChartMath.scale(3200.0, 3450.0, wholeNumbers = true)
        assertEquals(listOf("3,200", "3,300", "3,400", "3,500"), close.ticks.map { ExerciseChartMath.tickLabel(it, close.step) })
        assertEquals("12,500.5", ExerciseChartMath.tickLabel(12500.5, 0.5))
    }

    @Test
    fun `initial chart state keeps saved choices, else picks the default range and Best set`() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = 1_796_396_400_000L
        val old = point.copy(startMs = now - 200L * 24 * 60 * 60 * 1000) // inside 1 year, outside 3 months
        val saved = ExerciseChartSection.State(ExerciseChartRules.Range.THREE_MONTHS, Metric.ESTIMATED_1RM)
        // First view: nothing saved, so the default; this is what gets published for Back.
        assertEquals(
            ExerciseChartSection.State(ExerciseChartRules.Range.ONE_YEAR, Metric.BEST_WEIGHT),
            ExerciseChartSection.initialState(listOf(old), bodyweight = false, saved = null, nowMs = now, tz = utc)
        )
        // Back: the saved choice wins even if the default range would now differ.
        assertEquals(saved, ExerciseChartSection.initialState(listOf(old), bodyweight = false, saved = saved, nowMs = now, tz = utc))
        // Bodyweight always charts reps.
        assertEquals(Metric.REPS, ExerciseChartSection.initialState(listOf(old), bodyweight = true, saved = saved, nowMs = now, tz = utc).metric)
        // A saved Volume choice comes back, except on a bodyweight exercise.
        val volume = saved.copy(metric = Metric.VOLUME)
        assertEquals(volume, ExerciseChartSection.initialState(listOf(old), bodyweight = false, saved = volume, nowMs = now, tz = utc))
        assertEquals(Metric.REPS, ExerciseChartSection.initialState(listOf(old), bodyweight = true, saved = volume, nowMs = now, tz = utc).metric)
    }
}
