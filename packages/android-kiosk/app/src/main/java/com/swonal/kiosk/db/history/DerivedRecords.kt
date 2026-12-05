package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.PersonalRecord
import com.swonal.kiosk.model.Units

// Derived values for the kiosk's older readers (overload hint, partner start weight, main-screen PR
// badge, AI coach, post-workout summary), so an edited or deleted set stops counting locally.
// The stored personal_records and workout_sessions.total_volume are synced with MAX and can only go
// up, so they can't follow an edit or delete (docs/history-design.md, implementation rules).

/**
 * A workout's volume from its live sets, rounded like logging. A workout with no set rows at all
 * (e.g. pulled without its sets) keeps its stored total. Use with `ws` as the workout alias.
 */
internal const val LIVE_SESSION_VOLUME_SQL = """
    CASE WHEN EXISTS (SELECT 1 FROM set_logs lv WHERE lv.session_id = ws.id)
         THEN ROUND(COALESCE((SELECT SUM(lv.volume_lb) FROM set_logs lv WHERE lv.session_id = ws.id AND lv.deleted_at_ms IS NULL), 0.0), 1)
         ELSE ws.total_volume END
"""

/**
 * The lifter's single-best records (heaviest weight, best estimated 1RM), from their live sets with
 * at least one rep, same rule as `personal_records` and with the same id when one is stored. The
 * stored record is used as is only where the lifter has never logged a counted set of the
 * exercise on this kiosk, deleted or not (seeded demo records, records pulled without sets).
 * Newest first, like [SwonalDatabase.listPrs]. [exerciseId] limits it to one exercise.
 */
internal fun SwonalDatabase.derivedPrsUnlocked(c: SQLiteConnection, userId: String, exerciseId: String? = null): List<PersonalRecord> {
    val exFilter = if (exerciseId != null) " AND sl.exercise_id = ?" else ""

    class Acc(var maxWeight: Double, var max1Rm: Double, var updatedAt: String)
    val derived = LinkedHashMap<String, Acc>()
    c.prepare(
        """
        SELECT sl.exercise_id, sl.weight_lb, sl.reps_completed, sl.timestamp
        FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
        WHERE COALESCE(sl.user_id, ws.user_id) = ? AND sl.reps_completed >= 1
          AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL$exFilter
        ORDER BY sl.timestamp, sl.id
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        if (exerciseId != null) s.bindText(2, exerciseId)
        while (s.step()) {
            val weight = s.getDouble(1)
            val oneRm = Units.estimateEpley1Rm(weight, s.getInt(2))
            val acc = derived[s.getText(0)]
            if (acc == null) {
                derived[s.getText(0)] = Acc(weight, oneRm, s.getText(3))
            } else if (weight > acc.maxWeight || oneRm > acc.max1Rm) {
                acc.maxWeight = maxOf(acc.maxWeight, weight)
                acc.max1Rm = maxOf(acc.max1Rm, oneRm)
                acc.updatedAt = s.getText(3)
            }
        }
    }

    val out = ArrayList<PersonalRecord>()
    val storedIds = HashMap<String, String>()
    c.prepare(
        """
        SELECT pr.id, pr.exercise_id, pr.one_rep_max_est, pr.max_weight_lb, pr.updated_at,
               EXISTS (SELECT 1 FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                       WHERE sl.exercise_id = pr.exercise_id AND COALESCE(sl.user_id, ws.user_id) = pr.user_id
                         AND sl.reps_completed >= 1)
        FROM personal_records pr
        WHERE pr.user_id = ?${if (exerciseId != null) " AND pr.exercise_id = ?" else ""}
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        if (exerciseId != null) s.bindText(2, exerciseId)
        while (s.step()) {
            val exId = s.getText(1)
            storedIds[exId] = s.getText(0)
            if (s.getInt(5) == 0 && exId !in derived) {
                out += PersonalRecord(
                    id = s.getText(0), userId = userId, exerciseId = exId,
                    oneRepMaxEst = s.getDouble(2), maxWeightLb = s.getDouble(3), updatedAt = s.getText(4)
                )
            }
        }
    }
    for ((exId, acc) in derived) {
        out += PersonalRecord(
            id = storedIds[exId] ?: "$userId:$exId", userId = userId, exerciseId = exId,
            oneRepMaxEst = acc.max1Rm, maxWeightLb = acc.maxWeight, updatedAt = acc.updatedAt
        )
    }

    val exercises = exercisesByIdUnlocked(c, out.map { it.exerciseId })
    return out.map { it.copy(exercise = exercises[it.exerciseId]) }.sortedByDescending { it.updatedAt }
}

private fun SwonalDatabase.exercisesByIdUnlocked(c: SQLiteConnection, ids: List<String>): Map<String, Exercise> {
    if (ids.isEmpty()) return emptyMap()
    val out = HashMap<String, Exercise>()
    ids.distinct().chunked(500).forEach { chunk ->
        c.prepare(
            "SELECT ${SwonalDatabase.EXERCISE_COLUMNS} FROM exercises WHERE id IN (${chunk.joinToString(",") { "?" }})"
        ).useStmt { s ->
            chunk.forEachIndexed { i, id -> s.bindText(i + 1, id) }
            while (s.step()) {
                val ex = readExerciseFromRow(s)
                out[ex.id] = ex
            }
        }
    }
    return out
}
