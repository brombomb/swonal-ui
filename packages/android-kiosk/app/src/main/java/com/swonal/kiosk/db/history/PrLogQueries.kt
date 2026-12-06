package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt

/** One row of the PR log. [prevWeightLb]/[prevReps] are null for a [PrLog.KIND_FIRST]. */
data class PrEvent(
    val id: String,
    val userId: String,
    val exerciseId: String,
    val sessionId: String,
    val setLogId: String,
    val kind: String,
    val weightLb: Double,
    val reps: Int,
    val mode: String,
    val modifierPct: Int,
    val prevWeightLb: Double?,
    val prevReps: Int?,
    val achievedAt: String,
    val achievedAtMs: Long
) {
    val isFirst: Boolean get() = kind == PrLog.KIND_FIRST
}

private const val EVENT_COLUMNS =
    "id, user_id, exercise_id, session_id, set_log_id, kind, weight_lb, reps, mode, modifier_pct, " +
        "prev_weight_lb, prev_reps, achieved_at, achieved_at_ms"

private fun readEvent(s: SQLiteStatement) = PrEvent(
    id = s.getText(0), userId = s.getText(1), exerciseId = s.getText(2), sessionId = s.getText(3),
    setLogId = s.getText(4), kind = s.getText(5), weightLb = s.getDouble(6), reps = s.getInt(7),
    mode = s.getText(8), modifierPct = s.getInt(9),
    prevWeightLb = if (s.isNull(10)) null else s.getDouble(10),
    prevReps = if (s.isNull(11)) null else s.getInt(11),
    achievedAt = s.getText(12), achievedAtMs = s.getLong(13)
)

private fun SQLiteStatement.readEvents(): List<PrEvent> {
    val out = ArrayList<PrEvent>()
    while (step()) out += readEvent(this)
    return out
}

/** The lifter's events achieved in [fromMs, toMs), oldest first; `first` events only when [includeFirsts]. */
suspend fun SwonalDatabase.prEventsForLifter(
    userId: String,
    fromMs: Long,
    toMs: Long,
    includeFirsts: Boolean = false
): List<PrEvent> = withDb { c ->
    PrLog.replayMarkedUnlocked(c)
    c.prepare(
        "SELECT $EVENT_COLUMNS FROM pr_events WHERE user_id = ? AND achieved_at_ms >= ? AND achieved_at_ms < ?" +
            (if (includeFirsts) "" else " AND kind = '${PrLog.KIND_PR}'") +
            " ORDER BY achieved_at_ms, set_log_id"
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindLong(2, fromMs)
        s.bindLong(3, toMs)
        s.readEvents()
    }
}

/** Every event (firsts included) from the sets of workout [sessionId], in the order achieved. */
suspend fun SwonalDatabase.prEventsForSession(sessionId: String): List<PrEvent> =
    withDb { c -> prEventsForSessionUnlocked(c, sessionId) }

/** [prEventsForSession] on a connection the caller already holds (under dbMutex). */
internal fun prEventsForSessionUnlocked(c: SQLiteConnection, sessionId: String): List<PrEvent> {
    PrLog.replayMarkedUnlocked(c)
    return c.prepare("SELECT $EVENT_COLUMNS FROM pr_events WHERE session_id = ? ORDER BY achieved_at_ms, set_log_id").useStmt { s ->
        s.bindText(1, sessionId)
        s.readEvents()
    }
}

/** The lifter's current best set of [exerciseId] by the PR rule, or null before their first set. */
suspend fun SwonalDatabase.currentPrBest(userId: String, exerciseId: String): PrRule.Best? = withDb { c ->
    PrLog.replayMarkedUnlocked(c)
    PrLog.currentBestUnlocked(c, userId, exerciseId)
}

/**
 * The lifter's best set of [exerciseId] in each mode they used: base weight, then reps (a bodyweight
 * exercise: most reps, then weight).
 */
suspend fun SwonalDatabase.bestSetPerMode(userId: String, exerciseId: String): Map<String, PrRule.Best> = withDb { c ->
    val order = if (PrLog.isBodyweightUnlocked(c, exerciseId)) "sl.reps_completed DESC, sl.weight_lb DESC" else "sl.weight_lb DESC, sl.reps_completed DESC"
    c.prepare(
        "SELECT sl.mode, sl.weight_lb, sl.reps_completed FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id " +
            "WHERE sl.user_id = ? AND sl.exercise_id = ? AND sl.reps_completed >= 1 " +
            "AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL " +
            "ORDER BY $order"
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        val out = LinkedHashMap<String, PrRule.Best>()
        while (s.step()) {
            val mode = s.getText(0)
            if (mode !in out) out[mode] = PrRule.Best(s.getDouble(1), s.getInt(2))
        }
        out
    }
}
