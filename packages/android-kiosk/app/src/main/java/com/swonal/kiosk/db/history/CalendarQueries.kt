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

/**
 * One row of the month grid: a whole week from the lifter's week start, including the days of the
 * neighbouring months that the grid leaves blank.
 */
data class WeekTotals(
    /** yyyymmdd of the week's first day (may be in the previous month), see [HistoryCalendar.dayKey]. */
    val startDayKey: Int,
    /** The lifter's workouts started in the week. */
    val workouts: Int,
    val volumeLb: Double
)

/** A month as the Calendar tab shows it. [days] only holds days with a workout. */
data class CalendarMonth(
    val startMs: Long,
    val endMs: Long,
    val days: Map<Int, CalendarDay>,
    /** False when there's too little recent history to compare days, so every workout day gets one shade. */
    val graded: Boolean,
    /** Workout days in the baseline (see [CalendarShading.BASELINE_DAYS]); tells "too few" from "all the same". */
    val baselineDays: Int,
    /** One entry per grid row, top to bottom (see [CalendarWeeks.rows]); empty weeks included. */
    val weeks: List<WeekTotals>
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

/** The month grid's rows as weeks, and each week's totals (pure, unit-tested). */
object CalendarWeeks {
    /**
     * The weeks, starting on [weekStart], that hold a day of [month]: one per row of the Calendar
     * tab's grid. Built with [HistoryCalendar]'s calendar arithmetic, so a week across a DST change
     * still runs midnight to midnight and the weeks tile without gaps or overlap.
     */
    fun rows(month: HistoryCalendar.Period, tz: TimeZone, weekStart: Int): List<HistoryCalendar.Period> {
        val out = ArrayList<HistoryCalendar.Period>()
        var week = HistoryCalendar.periodContaining(HistoryCalendar.PeriodKind.WEEK, month.startMs, tz, weekStart)
        while (week.startMs < month.endMs) {
            out += week
            week = HistoryCalendar.next(week, tz)
        }
        return out
    }

    /**
     * Each of [rows]' workout count and volume from [workouts]: all seven days count, including those
     * outside the month. A workout goes in the row holding its local start day, the same rule that
     * places it on a day cell ([CalendarShading.buildDays]), so a row's total is always the sum of
     * the days it shows, even where a fall-back repeats the hour before midnight. A workout whose
     * day is in no row is left out.
     */
    fun totals(rows: List<HistoryCalendar.Period>, workouts: List<WorkoutSummary>, tz: TimeZone): List<WeekTotals> {
        if (rows.isEmpty()) return emptyList()
        // Day keys are yyyymmdd, so they sort like dates; each row runs from its first day to the next row's.
        val startKeys = rows.map { HistoryCalendar.dayKey(it.startMs, tz) }
        val endKey = HistoryCalendar.dayKey(rows.last().endMs, tz)
        val counts = IntArray(rows.size)
        val volumes = DoubleArray(rows.size)
        for (w in workouts) {
            val day = HistoryCalendar.dayKey(w.startMs, tz)
            if (day >= endKey) continue
            val row = startKeys.indexOfLast { it <= day }
            if (row < 0) continue
            counts[row]++
            volumes[row] += w.volumeLb
        }
        return startKeys.mapIndexed { i, key -> WeekTotals(key, counts[i], volumes[i]) }
    }
}

/**
 * The month containing [anchorMs] for the lifter, each workout day shaded against the lifter's own
 * daily volumes over the [CalendarShading.BASELINE_DAYS] days ending with the day of [nowMs], and the
 * totals of each grid row's week starting on [weekStart]. All reads share one database snapshot, so
 * the week totals always agree with the days.
 */
suspend fun SwonalDatabase.calendarMonth(userId: String, anchorMs: Long, nowMs: Long, tz: TimeZone, weekStart: Int): CalendarMonth {
    val month = HistoryCalendar.periodContaining(HistoryCalendar.PeriodKind.MONTH, anchorMs, tz, weekStart)
    val (fromMs, untilMs) = CalendarShading.baselineRange(nowMs, tz)
    val rows = CalendarWeeks.rows(month, tz, weekStart)
    val (baselineWorkouts, gridWorkouts) = withDb { c ->
        historyWorkoutsUnlocked(c, userId, fromMs, untilMs) to
            historyWorkoutsUnlocked(c, userId, rows.first().startMs, rows.last().endMs)
    }
    // The grid's weeks cover the whole month, so the month's own workouts are those that started in it
    // (the same half-open range historyWorkouts applies).
    val monthWorkouts = gridWorkouts.filter { it.startMs in month }
    val baseline = HistoryRules.totalsByDay(baselineWorkouts, tz).map { it.totals.volumeLb }
    val scale = CalendarShading.scale(baseline)
    return CalendarMonth(
        month.startMs, month.endMs, CalendarShading.buildDays(monthWorkouts, scale, tz), scale != null, baseline.size,
        CalendarWeeks.totals(rows, gridWorkouts, tz)
    )
}
