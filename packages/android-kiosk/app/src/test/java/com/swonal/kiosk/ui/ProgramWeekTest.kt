package com.swonal.kiosk.ui

import com.swonal.kiosk.db.DAY_MS
import com.swonal.kiosk.db.ProgramRun
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.calendarDays
import com.swonal.kiosk.db.localDay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class ProgramWeekTest {
    private val now = 1_798_000_000_000L
    private val start = localDay(now)
    private val plan = TrainingProgram("user", "Plan", List(12) { listOf("a", "b") }, createdAtMs = now)

    private fun utcDay(year: Int, monthZeroBased: Int, dayOfMonth: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, monthZeroBased, dayOfMonth, 0, 0, 0)
        }
        return cal.timeInMillis / DAY_MS
    }

    @Test
    fun fourTabsFollowSelectionAndClampAtBothEnds() {
        val calendar = ProgramWeek(plan, plan.calendarDays(start))
        assertEquals(0..3, calendar.tabs(0))
        assertEquals(4..7, calendar.tabs(5))
        assertEquals(8..11, calendar.tabs(11))
        assertEquals(start + 35, calendar.select(5))
    }

    @Test
    fun nextWorkoutTakesPriorityOverCompletedWorkoutOnSamePage() {
        val calendar = ProgramWeek(plan.copy(completed = 1), plan.calendarDays(start))
        assertEquals(start + 3, calendar.initial)
        assertEquals(calendar.initial, calendar.select(0))
    }

    @Test
    fun delayedSessionsAndExtrasRemainReachable() {
        val run = ProgramRun("root", now, extras = mapOf(0 to start + 30), extraTemplates = mapOf(0 to "extra"))
        val short = plan.copy(weeks = plan.weeks.take(1), run = run)
        val calendar = ProgramWeek(short, short.calendarDays(start + 10))
        assertEquals(5, calendar.count)
        assertEquals(1, calendar.page(calendar.initial))
        assertEquals(start + 14, calendar.select(2))
        assertEquals(start + 30, calendar.select(4))
        assertEquals(listOf(0), calendar.extras[start + 30])
    }

    @Test
    fun tilesKeepShortFocusNames() {
        assertEquals("Legs", programDayLabel("Legs & Core"))
        assertEquals("Upper Body", programDayLabel("Upper Body Sculpt & Eccentric"))
        assertEquals("Shoulders", programDayLabel("Shoulders"))
    }

    @Test
    fun emptyBuilderWeekHasSevenRestDays() {
        val draft = plan.copy(weeks = listOf(emptyList()))
        val calendar = ProgramWeek(draft, draft.calendarDays(start))
        assertEquals(0..0, calendar.tabs(0))
        assertEquals(start, calendar.initial)
        assertEquals(0, calendar.slots.size)
    }

    @Test
    fun weekdayLabelsAnchorToRealCalendarDatesAndRollOverYear() {
        // Wednesday, Dec 30, 2026 -> rolls over into Jan 2027
        val wedDec30 = utcDay(2026, Calendar.DECEMBER, 30)
        assertEquals(3, weekdayIndex(wedDec30)) // Wed
        assertEquals(4, weekdayIndex(0L)) // Thu (1970-01-01)
        assertEquals(3, weekdayIndex(-1L)) // Wed (1969-12-31)
        assertEquals(30, civilDayOfMonth(wedDec30))
        assertEquals(1, civilDayOfMonth(wedDec30 + 2))

        val weekLabels = (0L..6L).map { programWeekdayDateLabel(wedDec30 + it, Locale.US) }
        assertEquals(
            listOf("Wed 30", "Thu 31", "Fri 1", "Sat 2", "Sun 3", "Mon 4", "Tue 5"),
            weekLabels
        )
        assertEquals("Today · Wed, Dec 30", programSlotDateLabel(wedDec30, wedDec30, Locale.US))
        assertEquals("Tomorrow · Thu, Dec 31", programSlotDateLabel(wedDec30 + 1, wedDec30, Locale.US))
        assertEquals("Fri, Jan 1", programSlotDateLabel(wedDec30 + 2, wedDec30, Locale.US))
    }

    @Test
    fun weekPagesRollOverAndHighlightToday() {
        val wedDec30 = utcDay(2026, Calendar.DECEMBER, 30)
        val anchorMs = wedDec30 * DAY_MS + 12 * 3_600_000L
        val anchoredPlan = TrainingProgram("user", "Plan", List(2) { listOf("a", "b") }, createdAtMs = anchorMs)
        val startDay = localDay(anchorMs)
        val today = startDay + 8 // Page 1 (second day of week 2)
        val calendar = ProgramWeek(anchoredPlan, anchoredPlan.calendarDays(today), today)

        val page0 = calendar.days(0)
        val page1 = calendar.days(1)
        assertEquals(7, page0.size)
        assertEquals(7, page1.size)
        assertEquals(page0.last() + 1, page1.first())
        assertFalse(calendar.isToday(page0.first()))
        assertTrue(calendar.isToday(today))
        assertEquals(today, page1[1])
        assertEquals(1, calendar.page(today))
    }
}
