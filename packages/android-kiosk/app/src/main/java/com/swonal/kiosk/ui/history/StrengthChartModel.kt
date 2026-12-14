package com.swonal.kiosk.ui.history

import com.swonal.kiosk.db.history.ExerciseChartRules
import com.swonal.kiosk.strength.StrengthPoint
import com.swonal.kiosk.strength.StrengthRegion
import java.util.TimeZone

/**
 * Pure rules for the Strength Score over time chart ([StrengthChartSection]), kept apart from the views so
 * they can be unit-tested. Every number comes from the engine's history points; nothing is recomputed here.
 */
internal object StrengthChartModel {
    /** A line needs two points: with fewer, the chart is hidden. */
    const val MIN_POINTS = 2

    /** One series the chart can show: the overall score, or one region's score ([region] null = overall). */
    data class Series(val region: StrengthRegion?) {
        val label: String get() = region?.label ?: "Overall"
    }

    val OVERALL = Series(null)

    /**
     * One workout on the chart (identified by [sessionId]): its score in the series, and whether it beat every
     * earlier score in that series.
     */
    data class Point(val sessionId: String, val startedMs: Long, val value: Int, val newHigh: Boolean)

    /** What the chart draws for one series and range: [points] oldest first, over [startMs]..[endMs]. */
    data class Chart(val points: List<Point>, val startMs: Long, val endMs: Long)

    /** Whether the section shows at all: the overall line needs [MIN_POINTS] workouts with a score. */
    fun visible(history: List<StrengthPoint>): Boolean = history.size >= MIN_POINTS

    /** The metric chips: Overall, then each region that has a score in any history point, in region order. */
    fun series(history: List<StrengthPoint>): List<Series> =
        listOf(OVERALL) + StrengthRegion.values()
            .filter { r -> history.any { r in it.score.regions } }
            .map { Series(it) }

    /**
     * [series] over the whole history, oldest first. A workout without that region's score is skipped: the
     * engine's scores are cumulative, so that is every workout before the region's first score, and a later
     * workout that didn't train the region repeats its held score. A
     * point is a new high when it is above every earlier point of the series (the first point is not: there
     * is nothing to beat, as the exercise chart rings PRs but not firsts); a tie is not a new high.
     */
    fun points(history: List<StrengthPoint>, series: Series): List<Point> {
        var best: Int? = null
        return history.mapNotNull { h ->
            val value = (if (series.region == null) h.score.overall else h.score.regions[series.region])
                ?: return@mapNotNull null
            val high = best
            if (high == null || value > high) best = value
            Point(h.sessionId, h.startedMs, value, newHigh = high != null && value > high)
        }
    }

    /**
     * The chart for [series] over [range], or null when fewer than [MIN_POINTS] workouts fall in it. New-high
     * flags are counted over the whole history first, so a range never turns an old score into a new high.
     */
    fun chart(history: List<StrengthPoint>, series: Series, range: ExerciseChartRules.Range, nowMs: Long, tz: TimeZone): Chart? {
        val all = points(history, series)
        val start = ExerciseChartRules.rangeStartMs(range, nowMs, tz)
        val shown = if (start == null) all else all.filter { it.startedMs >= start }
        if (shown.size < MIN_POINTS) return null
        return Chart(shown, start ?: shown.first().startedMs, maxOf(nowMs, shown.last().startedMs))
    }

    /** The range the chart opens with: the shortest one whose overall line can be drawn, else All. */
    fun defaultRange(history: List<StrengthPoint>, nowMs: Long, tz: TimeZone): ExerciseChartRules.Range =
        ExerciseChartRules.Range.values().firstOrNull { chart(history, OVERALL, it, nowMs, tz) != null }
            ?: ExerciseChartRules.Range.ALL

    /** The line shown in place of the chart when [chart] is null for the chosen range. */
    fun emptyText(range: ExerciseChartRules.Range): String = when (range) {
        ExerciseChartRules.Range.THREE_MONTHS -> "Not enough workouts in the last 3 months to chart."
        ExerciseChartRules.Range.ONE_YEAR -> "Not enough workouts in the last year to chart."
        ExerciseChartRules.Range.ALL -> "Not enough workouts to chart yet."
    }

    /** The caption for a selected workout: "Mar 3, 2026 · 512", plus "New high" when it is ringed. [date] is formatted. */
    fun caption(point: Point, date: String): String =
        "$date · ${point.value}" + if (point.newHigh) " · New high" else ""

    /** What TalkBack reads for the chart: the series and range, then the selected workout's caption. */
    fun description(series: Series, range: ExerciseChartRules.Range, caption: String): String =
        "Strength Score over time, ${series.label}, ${range.label}. Selected: $caption"
}
