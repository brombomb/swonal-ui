package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.util.IsoTime
import java.util.TimeZone
import kotlin.math.roundToInt

// Week and month summaries (design §6). Same rules as HistoryQueries: the lifter's own live sets,
// totals from the sets (never workout_sessions.total_volume), PRs from the PR log (never
// personal_records), half-open ranges on the workout's start.

/** Everything one summary period shows. */
data class PeriodStats(
    val totals: HistoryTotals = HistoryTotals(),
    /** PR events (firsts excluded) set in the lifter's workouts of the period. */
    val prs: Int = 0,
    /** Sets per display muscle group, in [HistoryRules.MUSCLE_GROUP_ORDER], empty groups left out. */
    val setsPerGroup: Map<String, Int> = emptyMap()
) {
    val isEmpty: Boolean get() = totals.workouts == 0
}

/** The half-open ranges a summary covers and is compared with. */
data class SummaryWindow(
    val currentFromMs: Long,
    val currentUntilMs: Long,
    val previousFromMs: Long,
    val previousUntilMs: Long,
    /** True when the period isn't over yet, so only the same stretch of the previous one is compared. */
    val partial: Boolean
)

/** A period's numbers next to the previous period's (see [SummaryWindow]). */
data class PeriodSummary(
    val period: HistoryCalendar.Period,
    val window: SummaryWindow,
    val current: PeriodStats,
    val previous: PeriodStats
)

/** Pure summary rules, kept apart from SQL so they can be unit-tested. */
object SummaryRules {

    /**
     * The ranges to show and compare. A finished (or future) period is compared whole with the
     * previous one. An unfinished period — one holding [nowMs] — shows [start, now) and is compared
     * with the previous period up to the same point ([HistoryCalendar.samePointInPrevious]).
     */
    fun window(period: HistoryCalendar.Period, nowMs: Long, tz: TimeZone): SummaryWindow {
        val prev = HistoryCalendar.previous(period, tz)
        if (nowMs !in period) {
            return SummaryWindow(period.startMs, period.endMs, prev.startMs, prev.endMs, partial = false)
        }
        // Clamped: the same point can't fall outside the previous period (e.g. Mar 31 -> Feb 28 23:59 stays in Feb).
        val samePoint = HistoryCalendar.samePointInPrevious(period.kind, nowMs, tz).coerceIn(prev.startMs, prev.endMs)
        // Ends at now: a workout stamped later in this period (clock skew, a restore) isn't "so far" yet.
        return SummaryWindow(period.startMs, nowMs, prev.startMs, samePoint, partial = true)
    }

    /**
     * Whole-percent change from [previous] to [current], or null when the previous period had
     * nothing (shown as "—"). Rounded half away from zero.
     */
    fun percentChange(current: Double, previous: Double): Int? {
        if (previous <= 0.0) return null
        val pct = (current - previous) / previous * 100.0
        return if (pct < 0) -((-pct).roundToInt()) else pct.roundToInt()
    }

    fun percentChange(current: Int, previous: Int): Int? = percentChange(current.toDouble(), previous.toDouble())

    fun percentChange(current: Long, previous: Long): Int? = percentChange(current.toDouble(), previous.toDouble())

    /** "+12%", "−5%" (true minus), "0%", or "—" when there's nothing to compare with. */
    fun formatChange(pct: Int?): String = when {
        pct == null -> "—"
        pct > 0 -> "+$pct%"
        pct < 0 -> "−${-pct}%"
        else -> "0%"
    }
}

/**
 * The lifter's PR events (firsts excluded) set in their workouts started in [fromMs, untilMs).
 * Bucketed by the workout's start, like every other summary number, and limited to live sets that
 * still belong to the lifter (a set re-attributed by a sync pull before the PR log is rebuilt
 * doesn't count for its old lifter, so the PR count agrees with the set totals).
 */
suspend fun SwonalDatabase.historyPrCount(userId: String, fromMs: Long, untilMs: Long): Int =
    withDb { c -> historyPrCountUnlocked(c, userId, fromMs, untilMs) }

private fun historyPrCountUnlocked(c: SQLiteConnection, userId: String, fromMs: Long, untilMs: Long): Int {
    // An exercise switched to/from bodyweight is replayed first, like every other PR-log read.
    PrLog.replayMarkedUnlocked(c)
    return c.prepare(
        """
        SELECT COUNT(*)
        FROM pr_events pe
        JOIN set_logs sl ON sl.id = pe.set_log_id
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE pe.user_id = ? AND COALESCE(sl.user_id, ws.user_id) = ? AND pe.kind = '${PrLog.KIND_PR}'
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND $SUMMARY_STARTED_AT >= ? AND $SUMMARY_STARTED_AT < ?
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, userId)
        s.bindText(3, summaryIsoBound(fromMs))
        s.bindText(4, summaryIsoBound(untilMs))
        if (s.step()) s.getInt(0) else 0
    }
}

/**
 * Totals, PR count and sets per muscle group for the lifter's workouts started in [fromMs, untilMs),
 * read under one lock so a sync write can't land between them (Sets and the muscle groups agree).
 */
suspend fun SwonalDatabase.historyPeriodStats(userId: String, fromMs: Long, untilMs: Long): PeriodStats =
    if (untilMs <= fromMs) PeriodStats() else withDb { c -> historyPeriodStatsUnlocked(c, userId, fromMs, untilMs) }

private fun SwonalDatabase.historyPeriodStatsUnlocked(c: SQLiteConnection, userId: String, fromMs: Long, untilMs: Long): PeriodStats {
    if (untilMs <= fromMs) return PeriodStats()
    val totals = HistoryRules.totalsOf(historyWorkoutsUnlocked(c, userId, fromMs, untilMs))
    afterSummaryTotalsForTest?.invoke()
    return PeriodStats(
        totals = totals,
        prs = historyPrCountUnlocked(c, userId, fromMs, untilMs),
        setsPerGroup = historySetsPerMuscleGroupUnlocked(c, userId, fromMs, untilMs)
    )
}

/**
 * [period]'s summary for the lifter and the previous period's, compared per [SummaryRules.window].
 * Both periods are read under one lock, so the comparison is from one state of the database.
 */
suspend fun SwonalDatabase.historyPeriodSummary(
    userId: String,
    period: HistoryCalendar.Period,
    nowMs: Long,
    tz: TimeZone
): PeriodSummary {
    val w = SummaryRules.window(period, nowMs, tz)
    // Both windows empty (the period's very first instant): nothing to read, so don't wait for the lock.
    if (w.currentUntilMs <= w.currentFromMs && w.previousUntilMs <= w.previousFromMs) {
        return PeriodSummary(period, w, PeriodStats(), PeriodStats())
    }
    return withDb { c ->
        PeriodSummary(
            period = period,
            window = w,
            current = historyPeriodStatsUnlocked(c, userId, w.currentFromMs, w.currentUntilMs),
            previous = historyPeriodStatsUnlocked(c, userId, w.previousFromMs, w.previousUntilMs)
        )
    }
}

/**
 * The lifter's weekly streak as of [nowMs] using [weekStart] as given (the one the summary's periods
 * use, so the two always agree), counting only workouts started up to now like
 * [historyWeeklyStreak]: one stamped ahead by a skewed clock doesn't count early.
 */
suspend fun SwonalDatabase.historyWeeklyStreakFor(userId: String, nowMs: Long, tz: TimeZone, weekStart: Int): HistoryCalendar.Streak =
    HistoryCalendar.weeklyStreak(historyWorkoutDayKeys(userId, tz, nowMs), HistoryCalendar.dayKey(nowMs, tz), weekStart)

/**
 * ws.started_at in the exact format of [summaryIsoBound], as HistoryQueries compares it (kept
 * private there; not restructured here), so a timestamp stored without milliseconds or with an
 * offset (a JSON restore) lands in the same period as its workout's totals.
 */
private const val SUMMARY_STARTED_AT = "strftime('%Y-%m-%dT%H:%M:%fZ', ws.started_at)"

/** 9999-12-31T23:59:59.999Z, as in HistoryQueries (kept private there; not restructured here). */
private const val SUMMARY_MAX_ISO_MS = 253_402_300_799_999L

private fun summaryIsoBound(ms: Long): String = IsoTime.formatUtc(ms.coerceIn(0L, SUMMARY_MAX_ISO_MS))
