package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.ExerciseChartRules.Range
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import com.swonal.kiosk.strength.StrengthRegion.CORE
import com.swonal.kiosk.strength.StrengthRegion.LOWER
import com.swonal.kiosk.strength.StrengthRegion.UPPER
import com.swonal.kiosk.strength.StrengthScore
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

class StrengthChartModelTest {
    private val tz = TimeZone.getTimeZone("America/New_York")
    private val now = ms(2026, 6, 1)
    private val upper = StrengthChartModel.Series(UPPER)
    private val lower = StrengthChartModel.Series(LOWER)

    private fun ms(y: Int, m: Int, d: Int, h: Int = 12): Long = Calendar.getInstance(tz).apply {
        clear()
        set(y, m - 1, d, h, 0, 0)
    }.timeInMillis

    private fun pt(session: String, startedMs: Long, overall: Int, vararg regions: Pair<StrengthRegion, Int>) =
        StrengthPoint(session, startedMs, StrengthScore(overall, mapOf(*regions), emptyMap()))

    @Test
    fun `overall series keeps every workout, oldest first, with its overall score`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 300, UPPER to 300),
            pt("b", ms(2026, 2, 5), 350, UPPER to 300, LOWER to 400),
            pt("c", ms(2026, 3, 5), 340, LOWER to 380, UPPER to 300)
        )
        val points = StrengthChartModel.points(history, StrengthChartModel.OVERALL)
        assertEquals(listOf("a", "b", "c"), points.map { it.sessionId })
        assertEquals(listOf(300, 350, 340), points.map { it.value })
        assertEquals(listOf(ms(2026, 1, 5), ms(2026, 2, 5), ms(2026, 3, 5)), points.map { it.startedMs })
    }

    @Test
    fun `region series skips workouts without that region`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 300, UPPER to 300),
            pt("b", ms(2026, 2, 5), 350, UPPER to 300, LOWER to 400),
            pt("c", ms(2026, 3, 5), 310, UPPER to 310),
            pt("d", ms(2026, 4, 5), 365, UPPER to 310, LOWER to 420)
        )
        assertEquals(listOf("b", "d"), StrengthChartModel.points(history, lower).map { it.sessionId })
        assertEquals(listOf(400, 420), StrengthChartModel.points(history, lower).map { it.value })
        assertEquals(listOf(300, 300, 310, 310), StrengthChartModel.points(history, upper).map { it.value })
        // Core was never trained: no points, so no chart.
        assertTrue(StrengthChartModel.points(history, StrengthChartModel.Series(CORE)).isEmpty())
        assertNull(StrengthChartModel.chart(history, StrengthChartModel.Series(CORE), Range.ALL, now, tz))
    }

    @Test
    fun `a workout that didn't train a part repeats that part's held score, unringed`() {
        // The engine's scores are cumulative: after a bench-only workout, a core-only one still carries Upper 300.
        val history = listOf(
            pt("bench", ms(2026, 4, 1), 300, UPPER to 300),
            pt("core", ms(2026, 4, 8), 250, UPPER to 300, CORE to 200)
        )
        val points = StrengthChartModel.points(history, upper)
        assertEquals(listOf("bench", "core"), points.map { it.sessionId })
        assertEquals(listOf(300, 300), points.map { it.value })
        assertEquals(listOf(false, false), points.map { it.newHigh })
        assertEquals(listOf("core"), StrengthChartModel.points(history, StrengthChartModel.Series(CORE)).map { it.sessionId })
    }

    @Test
    fun `metric chips are Overall then each region present, in region order`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 200, CORE to 200),
            pt("b", ms(2026, 2, 5), 250, CORE to 200, UPPER to 300)
        )
        assertEquals(listOf("Overall", "Upper body", "Core"), StrengthChartModel.series(history).map { it.label })
        assertEquals(listOf(StrengthChartModel.OVERALL), StrengthChartModel.series(emptyList()))
    }

    @Test
    fun `a ring marks a new high for its own series, never the first point or a tie`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 300, UPPER to 300),
            pt("b", ms(2026, 2, 5), 350, UPPER to 300, LOWER to 400),
            pt("c", ms(2026, 3, 5), 350, UPPER to 300, LOWER to 400),
            pt("d", ms(2026, 4, 5), 340, UPPER to 320, LOWER to 360),
            pt("e", ms(2026, 5, 5), 380, UPPER to 310, LOWER to 450)
        )
        assertEquals(listOf(false, true, false, false, true), StrengthChartModel.points(history, StrengthChartModel.OVERALL).map { it.newHigh })
        assertEquals(listOf(false, false, false, true, false), StrengthChartModel.points(history, upper).map { it.newHigh })
        // Lower starts at b: b is its first point, e beats 400.
        assertEquals(listOf(false, false, false, true), StrengthChartModel.points(history, lower).map { it.newHigh })
    }

    @Test
    fun `range filtering keeps points from the range start and new highs counted over the whole history`() {
        val history = listOf(
            pt("old-high", ms(2025, 1, 5), 500),
            pt("x", ms(2026, 1, 5), 300),
            pt("y", ms(2026, 4, 1), 320),
            pt("z", ms(2026, 5, 20), 450)
        )
        // 3 months before Jun 1 noon is Mar 1 noon: x is out.
        val three = StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.THREE_MONTHS, now, tz)!!
        assertEquals(listOf("y", "z"), three.points.map { it.sessionId })
        // y and z beat nothing shown before them in the range, but neither beats the 500 from 2025.
        assertEquals(listOf(false, false), three.points.map { it.newHigh })
        assertEquals(ms(2026, 3, 1), three.startMs)
        assertEquals(now, three.endMs)

        val year = StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.ONE_YEAR, now, tz)!!
        assertEquals(listOf("x", "y", "z"), year.points.map { it.sessionId })

        val all = StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.ALL, now, tz)!!
        assertEquals(4, all.points.size)
        // All starts at the first workout.
        assertEquals(ms(2025, 1, 5), all.startMs)
    }

    @Test
    fun `a workout exactly at the range start is in the range`() {
        val history = listOf(pt("edge", ms(2026, 3, 1), 300), pt("later", ms(2026, 5, 1), 310))
        val chart = StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.THREE_MONTHS, now, tz)!!
        assertEquals(listOf("edge", "later"), chart.points.map { it.sessionId })
    }

    @Test
    fun `a region series in a short range keeps its gaps and its whole-history highs`() {
        val history = listOf(
            pt("a", ms(2025, 6, 5), 400, UPPER to 400),
            pt("b", ms(2026, 4, 1), 300, UPPER to 300, LOWER to 300),
            pt("c", ms(2026, 4, 15), 250, LOWER to 250),
            pt("d", ms(2026, 5, 1), 360, UPPER to 380, LOWER to 340),
            pt("e", ms(2026, 5, 20), 420, UPPER to 410, LOWER to 430)
        )
        val chart = StrengthChartModel.chart(history, upper, Range.THREE_MONTHS, now, tz)!!
        // c has no Upper score; a (Upper 400, out of range) still counts as the high to beat.
        assertEquals(listOf("b", "d", "e"), chart.points.map { it.sessionId })
        assertEquals(listOf(300, 380, 410), chart.points.map { it.value })
        assertEquals(listOf(false, false, true), chart.points.map { it.newHigh })
    }

    @Test
    fun `the chart ends at the latest workout when it is after now`() {
        val history = listOf(pt("a", ms(2026, 5, 1), 300), pt("b", ms(2026, 6, 2), 310))
        assertEquals(ms(2026, 6, 2), StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.ALL, now, tz)!!.endMs)
    }

    @Test
    fun `fewer than 2 points after range filtering hides the chart`() {
        val history = listOf(pt("a", ms(2025, 1, 5), 300), pt("b", ms(2026, 5, 5), 310))
        assertNull(StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.THREE_MONTHS, now, tz))
        assertNull(StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.ONE_YEAR, now, tz))
        assertNotNull(StrengthChartModel.chart(history, StrengthChartModel.OVERALL, Range.ALL, now, tz))
        assertEquals("Not enough workouts in the last 3 months to chart.", StrengthChartModel.emptyText(Range.THREE_MONTHS))
        assertEquals("Not enough workouts in the last year to chart.", StrengthChartModel.emptyText(Range.ONE_YEAR))
        assertEquals("Not enough workouts to chart yet.", StrengthChartModel.emptyText(Range.ALL))

        // One workout in all: the section stays hidden.
        assertFalse(StrengthChartModel.visible(history.take(1)))
        assertFalse(StrengthChartModel.visible(emptyList()))
        assertTrue(StrengthChartModel.visible(history))
        assertNull(StrengthChartModel.chart(history.take(1), StrengthChartModel.OVERALL, Range.ALL, now, tz))
    }

    @Test
    fun `the default range is the shortest one whose overall line can be drawn`() {
        val recent = listOf(pt("a", ms(2026, 4, 5), 300), pt("b", ms(2026, 5, 5), 310))
        assertEquals(Range.THREE_MONTHS, StrengthChartModel.defaultRange(recent, now, tz))
        val lastYear = listOf(pt("a", ms(2025, 9, 5), 300), pt("b", ms(2026, 5, 5), 310))
        assertEquals(Range.ONE_YEAR, StrengthChartModel.defaultRange(lastYear, now, tz))
        val old = listOf(pt("a", ms(2024, 9, 5), 300), pt("b", ms(2026, 5, 5), 310))
        assertEquals(Range.ALL, StrengthChartModel.defaultRange(old, now, tz))
        assertEquals(Range.ALL, StrengthChartModel.defaultRange(emptyList(), now, tz))
    }

    @Test
    fun `captions show the date and score, and name a new high`() {
        val plain = StrengthChartModel.Point("a", ms(2026, 3, 3), 512, newHigh = false)
        val high = StrengthChartModel.Point("b", ms(2026, 3, 3), 512, newHigh = true)
        assertEquals("Mar 3, 2026 · 512", StrengthChartModel.caption(plain, "Mar 3, 2026"))
        assertEquals("Mar 3, 2026 · 512 · New high", StrengthChartModel.caption(high, "Mar 3, 2026"))
        assertEquals(
            "Strength Score over time, Lower body, 1 year. Selected: Mar 3, 2026 · 512",
            StrengthChartModel.description(lower, Range.ONE_YEAR, "Mar 3, 2026 · 512")
        )
    }
}
