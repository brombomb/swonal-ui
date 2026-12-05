package com.swonal.kiosk.db.history

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.history.HistoryCalendar
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

// Calendar tab (design §5). Built on historyWorkouts, so it follows the same rules: the lifter's own
// live sets only, never workout_sessions.total_volume; a workout counts on the local day it started.

/** One local day of the month grid that has at least one workout. */
data class CalendarDay(
    /** yyyymmdd, see [HistoryCalendar.dayKey]. */
    val dayKey: Int,
    /** The lifter's workouts started that day, oldest first. */
    val workouts: List<WorkoutSummary>,
    val volumeLb: Double,
    /** 1..[CalendarShading.LEVELS]; see [CalendarShading.level]. */
    val level: Int
)

/** A month as the Calendar tab shows it. [days] only holds days with a workout. */
data class CalendarMonth(
    val startMs: Long,
    val endMs: Long,
    val days: Map<Int, CalendarDay>,
    /** False when there's too little recent history to compare days, so every workout day gets one shade. */
    val graded: Boolean
)

/** Volume cut-offs between the shade levels: a day at or below [q1] is level 1, above [q3] level 4. */
data class ShadeThresholds(val q1: Double, val q2: Double, val q3: Double)

/** How workout days are shaded (pure, unit-tested). */
object CalendarShading {
    const val LEVELS = 4

    /** Shade for every workout day when there's too little history to grade them. */
    const val SINGLE_LEVEL = 3

    /** How far back "the lifter's own recent days" reaches, counting today. */
    const val BASELINE_DAYS = 90

    /** Fewer workout days than this in the baseline means one shade for all. */
    const val MIN_BASELINE_DAYS = 6

    /**
     * Quartile cut-offs of the baseline's daily volumes, or null when they can't grade days: fewer
     * than [MIN_BASELINE_DAYS] workout days, or no spread (every day the same volume).
     */
    fun thresholds(baselineDayVolumes: Collection<Double>): ShadeThresholds? {
        if (baselineDayVolumes.size < MIN_BASELINE_DAYS) return null
        val sorted = baselineDayVolumes.sorted()
        // Only a flat history can't be graded; equal quartiles with outliers still split light from heavy days.
        if (sorted.last() <= sorted.first()) return null
        fun at(p: Double): Double = sorted[(p * (sorted.size - 1)).toInt()]
        return ShadeThresholds(at(0.25), at(0.5), at(0.75))
    }

    /** 1 (light) .. [LEVELS] (heavy) for a workout day's volume; [SINGLE_LEVEL] without [thresholds]. */
    fun level(volumeLb: Double, thresholds: ShadeThresholds?): Int = when {
        thresholds == null -> SINGLE_LEVEL
        volumeLb <= thresholds.q1 -> 1
        volumeLb <= thresholds.q2 -> 2
        volumeLb <= thresholds.q3 -> 3
        else -> 4
    }

    /** [BASELINE_DAYS] local days ending with today, as [fromMs, untilMs). */
    fun baselineRange(nowMs: Long, tz: TimeZone): Pair<Long, Long> {
        val c = Calendar.getInstance(tz, Locale.US).apply { timeInMillis = HistoryCalendar.startOfDay(nowMs, tz) }
        c.add(Calendar.DAY_OF_MONTH, 1)
        val until = HistoryCalendar.startOfDay(c.timeInMillis, tz)
        c.add(Calendar.DAY_OF_MONTH, -BASELINE_DAYS)
        return HistoryCalendar.startOfDay(c.timeInMillis, tz) to until
    }

    /** Groups a month's workouts by local start day and shades each day. */
    fun buildDays(monthWorkouts: List<WorkoutSummary>, thresholds: ShadeThresholds?, tz: TimeZone): Map<Int, CalendarDay> =
        monthWorkouts.groupBy { HistoryCalendar.dayKey(it.startMs, tz) }.mapValues { (day, ws) ->
            val volume = ws.sumOf { it.volumeLb }
            CalendarDay(day, ws.sortedBy { it.startMs }, volume, level(volume, thresholds))
        }
}

/**
 * The month containing [anchorMs] for the lifter, each workout day shaded against the lifter's own
 * daily volumes over the [CalendarShading.BASELINE_DAYS] days ending with the day of [nowMs].
 */
suspend fun SwonalDatabase.calendarMonth(userId: String, anchorMs: Long, nowMs: Long, tz: TimeZone): CalendarMonth {
    val month = HistoryCalendar.periodContaining(HistoryCalendar.PeriodKind.MONTH, anchorMs, tz, Calendar.SUNDAY)
    val (fromMs, untilMs) = CalendarShading.baselineRange(nowMs, tz)
    val baseline = historyDailyTotals(userId, fromMs, untilMs, tz).map { it.totals.volumeLb }
    val thresholds = CalendarShading.thresholds(baseline)
    val workouts = historyWorkouts(userId, month.startMs, month.endMs)
    return CalendarMonth(month.startMs, month.endMs, CalendarShading.buildDays(workouts, thresholds, tz), thresholds != null)
}
