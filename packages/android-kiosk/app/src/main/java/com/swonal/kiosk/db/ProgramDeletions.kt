package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import java.util.UUID
import kotlinx.serialization.Serializable

/**
 * A deleted program. The program's own rows are removed, so an older app version can't show it again;
 * this mark stays and syncs. A deletion is final whatever the revision of a copy that arrives later:
 * peers raise a program's revision on their own (starting one pauses the others), so "newest wins"
 * would bring a deleted program back. Starting the same library program again makes a new run.
 */
@Serializable
data class ProgramDeletion(val id: String, val userId: String, val deletedAtMs: Long)

// No foreign key: a mark can arrive before its lifter does, and has to outlive the program. Keyed by lifter
// too, so a mark naming the wrong one never hides or blocks the owner's.
internal fun ensureProgramDeletionTable(c: SQLiteConnection) = c.execSQL(
    """
    CREATE TABLE IF NOT EXISTS program_deletions (
        id TEXT NOT NULL, user_id TEXT NOT NULL,
        deleted_at_ms INTEGER NOT NULL, dirty_sync INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY (id, user_id)
    )
    """.trimIndent()
)

internal fun readProgramDeletions(c: SQLiteConnection, dirtyOnly: Boolean = false): List<ProgramDeletion> =
    c.prepare("SELECT id, user_id, deleted_at_ms FROM program_deletions${if (dirtyOnly) " WHERE dirty_sync = 1" else ""}")
        .useStmt { s ->
            buildList { while (s.step()) add(ProgramDeletion(s.getText(0), s.getText(1), s.getLong(2))) }
        }

internal fun programDeletedUnlocked(c: SQLiteConnection, id: String, userId: String): Boolean =
    c.prepare("SELECT 1 FROM program_deletions WHERE id = ? AND user_id = ?").useStmt { s ->
        s.bindText(1, id)
        s.bindText(2, userId)
        s.step()
    }

/** A peer still sends this program, so it hasn't stored the deletion (or lost it): send it again. */
internal fun resendProgramDeletion(c: SQLiteConnection, id: String, userId: String) =
    c.prepare("UPDATE program_deletions SET dirty_sync = 1 WHERE id = ? AND user_id = ?").useStmt { s ->
        s.bindText(1, id)
        s.bindText(2, userId)
        s.step()
    }

internal fun markProgramDeletionsPushed(c: SQLiteConnection, pushed: List<ProgramDeletion>) {
    c.prepare("UPDATE program_deletions SET dirty_sync = 0 WHERE id = ? AND user_id = ?").useStmt { s ->
        for (row in pushed) {
            s.bindText(1, row.id)
            s.bindText(2, row.userId)
            s.step()
            s.reset()
        }
    }
}

/**
 * Removes a program and leaves its mark. Its routines (library copies included), sessions and sets
 * are untouched. Another lifter's program under the same id is left alone.
 */
internal fun deleteProgramUnlocked(c: SQLiteConnection, deletion: ProgramDeletion, dirty: Boolean) {
    val owner = c.prepare("SELECT user_id FROM training_programs WHERE id = ?").useStmt { s ->
        s.bindText(1, deletion.id)
        if (s.step()) s.getText(0) else null
    }
    if (owner != null && owner != deletion.userId) return
    if (owner != null) {
        keepRunsAsShown(c, deletion)
        c.prepare("DELETE FROM training_programs WHERE id = ?").useStmt { s ->
            s.bindText(1, deletion.id)
            s.step()
        }
    }
    // The first mark stays. It is sent if either is unsent: a pull never clears that, and a backup asks for it again.
    c.prepare(
        """
        INSERT INTO program_deletions(id, user_id, deleted_at_ms, dirty_sync) VALUES(?,?,?,?)
        ON CONFLICT(id, user_id) DO UPDATE SET dirty_sync = MAX(dirty_sync, excluded.dirty_sync)
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, deletion.id)
        s.bindText(2, deletion.userId)
        s.bindLong(3, deletion.deletedAtMs)
        s.bindInt(4, if (dirty) 1 else 0)
        s.step()
    }
}

/**
 * A run started later pauses an earlier one even when only [resolveRunWindows] knows it (two peers each
 * started one offline). Without the deleted run the earlier one would become active again and could
 * take credit for its workouts, so what it shows now is stored first.
 */
private fun keepRunsAsShown(c: SQLiteConnection, deletion: ProgramDeletion) {
    val plans = readPrograms(c, deletion.userId)
    val effective = resolveRunWindows(plans)
    val deletedIndex = plans.indexOfFirst { it.id == deletion.id }
    if (deletedIndex < 0) return
    val deleted = effective[deletedIndex]
    val windows = deleted.windows + if (deleted.status == "active") listOf(listOf(deleted.since, 8640000000000000L)) else emptyList()
    var runs = plans.mapIndexedNotNull { i, plan ->
        if (i == deletedIndex) return@mapIndexedNotNull null
        val run = effective[i]
        val exclusions = run.prior.flatMap { (start, end, closed) ->
            (windows + deleted.prior.filter { it[2] < closed || (it[2] == closed && deletedIndex < i) })
                .map { listOf(maxOf(start, it[0]), minOf(end, it[1]), closed) }.filter { it[0] < it[1] }
        }
        plan to run.copy(
            activationDependency = run.activationDependency?.takeUnless { it.id == deletion.id },
            priorExclusions = (run.priorExclusions + exclusions).distinct()
        )
    }
    // Storing one run as paused takes away the activation that kept another paused, so look again until
    // nothing changes. Runs the deletion doesn't touch keep their revision: raising it would beat an edit
    // made on another device.
    repeat(runs.size) {
        val alone = resolveRunWindows(runs.map { it.first })
        runs = runs.mapIndexed { i, (plan, run) ->
            if (run == alone[i]) return@mapIndexed plan to run
            val kept = run.copy(revision = maxOf(deletion.deletedAtMs, plan.state.revision + 1))
            saveRun(c, plan, kept, true)
            plan.copy(run = kept) to kept
        }
    }
}

/** Deletes under the same checks as [changeProgram]. False when the lifter has no such program; repeating is fine. */
suspend fun SwonalDatabase.deleteProgram(q: ProgramChange, authorized: () -> Boolean = { true }): Boolean = withTx { c ->
    requireProgramWrite(authorized)
    require(liveUserExistsUnlocked(c, q.userId)) { "Profile unavailable" }
    val plan = readPrograms(c, q.userId).firstOrNull { it.id == q.programId }
        ?: return@withTx programDeletedUnlocked(c, q.programId, q.userId)
    require(q.revision == null || q.revision == plan.state.revision) { "Refresh this program." }
    deleteProgramUnlocked(c, ProgramDeletion(plan.id, q.userId, System.currentTimeMillis()), true)
    requireProgramWrite(authorized)
    true
}

/**
 * Marks from sync or a backup. One unusable row (a hand-edited backup) must not block the rest.
 * [dirty]: they come from a backup, so the server may not have them yet.
 */
internal fun applyProgramDeletions(c: SQLiteConnection, rows: List<ProgramDeletion>, dirty: Boolean) {
    for (row in rows) {
        val valid = row.userId.isNotBlank() && row.deletedAtMs in 1L until 8640000000000000L &&
            runCatching { UUID.fromString(row.id).toString() == row.id }.getOrDefault(false)
        if (valid) deleteProgramUnlocked(c, row, dirty)
    }
}
