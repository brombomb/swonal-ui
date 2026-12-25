package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt

/**
 * The moves a lifter has logged sets of, for the one-time Smart Bar notice ([com.swonal.kiosk.model.BarTotalNotice]):
 * whether they lifted a bar move before bar moves showed the total. A set's lifter is `COALESCE(sl.user_id,
 * ws.user_id)`, as in [LastTimeQueries]; deleted sets and workouts (where the columns exist) and prepared starts
 * don't count.
 */
object BarHistoryQueries {

    suspend fun loggedExerciseIds(db: SwonalDatabase, userId: String): Set<String> =
        db.withDb { c -> loggedExerciseIdsUnlocked(c, userId) }

    internal fun loggedExerciseIdsUnlocked(c: SQLiteConnection, userId: String): Set<String> {
        val live = (if (hasColumn(c, "set_logs", "deleted_at_ms")) " AND sl.deleted_at_ms IS NULL" else "") +
            (if (hasColumn(c, "workout_sessions", "deleted_at_ms")) " AND ws.deleted_at_ms IS NULL" else "")
        return c.prepare(
            """
            SELECT DISTINCT sl.exercise_id
            FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
            WHERE COALESCE(sl.user_id, ws.user_id) = ? AND ws.prepared = 0$live
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, userId)
            val out = LinkedHashSet<String>()
            while (s.step()) if (!s.isNull(0)) out += s.getText(0)
            out
        }
    }

    private fun hasColumn(c: SQLiteConnection, table: String, column: String): Boolean =
        c.prepare("SELECT 1 FROM pragma_table_info(?) WHERE name = ?").useStmt { s ->
            s.bindText(1, table)
            s.bindText(2, column)
            s.step()
        }
}
