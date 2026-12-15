package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.strength.StrengthGroup
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure rules for the Strength Score over time chart ([StrengthChartSection]), kept apart from the views so
 * they can be unit-tested. Every number comes from the engine's history points; nothing is recomputed here.
 * The chart has one dot per day: the score after that day's last workout that counts for the line.
 */
internal object StrengthChartModel {
    /** A line needs two days: with fewer, the chart is hidden. */
    const val MIN_DAYS = 2

    /** One series the chart can show: the overall score, or one region's score ([region] null = overall). */
    data class Series(val region: StrengthRegion?) {
        val label: String get() = region?.label ?: "Overall"

        /** Whether [group] belongs to this series: every group for Overall, else only the region's own. */
        fun has(group: StrengthGroup): Boolean = region == null || group.region == region
    }

    val OVERALL = Series(null)

    /** The chart's timeframes, shortest first: each reaches back [months] calendar months; Lifetime has no limit. */
    enum class Timeframe(val label: String, val months: Int?) {
        ONE_MONTH("1 month", 1),
        THREE_MONTHS("3 months", 3),
        SIX_MONTHS("6 months", 6),
        TWELVE_MONTHS("12 months", 12),
        LIFETIME("Lifetime", null)
    }

    /** The timeframes the chart may open with, in the order it tries them; Lifetime when none fits. */
    private val DEFAULT_ORDER = listOf(Timeframe.THREE_MONTHS, Timeframe.SIX_MONTHS, Timeframe.TWELVE_MONTHS)

    /**
     * One day on the chart, at [dayMs] (its local midnight): the series' score after the day's last workout that
     * counts for it, and how many such [workouts] the day had. [newHigh]: the score beats every earlier day of
     * the series. [firstCounted]: the series' groups whose first score came from a workout that day, in group
     * order; empty on the day of the series' first workout, when every group is new.
     */
    data class Point(
        val dayMs: Long,
        val value: Int,
        val newHigh: Boolean,
        val workouts: Int,
        val firstCounted: List<StrengthGroup>
    )

    /** What the chart draws for one series and timeframe: [points] oldest first, over [startMs]..[endMs]. */
    data class Chart(val points: List<Point>, val startMs: Long, val endMs: Long)

    /** Whether the section shows at all: the overall line needs [MIN_DAYS] days with a score. */
    fun visible(history: List<StrengthPoint>, tz: TimeZone): Boolean = points(history, OVERALL, tz).size >= MIN_DAYS

    /** The metric chips: Overall, then each region that has a score in any history point, in region order. */
    fun series(history: List<StrengthPoint>): List<Series> =
        listOf(OVERALL) + StrengthRegion.values()
            .filter { r -> history.any { r in it.score.regions } }
            .map { Series(it) }

    /**
     * [series] over the whole history, one point per local day of [tz], oldest first. A workout counts for
     * Overall when it trained anything, and for a region only when it trained one of the region's groups: a
     * day that didn't train the region has no dot, though the region's score holds. A day is a new high when
     * its score beats every earlier day of the series (the first day is not: there is nothing to beat, as the
     * exercise chart rings PRs but not firsts); a tie is not a new high.
     *
     * [history] is in workout order (the engine's, by start time). Days come out in calendar order even when a
     * daylight-saving fall-back at midnight puts a later workout on an earlier day; within a day the workouts
     * keep their order. A group is first counted on the day of the first workout whose score has it, whatever
     * that day's last workout holds.
     */
    fun points(history: List<StrengthPoint>, series: Series, tz: TimeZone): List<Point> {
        val firstDay = HashMap<StrengthGroup, Long>()
        for (h in history) {
            for (group in h.score.groups.keys) {
                if (series.has(group) && group !in firstDay) firstDay[group] = HistoryCalendar.startOfDay(h.startedMs, tz)
            }
        }
        val counted = history.mapNotNull { h ->
            val value = valueOf(h, series)
            if (value != null && h.trained.any(series::has)) h to value else null
        }
        val days = counted.groupBy { HistoryCalendar.startOfDay(it.first.startedMs, tz) }.toSortedMap()
        // Usually the series' first day; after a fall-back at midnight, possibly a later one.
        val firstWorkoutDay = counted.firstOrNull()?.let { HistoryCalendar.startOfDay(it.first.startedMs, tz) }
        val out = ArrayList<Point>()
        var best: Int? = null
        for ((dayMs, day) in days) {
            val value = day.last().second
            val firstCounted =
                if (dayMs == firstWorkoutDay) emptyList() else StrengthGroup.values().filter { firstDay[it] == dayMs }
            val high = best
            out += Point(dayMs, value, newHigh = high != null && value > high, workouts = day.size, firstCounted = firstCounted)
            if (high == null || value > high) best = value
        }
        return out
    }

    private fun valueOf(h: StrengthPoint, series: Series): Int? =
        if (series.region == null) h.score.overall else h.score.regions[series.region]

    /** Where [timeframe] starts in [tz]: local midnight of the day its months before [nowMs]; null for Lifetime. */
    fun startMs(timeframe: Timeframe, nowMs: Long, tz: TimeZone): Long? {
        val months = timeframe.months ?: return null
        // Locale.US keeps the calendar Gregorian whatever the device locale, as HistoryCalendar does.
        val cal = Calendar.getInstance(tz, Locale.US)
        cal.timeInMillis = nowMs
        cal.add(Calendar.MONTH, -months)
        return HistoryCalendar.startOfDay(cal.timeInMillis, tz)
    }

    /**
     * The chart for [series] over [timeframe], or null when fewer than [MIN_DAYS] days fall in it. The axis
     * starts at the first day shown, not at the timeframe's start, so the line uses the whole width; it ends
     * today, or on the latest day when that is later. New-high flags are counted over the whole history first,
     * so a timeframe never turns an old score into a new high.
     */
    fun chart(history: List<StrengthPoint>, series: Series, timeframe: Timeframe, nowMs: Long, tz: TimeZone): Chart? {
        val start = startMs(timeframe, nowMs, tz)
        val shown = points(history, series, tz).filter { start == null || it.dayMs >= start }
        if (shown.size < MIN_DAYS) return null
        return Chart(shown, shown.first().dayMs, maxOf(HistoryCalendar.startOfDay(nowMs, tz), shown.last().dayMs))
    }

    /**
     * The timeframe chips, shortest first: each one that starts after the earliest day with a scored workout
     * (a longer one would draw the same line as Lifetime), then Lifetime. They come from the whole history, so
     * they stay put when the lifter switches between Overall and a region. The earliest day is the earliest
     * calendar day, which after a daylight-saving fall-back at midnight may not be the first workout's day.
     */
    fun timeframes(history: List<StrengthPoint>, nowMs: Long, tz: TimeZone): List<Timeframe> {
        val firstDay = history.minOfOrNull { HistoryCalendar.startOfDay(it.startedMs, tz) }
        return Timeframe.values().filter { timeframe ->
            val start = startMs(timeframe, nowMs, tz)
            start == null || (firstDay != null && firstDay < start)
        }
    }

    /**
     * The timeframe the chart opens with: 3 months; when its overall line can't be drawn, the shortest longer
     * chip whose line can; else Lifetime. A history shorter than 3 months opens on Lifetime, since the longer
     * chips aren't offered for it.
     */
    fun defaultTimeframe(history: List<StrengthPoint>, nowMs: Long, tz: TimeZone): Timeframe {
        val offered = timeframes(history, nowMs, tz)
        return DEFAULT_ORDER.firstOrNull { it in offered && chart(history, OVERALL, it, nowMs, tz) != null }
            ?: Timeframe.LIFETIME
    }

    /**
     * "Mar 3, 2026" for [ms] in [tz], the zone the chart's days were built in, so a zone change while the
     * card is open can't label a day with the date before it. A new formatter each call: SimpleDateFormat
     * isn't thread-safe.
     */
    fun date(ms: Long, tz: TimeZone): String =
        SimpleDateFormat("MMM d, yyyy", Locale.US).apply { timeZone = tz }.format(Date(ms))

    /** The line shown in place of the chart when [chart] is null for the chosen timeframe. */
    fun emptyText(timeframe: Timeframe): String = when (val months = timeframe.months) {
        null -> "Not enough training days to chart yet: a line needs $MIN_DAYS."
        1 -> "Not enough training days in the last month to chart: a line needs $MIN_DAYS."
        else -> "Not enough training days in the last $months months to chart: a line needs $MIN_DAYS."
    }

    /**
     * The caption for a selected day: "Mar 3, 2026 · 512", plus "New high" when it is ringed, the day's workouts
     * when there was more than one, and the groups first counted that day. [date] is formatted.
     */
    fun caption(point: Point, date: String): String {
        val parts = arrayListOf(date, point.value.toString())
        if (point.newHigh) parts += "New high"
        if (point.workouts > 1) parts += "${point.workouts} workouts"
        if (point.firstCounted.isNotEmpty()) {
            parts += "${joinNames(point.firstCounted.map { it.label })} counted for the first time"
        }
        return parts.joinToString(" · ")
    }

    /** "Back", "Back and Arms", "Chest, Back and Arms". */
    private fun joinNames(names: List<String>): String =
        if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()

    /** What TalkBack reads for the chart: the series and timeframe, then the selected day's caption. */
    fun description(series: Series, timeframe: Timeframe, caption: String): String =
        "Strength Score over time, ${series.label}, ${timeframe.label}. Selected: $caption"

    /** The line under the chart: what a dot stands for in [series]. */
    fun footnote(series: Series): String {
        val day = series.region?.let { "a day you trained your ${it.label.lowercase(Locale.ROOT)}" } ?: "a day you trained"
        return "Each dot is $day · ringed dots are new highs · tap to see a day"
    }
}
