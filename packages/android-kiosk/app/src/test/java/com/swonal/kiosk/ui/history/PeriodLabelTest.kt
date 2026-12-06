package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.history.HistoryCalendar.PeriodKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class PeriodLabelTest {

    private val ny = TimeZone.getTimeZone("America/New_York")

    private fun at(local: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = ny }.parse(local)!!.time

    private fun period(kind: PeriodKind, local: String) =
        HistoryCalendar.periodContaining(kind, at(local), ny, Calendar.MONDAY)

    @Test
    fun `labels weeks months and years`() {
        assertEquals("Nov 30 – Dec 6, 2026", formatPeriodLabel(period(PeriodKind.WEEK, "2026-12-04 10:00"), ny, Locale.US))
        assertEquals("Dec 28, 2026 – Jan 3, 2027", formatPeriodLabel(period(PeriodKind.WEEK, "2026-12-30 10:00"), ny, Locale.US))
        assertEquals("December 2026", formatPeriodLabel(period(PeriodKind.MONTH, "2026-12-04 10:00"), ny, Locale.US))
        assertEquals("2026", formatPeriodLabel(period(PeriodKind.YEAR, "2026-12-04 10:00"), ny, Locale.US))
    }

    @Test
    fun `a Buddhist-calendar locale still labels the Gregorian year`() {
        val thai = Locale("th", "TH")
        assertEquals("2026", formatPeriodLabel(period(PeriodKind.YEAR, "2026-12-04 10:00"), ny, thai))
        assertTrue(formatPeriodLabel(period(PeriodKind.MONTH, "2026-12-04 10:00"), ny, thai).endsWith("2026"))
    }
}
