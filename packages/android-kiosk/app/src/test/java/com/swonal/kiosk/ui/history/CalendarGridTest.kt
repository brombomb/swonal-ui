package com.swonal.kiosk.ui.history

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import com.swonal.kiosk.db.history.CalendarDay
import com.swonal.kiosk.db.history.CalendarMonth
import com.swonal.kiosk.db.history.CalendarShading
import com.swonal.kiosk.db.history.CalendarWeeks
import com.swonal.kiosk.db.history.WeekTotals
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.history.HistoryCalendar
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import java.io.File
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
        fun month(days: Map<Int, CalendarDay>, graded: Boolean, baseline: Int) = CalendarMonth(0, 1, days, graded, baseline, emptyList())
        assertEquals("Couldn't load this month.", CalendarGrid.footnote(null))
        assertEquals("No workouts this month.", CalendarGrid.footnote(month(emptyMap(), true, 20)))
        assertEquals(
            "Day colors run from mint (less volume) to pink-red (more), compared with your usual day over the last 90 days.",
            CalendarGrid.footnote(month(day, true, 20))
        )
        assertTrue(CalendarGrid.footnote(month(day, false, CalendarShading.MIN_BASELINE_DAYS - 1)).contains("a few more workouts"))
        assertTrue(CalendarGrid.footnote(month(day, false, 20)).contains("all had the same volume"))
    }

    @Test
    fun `leap February has 29 days`() {
        assertEquals(20280229, CalendarGrid.cells(monthStart(2028, 2), ny, Calendar.MONDAY).filterNotNull().last())
    }

    @Test
    fun `the calendar redraws once when the local date changes`() = runTest {
        val beforeMidnight = Calendar.getInstance(ny, Locale.US).apply { clear(); set(2026, 11, 31, 23, 59, 30) }.timeInMillis
        var nowMs = beforeMidnight
        var shownDay = HistoryCalendar.dayKey(nowMs, ny)
        var reloads = 0
        backgroundScope.launch {
            CalendarGrid.refreshOnNewDay(ny, { nowMs }, { shownDay }) { reloads++; shownDay = HistoryCalendar.dayKey(nowMs, ny) }
        }

        testScheduler.advanceTimeBy(CalendarGrid.DAY_CHECK_MS * 3)
        assertEquals(0, reloads, "same day: nothing to redraw")

        nowMs = beforeMidnight + 60_000 // 00:00:30 on January 1st: new day, new month
        testScheduler.advanceTimeBy(CalendarGrid.DAY_CHECK_MS + 1)
        assertEquals(1, reloads)
        assertEquals(20270101, shownDay)

        testScheduler.advanceTimeBy(CalendarGrid.DAY_CHECK_MS * 5)
        assertEquals(1, reloads, "already showing the new day")
    }

    @Test
    fun `a calendar already redrawn for the new day isn't redrawn again`() = runTest {
        val beforeMidnight = Calendar.getInstance(ny, Locale.US).apply { clear(); set(2026, 11, 4, 23, 59, 30) }.timeInMillis
        var nowMs = beforeMidnight
        var shownDay = HistoryCalendar.dayKey(nowMs, ny)
        var reloads = 0
        backgroundScope.launch { CalendarGrid.refreshOnNewDay(ny, { nowMs }, { shownDay }) { reloads++ } }

        nowMs = beforeMidnight + 60_000
        shownDay = HistoryCalendar.dayKey(nowMs, ny) // e.g. Today was tapped after midnight
        testScheduler.advanceTimeBy(CalendarGrid.DAY_CHECK_MS * 3)
        assertEquals(0, reloads)
    }

    @Test
    fun `week volume is compact in the lifter's unit`() {
        assertEquals("0 lb", CalendarGrid.weekVolumeLabel(0.0, "LB"))
        assertEquals("850 lb", CalendarGrid.weekVolumeLabel(850.0, "LB"))
        assertEquals("999 lb", CalendarGrid.weekVolumeLabel(999.0, "LB"))
        assertEquals("1k lb", CalendarGrid.weekVolumeLabel(1000.0, "LB"))
        // Rounded before the threshold: never "1000 lb".
        assertEquals("1k lb", CalendarGrid.weekVolumeLabel(999.6, "LB"))
        assertEquals("12.4k lb", CalendarGrid.weekVolumeLabel(12_400.0, "LB"))
        assertEquals("12.4k lb", CalendarGrid.weekVolumeLabel(12_449.0, "LB"))
        assertEquals("99.9k lb", CalendarGrid.weekVolumeLabel(99_940.0, "LB"))
        // 99,950 rounds up to a hundred thousand, shown without tenths.
        assertEquals("100k lb", CalendarGrid.weekVolumeLabel(99_950.0, "LB"))
        assertEquals("124k lb", CalendarGrid.weekVolumeLabel(124_400.0, "LB"))
        assertEquals("1,250k lb", CalendarGrid.weekVolumeLabel(1_250_000.0, "LB"))

        assertEquals("999 kg", CalendarGrid.weekVolumeLabel(999 * Units.KG_TO_LB, "KG"))
        assertEquals("1k kg", CalendarGrid.weekVolumeLabel(1000 * Units.KG_TO_LB, "KG"))
        assertEquals("5.6k kg", CalendarGrid.weekVolumeLabel(12_400.0, "kg"))
    }

    @Test
    fun `a week's totals are read aloud in full`() {
        assertEquals("Week of December 1: 3 workouts, 12,400 lb", CalendarGrid.weekDescription("December 1", 3, 12_400.0, "LB"))
        assertEquals("Week of December 1: 1 workout, 850 lb", CalendarGrid.weekDescription("December 1", 1, 850.0, "LB"))
        assertEquals("Week of December 1: 2 workouts, 5,625 kg", CalendarGrid.weekDescription("December 1", 2, 12_400.0, "KG"))
        assertEquals("Week of December 1: no workouts", CalendarGrid.weekDescription("December 1", 0, 0.0, "LB"))
    }

    @Test
    fun `week rows line up with the grid's rows`() {
        val stJohns = TimeZone.getTimeZone("America/St_Johns")
        val cases = listOf(
            Triple(ny, 2026, 12), Triple(ny, 2026, 2), Triple(ny, 2026, 3), Triple(ny, 2026, 11),
            Triple(ny, 2028, 2), Triple(ny, 2027, 1),
            // Clocks there fell back from 00:01 to 23:01 the day before on 2010-11-07.
            Triple(stJohns, 2010, 11)
        )
        for ((tz, year, month) in cases) {
            for (weekStart in listOf(Calendar.SUNDAY, Calendar.MONDAY, Calendar.SATURDAY)) {
                val start = Calendar.getInstance(tz, Locale.US).apply { clear(); set(year, month - 1, 1) }.timeInMillis
                val period = HistoryCalendar.periodContaining(HistoryCalendar.PeriodKind.MONTH, start, tz, weekStart)
                val cellRows = CalendarGrid.cells(period.startMs, tz, weekStart).chunked(7)
                val rows = CalendarWeeks.rows(period, tz, weekStart)
                val where = "$year-$month ${tz.id} weekStart=$weekStart"
                assertEquals(cellRows.size, rows.size, where)
                rows.forEachIndexed { i, row ->
                    val first = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = row.startMs }
                    assertEquals(weekStart, first.get(Calendar.DAY_OF_WEEK), where)
                    assertEquals(row.startMs, HistoryCalendar.startOfDay(row.startMs, tz), "$where: rows start at midnight")
                    if (i > 0) assertEquals(rows[i - 1].endMs, row.startMs, "$where: rows tile without gaps")
                    for (dayKey in cellRows[i].filterNotNull()) {
                        assertTrue(HistoryCalendar.startOfDayKey(dayKey, tz) in row, "$where: $dayKey in row $i")
                    }
                }
            }
        }
    }

    @Test
    fun `the totals column is blank for weeks not yet begun, a dash for empty ones`() {
        val today = 20261208
        assertEquals(CalendarGrid.WeekCellContent.BLANK, CalendarGrid.weekCellContent(null, today), "load failed: no zeros")
        assertEquals(CalendarGrid.WeekCellContent.BLANK, CalendarGrid.weekCellContent(WeekTotals(20261213, 0, 0.0), today))
        // The current week, from its first day on.
        assertEquals(CalendarGrid.WeekCellContent.NONE, CalendarGrid.weekCellContent(WeekTotals(20261208, 0, 0.0), today))
        assertEquals(CalendarGrid.WeekCellContent.NONE, CalendarGrid.weekCellContent(WeekTotals(20261206, 0, 0.0), today))
        assertEquals(CalendarGrid.WeekCellContent.TOTALS, CalendarGrid.weekCellContent(WeekTotals(20261206, 2, 0.0), today))
        assertEquals(CalendarGrid.WeekCellContent.TOTALS, CalendarGrid.weekCellContent(WeekTotals(20261129, 1, 500.0), today))
    }

    @Test
    fun `the tab loads weeks with the week start its grid uses`() {
        val tab = File("src/main/java/com/swonal/kiosk/ui/history/CalendarTab.kt").readText().replace("\r\n", "\n")
        assertTrue(tab.contains("host.repo.localDb.calendarMonth(lifterId, anchor, now, tz, weekStart)"))
        assertTrue(tab.contains("val rows = CalendarGrid.cells(shownMonth, tz, weekStart).chunked(7)"))
    }
}
