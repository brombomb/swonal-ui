package com.swonal.kiosk.db.history

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt

/** A start time as canonical UTC, so stored offset and UTC timestamps compare as times (as in [LastTimeQueries]). */
private fun utcStart(column: String) = "COALESCE(strftime('%Y-%m-%dT%H:%M:%fZ', $column), $column)"

/**
 * The lifter's (?1) own volume the last time they did the routine (?2). Sets are attributed as
 * in History and [LastTimeQueries]: a set's lifter is `COALESCE(sl.user_id, ws.user_id)`, so a
 * workout of the routine they joined as a Work-In partner counts, and only their own live sets
 * are summed
 * (`volume_lb`, `weight × reps` where it is missing; the column is NOT NULL, so this only mirrors
 * the summary's own `volumeLb ?: weight × reps` total). The workout is the most recent completed,
 * live (not deleted), admitted (not prepared) one of the routine that started before the current
 * workout (?3) did and in which that volume is above 0; one where they lifted nothing (or only
 * 0 lb) is skipped for the one before it. NULL when there is none. This deliberately differs from
 * Workout Detail's `lastRoutineBestsUnlocked`, which also takes an unfinished workout and one with
 * only 0 lb sets: the chip compares one finished total with another, so an abandoned or empty
 * workout would read as a misleading ▲. Each workout of the routine is reached through
 * `idx_sessions_template` and its sets through `idx_setlogs_session`, so the lifter check needs
 * no `user_id` index split.
 */
private val PREVIOUS_ROUTINE_VOLUME_SQL = """
    SELECT volume FROM (
        SELECT ${utcStart("ws.started_at")} AS started, ws.id AS id, (
            SELECT SUM(COALESCE(sl.volume_lb, sl.weight_lb * sl.reps_completed))
            FROM set_logs sl
            WHERE sl.session_id = ws.id AND sl.deleted_at_ms IS NULL AND COALESCE(sl.user_id, ws.user_id) = ?1
        ) AS volume
        FROM workout_sessions ws
        JOIN (SELECT ${utcStart("started_at")} AS started FROM workout_sessions WHERE id = ?3) cur
        WHERE ws.template_id = ?2 AND ws.id <> ?3
          AND ws.completed_at IS NOT NULL AND ws.deleted_at_ms IS NULL AND ws.prepared = 0
          AND ${utcStart("ws.started_at")} < cur.started
    )
    WHERE volume > 0
    ORDER BY started DESC, id DESC
    LIMIT 1
""".trimIndent()

/**
 * [userId]'s own volume (lb) the last time they did routine [templateId] before workout
 * [currentSessionId], for the post-workout summary's "vs last time" chip: see
 * [PREVIOUS_ROUTINE_VOLUME_SQL] for which workout counts. Null when there is nothing to compare
 * with: a Free Lift (no [templateId]), no earlier workout of the routine with volume of theirs in
 * it, or a current workout that isn't saved.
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
    }
}
