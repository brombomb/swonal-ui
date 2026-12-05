package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import com.swonal.kiosk.db.history.CalendarDay
import com.swonal.kiosk.db.history.CalendarMonth
import com.swonal.kiosk.db.history.CalendarShading
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class CalendarGridTest {

    private val ny = TimeZone.getTimeZone("America/New_York")

    private fun monthStart(year: Int, month: Int): Long =
        Calendar.getInstance(ny, Locale.US).apply { clear(); set(year, month - 1, 1) }.timeInMillis

    @Test
    fun `weeks start on the lifter's day`() {
        // December 1, 2026 is a Tuesday.
        val sunday = CalendarGrid.cells(monthStart(2026, 12), ny, Calendar.SUNDAY)
        assertEquals(listOf(null, null, 20261201), sunday.take(3))
        assertEquals(35, sunday.size)
        assertEquals(20261231, sunday.filterNotNull().last())

        val monday = CalendarGrid.cells(monthStart(2026, 12), ny, Calendar.MONDAY)
        assertEquals(listOf(null, 20261201), monday.take(2))
        assertEquals(35, monday.size)

        val saturday = CalendarGrid.cells(monthStart(2026, 12), ny, Calendar.SATURDAY)
        assertEquals(listOf(null, null, null, 20261201), saturday.take(4))
    }

    @Test
    fun `a month can fill exactly four weeks`() {
        // February 1, 2026 is a Sunday.
        val cells = CalendarGrid.cells(monthStart(2026, 2), ny, Calendar.SUNDAY)
        assertEquals((20260201..20260228).toList(), cells)
    }

    @Test
    fun `the footnote says why days are or aren't shaded`() {
        val day = mapOf(20261204 to CalendarDay(20261204, emptyList(), 100.0, 3))
        fun month(days: Map<Int, CalendarDay>, graded: Boolean, baseline: Int) = CalendarMonth(0, 1, days, graded, baseline)
        assertEquals("Couldn't load this month.", CalendarGrid.footnote(null))
        assertEquals("No workouts this month.", CalendarGrid.footnote(month(emptyMap(), true, 20)))
        assertTrue(CalendarGrid.footnote(month(day, true, 20)).startsWith("Darker days"))
        assertTrue(CalendarGrid.footnote(month(day, false, CalendarShading.MIN_BASELINE_DAYS - 1)).contains("a few more workouts"))
        assertTrue(CalendarGrid.footnote(month(day, false, 20)).contains("all had the same volume"))
    }

    @Test
    fun `leap February has 29 days`() {
        assertEquals(20280229, CalendarGrid.cells(monthStart(2028, 2), ny, Calendar.MONDAY).filterNotNull().last())
    }
}
