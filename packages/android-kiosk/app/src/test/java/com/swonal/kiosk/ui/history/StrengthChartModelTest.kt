package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthGroup.ARMS
import com.swonal.kiosk.strength.StrengthGroup.BACK
import com.swonal.kiosk.strength.StrengthGroup.CHEST
import com.swonal.kiosk.strength.StrengthGroup.LEGS_SQUAT
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import com.swonal.kiosk.strength.StrengthRegion.CORE
import com.swonal.kiosk.strength.StrengthRegion.LOWER
import com.swonal.kiosk.strength.StrengthRegion.UPPER
import com.swonal.kiosk.strength.StrengthScore
import com.swonal.kiosk.ui.history.StrengthChartModel.OVERALL
import com.swonal.kiosk.ui.history.StrengthChartModel.Timeframe
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.roundToInt

class StrengthChartModelTest {
    private val tz = TimeZone.getTimeZone("America/New_York")
    private val now = ms(2026, 6, 1)
    private val upper = StrengthChartModel.Series(UPPER)
    private val lower = StrengthChartModel.Series(LOWER)
    private val core = StrengthChartModel.Series(CORE)

    // Locale.US keeps the calendar Gregorian whatever the machine's locale, as the code under test does.
    private fun ms(y: Int, m: Int, d: Int, h: Int = 12): Long = Calendar.getInstance(tz, Locale.US).apply {
        clear()
        set(y, m - 1, d, h, 0, 0)
    }.timeInMillis

    // St. John's fell back at 00:01 on Nov 1, 2009 to 23:01 on Oct 31: 02:30 UTC was Nov 1 there, and a minute
    // later it was Oct 31 again.
    private val stJohns = TimeZone.getTimeZone("America/St_Johns")

    private fun utc(m: Int, d: Int, h: Int, min: Int): Long = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US).apply {
        clear()
        set(2009, m - 1, d, h, min, 0)
    }.timeInMillis

    /** Local midnight of the date (New York has no DST change at midnight). */
    private fun day(y: Int, m: Int, d: Int): Long = ms(y, m, d, 0)

    /**
     * A history point: [groups] are the score's groups so far (each region scores the mean of its groups),
     * [trained] the groups that workout trained (by default all of [groups]).
     */
    private fun pt(
        session: String,
        startedMs: Long,
        overall: Int,
        groups: Map<StrengthGroup, Int>,
        trained: Set<StrengthGroup> = groups.keys
    ): StrengthPoint {
        val regions = StrengthRegion.values().mapNotNull { r ->
            val inRegion = groups.filterKeys { it.region == r }.values
            if (inRegion.isEmpty()) null else r to inRegion.average().roundToInt()
        }.toMap()
        return StrengthPoint(session, startedMs, StrengthScore(overall, regions, groups), trained)
    }

    /** A chest-only workout scoring [value] overall. */
    private fun chest(session: String, startedMs: Long, value: Int) = pt(session, startedMs, value, mapOf(CHEST to value))

    @Test
    fun `the test dates are the days they claim`() {
        assertEquals(day(2026, 6, 1), now - 12 * 60 * 60 * 1000L)
        assertEquals(day(2026, 3, 2) - 24 * 60 * 60 * 1000L, day(2026, 3, 1))
    }

    @Test
    fun `overall has one point per day, the score after its last workout, with that day's workout count`() {
        val history = listOf(
            chest("a", ms(2026, 1, 5, 9), 300),
            chest("b", ms(2026, 1, 5, 18), 320),
            chest("c", ms(2026, 2, 5), 310)
        )
        val points = StrengthChartModel.points(history, OVERALL, tz)
        assertEquals(listOf(day(2026, 1, 5), day(2026, 2, 5)), points.map { it.dayMs })
        assertEquals(listOf(320, 310), points.map { it.value })
        assertEquals(listOf(2, 1), points.map { it.workouts })
    }

    @Test
    fun `days split at local midnight, not UTC`() {
        // 6 pm and 8 pm in New York (UTC-5) fall on Jan 5 and Jan 6 in UTC, but on the same local day.
        val history = listOf(chest("a", ms(2026, 1, 5, 18), 300), chest("b", ms(2026, 1, 5, 20), 310))
        val points = StrengthChartModel.points(history, OVERALL, tz)
        assertEquals(listOf(day(2026, 1, 5)), points.map { it.dayMs })
        assertEquals(listOf(2), points.map { it.workouts })
    }

    @Test
    fun `a day that is 25 hours long when the clocks fall back is still one day`() {
        // New York falls back at 2 am on Nov 1, 2026: 00:30 and 23:30 are 24 hours apart, on the same local day.
        val history = listOf(chest("a", ms(2026, 11, 1, 0) + 30 * 60 * 1000L, 300), chest("b", ms(2026, 11, 1, 23) + 30 * 60 * 1000L, 310))
        val points = StrengthChartModel.points(history, OVERALL, tz)
        assertEquals(listOf(day(2026, 11, 1)), points.map { it.dayMs })
        assertEquals(listOf(310), points.map { it.value })
    }

    @Test
    fun `a fall-back at midnight keeps days in calendar order and names a group on its first workout's day`() {
        val first = utc(10, 30, 15, 0)
        val lateOct31 = utc(11, 1, 2, 0) // 23:30 on Oct 31, before the fall-back
        val back = utc(11, 1, 2, 30)
        val chestAgain = utc(11, 1, 2, 31) // 23:01 on Oct 31, after it: later, though its clock time is earlier
        assertTrue(HistoryCalendar.startOfDay(chestAgain, stJohns) < HistoryCalendar.startOfDay(back, stJohns))
        val history = listOf(
            pt("a", first, 300, mapOf(CHEST to 300)),
            pt("a2", lateOct31, 295, mapOf(CHEST to 295)),
            pt("b", back, 280, mapOf(CHEST to 295, BACK to 260), trained = setOf(BACK)),
            pt("c", chestAgain, 290, mapOf(CHEST to 320, BACK to 260), trained = setOf(CHEST))
        )
        val points = StrengthChartModel.points(history, OVERALL, stJohns)
        assertEquals(
            listOf(first, chestAgain, back).map { HistoryCalendar.startOfDay(it, stJohns) },
            points.map { it.dayMs }
        )
        // Oct 31 holds two workouts and shows the score after the later one, not the one later on the clock.
        assertEquals(listOf(300, 290, 280), points.map { it.value })
        assertEquals(listOf(1, 2, 1), points.map { it.workouts })
        // Oct 31's last workout already had Back, but Back's first workout was on Nov 1.
        assertEquals(listOf(emptyList(), emptyList(), listOf(BACK)), points.map { it.firstCounted })
    }

    @Test
    fun `after a fall-back at midnight, the groups of the very first workout are never named`() {
        // The first workout (Chest) is on Nov 1 and the next one (adding Back) a minute later on Oct 31.
        val chestFirst = utc(11, 1, 2, 30)
        val backNext = utc(11, 1, 2, 31)
        val history = listOf(
            pt("a", chestFirst, 300, mapOf(CHEST to 300)),
            pt("b", backNext, 280, mapOf(CHEST to 300, BACK to 260), trained = setOf(BACK))
        )
        val points = StrengthChartModel.points(history, OVERALL, stJohns)
        assertEquals(listOf(backNext, chestFirst).map { HistoryCalendar.startOfDay(it, stJohns) }, points.map { it.dayMs })
        assertEquals(listOf(listOf(BACK), emptyList()), points.map { it.firstCounted })
    }

    @Test
    fun `a region gets a dot only on days that trained it`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 300, mapOf(CHEST to 300)),
            pt("b", ms(2026, 2, 5), 350, mapOf(CHEST to 300, LEGS_SQUAT to 400), trained = setOf(LEGS_SQUAT)),
            pt("c", ms(2026, 3, 5), 355, mapOf(CHEST to 310, LEGS_SQUAT to 400), trained = setOf(CHEST)),
            pt("d", ms(2026, 4, 5), 365, mapOf(CHEST to 310, LEGS_SQUAT to 420), trained = setOf(LEGS_SQUAT))
        )
        assertEquals(listOf(day(2026, 1, 5), day(2026, 3, 5)), StrengthChartModel.points(history, upper, tz).map { it.dayMs })
        assertEquals(listOf(300, 310), StrengthChartModel.points(history, upper, tz).map { it.value })
        assertEquals(listOf(400, 420), StrengthChartModel.points(history, lower, tz).map { it.value })
        assertEquals(4, StrengthChartModel.points(history, OVERALL, tz).size)
        // Core was never trained: no points, so no chart.
        assertTrue(StrengthChartModel.points(history, core, tz).isEmpty())
        assertNull(StrengthChartModel.chart(history, core, Timeframe.LIFETIME, now, tz))
    }

    @Test
    fun `a region's day counts only the workouts that trained it`() {
        val history = listOf(
            pt("bench", ms(2026, 4, 5, 9), 320, mapOf(CHEST to 320)),
            pt("chop", ms(2026, 4, 5, 17), 260, mapOf(CHEST to 320, StrengthGroup.CORE to 200), trained = setOf(StrengthGroup.CORE))
        )
        val upperDay = StrengthChartModel.points(history, upper, tz).single()
        assertEquals(320, upperDay.value)
        assertEquals(1, upperDay.workouts)
        val overallDay = StrengthChartModel.points(history, OVERALL, tz).single()
        assertEquals(260, overallDay.value)
        assertEquals(2, overallDay.workouts)
    }

    @Test
    fun `metric chips are Overall then each region present, in region order`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 200, mapOf(StrengthGroup.CORE to 200)),
            pt("b", ms(2026, 2, 5), 250, mapOf(StrengthGroup.CORE to 200, CHEST to 300), trained = setOf(CHEST))
        )
        assertEquals(listOf("Overall", "Upper body", "Core"), StrengthChartModel.series(history).map { it.label })
        assertEquals(listOf(OVERALL), StrengthChartModel.series(emptyList()))
    }

    @Test
    fun `a ring marks a day that beats every earlier day of its series, never the first day or a tie`() {
        val history = listOf(
            pt("a", ms(2026, 1, 5), 300, mapOf(CHEST to 300)),
            pt("b", ms(2026, 2, 5), 350, mapOf(CHEST to 300, LEGS_SQUAT to 400), trained = setOf(LEGS_SQUAT)),
            pt("c", ms(2026, 3, 5), 350, mapOf(CHEST to 300, LEGS_SQUAT to 400)),
            pt("d", ms(2026, 4, 5), 340, mapOf(CHEST to 320, LEGS_SQUAT to 360)),
            pt("e", ms(2026, 5, 5), 380, mapOf(CHEST to 310, LEGS_SQUAT to 450))
        )
        assertEquals(listOf(false, true, false, false, true), StrengthChartModel.points(history, OVERALL, tz).map { it.newHigh })
        // Upper has no dot on b's day: a, c, d, e.
        assertEquals(listOf(false, false, true, false), StrengthChartModel.points(history, upper, tz).map { it.newHigh })
        // Lower starts at b: b is its first day, e beats 400.
        assertEquals(listOf(false, false, false, true), StrengthChartModel.points(history, lower, tz).map { it.newHigh })
    }

    @Test
    fun `rings compare days, so a high a later workout that day lowered is not the one to beat`() {
        val history = listOf(
            chest("a", ms(2026, 1, 5), 300),
            chest("b1", ms(2026, 1, 6, 9), 350),
            chest("b2", ms(2026, 1, 6, 17), 320),
            chest("c", ms(2026, 1, 7), 330)
        )
        val points = StrengthChartModel.points(history, OVERALL, tz)
        assertEquals(listOf(300, 320, 330), points.map { it.value })
        assertEquals(listOf(false, true, true), points.map { it.newHigh })
    }

    @Test
    fun `a day names the series' groups that got their first score that day, never on the series' first day`() {
        val history = listOf(
            pt("d1", ms(2026, 1, 5), 300, mapOf(CHEST to 300)),
            pt("d2", ms(2026, 1, 6), 280, mapOf(CHEST to 300, BACK to 260), trained = setOf(BACK)),
            pt("d3", ms(2026, 1, 7), 250, mapOf(CHEST to 300, BACK to 260, StrengthGroup.CORE to 200), trained = setOf(StrengthGroup.CORE)),
            // Two workouts on d4: Legs (squat) first, then Arms; the day names both, in group order.
            pt(
                "d4a", ms(2026, 1, 8, 9), 260,
                mapOf(CHEST to 300, BACK to 260, LEGS_SQUAT to 300, StrengthGroup.CORE to 200), trained = setOf(LEGS_SQUAT)
            ),
            pt(
                "d4b", ms(2026, 1, 8, 17), 255,
                mapOf(CHEST to 300, BACK to 260, ARMS to 240, LEGS_SQUAT to 300, StrengthGroup.CORE to 200), trained = setOf(ARMS)
            )
        )
        assertEquals(
            listOf(emptyList(), listOf(BACK), listOf(StrengthGroup.CORE), listOf(ARMS, LEGS_SQUAT)),
            StrengthChartModel.points(history, OVERALL, tz).map { it.firstCounted }
        )
        assertEquals(
            listOf(emptyList(), listOf(BACK), listOf(ARMS)),
            StrengthChartModel.points(history, upper, tz).map { it.firstCounted }
        )
        // Lower and Core start on d4 and d3: their first day names nothing.
        assertEquals(listOf(emptyList<StrengthGroup>()), StrengthChartModel.points(history, lower, tz).map { it.firstCounted })
        assertEquals(listOf(emptyList<StrengthGroup>()), StrengthChartModel.points(history, core, tz).map { it.firstCounted })
    }

    @Test
    fun `a timeframe starts at local midnight of the day its months back`() {
        assertEquals(day(2026, 5, 1), StrengthChartModel.startMs(Timeframe.ONE_MONTH, now, tz))
        assertEquals(day(2026, 3, 1), StrengthChartModel.startMs(Timeframe.THREE_MONTHS, now, tz))
        assertEquals(day(2025, 12, 1), StrengthChartModel.startMs(Timeframe.SIX_MONTHS, now, tz))
        assertEquals(day(2025, 6, 1), StrengthChartModel.startMs(Timeframe.TWELVE_MONTHS, now, tz))
        assertNull(StrengthChartModel.startMs(Timeframe.LIFETIME, now, tz))
        // A month before Mar 31 is Feb 28: the calendar keeps to the shorter month.
        assertEquals(day(2026, 2, 28), StrengthChartModel.startMs(Timeframe.ONE_MONTH, ms(2026, 3, 31), tz))
    }

    @Test
    fun `the axis starts at the first day shown and ends today`() {
        val history = listOf(chest("a", ms(2026, 5, 20, 7), 300), chest("b", ms(2026, 5, 25, 19), 320))
        val chart = StrengthChartModel.chart(history, OVERALL, Timeframe.THREE_MONTHS, now, tz)!!
        assertEquals(day(2026, 5, 20), chart.startMs)
        assertEquals(day(2026, 6, 1), chart.endMs)
        assertEquals(listOf(day(2026, 5, 20), day(2026, 5, 25)), chart.points.map { it.dayMs })
    }

    @Test
    fun `a timeframe keeps the days from its start on, with new highs counted over the whole history`() {
        val history = listOf(
            chest("old-high", ms(2025, 1, 5), 500),
            chest("x", ms(2026, 1, 5), 300),
            chest("y", ms(2026, 4, 1), 320),
            chest("z", ms(2026, 5, 20), 450)
        )
        val three = StrengthChartModel.chart(history, OVERALL, Timeframe.THREE_MONTHS, now, tz)!!
        assertEquals(listOf(day(2026, 4, 1), day(2026, 5, 20)), three.points.map { it.dayMs })
        // y and z beat nothing shown before them in the timeframe, but neither beats the 500 from 2025.
        assertEquals(listOf(false, false), three.points.map { it.newHigh })
        assertEquals(day(2026, 4, 1), three.startMs)

        val year = StrengthChartModel.chart(history, OVERALL, Timeframe.TWELVE_MONTHS, now, tz)!!
        assertEquals(listOf(300, 320, 450), year.points.map { it.value })

        val lifetime = StrengthChartModel.chart(history, OVERALL, Timeframe.LIFETIME, now, tz)!!
        assertEquals(4, lifetime.points.size)
        assertEquals(day(2025, 1, 5), lifetime.startMs)
    }

    @Test
    fun `a workout on a timeframe's first day is in it, even earlier in the day than now`() {
        val history = listOf(chest("edge", ms(2026, 3, 1, 8), 300), chest("later", ms(2026, 5, 1), 310))
        val chart = StrengthChartModel.chart(history, OVERALL, Timeframe.THREE_MONTHS, now, tz)!!
        assertEquals(listOf(day(2026, 3, 1), day(2026, 5, 1)), chart.points.map { it.dayMs })
    }

    @Test
    fun `the chart ends on the latest day when it is after today`() {
        val history = listOf(chest("a", ms(2026, 5, 1), 300), chest("b", ms(2026, 6, 2), 310))
        assertEquals(day(2026, 6, 2), StrengthChartModel.chart(history, OVERALL, Timeframe.LIFETIME, now, tz)!!.endMs)
    }

    @Test
    fun `fewer than 2 days hides the chart, and two workouts on one day are one day`() {
        val history = listOf(chest("a", ms(2025, 1, 5), 300), chest("b", ms(2026, 5, 5), 310))
        assertNull(StrengthChartModel.chart(history, OVERALL, Timeframe.THREE_MONTHS, now, tz))
        assertNull(StrengthChartModel.chart(history, OVERALL, Timeframe.TWELVE_MONTHS, now, tz))
        assertNotNull(StrengthChartModel.chart(history, OVERALL, Timeframe.LIFETIME, now, tz))
        assertTrue(StrengthChartModel.visible(history, tz))

        val oneDay = listOf(chest("a", ms(2026, 5, 5, 9), 300), chest("b", ms(2026, 5, 5, 17), 310))
        assertFalse(StrengthChartModel.visible(oneDay, tz))
        assertNull(StrengthChartModel.chart(oneDay, OVERALL, Timeframe.LIFETIME, now, tz))
        assertFalse(StrengthChartModel.visible(emptyList(), tz))
    }

    @Test
    fun `the empty text names the timeframe`() {
        assertEquals(
            listOf(
                "Not enough training days in the last month to chart: a line needs 2.",
                "Not enough training days in the last 3 months to chart: a line needs 2.",
                "Not enough training days in the last 6 months to chart: a line needs 2.",
                "Not enough training days in the last 12 months to chart: a line needs 2.",
                "Not enough training days to chart yet: a line needs 2."
            ),
            Timeframe.values().map { StrengthChartModel.emptyText(it) }
        )
    }

    @Test
    fun `a timeframe chip shows only once the history reaches back past its start`() {
        fun offered(firstMs: Long) =
            StrengthChartModel.timeframes(listOf(chest("first", firstMs, 300), chest("last", ms(2026, 5, 30), 310)), now, tz)

        assertEquals(listOf(Timeframe.LIFETIME), offered(ms(2026, 5, 22)))
        // On the 1-month start day itself, 1 month would draw the same line as Lifetime.
        assertEquals(listOf(Timeframe.LIFETIME), offered(ms(2026, 5, 1, 8)))
        assertEquals(listOf(Timeframe.ONE_MONTH, Timeframe.LIFETIME), offered(ms(2026, 4, 15)))
        assertEquals(
            listOf(Timeframe.ONE_MONTH, Timeframe.THREE_MONTHS, Timeframe.SIX_MONTHS, Timeframe.LIFETIME),
            offered(ms(2025, 10, 1))
        )
        assertEquals(Timeframe.values().toList(), offered(ms(2024, 9, 5)))
        assertEquals(listOf(Timeframe.LIFETIME), StrengthChartModel.timeframes(emptyList(), now, tz))
    }

    @Test
    fun `a timeframe chip counts the earliest calendar day, not the first workout's, after a fall-back at midnight`() {
        // The first workout is on Nov 1 and the next, a minute later, on Oct 31; on Dec 1 the 1-month chip starts
        // on Nov 1, and the history reaches back past it.
        val decFirst = utc(12, 1, 15, 30) // noon in St. John's
        val history = listOf(
            pt("a", utc(11, 1, 2, 30), 300, mapOf(CHEST to 300)),
            pt("b", utc(11, 1, 2, 31), 280, mapOf(CHEST to 300, BACK to 260), trained = setOf(BACK)),
            pt("c", utc(11, 5, 15, 30), 290, mapOf(CHEST to 320, BACK to 260), trained = setOf(CHEST))
        )
        assertEquals(listOf(Timeframe.ONE_MONTH, Timeframe.LIFETIME), StrengthChartModel.timeframes(history, decFirst, stJohns))
        assertEquals(2, StrengthChartModel.chart(history, OVERALL, Timeframe.ONE_MONTH, decFirst, stJohns)?.points?.size)
    }

    @Test
    fun `the chart opens on 3 months, else the shortest longer timeframe that can draw, else Lifetime`() {
        // A new lifter (10 days) and one of 6 weeks: 3 months isn't offered, so Lifetime.
        val newLifter = listOf(chest("a", ms(2026, 5, 22), 300), chest("b", ms(2026, 5, 30), 310))
        assertEquals(Timeframe.LIFETIME, StrengthChartModel.defaultTimeframe(newLifter, now, tz))
        val sixWeeks = listOf(chest("a", ms(2026, 4, 15), 300), chest("b", ms(2026, 5, 30), 310))
        assertEquals(Timeframe.LIFETIME, StrengthChartModel.defaultTimeframe(sixWeeks, now, tz))

        // Two years, training lately: 3 months.
        val steady = listOf(chest("a", ms(2024, 6, 5), 300), chest("b", ms(2026, 4, 5), 310), chest("c", ms(2026, 5, 5), 320))
        assertEquals(Timeframe.THREE_MONTHS, StrengthChartModel.defaultTimeframe(steady, now, tz))

        // Back from a break: one day in the last 3 months, two in the last 6.
        val comeback = listOf(chest("a", ms(2024, 6, 5), 300), chest("b", ms(2026, 1, 5), 310), chest("c", ms(2026, 5, 5), 320))
        assertEquals(Timeframe.SIX_MONTHS, StrengthChartModel.defaultTimeframe(comeback, now, tz))

        // One day in the last 6 months, two in the last 12.
        val yearBack = listOf(chest("a", ms(2024, 6, 5), 300), chest("b", ms(2025, 8, 5), 310), chest("c", ms(2026, 5, 5), 320))
        assertEquals(Timeframe.TWELVE_MONTHS, StrengthChartModel.defaultTimeframe(yearBack, now, tz))

        // One day in the last 12 months: nothing shorter than Lifetime can draw.
        val longBreak = listOf(chest("a", ms(2024, 6, 5), 300), chest("b", ms(2024, 7, 5), 310), chest("c", ms(2026, 5, 5), 320))
        assertEquals(Timeframe.LIFETIME, StrengthChartModel.defaultTimeframe(longBreak, now, tz))

        assertEquals(Timeframe.LIFETIME, StrengthChartModel.defaultTimeframe(emptyList(), now, tz))
    }

    @Test
    fun `captions show the date and score, then a new high, the day's workouts and first-counted groups`() {
        fun point(newHigh: Boolean = false, workouts: Int = 1, first: List<StrengthGroup> = emptyList()) =
            StrengthChartModel.Point(day(2026, 3, 3), 512, newHigh, workouts, first)
        val date = "Mar 3, 2026"
        assertEquals("Mar 3, 2026 · 512", StrengthChartModel.caption(point(), date))
        assertEquals("Mar 3, 2026 · 512 · New high", StrengthChartModel.caption(point(newHigh = true), date))
        assertEquals("Mar 3, 2026 · 512 · New high · 3 workouts", StrengthChartModel.caption(point(newHigh = true, workouts = 3), date))
        assertEquals("Mar 3, 2026 · 512 · Back counted for the first time", StrengthChartModel.caption(point(first = listOf(BACK)), date))
        assertEquals(
            "Mar 3, 2026 · 512 · 2 workouts · Back and Arms counted for the first time",
            StrengthChartModel.caption(point(workouts = 2, first = listOf(BACK, ARMS)), date)
        )
        assertEquals(
            "Mar 3, 2026 · 512 · Chest, Back and Legs (squat) counted for the first time",
            StrengthChartModel.caption(point(first = listOf(CHEST, BACK, LEGS_SQUAT)), date)
        )
        assertEquals(
            "Strength Score over time, Lower body, 12 months. Selected: Mar 3, 2026 · 512",
            StrengthChartModel.description(lower, Timeframe.TWELVE_MONTHS, "Mar 3, 2026 · 512")
        )
    }

    @Test
    fun `a day's date is written in the zone its days were built in, not the device's`() {
        // New York's midnight on Jun 1 is still May 31 in Los Angeles.
        assertEquals("Jun 1, 2026", StrengthChartModel.date(day(2026, 6, 1), tz))
        assertEquals("May 31, 2026", StrengthChartModel.date(day(2026, 6, 1), TimeZone.getTimeZone("America/Los_Angeles")))
    }

    @Test
    fun `the footnote says what a dot is for the series`() {
        assertEquals("Each dot is a day you trained · ringed dots are new highs · tap to see a day", StrengthChartModel.footnote(OVERALL))
        assertEquals(
            "Each dot is a day you trained your upper body · ringed dots are new highs · tap to see a day",
            StrengthChartModel.footnote(upper)
        )
        assertEquals(
            "Each dot is a day you trained your core · ringed dots are new highs · tap to see a day",
            StrengthChartModel.footnote(core)
        )
    }
}
