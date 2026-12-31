package com.swonal.kiosk.ui

import com.swonal.kiosk.db.DAY_MS
import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.localDay
import com.swonal.kiosk.db.state
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

private val UTC_ZONE: TimeZone = TimeZone.getTimeZone("UTC")
internal val PROGRAM_WEEKDAY_NAMES = listOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")

/** Weekday index in 0..6 (0 = Sun .. 6 = Sat) for a UTC civil day number. API 23 safe. */
internal fun weekdayIndex(civilDay: Long): Int = ((((civilDay + 4L) % 7L) + 7L) % 7L).toInt()

/** Day of month (1..31) for a UTC civil day number. API 23 safe. */
internal fun civilDayOfMonth(civilDay: Long): Int {
    val cal = Calendar.getInstance(UTC_ZONE)
    cal.timeInMillis = civilDay * DAY_MS
    return cal.get(Calendar.DAY_OF_MONTH)
}

/** Short weekday name + calendar day number, e.g. "Wed 30", "Thu 31", "Fri 1". */
internal fun programWeekdayDateLabel(civilDay: Long, locale: Locale = Locale.getDefault()): String {
    val fmt = SimpleDateFormat("EEE d", locale).apply { timeZone = UTC_ZONE }
    return fmt.format(Date(civilDay * DAY_MS))
}

/** Full short date label, e.g. "Wed, Dec 30". */
internal fun programFullDateLabel(civilDay: Long, locale: Locale = Locale.getDefault()): String {
    val fmt = SimpleDateFormat("EEE, MMM d", locale).apply { timeZone = UTC_ZONE }
    return fmt.format(Date(civilDay * DAY_MS))
}

/** Human-readable slot date anchored to [today], e.g. "Today · Wed, Dec 30", "Tomorrow · Thu, Dec 31", or "Fri, Jan 1". */
internal fun programSlotDateLabel(civilDay: Long, today: Long, locale: Locale = Locale.getDefault()): String {
    val stamp = programFullDateLabel(civilDay, locale)
    return when (civilDay) {
        today -> "Today · $stamp"
        today + 1L -> "Tomorrow · $stamp"
        else -> stamp
    }
}

/** Seven civil days per page, anchored to enrollment even when training days move. */
internal class ProgramWeek(
    plan: TrainingProgram,
    dates: List<Long>,
    val today: Long = localDay(plan.createdAtMs)
) {
    val start = localDay(plan.createdAtMs)
    val slots = dates.indices.groupBy { dates[it] }
    val extras = plan.state.extras.keys.groupBy { plan.state.extras.getValue(it) }
    private val last = maxOf(dates.maxOrNull() ?: start, extras.keys.maxOrNull() ?: start)
    val count = maxOf(plan.weeks.size, ((last - start) / 7).toInt() + 1)
    val initial = dates.getOrNull(plan.completed) ?: dates.lastOrNull() ?: start

    fun page(date: Long) = ((date - start) / 7).toInt().coerceIn(0, count - 1)
    fun days(page: Int): List<Long> {
        val first = start + page.coerceIn(0, count - 1) * 7L
        return (0L..6L).map { first + it }
    }

    fun isToday(day: Long): Boolean = day == today

    fun tabs(page: Int): IntRange {
        val first = (page - 1).coerceIn(0, (count - 4).coerceAtLeast(0))
        return first until minOf(first + 4, count)
    }

    fun select(page: Int): Long {
        val first = start + page * 7
        val days = first..first + 6
        if (initial in days) return initial
        if (today in days) return today
        return days.firstOrNull { it in slots || it in extras } ?: first
    }
}

internal fun programDayLabel(name: String): String {
    val focus = name.substringBefore(" & ")
    if (focus.length <= 10) return focus
    val words = focus.split(' ')
    return words.take(2).joinToString(" ").takeIf { it.length <= 10 } ?: words.first()
}
