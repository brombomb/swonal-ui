package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt

/** One set from the last workout, as logged: base weight (0 = bodyweight) and completed reps. */
data class LastTimeSet(val weightLb: Double, val reps: Int)

/**
 * The "Last time" line's data (design §10): a lifter's sets of one exercise from the last workout
 * that included it, and their record on it.
 *
 * [prWeightLb] is the heaviest weight in the lifter's live sets (null for bodyweight);
 * [prReps] is the most reps in one bodyweight set, filled only when every set in [sets] is
 * bodyweight.
 */
data class LastTime(
    val sessionId: String,
    /** The workout's start (`workout_sessions.started_at`, UTC ISO): a workout counts on the day it started. */
    val startedAt: String,
    val sets: List<LastTimeSet>,
    val prWeightLb: Double?,
    val prReps: Int?
) {
    val bodyweight: Boolean get() = sets.all { it.weightLb <= 0.0 }
}

/**
 * Reads for the in-workout "Last time" line. Each call is a few indexed lookups:
 * `idx_setlogs_user_ex_time` (lifter, exercise, time) finds the last workout, `idx_setlogs_session`
 * lists its sets, and the record is a MAX over the same (lifter, exercise) range.
 *
 * A set's lifter is `COALESCE(sl.user_id, ws.user_id)`: in partner mode each set carries its own
 * lifter, and a row with no lifter belongs to its workout's owner. Each lookup is split into the
 * `sl.user_id = ?` branch and the `sl.user_id IS NULL` branch so both can use the index (a
 * COALESCE in the WHERE would not).
 */
object LastTimeQueries {

    /**
     * [userId]'s sets of [exerciseId] from their last workout that included it, skipping
     * [excludeSessionId] (the workout in progress) and prepared starts. Sets with no completed
     * reps are left out. Null when there is no earlier workout with this exercise.
     */
    suspend fun lastTime(
        db: SwonalDatabase,
        userId: String,
        exerciseId: String,
        excludeSessionId: String?
    ): LastTime? = db.withDb { c -> lastTimeUnlocked(c, userId, exerciseId, excludeSessionId) }

    internal fun lastTimeUnlocked(
        c: SQLiteConnection,
        userId: String,
        exerciseId: String,
        excludeSessionId: String?
    ): LastTime? {
        val live = liveFilter(c)
        val last = c.prepare(lastWorkoutSql(live)).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            s.bindText(3, excludeSessionId ?: "")
            if (s.step()) s.getText(0) to s.getText(1) else null
        } ?: return null

        val sets = c.prepare(
            """
            SELECT sl.weight_lb, sl.reps_completed
            FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
            WHERE sl.session_id = ? AND sl.exercise_id = ? AND COALESCE(sl.user_id, ws.user_id) = ?
              AND sl.reps_completed >= 1$live
            ORDER BY sl.timestamp, sl.set_number, sl.rowid
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, last.first)
            s.bindText(2, exerciseId)
            s.bindText(3, userId)
            val out = mutableListOf<LastTimeSet>()
            while (s.step()) out += LastTimeSet(s.getDouble(0), s.getInt(1))
            out
        }
        if (sets.isEmpty()) return null

        // TODO(history PR 4, brombomb/swonal-ui#135): read the record from the PR log once it
        // merges. Until then it is the best of the lifter's own live sets: the heaviest weight, or
        // for bodyweight the most reps in one set. Not `personal_records`, which sync merges with
        // MAX and so can't drop a deleted set (design: History never reads it).
        val bodyweight = sets.all { it.weightLb <= 0.0 }
        val best = bestOfLiveSets(c, userId, exerciseId, live, bodyweight)
        val prWeight = if (bodyweight) null else best?.takeIf { it > 0.0 }
        val prReps = if (bodyweight) best?.toInt()?.takeIf { it >= 1 } else null
        return LastTime(last.first, last.second, sets, prWeight, prReps)
    }

    /**
     * The newest live set of the exercise by the lifter (?1 lifter, ?2 exercise, ?3 session to
     * skip): one branch per index-friendly lifter test, newest of the two.
     */
    internal fun lastWorkoutSql(live: String): String =
        """
            SELECT session_id, started_at, ts FROM (
                SELECT sl.session_id AS session_id, ws.started_at AS started_at, sl.timestamp AS ts
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id = ?1 AND sl.exercise_id = ?2 AND sl.session_id <> ?3
                  AND ws.prepared = 0 AND sl.reps_completed >= 1$live
                ORDER BY sl.timestamp DESC LIMIT 1
            )
            UNION ALL
            SELECT session_id, started_at, ts FROM (
                SELECT sl.session_id AS session_id, ws.started_at AS started_at, sl.timestamp AS ts
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id IS NULL AND ws.user_id = ?1 AND sl.exercise_id = ?2 AND sl.session_id <> ?3
                  AND ws.prepared = 0 AND sl.reps_completed >= 1$live
                ORDER BY sl.timestamp DESC LIMIT 1
            )
            ORDER BY ts DESC LIMIT 1
        """.trimIndent()

    /**
     * The lifter's best on [exerciseId] over all their live sets with reps (the workout in
     * progress included): the heaviest weight, or with [bodyweight] the most reps in one 0 lb set.
     */
    private fun bestOfLiveSets(c: SQLiteConnection, userId: String, exerciseId: String, live: String, bodyweight: Boolean): Double? {
        val value = if (bodyweight) "sl.reps_completed" else "sl.weight_lb"
        val which = if (bodyweight) "sl.weight_lb <= 0" else "sl.weight_lb > 0"
        return c.prepare(
            """
            SELECT MAX(v) FROM (
                SELECT $value AS v
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id = ?1 AND sl.exercise_id = ?2 AND $which AND sl.reps_completed >= 1
                  AND ws.prepared = 0$live
                UNION ALL
                SELECT $value AS v
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id IS NULL AND ws.user_id = ?1 AND sl.exercise_id = ?2 AND $which
                  AND sl.reps_completed >= 1 AND ws.prepared = 0$live
            )
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, exerciseId)
            if (s.step() && !s.isNull(0)) s.getDouble(0) else null
        }
    }

    /**
     * Excludes deleted sets and workouts when the database has deletion marks. The history data
     * layer (brombomb/swonal-ui#136) adds `deleted_at_ms` to both tables; this branch's base does
     * not have it yet, so the filter applies only where the columns exist.
     */
    private fun liveFilter(c: SQLiteConnection): String {
        val sets = hasColumn(c, "set_logs", "deleted_at_ms")
        val sessions = hasColumn(c, "workout_sessions", "deleted_at_ms")
        return (if (sets) " AND sl.deleted_at_ms IS NULL" else "") +
            (if (sessions) " AND ws.deleted_at_ms IS NULL" else "")
    }

    private fun hasColumn(c: SQLiteConnection, table: String, column: String): Boolean =
        c.prepare("SELECT 1 FROM pragma_table_info(?) WHERE name = ?").useStmt { s ->
            s.bindText(1, table)
            s.bindText(2, column)
            s.step()
        }
}
