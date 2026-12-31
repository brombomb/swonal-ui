package com.swonal.kiosk.db.history

import com.swonal.kiosk.model.PerSide
import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Accessories

/** One set from the last workout, as logged: base weight (0 = bodyweight) and completed reps. */
data class LastTimeSet(
    val weightLb: Double,
    val reps: Int,
    /** Side 2's reps when the set was done as Side 1 ([reps]) and Side 2 at the same weight; else null. */
    val side2Reps: Int? = null
)

/**
 * The "Last time" line's data (design §10): a lifter's sets of one exercise from the last workout
 * that included it, and their record on it.
 *
 * [bodyweight] follows the exercise catalog's `BODYWEIGHT` attachment rule (matching `PrLog` and
 * the History screens). [prWeightLb] is the heaviest weight in the lifter's live sets (null for
 * bodyweight); [prReps] is the most reps in any counted set for a bodyweight exercise.
 */
data class LastTime(
    val sessionId: String,
    /** The workout's start (`workout_sessions.started_at`, canonical UTC ISO): a workout counts on the day it started. */
    val startedAt: String,
    val sets: List<LastTimeSet>,
    val prWeightLb: Double?,
    val prReps: Int?,
    val bodyweight: Boolean = sets.all { it.weightLb <= 0.0 }
)

/**
 * Reads for the in-workout "Last time" line. Each call is a few indexed lookups:
 * `idx_setlogs_user_ex_time` (lifter, exercise, time) narrows the last-workout search to the
 * lifter's sets of the exercise, `idx_setlogs_session` lists that workout's sets, and the record is
 * a MAX over the same (lifter, exercise) range.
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
            SELECT sl.weight_lb, sl.reps_completed, sl.side, sl.set_number, sl.block_index
            FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
            WHERE sl.session_id = ? AND sl.exercise_id = ? AND COALESCE(sl.user_id, ws.user_id) = ?$live
            ORDER BY COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', sl.timestamp), sl.timestamp), sl.set_number, sl.rowid
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, last.first)
            s.bindText(2, exerciseId)
            s.bindText(3, userId)
            val rows = mutableListOf<LastTimeSet>()
            val sides = mutableListOf<PerSide.SideRow>()
            while (s.step()) {
                val set = LastTimeSet(s.getDouble(0), s.getInt(1))
                val side = if (s.isNull(2)) null else s.getInt(2)
                rows += set
                sides += PerSide.SideRow(side, s.getInt(3), blockIndex = if (s.isNull(4)) null else s.getInt(4))
            }
            // Rows with no reps take part in the pairing, so no side pairs across sets, and then drop out
            val setOf = PerSide.setOfRows(sides)
            // Then by weight: two sides at different weights stay two entries, never re-paired with another set's
            rows.indices.groupBy { setOf[it] to rows[it].weightLb }.values.mapNotNull { set ->
                val lifted = set.sortedBy { sides[it].side }.map { rows[it] }.filter { it.reps >= 1 }
                lifted.firstOrNull()?.copy(side2Reps = lifted.getOrNull(1)?.reps)
            }
        }
        if (sets.isEmpty()) return null

        val bodyweight = isBodyweightExercise(c, exerciseId)
        val best = bestOfLiveSets(c, userId, exerciseId, live, bodyweight)
        val prWeight = if (bodyweight) null else best?.takeIf { it > 0.0 }
        val prReps = if (bodyweight) best?.toInt()?.takeIf { it >= 1 } else null
        return LastTime(last.first, last.second, sets, prWeight, prReps, bodyweight)
    }

    private fun isBodyweightExercise(c: SQLiteConnection, exerciseId: String): Boolean =
        c.prepare(
            "SELECT 1 FROM exercises WHERE id = ? AND UPPER(TRIM(COALESCE(accessory, ''), char(32, 9, 10, 13))) = '${Accessories.BODYWEIGHT}'"
        ).useStmt { s ->
            s.bindText(1, exerciseId)
            s.step()
        }

    /**
     * The latest-started workout with a live set of the exercise by the lifter (?1 lifter,
     * ?2 exercise, ?3 session to skip), and its start in canonical UTC: one branch per
     * index-friendly lifter test, latest of the two. The workout's start decides, not its newest
     * set's time, so a set logged into an older workout later never makes it "last time" (the line
     * is dated by the start). Starts are normalized to canonical UTC so stored offset and UTC
     * timestamps compare as times; the sort is over the lifter's sets of this one exercise, which
     * the index finds.
     */
    internal fun lastWorkoutSql(live: String): String =
        """
            SELECT session_id, started_at FROM (
                SELECT sl.session_id AS session_id,
                       COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', ws.started_at), ws.started_at) AS started_at
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id = ?1 AND sl.exercise_id = ?2 AND sl.session_id <> ?3
                  AND ws.prepared = 0 AND sl.reps_completed >= 1$live
                ORDER BY started_at DESC LIMIT 1
            )
            UNION ALL
            SELECT session_id, started_at FROM (
                SELECT sl.session_id AS session_id,
                       COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', ws.started_at), ws.started_at) AS started_at
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id IS NULL AND ws.user_id = ?1 AND sl.exercise_id = ?2 AND sl.session_id <> ?3
                  AND ws.prepared = 0 AND sl.reps_completed >= 1$live
                ORDER BY started_at DESC LIMIT 1
            )
            ORDER BY started_at DESC LIMIT 1
        """.trimIndent()

    /**
     * The lifter's best on [exerciseId] over all their live sets with reps (the workout in
     * progress included): the heaviest weight, or with [bodyweight] the most reps in any counted set
     * (including loaded sets, matching `PrRule` and the exercise-history header).
     */
    private fun bestOfLiveSets(c: SQLiteConnection, userId: String, exerciseId: String, live: String, bodyweight: Boolean): Double? {
        val value = if (bodyweight) "sl.reps_completed" else "sl.weight_lb"
        val which = if (bodyweight) "" else " AND sl.weight_lb > 0"
        return c.prepare(
            """
            SELECT MAX(v) FROM (
                SELECT $value AS v
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id = ?1 AND sl.exercise_id = ?2$which AND sl.reps_completed >= 1
                  AND ws.prepared = 0$live
                UNION ALL
                SELECT $value AS v
                FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                WHERE sl.user_id IS NULL AND ws.user_id = ?1 AND sl.exercise_id = ?2$which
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
