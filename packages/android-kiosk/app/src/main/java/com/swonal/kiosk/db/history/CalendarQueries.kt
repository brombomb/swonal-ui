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
    val graded: Boolean,
    /** Workout days in the baseline (see [CalendarShading.BASELINE_DAYS]); tells "too few" from "all the same". */
    val baselineDays: Int
)

/** The baseline's daily volumes, sorted ascending, that a day's volume is ranked against. */
class ShadeScale internal constructor(val sortedVolumes: List<Double>)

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
     * The scale to grade days against, or null when it can't grade them: fewer than
     * [MIN_BASELINE_DAYS] workout days, or a flat history (every day the same volume).
     */
    fun scale(baselineDayVolumes: Collection<Double>): ShadeScale? {
        if (baselineDayVolumes.size < MIN_BASELINE_DAYS) return null
        val sorted = baselineDayVolumes.sorted()
        return if (sorted.last() <= sorted.first()) null else ShadeScale(sorted)
    }

    /**
     * 1 (light) .. [LEVELS] (heavy) by the volume's mid-rank percentile in [scale] (days below it plus
     * half the days equal to it), in quarters; [SINGLE_LEVEL] without a scale. Mid-rank keeps tied
     * days together and still separates a lone light or heavy day from a run of equal ones, which
     * fixed quartile cut-offs can't when they collapse onto one value.
     */
    fun level(volumeLb: Double, scale: ShadeScale?): Int {
        if (scale == null) return SINGLE_LEVEL
        val v = scale.sortedVolumes
        val below = v.count { it < volumeLb }
        val equal = v.count { it == volumeLb }
        val percentile = (below + equal / 2.0) / v.size
        return (1 + (percentile * LEVELS).toInt()).coerceIn(1, LEVELS)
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
    fun buildDays(monthWorkouts: List<WorkoutSummary>, scale: ShadeScale?, tz: TimeZone): Map<Int, CalendarDay> =
        monthWorkouts.groupBy { HistoryCalendar.dayKey(it.startMs, tz) }.mapValues { (day, ws) ->
            val volume = ws.sumOf { it.volumeLb }
            CalendarDay(day, ws.sortedBy { it.startMs }, volume, level(volume, scale))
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
    val scale = CalendarShading.scale(baseline)
    val workouts = historyWorkouts(userId, month.startMs, month.endMs)
    return CalendarMonth(month.startMs, month.endMs, CalendarShading.buildDays(workouts, scale, tz), scale != null, baseline.size)
}
