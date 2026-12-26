package com.swonal.kiosk.db.history

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.db.StoredSessionSyncRecord
import com.swonal.kiosk.db.StoredSetLogSyncRecord
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.isOmittedMark
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.model.SetVolume

// Sync of history edits and deletion marks (docs/history-design.md §13, PR 14b), kiosk side.
//  - Push sends each set's and workout's deletion mark with its revision (`revisionMs` = the row's
//    `updated_at_ms`), so the server applies it update-if-newer.
//  - Pull applies a row from an edit-aware server (it sends `revisionMs`) only when that revision
//    is newer than the local `updated_at_ms`: a set's weight, reps, volume and mark, a workout's mark.
//    A set with a stored lighter-reps volume keeps it: when the pulled row carries none (a peer that
//    doesn't know the column), its volume is recomputed here ([SetVolume]) so it can't drop it.
//    A row from an older server (no `revisionMs`) changes nothing here, so a missing field keeps the
//    local value. Each change rebuilds the PR log of the (lifter, exercise) it touches.
//  - The workout in progress is never changed by a pull: its local row wins, re-stamped newer and
//    marked dirty so the server and other devices take it back.
//  - A workout's stored total_volume becomes the sum of its live sets after a pull, so the MAX merge
//    of totals never brings back a deleted set's volume.

/** What a pull changed: PR-log pairs (lifter, exercise) to rebuild, and workouts to re-total. */
internal class PulledHistoryChanges {
    val prPairs = LinkedHashSet<Pair<String, String>>()
    val sessions = LinkedHashSet<String>()
}

internal object HistoryEditSync {
    /** app_settings key: "1" while the server last answered a push as edit-aware. */
    internal const val SETTING_SERVER_EDIT_SYNC = "history_edit_sync_server"

    /**
     * The latest history time the Home Server stores or sends: the end of year 9999 (no real clock
     * reaches it); later values saturate to it (server `MAX_HISTORY_MS`).
     */
    internal const val MAX_HISTORY_MS = 253_402_300_799_999L

    /**
     * Whether a pulled [incoming] revision replaces a local one, as the server decides it
     * (`isNewerRevision`): strictly newer, or, at the ceiling, where no later revision exists, equal.
     * Both sides compare saturated, so a local repair stamped past the ceiling still takes another
     * kiosk's equal one. Below the ceiling an equal revision changes nothing.
     */
    internal fun isNewerRevision(incoming: Long, local: Long): Boolean {
        val i = minOf(incoming, MAX_HISTORY_MS)
        val l = minOf(local, MAX_HISTORY_MS)
        return i > l || (i == l && l >= MAX_HISTORY_MS)
    }

    /** A workout's local mark and revision before a pull touches it. */
    internal class SessionState(val deletedAtMs: Long?, val updatedAtMs: Long)

    internal fun sessionStateUnlocked(c: SQLiteConnection, sessionId: String): SessionState? = c.prepare(
        "SELECT deleted_at_ms, updated_at_ms FROM workout_sessions WHERE id = ?"
    ).useStmt { s ->
        s.bindText(1, sessionId)
        if (s.step()) SessionState(if (s.isNull(0)) null else s.getLong(0), s.getLong(1)) else null
    }

    /** The revision to store with a pulled row: its own from an edit-aware peer, else the legacy stamp. */
    internal fun storedRevision(revisionMs: Long?, updatedAtMs: Long): Long = revisionMs ?: updatedAtMs

    /**
     * Applies a pulled workout's deletion mark when its revision is newer than [before] (the row as it
     * was before this pull's upsert; null = the upsert just inserted it, with the mark).
     */
    internal fun applyPulledSessionMarkUnlocked(
        c: SQLiteConnection,
        sess: StoredSessionSyncRecord,
        before: SessionState?,
        inProgress: Set<String>,
        out: PulledHistoryChanges
    ) {
        val revision = sess.revisionMs ?: return
        if (before == null || !isNewerRevision(revision, before.updatedAtMs)) return
        // An omitted mark keeps the stored one; only an explicit null is an Undo.
        if (sess.deletedAtMs.isOmittedMark() || before.deletedAtMs == sess.deletedAtMs) return
        if (sess.id in inProgress) {
            // The workout in progress stays as it is here; the newer stamp sends it back out.
            c.prepare("UPDATE workout_sessions SET updated_at_ms = ?, dirty_sync = 1 WHERE id = ?").useStmt { s ->
                s.bindLong(1, maxOf(revision, before.updatedAtMs) + 1); s.bindText(2, sess.id); s.step()
            }
            return
        }
        c.prepare("UPDATE workout_sessions SET deleted_at_ms = ?, updated_at_ms = MAX(updated_at_ms, ?) WHERE id = ?").useStmt { s ->
            val mark = sess.deletedAtMs
            if (mark != null) s.bindLong(1, mark) else s.bindNull(1)
            s.bindLong(2, revision); s.bindText(3, sess.id); s.step()
        }
        out.prPairs += sessionPairsUnlocked(c, sess.id)
        out.sessions += sess.id
    }

    /**
     * Applies a pulled set's weight, reps, volume and mark when its revision is newer than the local
     * row's. Only for the same set (same workout); a newly inserted row already holds the pulled values.
     * The lighter-reps columns never change here; with a stored lighter-reps volume the set's volume is
     * recomputed from the pulled weight and reps plus that volume, else the pulled volume is taken.
     */
    internal fun applyPulledSetEditUnlocked(
        c: SQLiteConnection,
        sl: StoredSetLogSyncRecord,
        inProgress: Set<String>,
        out: PulledHistoryChanges
    ) {
        val revision = sl.revisionMs ?: return
        class Local(
            val sessionId: String, val weightLb: Double, val reps: Int, val volumeLb: Double,
            val deletedAtMs: Long?, val updatedAtMs: Long, val lifterId: String?, val exerciseId: String,
            val assistedReps: Int?, val assistedVolumeLb: Double?
        )
        val local = c.prepare(
            """
            SELECT sl.session_id, sl.weight_lb, sl.reps_completed, sl.volume_lb, sl.deleted_at_ms, sl.updated_at_ms,
                   COALESCE(sl.user_id, ws.user_id), sl.exercise_id, sl.assisted_reps, sl.assisted_volume_lb
            FROM set_logs sl LEFT JOIN workout_sessions ws ON ws.id = sl.session_id
            WHERE sl.id = ?
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, sl.id)
            if (!s.step()) return@useStmt null
            Local(
                s.getText(0), s.getDouble(1), s.getInt(2), s.getDouble(3),
                if (s.isNull(4)) null else s.getLong(4), s.getLong(5),
                if (s.isNull(6)) null else s.getText(6), s.getText(7),
                if (s.isNull(8)) null else s.getInt(8), if (s.isNull(9)) null else s.getDouble(9)
            )
        } ?: return
        if (local.sessionId != sl.sessionId || !isNewerRevision(revision, local.updatedAtMs)) return
        // An omitted mark keeps the stored one; only an explicit null is an Undo.
        val mark = if (sl.deletedAtMs.isOmittedMark()) local.deletedAtMs else sl.deletedAtMs
        // A row that carries a lighter-reps volume counted it already; one without it counted full reps only.
        val volumeLb = if (local.assistedVolumeLb == null || sl.assistedVolumeLb != null) {
            sl.volumeLb
        } else {
            SetVolume.volumeLb(sl.weightLb, sl.repsCompleted, local.assistedReps, local.assistedVolumeLb)
        }
        val same = local.weightLb == sl.weightLb && local.reps == sl.repsCompleted &&
            local.volumeLb == volumeLb && local.deletedAtMs == mark
        if (same) {
            c.prepare("UPDATE set_logs SET updated_at_ms = MAX(updated_at_ms, ?) WHERE id = ?").useStmt { s ->
                s.bindLong(1, revision); s.bindText(2, sl.id); s.step()
            }
            return
        }
        if (local.sessionId in inProgress) {
            c.prepare("UPDATE set_logs SET updated_at_ms = ?, dirty_sync = 1 WHERE id = ?").useStmt { s ->
                s.bindLong(1, maxOf(revision, local.updatedAtMs) + 1); s.bindText(2, sl.id); s.step()
            }
            return
        }
        c.prepare(
            "UPDATE set_logs SET weight_lb = ?, reps_completed = ?, volume_lb = ?, deleted_at_ms = ?, updated_at_ms = MAX(updated_at_ms, ?) WHERE id = ?"
        ).useStmt { s ->
            s.bindDouble(1, sl.weightLb); s.bindInt(2, sl.repsCompleted); s.bindDouble(3, volumeLb)
            if (mark != null) s.bindLong(4, mark) else s.bindNull(4)
            s.bindLong(5, revision); s.bindText(6, sl.id)
            s.step()
        }
        if (local.lifterId != null) out.prPairs += local.lifterId to local.exerciseId
        out.sessions += local.sessionId
    }

    /**
     * Sets each workout's total_volume to the sum of its live sets (rounded like logging). A workout
     * with no set rows here keeps its total: its sets may not have arrived.
     */
    internal fun recomputeVolumesUnlocked(c: SQLiteConnection, sessionIds: Collection<String>) {
        c.prepare(
            """
            UPDATE workout_sessions SET total_volume = ROUND(COALESCE(
                (SELECT SUM(volume_lb) FROM set_logs WHERE session_id = ?1 AND deleted_at_ms IS NULL), 0.0), 1)
            WHERE id = ?1 AND EXISTS (SELECT 1 FROM set_logs WHERE session_id = ?1)
            """.trimIndent()
        ).useStmt { s ->
            for (id in sessionIds) {
                s.bindText(1, id)
                s.step()
                s.reset()
            }
        }
    }

    /**
     * Marks for push every row whose edit or deletion an older server dropped: deleted sets and
     * workouts, and every set whose revision is later than its own time at all (logging stamps both
     * the same; any edit stamps after), however soon after logging it was edited. A set whose time
     * can't be read is re-sent too. Run when a server first answers as edit-aware; the server applies
     * a row only if it is newer than what it holds, so re-sending an unedited one changes nothing.
     * Returns how many rows it marked.
     */
    internal fun markEditsForResyncUnlocked(c: SQLiteConnection): Int {
        var marked = 0
        c.prepare(
            """
            UPDATE set_logs SET dirty_sync = 1
            WHERE dirty_sync = 0 AND (deleted_at_ms IS NOT NULL
                OR julianday(timestamp) IS NULL
                OR updated_at_ms > CAST(ROUND((julianday(timestamp) - 2440587.5) * 86400000.0) AS INTEGER))
            """.trimIndent()
        ).useStmt { it.step() }
        marked += changesUnlocked(c)
        c.prepare("UPDATE workout_sessions SET dirty_sync = 1 WHERE dirty_sync = 0 AND deleted_at_ms IS NOT NULL")
            .useStmt { it.step() }
        marked += changesUnlocked(c)
        return marked
    }

    private fun changesUnlocked(c: SQLiteConnection): Int =
        c.prepare("SELECT changes()").useStmt { s -> s.step(); s.getInt(0) }

    /** Adds the (lifter, exercise) of every set in [sessionId] to [out]. */
    internal fun collectSessionPairsUnlocked(c: SQLiteConnection, sessionId: String, out: PulledHistoryChanges) {
        out.prPairs += sessionPairsUnlocked(c, sessionId)
    }

    /** (lifter, exercise) of every set in [sessionId], live or not. */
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
}

/**
 * Records whether the server answered the last push as edit-aware ([supported]). The first time it
 * does (a new server, or one upgraded since), every deleted or edited row an older server dropped is
 * marked for push again; returns how many rows that marked (0 otherwise).
 */
suspend fun SwonalDatabase.noteServerHistoryEditSync(supported: Boolean): Int = withTx { c ->
    val wasSupported = c.prepare("SELECT value_json FROM app_settings WHERE key = ?").useStmt { s ->
        s.bindText(1, HistoryEditSync.SETTING_SERVER_EDIT_SYNC)
        s.step() && s.getText(0) == "1"
    }
    if (!supported) {
        if (wasSupported) {
            c.prepare("DELETE FROM app_settings WHERE key = ?").useStmt { s ->
                s.bindText(1, HistoryEditSync.SETTING_SERVER_EDIT_SYNC); s.step()
            }
        }
        return@withTx 0
    }
    if (wasSupported) return@withTx 0
    val marked = HistoryEditSync.markEditsForResyncUnlocked(c)
    c.prepare(
        """
        INSERT INTO app_settings(key, value_json, updated_at_ms) VALUES (?, '1', ?)
        ON CONFLICT(key) DO UPDATE SET value_json = excluded.value_json, updated_at_ms = excluded.updated_at_ms
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, HistoryEditSync.SETTING_SERVER_EDIT_SYNC); s.bindLong(2, System.currentTimeMillis()); s.step()
    }
    marked
}

/**
 * Brings back a workout that is about to be (or just was) made active again but carries a deletion
 * mark: the workout in progress is never deleted. Run after the engine re-activates a workout (a failed
 * routine switch's recovery): the engine's state lock doesn't serialize with the database, so a pull
 * or History change that read another active workout can have marked it meanwhile; this runs under
 * the database lock, after any such write. Clears the workout's mark and the marks its sets share
 * with it (a set deleted on its own stays deleted), stamps them newer and dirty so the undelete
 * syncs, and rebuilds their records. Returns true when the workout was brought back.
 */
suspend fun SwonalDatabase.keepWorkoutLive(sessionId: String): Boolean = withTx { c ->
    HistoryEditSync.keepWorkoutLiveUnlocked(c, sessionId, this)
}

/**
 * [keepWorkoutLive] inside a caller's transaction (e.g. finishing the workout in progress). [db]
 * puts back the stored records the deletion removed ([reconcileStoredRecordsUnlocked]).
 */
internal fun HistoryEditSync.keepWorkoutLiveUnlocked(c: SQLiteConnection, sessionId: String, db: SwonalDatabase): Boolean {
    val state = sessionStateUnlocked(c, sessionId) ?: return false
    val mark = state.deletedAtMs ?: return false
    var latest = state.updatedAtMs
    c.prepare("SELECT MAX(updated_at_ms) FROM set_logs WHERE session_id = ?").useStmt { s ->
        s.bindText(1, sessionId)
        if (s.step() && !s.isNull(0)) latest = maxOf(latest, s.getLong(0))
    }
    val nowMs = maxOf(System.currentTimeMillis(), maxOf(latest, mark) + 1)
    c.prepare(
        "UPDATE set_logs SET deleted_at_ms = NULL, updated_at_ms = ?, dirty_sync = 1 WHERE session_id = ? AND deleted_at_ms = ?"
    ).useStmt { s -> s.bindLong(1, nowMs); s.bindText(2, sessionId); s.bindLong(3, mark); s.step() }
    c.prepare("UPDATE workout_sessions SET deleted_at_ms = NULL, updated_at_ms = ?, dirty_sync = 1 WHERE id = ?")
        .useStmt { s -> s.bindLong(1, nowMs); s.bindText(2, sessionId); s.step() }
    val changes = PulledHistoryChanges()
    collectSessionPairsUnlocked(c, sessionId, changes)
    for ((lifter, exercise) in changes.prPairs) PrLog.rebuildUnlocked(c, lifter, exercise)
    db.reconcileStoredRecordsUnlocked(c, changes.prPairs, raise = true)
    recomputeVolumesUnlocked(c, listOf(sessionId))
    return true
}
