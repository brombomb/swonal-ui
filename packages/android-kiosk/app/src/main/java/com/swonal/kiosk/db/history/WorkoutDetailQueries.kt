package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.PerSide
import com.swonal.kiosk.util.IsoTime
import java.util.Locale

// Workout detail queries (docs/history-design.md §7). Same rules as HistoryQueries.kt: a set
// belongs to COALESCE(sl.user_id, ws.user_id), deleted sets/workouts never count, totals come
// from the sets (never workout_sessions.total_volume or personal_records), PRs from the PR log.

/** A best set: the weight is the base weight the lifter set, whatever the mode. */
data class BestSet(val setId: String, val weightLb: Double, val reps: Int)

/** How today's best set compares with the last one. */
enum class Trend { UP, SAME, DOWN }

/** Today's best set of one exercise against the best set of the last time it was done. */
data class ExerciseComparison(val last: BestSet, val lastSessionId: String, val lastStartMs: Long, val trend: Trend)

/** One exercise card: the lifter's sets in the order logged. */
data class WorkoutDetailExercise(
    val exerciseId: String,
    /** Null only if the exercise row is gone. */
    val name: String?,
    val bodyweight: Boolean,
    val sets: List<HistorySet>,
    /** Highlighted set, or null if no set had a full-weight rep. */
    val best: BestSet?,
    /** Sets that set a new PR (PR log, kind `pr`). */
    val prSetIds: Set<String>,
    /** True when the PR log records this workout as the lifter's first time doing the exercise. */
    val firstTime: Boolean,
    /** Null when there is nothing to compare with. */
    val comparison: ExerciseComparison?
)

/** Everything the workout detail screen shows for one lifter. */
data class WorkoutDetail(
    /** Header numbers: the lifter's own sets only; the duration uses the whole workout's clock. */
    val summary: WorkoutSummary,
    val templateId: String?,
    /** Other lifters with sets in this workout (partner / work-in mode), by name. */
    val partnerNames: List<String>,
    val prCount: Int,
    val exercises: List<WorkoutDetailExercise>
) {
    val isFreeLift: Boolean get() = templateId == null
}

/** Pure workout-detail rules, kept apart from SQL so they can be unit-tested. */
object WorkoutDetailRules {
    private const val WEIGHT_EPSILON = 1e-6

    /**
     * Bodyweight exercises compare and display reps only. Bodyweight is the exercise's accessory,
     * as the PR log decides it, whatever weight the sets carry: a weighted move logged at 0 lb is
     * still weighted, so its comparison shows the load going down.
     */
    fun isBodyweight(accessory: String?): Boolean =
        accessory?.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
            .equals(Accessories.BODYWEIGHT, ignoreCase = true)

    /**
     * Compares two sets by the best-set rule (design §3): heaviest weight, more reps breaks a tie;
     * bodyweight compares reps only, as the PR rule does, so the best set and the PR badge agree.
     * Positive when [a] is the better set.
     */
    fun compare(aWeight: Double, aReps: Int, bWeight: Double, bReps: Int, bodyweight: Boolean): Int {
        val weight = when {
            kotlin.math.abs(aWeight - bWeight) <= WEIGHT_EPSILON -> 0
            aWeight > bWeight -> 1
            else -> -1
        }
        val reps = aReps.compareTo(bReps)
        return if (bodyweight) reps else (if (weight != 0) weight else reps)
    }

    /** The best set among [sets] (sets without a full-weight rep never count); the earliest wins a full tie. */
    fun bestSet(sets: List<HistorySet>, bodyweight: Boolean): BestSet? {
        var best: HistorySet? = null
        for (s in sets) {
            if (s.reps < 1) continue
            val b = best
            if (b == null || compare(s.weightLb, s.reps, b.weightLb, b.reps, bodyweight) > 0) best = s
        }
        return best?.let { BestSet(it.id, it.weightLb, it.reps) }
    }

    fun trend(today: BestSet, last: BestSet, bodyweight: Boolean): Trend =
        when (compare(today.weightLb, today.reps, last.weightLb, last.reps, bodyweight).coerceIn(-1, 1)) {
            1 -> Trend.UP
            0 -> Trend.SAME
            else -> Trend.DOWN
        }

    /** Null for Standard; known and combined modes get their display name; unknown modes show their raw name. */
    fun modeTag(mode: String?): String? {
        val raw = mode?.trim().orEmpty()
        return when (raw.lowercase(Locale.US)) {
            "", "standard" -> null
            "eccentric" -> "Eccentric"
            "chains" -> "Chains"
            "spotter" -> "Spotter"
            "burnout" -> "Burnout"
            "smart_flex" -> "Smart Flex"
            else -> if (ModeCombos.isComposite(raw)) ModeCombos.label(raw) else raw
        }
    }

    /** Groups sets into exercises in the order first done (a superset's exercises keep their first appearance). */
    fun groupByExercise(sets: List<HistorySet>): List<List<HistorySet>> =
        sets.groupByTo(LinkedHashMap()) { it.exerciseId }.values.toList()
}

/**
 * [column] (a stored ISO timestamp) in one exact UTC format, as HistoryQueries.kt does, so text
 * comparison and ORDER BY follow time order even for one stored without milliseconds or with an
 * offset (a JSON restore). NULL if unparseable.
 */
private fun utcIso(column: String) = "strftime('%Y-%m-%dT%H:%M:%fZ', $column)"

/**
 * The lifter's live sets, as HistoryQueries.kt's OWN_SETS: a set belongs to COALESCE(sl.user_id, ws.user_id).
 * Spelled as an OR so SQLite can use idx_setlogs_user_ex_time; bind the lifter with [bindLifter].
 */
private const val LIFTER_SETS = """
    FROM set_logs sl
    JOIN workout_sessions ws ON ws.id = sl.session_id
    WHERE (sl.user_id = ? OR (sl.user_id IS NULL AND ws.user_id = ?))
      AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
"""

/** Binds the lifter to [LIFTER_SETS]'s two placeholders (1 and 2); the query's own parameters start at 3. */
private fun bindLifter(s: SQLiteStatement, userId: String) {
    s.bindText(1, userId)
    s.bindText(2, userId)
}

private class SessionRow(
    val routineName: String?,
    val templateId: String?,
    val startedAt: String,
    val completedAt: String?,
    val lastSetAt: String?
)

/**
 * The workout as [userId] sees it, or null if it is deleted or holds no live set of theirs
 * (History hides workouts without sets). Read under one lock, so a sync write or edit can't land
 * between the sets, the PR log and the comparisons.
 */
suspend fun SwonalDatabase.workoutDetail(sessionId: String, userId: String): WorkoutDetail? =
    withDb { c -> workoutDetailUnlocked(c, sessionId, userId) }

private fun SwonalDatabase.workoutDetailUnlocked(c: SQLiteConnection, sessionId: String, userId: String): WorkoutDetail? {
    val session = workoutSessionRowUnlocked(c, sessionId) ?: return null
    val sets = historyWorkoutSetsUnlocked(c, sessionId, userId)
    if (sets.isEmpty()) return null
    afterWorkoutDetailSetsForTest?.invoke()

    val startMs = IsoTime.parseUtcMs(session.startedAt)
    val finishMs = session.completedAt?.let { IsoTime.parseUtcMs(it, Long.MIN_VALUE) }?.takeIf { it != Long.MIN_VALUE }
    val times = HistoryRules.workoutTimes(startMs, finishMs, IsoTime.parseUtcMs(session.lastSetAt, startMs))
    val summary = WorkoutSummary(
        sessionId = sessionId,
        routineName = session.routineName,
        startMs = startMs,
        endMs = times.endMs,
        durationMs = times.durationMs,
        approximate = times.approximate,
        sets = PerSide.setCountPer(sets, { it.exerciseId }, { it.side }),
        reps = sets.sumOf { HistoryRules.totalReps(it.reps, it.assistedReps) },
        volumeLb = sets.sumOf { it.volumeLb },
        exerciseCount = sets.distinctBy { it.exerciseId }.size
    )

    // PR log rows are kept only for this lifter's live sets (the log isn't pruned on delete until PR 14a).
    val liveIds = sets.mapTo(HashSet()) { it.id }
    val events = prEventsForSessionUnlocked(c, sessionId).filter { it.userId == userId && it.setLogId in liveIds }
    val prSetIds = events.filter { it.kind == PrLog.KIND_PR }.mapTo(HashSet()) { it.setLogId }
    val firstExerciseIds = events.filter { it.isFirst }.mapTo(HashSet()) { it.exerciseId }

    val groups = WorkoutDetailRules.groupByExercise(sets)
    val bodyweightById = groups.associate { g -> g[0].exerciseId to WorkoutDetailRules.isBodyweight(g[0].accessory) }
    val lastBest: Map<String, Triple<BestSet, String, Long>> = if (session.templateId != null) {
        lastRoutineBestsUnlocked(c, session.templateId, sessionId, session.startedAt, userId, bodyweightById)
    } else {
        lastExerciseBestsUnlocked(c, groups.map { it[0].exerciseId }, sessionId, session.startedAt, userId, bodyweightById)
    }

    val exercises = groups.map { g ->
        val exerciseId = g[0].exerciseId
        val bodyweight = bodyweightById.getValue(exerciseId)
        val best = WorkoutDetailRules.bestSet(g, bodyweight)
        val comparison = lastBest[exerciseId]?.let { (last, lastSession, lastStart) ->
            best?.let { ExerciseComparison(last, lastSession, lastStart, WorkoutDetailRules.trend(it, last, bodyweight)) }
        }
        WorkoutDetailExercise(
            exerciseId = exerciseId,
            name = g[0].exerciseName,
            bodyweight = bodyweight,
            sets = g,
            best = best,
            prSetIds = g.mapNotNullTo(HashSet()) { s -> s.id.takeIf { it in prSetIds } },
            firstTime = exerciseId in firstExerciseIds,
            comparison = comparison
        )
    }
    return WorkoutDetail(
        summary = summary,
        templateId = session.templateId,
        partnerNames = workoutPartnerNamesUnlocked(c, sessionId, userId),
        prCount = exercises.sumOf { it.prSetIds.size },
        exercises = exercises
    )
}

private fun SwonalDatabase.workoutSessionRowUnlocked(c: SQLiteConnection, sessionId: String): SessionRow? {
    return c.prepare(
        """
        SELECT wt.name, ws.template_id, ${utcIso("ws.started_at")}, ${utcIso("ws.completed_at")},
               (SELECT MAX(${utcIso("a.timestamp")}) FROM set_logs a WHERE a.session_id = ws.id AND a.deleted_at_ms IS NULL)
        FROM workout_sessions ws
        LEFT JOIN workout_templates wt ON wt.id = ws.template_id
        WHERE ws.id = ? AND ws.deleted_at_ms IS NULL AND ${utcIso("ws.started_at")} IS NOT NULL
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, sessionId)
        if (s.step()) {
            SessionRow(
                routineName = getNullableText(s, 0),
                templateId = getNullableText(s, 1),
                startedAt = s.getText(2),
                completedAt = getNullableText(s, 3),
                lastSetAt = getNullableText(s, 4)
            )
        } else {
            null
        }
    }
}

/**
 * Names of the other lifters with live sets in the workout, in the order they first lifted.
 * A deleted profile isn't named, as the profile list hides it; its sets stay.
 */
private fun workoutPartnerNamesUnlocked(c: SQLiteConnection, sessionId: String, userId: String): List<String> {
    return c.prepare(
        """
        SELECT u.name
        FROM set_logs sl
        JOIN workout_sessions ws ON ws.id = sl.session_id
        JOIN users u ON u.id = COALESCE(sl.user_id, ws.user_id) AND u.deleted_at_ms IS NULL
        WHERE sl.session_id = ? AND COALESCE(sl.user_id, ws.user_id) <> ?
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
        GROUP BY u.id
        ORDER BY MIN(${utcIso("sl.timestamp")})
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, sessionId)
        s.bindText(2, userId)
        val out = ArrayList<String>()
        while (s.step()) out += s.getText(0)
        out
    }
}

/**
 * A routine compares with the last time the lifter did that routine (started before this one):
 * the best set of each exercise there. Exercises that weren't in it get no comparison.
 */
private fun SwonalDatabase.lastRoutineBestsUnlocked(
    c: SQLiteConnection,
    templateId: String,
    sessionId: String,
    startedAt: String,
    userId: String,
    bodyweightById: Map<String, Boolean>
): Map<String, Triple<BestSet, String, Long>> {
    val previous = c.prepare(
        """
        SELECT ws.id, ${utcIso("ws.started_at")}
        $LIFTER_SETS
          AND ws.template_id = ? AND ws.id <> ? AND ${utcIso("ws.started_at")} < ?
        ORDER BY ${utcIso("ws.started_at")} DESC, ws.id DESC
        LIMIT 1
        """.trimIndent()
    ).useStmt { s ->
        bindLifter(s, userId)
        s.bindText(3, templateId)
        s.bindText(4, sessionId)
        s.bindText(5, startedAt)
        if (s.step()) s.getText(0) to IsoTime.parseUtcMs(s.getText(1)) else null
    } ?: return emptyMap()
    val out = HashMap<String, Triple<BestSet, String, Long>>()
    for (g in WorkoutDetailRules.groupByExercise(historyWorkoutSetsUnlocked(c, previous.first, userId))) {
        val exerciseId = g[0].exerciseId
        val bodyweight = bodyweightById[exerciseId] ?: continue
        WorkoutDetailRules.bestSet(g, bodyweight)?.let { out[exerciseId] = Triple(it, previous.first, previous.second) }
    }
    return out
}

/**
 * A Free Lift compares each exercise with the last workout (any kind, started before this one)
 * in which the lifter did it with at least one rep: the best set of that exercise there.
 */
private fun lastExerciseBestsUnlocked(
    c: SQLiteConnection,
    exerciseIds: List<String>,
    sessionId: String,
    startedAt: String,
    userId: String,
    bodyweightById: Map<String, Boolean>
): Map<String, Triple<BestSet, String, Long>> {
    val out = HashMap<String, Triple<BestSet, String, Long>>()
    c.prepare(
        """
        SELECT ws.id, ${utcIso("ws.started_at")}
        $LIFTER_SETS
          AND sl.exercise_id = ? AND sl.reps_completed >= 1 AND ws.id <> ? AND ${utcIso("ws.started_at")} < ?
        ORDER BY ${utcIso("ws.started_at")} DESC, ws.id DESC
        LIMIT 1
        """.trimIndent()
    ).useStmt { last ->
        c.prepare(
            """
            SELECT sl.id, sl.weight_lb, sl.reps_completed
            $LIFTER_SETS
              AND sl.session_id = ? AND sl.exercise_id = ?
            ORDER BY ${utcIso("sl.timestamp")} ASC, sl.rowid ASC
            """.trimIndent()
        ).useStmt { sets ->
            for (exerciseId in exerciseIds) {
                last.reset()
                last.clearBindings()
                bindLifter(last, userId)
                last.bindText(3, exerciseId)
                last.bindText(4, sessionId)
                last.bindText(5, startedAt)
                if (!last.step()) continue
                val prevId = last.getText(0)
                val prevStartMs = IsoTime.parseUtcMs(last.getText(1))
                sets.reset()
                sets.clearBindings()
                bindLifter(sets, userId)
                sets.bindText(3, prevId)
                sets.bindText(4, exerciseId)
                val rows = ArrayList<HistorySet>()
                while (sets.step()) {
                    rows += HistorySet(
                        id = sets.getText(0), sessionId = prevId, exerciseId = exerciseId, exerciseName = null,
                        muscleGroup = null, accessory = null, setNumber = 0, mode = "", weightLb = sets.getDouble(1),
                        reps = sets.getInt(2), volumeLb = 0.0, timestampMs = 0L
                    )
                }
                val bodyweight = bodyweightById[exerciseId] ?: false
                WorkoutDetailRules.bestSet(rows, bodyweight)?.let { out[exerciseId] = Triple(it, prevId, prevStartMs) }
            }
        }
    }
    return out
}
