package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Calendar
import java.util.TimeZone

class CalendarGridTest {

    private val ny = TimeZone.getTimeZone("America/New_York")

    private fun monthStart(year: Int, month: Int): Long =
        Calendar.getInstance(ny).apply { clear(); set(year, month - 1, 1) }.timeInMillis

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
    fun `leap February has 29 days`() {
        assertEquals(20280229, CalendarGrid.cells(monthStart(2028, 2), ny, Calendar.MONDAY).filterNotNull().last())
    }
}
