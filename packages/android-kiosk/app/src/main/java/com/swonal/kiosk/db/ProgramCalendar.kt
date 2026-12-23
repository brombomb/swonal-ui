package com.swonal.kiosk.db

import java.util.TimeZone

internal const val DAY_MS = 86_400_000L

// Civil dates, so a daylight-saving transition never moves a workout by a day.
internal fun localDay(ms: Long, zone: TimeZone = TimeZone.getDefault()): Long =
    (ms + zone.getOffset(ms)) / DAY_MS

internal fun TrainingProgram.calendarDays(today: Long, zone: TimeZone = TimeZone.getDefault()): List<Long> {
    val start = localDay(createdAtMs, zone)
    var previousWeekFirst = start - 7
    var delay = 0L
    val dates = mutableListOf<Long>()
    for ((week, workouts) in weeks.withIndex()) {
        for (day in workouts.indices) {
            val offset = cadence.getOrNull(day) ?: (day * 7 / workouts.size)
            val index = dates.size
            val base = start + week * 7 + offset
            val preferred = run?.weekdays.orEmpty()
            val previous = dates.lastOrNull()
            val weekStart = if (day == 0) maxOf(start + week * 7, previousWeekFirst + 7) else start + week * 7
            val planned = if (preferred.isEmpty()) base + delay else maxOf(weekStart, (previous ?: (start - 1)) + 1)
            val moved = run?.moves?.get(index)
            val actual = history.getOrNull(dates.size)?.let { localDay(it.completedAtMs, zone) }
            var date = maxOf(today,moved ?: planned,(previous ?: (start-1))+1)
            if (preferred.isNotEmpty() && moved == null && actual == null) {
                while (((date+4)%7).toInt() !in preferred) date++
            }
            date = actual ?: date
            delay = if (moved != null) date-base else maxOf(delay,date-base)
            if (day == 0) previousWeekFirst = date
            dates.add(date)
        }
    }
    return dates
}
