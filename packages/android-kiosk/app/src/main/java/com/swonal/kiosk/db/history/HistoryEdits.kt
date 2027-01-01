package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.SetVolume
import com.swonal.kiosk.model.Units

// Editing and deleting history (docs/history-design.md §13), kiosk data side (PR 14a).
// Rules every operation here follows:
//  - the workout in progress is never changed. The workouts in progress ([InProgressWorkouts]) are
//    read inside the transaction and held still until the write is done: the engine changes its
//    active workout only under the same guard (engine/ActiveWorkoutGuard.kt), and a finish holds
//    the workout it completes until its completion is written. A new workout is saved hidden
//    (prepared) until its start applies, so History never sees it before it is active. Making an
//    existing workout active checks that History hasn't deleted it (activateSessionIfLive);
//  - deletions are marks (deleted_at_ms), never row deletes, and undo clears only its own mark;
//  - every change rebuilds the PR log of each affected (lifter, exercise), so deleting a PR set
//    restores the earlier record, and brings its stored personal_records row in line (removed once
//    all its counted sets are deleted, put back by an undo);
//  - changed rows are marked dirty; sync carries the edits and marks with each row's revision
//    (updated_at_ms), applied update-if-newer on the server and other kiosks (HistoryEditSync.kt).

enum class HistoryEditStatus {
    DONE,

    /** No such live set/workout, or (for undo) it changed again since. */
    NOT_FOUND,

    /** It belongs to the workout in progress. */
    IN_PROGRESS,

    /** Bad values: no change asked for, weight outside 0–200 lb (with the mode's extra load), or reps outside 1–500. */
    INVALID
}

/** What a change did, so [undoHistoryEdit] can put it back. */
sealed class HistoryUndo {
    /** [revisionMs] is the set's `updated_at_ms` after the edit: any later change to the set refuses the undo. */
    data class SetEdit(
        val setLogId: String,
        val revisionMs: Long,
        val oldWeightLb: Double,
        val oldReps: Int,
        val oldVolumeLb: Double,
        val newWeightLb: Double,
        val newReps: Int
    ) : HistoryUndo()

    data class SetDelete(val setLogId: String, val deletedAtMs: Long) : HistoryUndo()

    /** Clears the mark from the workout and from [setLogIds], the sets this delete marked (not ones deleted before). */
    data class WorkoutDelete(val sessionId: String, val deletedAtMs: Long, val setLogIds: List<String>) : HistoryUndo()
}

/**
 * The workouts History must not change, read and held still while a change is written.
 * [whileHeld] runs inside the database transaction; no workout can become in progress until it returns.
 */
interface InProgressWorkouts {
    fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T

    companion object {
        /** A fixed set (tests, callers with no engine). */
        fun of(vararg sessionIds: String?): InProgressWorkouts = object : InProgressWorkouts {
            private val ids = sessionIds.filterNotNull().toSet()
            override fun <T> whileHeld(block: (inProgress: Set<String>) -> T): T = block(ids)
        }
    }
}

/** A transaction that sees the workouts in progress and keeps them from changing until it ends. */
private suspend fun <T> SwonalDatabase.heldTx(
    inProgress: InProgressWorkouts,
    block: (c: SQLiteConnection, inProgress: Set<String>) -> T
): T = withTx { c -> inProgress.whileHeld { block(c, it) } }

data class HistoryEditResult(val status: HistoryEditStatus, val undo: HistoryUndo? = null)

/** Highest reps a set can be edited to (the same cap as logging). */
const val MAX_EDIT_REPS = 500

private class LiveSet(
    val sessionId: String,
    val lifterId: String,
    val exerciseId: String,
    val weightLb: Double,
    val reps: Int,
    val volumeLb: Double,
    val updatedAtMs: Long,
    val mode: String,
    val modifierPct: Int,
    val assistedReps: Int?,
    val assistedVolumeLb: Double?
)

/**
 * A stamp for a change: now, but always later than the row's last change, so two changes in the
 * same millisecond still differ and an undo token can tell its own change from a later one.
 */
private fun stampAfter(lastChangeMs: Long): Long = maxOf(System.currentTimeMillis(), lastChangeMs + 1)

/** A live set in a live workout, with its lifter (a set with no lifter belongs to the workout's). */
private fun liveSetUnlocked(c: SQLiteConnection, setLogId: String): LiveSet? = c.prepare(
    """
    SELECT sl.session_id, COALESCE(sl.user_id, ws.user_id), sl.exercise_id, sl.weight_lb, sl.reps_completed, sl.volume_lb, sl.updated_at_ms,
           sl.mode, sl.modifier_pct, sl.assisted_reps, sl.assisted_volume_lb
    FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
    WHERE sl.id = ? AND sl.deleted_at_ms IS NULL AND ws.deleted_at_ms IS NULL
    """.trimIndent()
).useStmt { s ->
    s.bindText(1, setLogId)
    if (s.step()) {
        LiveSet(
            s.getText(0), s.getText(1), s.getText(2), s.getDouble(3), s.getInt(4), s.getDouble(5), s.getLong(6), s.getText(7), s.getInt(8),
            if (s.isNull(9)) null else s.getInt(9), if (s.isNull(10)) null else s.getDouble(10)
        )
    } else null
}

private fun SQLiteConnection.update(sql: String, vararg args: Any?): Int {
    prepare(sql).useStmt { s ->
        args.forEachIndexed { i, a ->
            when (a) {
                null -> s.bindNull(i + 1)
                is String -> s.bindText(i + 1, a)
                is Long -> s.bindLong(i + 1, a)
                is Int -> s.bindInt(i + 1, a)
                is Double -> s.bindDouble(i + 1, a)
                else -> error("unsupported bind ${a::class}")
            }
        }
        s.step()
    }
    return prepare("SELECT changes()").useStmt { s -> s.step(); s.getInt(0) }
}

/** (lifter, exercise) of every set in [sessionId], live or not: a rebuild must see a mark added or cleared. */
private fun sessionPairsUnlocked(c: SQLiteConnection, sessionId: String): Set<Pair<String, String>> = c.prepare(
    """
    SELECT DISTINCT COALESCE(sl.user_id, ws.user_id), sl.exercise_id
    FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id
    WHERE sl.session_id = ?
    """.trimIndent()
).useStmt { s ->
    s.bindText(1, sessionId)
    val out = LinkedHashSet<Pair<String, String>>()
    while (s.step()) out += s.getText(0) to s.getText(1)
    out
}

/**
 * Brings the workout row in line with its live sets and marks it dirty. Its revision never moves
 * back, so each later workout deletion mark is later than every earlier one. Its stored total_volume is
 * recomputed from live sets by the server and by every pull too, so a deleted set's volume never returns.
 */
private fun touchSessionUnlocked(c: SQLiteConnection, sessionId: String, nowMs: Long) {
    c.update(
        """
        UPDATE workout_sessions SET
            total_volume = ROUND(COALESCE((SELECT SUM(volume_lb) FROM set_logs WHERE session_id = ?1 AND deleted_at_ms IS NULL), 0.0), 1),
            updated_at_ms = MAX(updated_at_ms, ?2), dirty_sync = 1
        WHERE id = ?1
        """.trimIndent(),
        sessionId, nowMs
    )
}

/**
 * Rebuilds the PR log of each pair and brings its stored personal_records row in line (raised for
 * sync, or removed once every counted set is deleted; [reconcileStoredRecordsUnlocked]).
 */
private fun SwonalDatabase.rebuildPairsUnlocked(c: SQLiteConnection, pairs: Collection<Pair<String, String>>) {
    for ((lifter, exercise) in pairs) PrLog.rebuildUnlocked(c, lifter, exercise)
    reconcileStoredRecordsUnlocked(c, pairs, raise = true)
}

private fun sessionStateUnlocked(c: SQLiteConnection, sessionId: String): Boolean? =
    c.prepare("SELECT deleted_at_ms IS NULL FROM workout_sessions WHERE id = ?").useStmt { s ->
        s.bindText(1, sessionId)
        if (s.step()) s.getInt(0) == 1 else null
    }

/**
 * Changes a set's weight and/or reps (null keeps it) and recomputes its volume, keeping its lighter
 * reps' stored volume (at most their count x the new weight, [SetVolume]). Weight is the base
 * weight the lifter set: 0–200 lb (0 = bodyweight), less in a mode that adds load, so base plus the
 * mode's extra stays within 200 lb. Reps are 1–[MAX_EDIT_REPS], and raising them can't take full plus
 * lighter reps past it; to remove a set, delete it.
 */
suspend fun SwonalDatabase.editHistorySet(
    setLogId: String,
    weightLb: Double?,
    reps: Int?,
    inProgress: InProgressWorkouts
): HistoryEditResult = heldTx(inProgress) { c, active ->
    if (weightLb == null && reps == null) return@heldTx HistoryEditResult(HistoryEditStatus.INVALID)
    if (weightLb != null && (weightLb.isNaN() || weightLb < 0.0 || weightLb > Units.MAX_WEIGHT_LB)) {
        return@heldTx HistoryEditResult(HistoryEditStatus.INVALID)
    }
    if (reps != null && reps !in 1..MAX_EDIT_REPS) return@heldTx HistoryEditResult(HistoryEditStatus.INVALID)
    val set = liveSetUnlocked(c, setLogId) ?: return@heldTx HistoryEditResult(HistoryEditStatus.NOT_FOUND)
    if (set.sessionId in active) return@heldTx HistoryEditResult(HistoryEditStatus.IN_PROGRESS)
    if (reps != null && reps > set.reps && reps + (set.assistedReps ?: 0).coerceAtLeast(0) > MAX_EDIT_REPS) {
        return@heldTx HistoryEditResult(HistoryEditStatus.INVALID)
    }
    // A mode that adds load (eccentric, chains, ...) caps the base weight as logging does: base
    // weight plus the mode's extra can't exceed 200 lb.
    if (weightLb != null && weightLb * (1.0 + Units.effectiveModifierPct(set.mode, set.modifierPct) / 100.0) > Units.MAX_WEIGHT_LB + 1e-6) {
        return@heldTx HistoryEditResult(HistoryEditStatus.INVALID)
    }

    val newWeight = weightLb ?: set.weightLb
    val newReps = reps ?: set.reps
    val nowMs = stampAfter(set.updatedAtMs)
    c.update(
        "UPDATE set_logs SET weight_lb = ?, reps_completed = ?, volume_lb = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?",
        newWeight, newReps, SetVolume.volumeLb(newWeight, newReps, set.assistedReps, set.assistedVolumeLb), nowMs, setLogId
    )
    touchSessionUnlocked(c, set.sessionId, nowMs)
    rebuildPairsUnlocked(c, listOf(set.lifterId to set.exerciseId))
    HistoryEditResult(
        HistoryEditStatus.DONE,
        HistoryUndo.SetEdit(setLogId, nowMs, set.weightLb, set.reps, set.volumeLb, newWeight, newReps)
    )
}

/** Marks one set deleted. */
suspend fun SwonalDatabase.deleteHistorySet(setLogId: String, inProgress: InProgressWorkouts): HistoryEditResult = heldTx(inProgress) { c, active ->
    val set = liveSetUnlocked(c, setLogId) ?: return@heldTx HistoryEditResult(HistoryEditStatus.NOT_FOUND)
    if (set.sessionId in active) return@heldTx HistoryEditResult(HistoryEditStatus.IN_PROGRESS)
    val nowMs = stampAfter(set.updatedAtMs)
    c.update("UPDATE set_logs SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?", nowMs, nowMs, setLogId)
    touchSessionUnlocked(c, set.sessionId, nowMs)
    rebuildPairsUnlocked(c, listOf(set.lifterId to set.exerciseId))
    HistoryEditResult(HistoryEditStatus.DONE, HistoryUndo.SetDelete(setLogId, nowMs))
}

/** Marks a whole workout and its live sets deleted (every lifter's sets in it, partners included). */
suspend fun SwonalDatabase.deleteHistoryWorkout(sessionId: String, inProgress: InProgressWorkouts): HistoryEditResult = heldTx(inProgress) { c, active ->
    if (sessionStateUnlocked(c, sessionId) != true) return@heldTx HistoryEditResult(HistoryEditStatus.NOT_FOUND)
    if (sessionId in active) return@heldTx HistoryEditResult(HistoryEditStatus.IN_PROGRESS)
    val marked = ArrayList<String>()
    var lastChangeMs = 0L
    c.prepare(
        "SELECT id, updated_at_ms FROM set_logs WHERE session_id = ? AND deleted_at_ms IS NULL " +
            "UNION ALL SELECT NULL, updated_at_ms FROM workout_sessions WHERE id = ?"
    ).useStmt { s ->
        s.bindText(1, sessionId)
        s.bindText(2, sessionId)
        while (s.step()) {
            if (!s.isNull(0)) marked += s.getText(0)
            lastChangeMs = maxOf(lastChangeMs, s.getLong(1))
        }
    }
    val nowMs = stampAfter(lastChangeMs)
    c.update(
        "UPDATE set_logs SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE session_id = ? AND deleted_at_ms IS NULL",
        nowMs, nowMs, sessionId
    )
    c.update(
        "UPDATE workout_sessions SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?",
        nowMs, nowMs, sessionId
    )
    rebuildPairsUnlocked(c, sessionPairsUnlocked(c, sessionId))
    HistoryEditResult(HistoryEditStatus.DONE, HistoryUndo.WorkoutDelete(sessionId, nowMs, marked))
}

/**
 * Atomically soft-deletes an uncompleted live workout (and its live sets), clears its paused
 * metadata, and reconciles PR logs/stored records in a single transaction. Returns false if
 * missing, already completed, or already deleted.
 */
internal suspend fun SwonalDatabase.discardUnfinishedWorkout(sessionId: String): Boolean = withTx { c ->
    val open = c.prepare(
        "SELECT 1 FROM workout_sessions WHERE id = ? AND completed_at IS NULL AND deleted_at_ms IS NULL"
    ).useStmt { s ->
        s.bindText(1, sessionId)
        s.step()
    }
    if (!open) return@withTx false
    var lastChangeMs = 0L
    c.prepare(
        "SELECT updated_at_ms FROM set_logs WHERE session_id = ? AND deleted_at_ms IS NULL " +
            "UNION ALL SELECT updated_at_ms FROM workout_sessions WHERE id = ?"
    ).useStmt { s ->
        s.bindText(1, sessionId)
        s.bindText(2, sessionId)
        while (s.step()) {
            lastChangeMs = maxOf(lastChangeMs, s.getLong(0))
        }
    }
    val nowMs = stampAfter(lastChangeMs)
    val sessionChanges = c.update(
        "UPDATE workout_sessions SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1, " +
            "paused_at = NULL, paused_step_index = NULL, paused_exercise_id = NULL " +
            "WHERE id = ? AND completed_at IS NULL AND deleted_at_ms IS NULL",
        nowMs, nowMs, sessionId
    )
    if (sessionChanges == 0) return@withTx false
    c.update(
        "UPDATE set_logs SET deleted_at_ms = ?, updated_at_ms = ?, dirty_sync = 1 WHERE session_id = ? AND deleted_at_ms IS NULL",
        nowMs, nowMs, sessionId
    )
    rebuildPairsUnlocked(c, sessionPairsUnlocked(c, sessionId))
    true
}

/**
 * Puts back what [undo] recorded. Refused for the workout in progress, and NOT_FOUND when the row
 * changed again since (any later change to an edited set, even back to the same values; or the
 * mark is no longer this change's).
 */
suspend fun SwonalDatabase.undoHistoryEdit(undo: HistoryUndo, inProgress: InProgressWorkouts): HistoryEditStatus = heldTx(inProgress) { c, active ->
    when (undo) {
        is HistoryUndo.SetEdit -> {
            val set = liveSetUnlocked(c, undo.setLogId) ?: return@heldTx HistoryEditStatus.NOT_FOUND
            if (set.sessionId in active) return@heldTx HistoryEditStatus.IN_PROGRESS
            if (set.updatedAtMs != undo.revisionMs) return@heldTx HistoryEditStatus.NOT_FOUND
            val nowMs = stampAfter(set.updatedAtMs)
            val changed = c.update(
                "UPDATE set_logs SET weight_lb = ?, reps_completed = ?, volume_lb = ?, updated_at_ms = ?, dirty_sync = 1 " +
                    "WHERE id = ? AND updated_at_ms = ?",
                undo.oldWeightLb, undo.oldReps, undo.oldVolumeLb, nowMs, undo.setLogId, undo.revisionMs
            )
            if (changed == 0) return@heldTx HistoryEditStatus.NOT_FOUND
            touchSessionUnlocked(c, set.sessionId, nowMs)
            rebuildPairsUnlocked(c, listOf(set.lifterId to set.exerciseId))
        }
        is HistoryUndo.SetDelete -> {
            val row = c.prepare(
                "SELECT sl.session_id, COALESCE(sl.user_id, ws.user_id), sl.exercise_id, sl.updated_at_ms " +
                    "FROM set_logs sl JOIN workout_sessions ws ON ws.id = sl.session_id " +
                    // A set can't come back inside a deleted workout: undo the workout first.
                    "WHERE sl.id = ? AND ws.deleted_at_ms IS NULL"
            ).useStmt { s ->
                s.bindText(1, undo.setLogId)
                if (s.step()) Triple(s.getText(0), s.getText(1), s.getText(2)) to s.getLong(3) else null
            } ?: return@heldTx HistoryEditStatus.NOT_FOUND
            val (ids, revision) = row
            if (ids.first in active) return@heldTx HistoryEditStatus.IN_PROGRESS
            // After the row's current revision too: a pull can advance it while keeping the mark.
            val nowMs = stampAfter(maxOf(undo.deletedAtMs, revision))
            val changed = c.update(
                "UPDATE set_logs SET deleted_at_ms = NULL, updated_at_ms = ?, dirty_sync = 1 WHERE id = ? AND deleted_at_ms = ?",
                nowMs, undo.setLogId, undo.deletedAtMs
            )
            if (changed == 0) return@heldTx HistoryEditStatus.NOT_FOUND
            touchSessionUnlocked(c, ids.first, nowMs)
            rebuildPairsUnlocked(c, listOf(ids.second to ids.third))
        }
        is HistoryUndo.WorkoutDelete -> {
            if (undo.sessionId in active) return@heldTx HistoryEditStatus.IN_PROGRESS
            // After every current revision of the workout and its sets: a pull can advance them.
            val latest = c.prepare(
                "SELECT MAX(updated_at_ms) FROM (SELECT updated_at_ms FROM workout_sessions WHERE id = ?1 " +
                    "UNION ALL SELECT updated_at_ms FROM set_logs WHERE session_id = ?1)"
            ).useStmt { s ->
                s.bindText(1, undo.sessionId)
                if (s.step() && !s.isNull(0)) s.getLong(0) else 0L
            }
            val nowMs = stampAfter(maxOf(undo.deletedAtMs, latest))
            val changed = c.update(
                "UPDATE workout_sessions SET deleted_at_ms = NULL, updated_at_ms = ?, dirty_sync = 1 WHERE id = ? AND deleted_at_ms = ?",
                nowMs, undo.sessionId, undo.deletedAtMs
            )
            if (changed == 0) return@heldTx HistoryEditStatus.NOT_FOUND
            for (setLogId in undo.setLogIds) {
                c.update(
                    "UPDATE set_logs SET deleted_at_ms = NULL, updated_at_ms = ?, dirty_sync = 1 " +
                        "WHERE id = ? AND session_id = ? AND deleted_at_ms = ?",
                    nowMs, setLogId, undo.sessionId, undo.deletedAtMs
                )
            }
            touchSessionUnlocked(c, undo.sessionId, nowMs)
            rebuildPairsUnlocked(c, sessionPairsUnlocked(c, undo.sessionId))
        }
    }
    HistoryEditStatus.DONE
}

// The same operations with the in-progress workout given as a value (tests, callers holding no engine).

suspend fun SwonalDatabase.editHistorySet(setLogId: String, weightLb: Double?, reps: Int?, activeSessionId: String?) =
    editHistorySet(setLogId, weightLb, reps, InProgressWorkouts.of(activeSessionId))

suspend fun SwonalDatabase.deleteHistorySet(setLogId: String, activeSessionId: String?) =
    deleteHistorySet(setLogId, InProgressWorkouts.of(activeSessionId))

suspend fun SwonalDatabase.deleteHistoryWorkout(sessionId: String, activeSessionId: String?) =
    deleteHistoryWorkout(sessionId, InProgressWorkouts.of(activeSessionId))

suspend fun SwonalDatabase.undoHistoryEdit(undo: HistoryUndo, activeSessionId: String?) =
    undoHistoryEdit(undo, InProgressWorkouts.of(activeSessionId))

/** Whether [sessionId] is a workout History hasn't deleted (false when there is no such workout). */
internal fun isLiveWorkoutUnlocked(c: SQLiteConnection, sessionId: String): Boolean = sessionStateUnlocked(c, sessionId) == true
