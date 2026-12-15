package com.swonal.kiosk.db.history

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt

/** A start time as canonical UTC, so stored offset and UTC timestamps compare as times (as in [LastTimeQueries]). */
private fun utcStart(column: String) = "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', $column), $column)"

/**
 * The lifter's (?1) own volume in their most recent earlier workout of the routine (?2): the inner
 * query picks their own completed, live (not deleted), admitted (not prepared) session of it that
 * started before the current workout (?3) did; the outer one sums their live sets' `volume_lb` there
 * (`weight × reps` where it is missing; the column is NOT NULL, so this only mirrors the summary's own
 * `volumeLb ?: weight × reps` total), partners' sets left out. A set with no lifter belongs to the
 * workout's owner, who is ?1. The volume is NULL when there is no such workout or no live sets of theirs.
 */
private val PREVIOUS_ROUTINE_VOLUME_SQL = """
    SELECT SUM(COALESCE(sl.volume_lb, sl.weight_lb * sl.reps_completed))
    FROM set_logs sl
    WHERE sl.session_id = (
        SELECT ws.id
        FROM workout_sessions ws
        JOIN (SELECT ${utcStart("started_at")} AS started FROM workout_sessions WHERE id = ?3) cur
        WHERE ws.user_id = ?1 AND ws.template_id = ?2 AND ws.id <> ?3
          AND ws.completed_at IS NOT NULL AND ws.deleted_at_ms IS NULL AND ws.prepared = 0
          AND ${utcStart("ws.started_at")} < cur.started
        ORDER BY ${utcStart("ws.started_at")} DESC, ws.id DESC
        LIMIT 1
    )
      AND sl.deleted_at_ms IS NULL AND COALESCE(sl.user_id, ?1) = ?1
""".trimIndent()

/**
 * [userId]'s own volume (lb) the last time they did routine [templateId] before workout
 * [currentSessionId], for the post-workout summary's "vs last time" chip: see
 * [PREVIOUS_ROUTINE_VOLUME_SQL] for which workout counts. Null when there is nothing to compare
 * with: a Free Lift (no [templateId]), no earlier workout of the routine, a current workout that
 * isn't saved, or an earlier volume of 0 or less (that workout is not skipped for an older one).
 */
suspend fun SwonalDatabase.previousRoutineVolume(
    userId: String,
    templateId: String?,
    currentSessionId: String
): Double? {
    if (templateId.isNullOrBlank()) return null
    return withDb { c ->
        c.prepare(PREVIOUS_ROUTINE_VOLUME_SQL).useStmt { s ->
            s.bindText(1, userId)
            s.bindText(2, templateId)
            s.bindText(3, currentSessionId)
            if (s.step() && !s.isNull(0)) s.getDouble(0) else null
        }
    }?.takeIf { it > 0.0 }
}
