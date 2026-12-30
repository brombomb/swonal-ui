package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.PersonalRecord
import com.swonal.kiosk.util.IsoTime
import java.util.UUID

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
 * [recordedOnly] derives from the sets whose lifter is recorded (not inferred from the session's owner).
 */
internal fun SwonalDatabase.derivedPrsUnlocked(
    c: SQLiteConnection,
    userId: String,
    exerciseId: String? = null,
    recordedOnly: Boolean = false
): List<PersonalRecord> {
    val exFilter = (if (exerciseId != null) " AND sl.exercise_id = ?" else "") +
        (if (recordedOnly) " AND sl.user_id_inferred = 0" else "")

    // Aggregated in SQL per exercise (not row by row), so refreshing after every logged set stays
    // cheap: it walks idx_setlogs_user_ex_time and returns one row per exercise. A set's lifter is
    // always stored (PR 1 back-fills it; sync and logging fill it), so user_id can use the index.
    // Timestamps are rewritten to canonical UTC (as in HistoryQueries) so MIN follows time order even
    // for one a JSON restore stored with an offset or without milliseconds.
    class Acc(val maxWeight: Double, val max1Rm: Double, val updatedAt: String)
    val derived = LinkedHashMap<String, Acc>()
    c.prepare(
        """
        WITH r AS (
            SELECT sl.exercise_id AS ex, sl.weight_lb AS w,
                   COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', sl.timestamp), sl.timestamp) AS ts,
                   10.0 * CASE WHEN sl.reps_completed = 1 THEN sl.weight_lb
                               ELSE sl.weight_lb * (1.0 + sl.reps_completed / 30.0) END AS x
            FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
            WHERE sl.user_id = ? AND sl.reps_completed >= 1
              AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL$exFilter
        ),
        s AS (
            SELECT ex, w, ts,
                   CASE WHEN x - CAST(x AS INTEGER) = 0.5 THEN (CAST(x AS INTEGER) + CAST(x AS INTEGER) % 2) / 10.0
                        ELSE ROUND(x) / 10.0 END AS e
            FROM r
        ),
        m AS (SELECT ex, MAX(w) AS mw, MAX(e) AS me FROM s GROUP BY ex)
        SELECT m.ex, m.mw, m.me,
               MAX((SELECT MIN(ts) FROM s WHERE s.ex = m.ex AND s.w = m.mw),
                   (SELECT MIN(ts) FROM s WHERE s.ex = m.ex AND s.e = m.me))
        FROM m
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        if (exerciseId != null) s.bindText(2, exerciseId)
        while (s.step()) {
            // Each set's estimate is rounded to 0.1 lb in SQL as in Units.estimateEpley1Rm (ties to
            // even), so the record and the date it was first reached use the value the lifter sees.
            val max1Rm = s.getDouble(2)
            // When the record last rose: the later of first reaching its weight and its 1RM.
            derived[s.getText(0)] = Acc(s.getDouble(1), max1Rm, s.getText(3))
        }
    }

    val out = ArrayList<PersonalRecord>()
    val storedIds = HashMap<String, String>()
    // updated_at in the same canonical UTC as the derived dates, so the newest-first sort is time order.
    c.prepare(
        """
        SELECT pr.id, pr.exercise_id, pr.one_rep_max_est, pr.max_weight_lb,
               COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', pr.updated_at), pr.updated_at),
               EXISTS (SELECT 1 FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
                       WHERE sl.exercise_id = pr.exercise_id AND sl.user_id = pr.user_id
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

/**
 * Brings the stored personal_records of each (lifter, exercise) in [pairs] in line with its live sets
 * after History or a pull changed them. The stored row is merged with MAX in sync, so it is never
 * lowered here (every reader uses [derivedPrsUnlocked]); but a row whose counted sets are all deleted
 * now is removed, so it stops travelling and the other side, which removes its own when the
 * deletion reaches it, isn't handed it back. With [raise] (a change made here: History edit, delete
 * or undo) a row below the live record is raised and marked for sync, so an undo puts back the row
 * its delete removed, here and, through the push, on the server. A pull only removes: the server
 * keeps its own rows in line. A row with no counted sets behind it (seeded, or synced without its
 * sets) is left as it is.
 * Only a set whose lifter is recorded changes a row: one inferred from its session's owner
 * (user_id_inferred = 1) may be a partner's that a later pull names, so a row raised from it could
 * carry someone else's lift, and one removed for it could be a seeded record no set can rebuild.
 * Readers still count such a set for the owner.
 */
internal fun SwonalDatabase.reconcileStoredRecordsUnlocked(
    c: SQLiteConnection,
    pairs: Collection<Pair<String, String>>,
    raise: Boolean
) {
    for ((userId, exerciseId) in pairs) {
        // Null: no live counted set, and either no stored row or counted sets that are all deleted
        // (with no counted set at all, the stored row comes back as is).
        if (derivedPrsUnlocked(c, userId, exerciseId).firstOrNull() == null) {
            // ...and only if a deleted one was recorded as this lifter's.
            c.prepare(
                """
                DELETE FROM personal_records WHERE user_id = ?1 AND exercise_id = ?2
                  AND EXISTS (SELECT 1 FROM set_logs sl WHERE sl.user_id = ?1 AND sl.exercise_id = ?2
                                AND sl.reps_completed >= 1 AND sl.user_id_inferred = 0)
                """.trimIndent()
            ).useStmt { s ->
                s.bindText(1, userId)
                s.bindText(2, exerciseId)
                s.step()
            }
            continue
        }
        if (!raise) continue
        // Raised from the live sets recorded as this lifter's (none: the row stays as it is).
        val live = derivedPrsUnlocked(c, userId, exerciseId, recordedOnly = true).firstOrNull() ?: continue
        val nowMs = System.currentTimeMillis()
        c.prepare(
            """
            INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms, dirty_sync)
            VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 1)
            ON CONFLICT(user_id, exercise_id) DO UPDATE SET
                one_rep_max_est = MAX(personal_records.one_rep_max_est, excluded.one_rep_max_est),
                max_weight_lb = MAX(personal_records.max_weight_lb, excluded.max_weight_lb),
                updated_at = excluded.updated_at,
                updated_at_ms = MAX(personal_records.updated_at_ms, excluded.updated_at_ms),
                dirty_sync = 1
            WHERE excluded.one_rep_max_est > personal_records.one_rep_max_est
               OR excluded.max_weight_lb > personal_records.max_weight_lb
            """.trimIndent()
        ).useStmt { s ->
            // A derived record without a stored row has a made-up id (lifter:exercise); store a real one.
            s.bindText(1, if (live.id == "$userId:$exerciseId") UUID.randomUUID().toString() else live.id)
            s.bindText(2, userId)
            s.bindText(3, exerciseId)
            s.bindDouble(4, live.oneRepMaxEst)
            s.bindDouble(5, live.maxWeightLb)
            s.bindText(6, IsoTime.formatUtc(nowMs))
            s.bindLong(7, nowMs)
            s.step()
        }
    }
}

private fun SwonalDatabase.exercisesByIdUnlocked(c: SQLiteConnection, ids: List<String>): Map<String, Exercise> {
    if (ids.isEmpty()) return emptyMap()
    val out = HashMap<String, Exercise>()
    ids.distinct().chunked(500).forEach { chunk ->
        c.prepare(
            "SELECT ${SwonalDatabase.EXERCISE_DISPLAY_COLUMNS} FROM exercises WHERE id IN (${chunk.joinToString(",") { "?" }})"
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
