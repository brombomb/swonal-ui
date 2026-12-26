package com.swonal.kiosk.ui

import com.swonal.kiosk.db.TrainingProgram
import com.swonal.kiosk.db.localDay
import com.swonal.kiosk.db.state

/** Seven civil days per page, anchored to enrollment even when training days move. */
internal class ProgramWeek(plan: TrainingProgram, dates: List<Long>) {
    val start = localDay(plan.createdAtMs)
    val slots = dates.indices.groupBy { dates[it] }
    val extras = plan.state.extras.keys.groupBy { plan.state.extras.getValue(it) }
    private val last = maxOf(dates.maxOrNull() ?: start, extras.keys.maxOrNull() ?: start)
    val count = maxOf(plan.weeks.size, ((last - start) / 7).toInt() + 1)
    val initial = dates.getOrNull(plan.completed) ?: dates.lastOrNull() ?: start

    fun page(date: Long) = ((date - start) / 7).toInt().coerceIn(0, count - 1)
    fun tabs(page: Int): IntRange {
        val first = (page - 1).coerceIn(0, (count - 4).coerceAtLeast(0))
        return first until minOf(first + 4, count)
    }

    fun select(page: Int): Long {
        val first = start + page * 7
        val days = first..first + 6
        if (initial in days) return initial
        return days.firstOrNull { it in slots || it in extras } ?: first
    }
}

internal fun programDayLabel(name: String): String {
    val focus = name.substringBefore(" & ")
    if (focus.length <= 10) return focus
    val words = focus.split(' ')
    return words.take(2).joinToString(" ").takeIf { it.length <= 10 } ?: words.first()
}
