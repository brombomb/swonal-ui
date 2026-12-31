package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.history.HistoryCalendar
import com.swonal.kiosk.history.MuscleReadiness
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.util.IsoTime
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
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
    val setsPerGroup: Map<String, Int> = emptyMap(),
    /**
     * Weighted sets per muscle ([SummaryRules.muscleLoad]), heaviest first: the detailed muscles of a
     * catalog exercise's muscle profile, or an exercise's own muscle tags when it has no profile.
     * Read for the period shown only; the previous period's stats leave it empty.
     */
    val muscleLoad: Map<String, Double> = emptyMap()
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

    /** One set's weight for each primary muscle it works, as in [MuscleReadiness.estimate]. */
    const val PRIMARY_WEIGHT = 1.0

    /** One set's weight for each secondary muscle it works, as in [MuscleReadiness.estimate]. */
    const val SECONDARY_WEIGHT = 0.5

    /** [sets] live sets of one exercise, with the exercise's catalog key and saved muscle tags. */
    data class ExerciseSets(val catalogKey: String?, val muscleGroup: String?, val muscleGroupsJson: String?, val sets: Int)

    /**
     * Weighted sets per muscle, heaviest first (ties by name), picked the way [muscleReadiness] picks
     * them: an exercise whose catalog key has a profile in [profiles] counts [PRIMARY_WEIGHT] per
     * set for each primary muscle and [SECONDARY_WEIGHT] for each secondary one; any other exercise
     * counts its saved muscle tags ([ExerciseFields.effectiveMuscleGroups]), the first as primary.
     */
    fun muscleLoad(rows: List<ExerciseSets>, profiles: Map<String, MuscleReadiness.MuscleProfile>): Map<String, Double> {
        val load = HashMap<String, Double>()
        for (row in rows) {
            val profile = row.catalogKey?.let(profiles::get)
            val muscles = profile?.let { it.primary + it.secondary } ?: ExerciseFields.effectiveMuscleGroups(
                ExerciseFields.decodeMuscleGroups(row.muscleGroupsJson),
                row.muscleGroup.orEmpty()
            )
            val primaryCount = profile?.primary?.size ?: 1
            ExerciseFields.cleanMuscleGroups(muscles).forEachIndexed { index, muscle ->
                val weight = if (index < primaryCount) PRIMARY_WEIGHT else SECONDARY_WEIGHT
                load[muscle] = (load[muscle] ?: 0.0) + weight * row.sets
            }
        }
        return load.entries
            .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
            .associate { it.key to it.value }
    }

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
 * Totals, PR count, sets per muscle group and muscle load for the lifter's workouts started in
 * [fromMs, untilMs), read under one lock so a sync write can't land between them (Sets, the muscle
 * groups and the muscle load agree). The muscle profiles load first, outside the lock.
 */
suspend fun SwonalDatabase.historyPeriodStats(userId: String, fromMs: Long, untilMs: Long): PeriodStats {
    if (untilMs <= fromMs) return PeriodStats()
    val profiles = summaryMuscleProfiles()
    return withDb { c -> historyPeriodStatsUnlocked(c, userId, fromMs, untilMs, profiles) }
}

/** [historyPeriodStats] under a lock the caller holds; null [profiles] leaves the muscle load out. */
private fun SwonalDatabase.historyPeriodStatsUnlocked(
    c: SQLiteConnection,
    userId: String,
    fromMs: Long,
    untilMs: Long,
    profiles: Map<String, MuscleReadiness.MuscleProfile>?
): PeriodStats {
    if (untilMs <= fromMs) return PeriodStats()
    val totals = HistoryRules.totalsOf(historyWorkoutsUnlocked(c, userId, fromMs, untilMs))
    afterSummaryTotalsForTest?.invoke()
    return PeriodStats(
        totals = totals,
        prs = historyPrCountUnlocked(c, userId, fromMs, untilMs),
        setsPerGroup = historySetsPerMuscleGroupUnlocked(c, userId, fromMs, untilMs),
        muscleLoad = profiles?.let { SummaryRules.muscleLoad(historySetsPerExerciseUnlocked(c, userId, fromMs, untilMs), it) }.orEmpty()
    )
}

/**
 * The catalog's muscle profiles for the body map, loaded outside the database lock. A catalog that
 * can't be read leaves the map to the exercises' own muscle tags instead of failing the whole summary.
 */
private suspend fun SwonalDatabase.summaryMuscleProfiles(): Map<String, MuscleReadiness.MuscleProfile> =
    try {
        loadReadinessProfiles()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        emptyMap()
    }

/**
 * The lifter's live sets per exercise in their workouts started in [fromMs, untilMs): the same sets
 * the muscle-group bars count, with what [SummaryRules.muscleLoad] needs to place them.
 */
private fun SwonalDatabase.historySetsPerExerciseUnlocked(
    c: SQLiteConnection,
    userId: String,
    fromMs: Long,
    untilMs: Long
): List<SummaryRules.ExerciseSets> = c.prepare(
    """
    SELECT catalog_key, muscle_group, muscle_groups, SUM(n_sets)
    FROM (
        SELECT sl.exercise_id AS exercise_id, ex.catalog_key AS catalog_key, ex.muscle_group AS muscle_group,
               ex.muscle_groups AS muscle_groups, ${PerSide.SET_COUNT_SQL} AS n_sets
        FROM set_logs sl
        JOIN workout_sessions ws ON ws.id = sl.session_id
        LEFT JOIN exercises ex ON ex.id = sl.exercise_id
        WHERE COALESCE(sl.user_id, ws.user_id) = ?1
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND $SUMMARY_STARTED_AT >= ?2 AND $SUMMARY_STARTED_AT < ?3
        GROUP BY sl.session_id, sl.exercise_id
    )
    GROUP BY exercise_id
    """.trimIndent()
).useStmt { s ->
    s.bindText(1, userId)
    s.bindText(2, summaryIsoBound(fromMs))
    s.bindText(3, summaryIsoBound(untilMs))
    buildList {
        while (s.step()) {
            add(SummaryRules.ExerciseSets(getNullableText(s, 0), getNullableText(s, 1), getNullableText(s, 2), s.getInt(3)))
        }
    }
}

/**
 * [period]'s summary for the lifter and the previous period's, compared per [SummaryRules.window].
 * Both periods are read under one lock, so the comparison is from one state of the database. The
 * muscle load is read for [period] only, with the muscle profiles loaded before the lock.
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
    val profiles = summaryMuscleProfiles()
    return withDb { c ->
        PeriodSummary(
            period = period,
            window = w,
            current = historyPeriodStatsUnlocked(c, userId, w.currentFromMs, w.currentUntilMs, profiles),
            previous = historyPeriodStatsUnlocked(c, userId, w.previousFromMs, w.previousUntilMs, profiles = null)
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
