package com.swonal.kiosk.db.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

class ExerciseChartRulesTest {
    private val tz = TimeZone.getTimeZone("America/New_York")

    private fun ms(y: Int, m: Int, d: Int, h: Int = 12): Long = Calendar.getInstance(tz).apply {
        clear()
        set(y, m - 1, d, h, 0, 0)
    }.timeInMillis

    private fun row(
        session: String,
        startMs: Long,
        weight: Double,
        reps: Int,
        mode: String = "standard",
        volume: Double = weight * reps
    ) = ExerciseChartRules.SetInWorkout(session, startMs, ExerciseHistoryRules.SetRow(weight, reps, mode), volume)

    private fun point(session: String, startMs: Long) = ExerciseChartPoint(
        session, startMs, PrRule.Best(100.0, 5), "standard", 116.7, PrRule.Best(100.0, 5), "standard", 5,
        volumeLb = 500.0, setCount = 1, hadPr = false
    )

    @Test
    fun `points use the best-set rule, skip rep-less sets and order by time`() {
        val t = ms(2026, 6, 1)
        val points = ExerciseChartRules.points(
            listOf(
                row("b", t + 1000, 50.0, 10),
                row("a", t, 100.0, 5),
                row("a", t, 100.0, 7, mode = "chains"),
                row("a", t, 300.0, 0),
                row("c", t + 2000, 80.0, 0)
            ),
            prSessions = setOf("b"),
            bodyweight = false
        )
        assertEquals(listOf("a", "b"), points.map { it.sessionId })
        assertEquals(PrRule.Best(100.0, 7), points[0].best)
        assertEquals("chains", points[0].bestMode)
        assertEquals(listOf(false, true), points.map { it.hadPr })
        assertEquals(7.0, ExerciseChartRules.value(points[0], ExerciseChartRules.Metric.REPS))
        assertEquals(100.0, ExerciseChartRules.value(points[0], ExerciseChartRules.Metric.BEST_WEIGHT))
        assertEquals(123.3, ExerciseChartRules.value(points[0], ExerciseChartRules.Metric.ESTIMATED_1RM), 1e-9)
    }

    @Test
    fun `the estimate keeps the set and mode it came from, not the best set's`() {
        val t = ms(2026, 6, 1)
        val p = ExerciseChartRules.points(
            listOf(row("a", t, 110.0, 6, mode = "eccentric"), row("a", t, 90.0, 15)),
            emptySet(),
            bodyweight = false
        ).single()
        assertEquals("eccentric", p.bestMode)
        assertEquals(135.0, p.estimated1RmLb, 1e-9)
        assertEquals(PrRule.Best(90.0, 15), p.estimated1RmSet)
        assertEquals("standard", p.estimated1RmMode)
    }

    @Test
    fun `a bodyweight exercise's best set is the most reps, even with a load`() {
        val t = ms(2026, 6, 1)
        val sets = listOf(row("a", t, 25.0, 5), row("a", t, 0.0, 15, mode = "eccentric"))
        val bw = ExerciseChartRules.points(sets, emptySet(), bodyweight = true).single()
        assertEquals(PrRule.Best(0.0, 15), bw.best)
        assertEquals("eccentric", bw.bestMode)
        assertEquals(PrRule.Best(25.0, 5), ExerciseChartRules.points(sets, emptySet(), bodyweight = false).single().best)
    }

    @Test
    fun `bodyweight sets chart the most reps in one set`() {
        val t = ms(2026, 6, 1)
        val p = ExerciseChartRules.points(listOf(row("a", t, 0.0, 12), row("a", t, 0.0, 15)), emptySet(), bodyweight = true).single()
        assertEquals(15.0, ExerciseChartRules.value(p, ExerciseChartRules.Metric.REPS))
    }

    @Test
    fun `volume sums the stored volume of every set with a rep, of any mode`() {
        val t = ms(2026, 6, 1)
        val points = ExerciseChartRules.points(
            listOf(
                row("a", t, 100.0, 5),
                row("a", t, 100.0, 7, mode = "chains", volume = 742.5), // the stored volume, not weight × reps
                row("a", t, 300.0, 0, volume = 999.0), // no rep: neither summed nor counted
                row("b", t + 1000, 50.0, 10),
                row("c", t + 2000, 80.0, 0, volume = 0.0) // a workout with no rep: no point
            ),
            prSessions = emptySet(),
            bodyweight = false
        )
        assertEquals(listOf("a", "b"), points.map { it.sessionId })
        assertEquals(1242.5, points[0].volumeLb, 1e-9)
        assertEquals(2, points[0].setCount)
        assertEquals(1242.5, ExerciseChartRules.value(points[0], ExerciseChartRules.Metric.VOLUME), 1e-9)
        assertEquals(500.0, points[1].volumeLb, 1e-9)
        assertEquals(1, points[1].setCount)
    }

    @Test
    fun `ranges go back by calendar months and years in the kiosk's time zone`() {
        val now = ms(2026, 5, 31, h = 9)
        assertEquals(ms(2026, 2, 28, h = 9), ExerciseChartRules.rangeStartMs(ExerciseChartRules.Range.THREE_MONTHS, now, tz))
        assertEquals(ms(2025, 5, 31, h = 9), ExerciseChartRules.rangeStartMs(ExerciseChartRules.Range.ONE_YEAR, now, tz))
        assertNull(ExerciseChartRules.rangeStartMs(ExerciseChartRules.Range.ALL, now, tz))
    }

    @Test
    fun `range filter and default range`() {
        val now = ms(2026, 12, 5)
        val old = point("old", ms(2025, 1, 10))
        val mid = point("mid", ms(2026, 6, 1))
        val recent = point("recent", ms(2026, 11, 20))
        val all = listOf(old, mid, recent)
        assertEquals(listOf(recent), ExerciseChartRules.inRange(all, ExerciseChartRules.Range.THREE_MONTHS, now, tz))
        assertEquals(listOf(mid, recent), ExerciseChartRules.inRange(all, ExerciseChartRules.Range.ONE_YEAR, now, tz))
        assertEquals(all, ExerciseChartRules.inRange(all, ExerciseChartRules.Range.ALL, now, tz))

        assertEquals(ExerciseChartRules.Range.THREE_MONTHS, ExerciseChartRules.defaultRange(all, now, tz))
        assertEquals(ExerciseChartRules.Range.ONE_YEAR, ExerciseChartRules.defaultRange(listOf(old, mid), now, tz))
        assertEquals(ExerciseChartRules.Range.ALL, ExerciseChartRules.defaultRange(listOf(old), now, tz))
        assertEquals(ExerciseChartRules.Range.THREE_MONTHS, ExerciseChartRules.defaultRange(emptyList(), now, tz))
    }
}
