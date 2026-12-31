package com.swonal.kiosk.db.history

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.util.IsoTime
import java.util.Calendar
import java.util.TimeZone

// Exercise progress chart (docs/history-design.md §8). Same rules as ExerciseHistoryQueries.kt: a set belongs to
// COALESCE(sl.user_id, ws.user_id); deleted sets/workouts never count; nothing reads workout_sessions.total_volume
// or personal_records. PR marks come from the PR log (pr_events), skipping events whose set or workout is deleted.

/**
 * ws.started_at in one exact format, as ExerciseHistoryQueries.kt reads it: a timestamp stored with an
 * offset or without milliseconds (a JSON restore) still parses and sorts by time; NULL (left out, like
 * the workout list does) when unparseable.
 */
private const val CHART_STARTED_AT = "strftime('%Y-%m-%dT%H:%M:%fZ', ws.started_at)"

/**
 * One workout on the chart: the lifter's best set of the exercise in it, and the exercise's volume.
 * Weights and volume are base values in lb.
 */
data class ExerciseChartPoint(
    val sessionId: String,
    val startMs: Long,
    /** The best set by [ExerciseHistoryRules.bestSet] (heaviest, more reps break a tie; bodyweight: most reps). */
    val best: PrRule.Best,
    val bestMode: String,
    /** The highest Epley estimate of any set in the workout with a full-weight rep (not only the best set's). */
    val estimated1RmLb: Double,
    /** The set that gave [estimated1RmLb], and its mode. */
    val estimated1RmSet: PrRule.Best,
    val estimated1RmMode: String,
    /** Most full-weight reps in one set: what a bodyweight exercise charts. */
    val maxReps: Int,
    /** Sum of the stored `volume_lb` of the workout's live sets of the exercise with at least one rep, full-weight or lighter. */
    val volumeLb: Double,
    /** How many sets [volumeLb] adds up: the workout's live sets of the exercise with at least one rep, full-weight or lighter. */
    val setCount: Int,
    /** True when the PR log has a PR (not a "first") from this workout. */
    val hadPr: Boolean
)

/** Pure rules for the chart, kept apart from SQL so they can be unit-tested. */
object ExerciseChartRules {
    enum class Range(val label: String) { THREE_MONTHS("3 months"), ONE_YEAR("1 year"), ALL("All") }

    enum class Metric { BEST_WEIGHT, ESTIMATED_1RM, REPS, VOLUME }

    /**
     * One live set of the exercise, tagged with its workout, with its stored volume in lb and its lighter reps
     * ([LIGHTER_REPS_SQL]). [points] skips sets with no rep, full-weight or lighter.
     */
    data class SetInWorkout(
        val sessionId: String,
        val startMs: Long,
        val set: ExerciseHistoryRules.SetRow,
        val volumeLb: Double,
        val lighterReps: Int = 0,
        /** Side 1 or 2 of a one-side move's set, else null: both sides count as one set. */
        val side: Int? = null
    )

    /**
     * One point per workout, oldest first (ties by session id, so the order is stable). The best set
     * follows [ExerciseHistoryRules.bestSet]: most reps first for a [bodyweight] exercise. Volume and
     * set count cover every set with a rep, whatever its mode, lighter reps included; the best set, the estimated
     * 1RM and the most reps read full-weight reps only, so a workout with no full-weight rep has no point.
     */
    fun points(sets: List<SetInWorkout>, prSessions: Set<String>, bodyweight: Boolean): List<ExerciseChartPoint> =
        sets.filter { it.set.reps >= 1 || it.lighterReps > 0 }
            .groupBy { it.sessionId }
            .mapNotNull { (sessionId, rows) ->
                val full = rows.map { it.set }.filter { it.reps >= 1 }
                val best = ExerciseHistoryRules.bestSet(full, bodyweight) ?: return@mapNotNull null
                // Ties go to the heavier set, then more reps, so the caption names a stable set.
                val top = full.maxWithOrNull(
                    compareBy<ExerciseHistoryRules.SetRow> { Units.estimateEpley1Rm(it.weightLb, it.reps) }
                        .thenBy { it.weightLb }.thenBy { it.reps }
                ) ?: best
                ExerciseChartPoint(
                    sessionId = sessionId,
                    startMs = rows.first().startMs,
                    best = PrRule.Best(best.weightLb, best.reps),
                    bestMode = best.mode,
                    estimated1RmLb = Units.estimateEpley1Rm(top.weightLb, top.reps),
                    estimated1RmSet = PrRule.Best(top.weightLb, top.reps),
                    estimated1RmMode = top.mode,
                    maxReps = full.maxOf { it.reps },
                    volumeLb = rows.sumOf { it.volumeLb },
                    setCount = PerSide.setCount(rows.map { it.side }),
                    hadPr = sessionId in prSessions
                )
            }
            .sortedWith(compareBy<ExerciseChartPoint> { it.startMs }.thenBy { it.sessionId })

    /** Where [range] starts, in the kiosk's time zone: the same moment 3 months / 1 year before [nowMs]; null for All. */
    fun rangeStartMs(range: Range, nowMs: Long, tz: TimeZone): Long? {
        if (range == Range.ALL) return null
        val cal = Calendar.getInstance(tz)
        cal.timeInMillis = nowMs
        if (range == Range.THREE_MONTHS) cal.add(Calendar.MONTH, -3) else cal.add(Calendar.YEAR, -1)
        return cal.timeInMillis
    }

    fun inRange(points: List<ExerciseChartPoint>, range: Range, nowMs: Long, tz: TimeZone): List<ExerciseChartPoint> {
        val start = rangeStartMs(range, nowMs, tz) ?: return points
        return points.filter { it.startMs >= start }
    }

    /** The shortest range with any workout in it, so the chart never opens empty when there is history. */
    fun defaultRange(points: List<ExerciseChartPoint>, nowMs: Long, tz: TimeZone): Range =
        Range.values().firstOrNull { inRange(points, it, nowMs, tz).isNotEmpty() } ?: Range.THREE_MONTHS

    /** The charted value: lb for the weight metrics and [Metric.VOLUME], reps for [Metric.REPS]. */
    fun value(point: ExerciseChartPoint, metric: Metric): Double = when (metric) {
        Metric.BEST_WEIGHT -> point.best.weightLb
        Metric.ESTIMATED_1RM -> point.estimated1RmLb
        Metric.REPS -> point.maxReps.toDouble()
        Metric.VOLUME -> point.volumeLb
    }
}

/** Every workout in which the lifter did [exerciseId] with at least one full-weight rep, oldest first, as chart points. */
suspend fun SwonalDatabase.exerciseChartPoints(userId: String, exerciseId: String): List<ExerciseChartPoint> = withDb { c ->
    // Exercises marked stale (e.g. their accessory changed to or from BODYWEIGHT) are replayed first, so
    // the PR marks below follow the current rule. A no-op when nothing is marked.
    PrLog.replayMarkedUnlocked(c)
    val sets = ArrayList<ExerciseChartRules.SetInWorkout>()
    // Within a workout, oldest set first (by instant, then id, as the PR log replays them), so a full
    // tie keeps the earlier set's mode.
    c.prepare(
        """
        SELECT ws.id, $CHART_STARTED_AT, sl.weight_lb, sl.reps_completed, sl.mode, COALESCE(sl.volume_lb, 0.0),
               $LIGHTER_REPS_SQL, sl.side
        FROM set_logs sl
        JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE COALESCE(sl.user_id, ws.user_id) = ?
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
          AND sl.exercise_id = ? AND (sl.reps_completed >= 1 OR $LIGHTER_REPS_SQL > 0)
          AND $CHART_STARTED_AT IS NOT NULL
        ORDER BY $CHART_STARTED_AT ASC, ws.id ASC,
                 COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', sl.timestamp), sl.timestamp) ASC, sl.id ASC
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        // started_at is parsed once per workout, not once per set.
        var lastStartedAt: String? = null
        var lastStartMs = 0L
        while (s.step()) {
            val startedAt = s.getText(1)
            if (startedAt != lastStartedAt) {
                lastStartedAt = startedAt
                lastStartMs = IsoTime.parseUtcMs(startedAt)
            }
            sets += ExerciseChartRules.SetInWorkout(
                sessionId = s.getText(0),
                startMs = lastStartMs,
                set = ExerciseHistoryRules.SetRow(s.getDouble(2), s.getInt(3), s.getText(4)),
                volumeLb = s.getDouble(5),
                lighterReps = s.getInt(6),
                side = getNullableInt(s, 7)
            )
        }
    }

    val prSessions = HashSet<String>()
    c.prepare(
        """
        SELECT DISTINCT ps.session_id
        FROM pr_events pe
        JOIN set_logs ps ON ps.id = pe.set_log_id
        JOIN workout_sessions ws ON ws.id = ps.session_id
        WHERE pe.user_id = ? AND pe.exercise_id = ? AND pe.kind = '${PrLog.KIND_PR}'
          AND ps.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        while (s.step()) prSessions += s.getText(0)
    }

    // Bodyweight is the catalog accessory, the same rule as the PR log and the exercise page header.
    ExerciseChartRules.points(sets, prSessions, PrLog.isBodyweightUnlocked(c, exerciseId))
}
