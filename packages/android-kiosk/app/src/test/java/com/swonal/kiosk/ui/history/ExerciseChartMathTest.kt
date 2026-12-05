package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
}
