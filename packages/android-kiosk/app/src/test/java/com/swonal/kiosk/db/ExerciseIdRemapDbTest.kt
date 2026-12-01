package com.swonal.kiosk.db

import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * An exercise id remap (local id -> canonical server id) on the two paths that reach it: a sync pull that
 * matches a local row by name, and markPushedClean with the server's exerciseIdRemap. When the canonical row
 * already exists locally the two rows merge, last writer wins on updated_at_ms, dirty if either was.
 */
class ExerciseIdRemapDbTest {

    private data class Row(
        val name: String,
        val muscleGroup: String,
        val notes: String?,
        val updatedAtMs: Long,
        val deletedAtMs: Long?,
        val dirty: Boolean
    )

    private fun SwonalDatabase.exec(sql: String) = runBlocking { withTx { c -> c.execSQL(sql) } }

    private fun SwonalDatabase.row(id: String): Row? = runBlocking {
        withDb { c ->
            c.prepare("SELECT name, muscle_group, notes, updated_at_ms, deleted_at_ms, dirty_sync FROM exercises WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                if (s.step()) {
                    Row(
                        name = s.getText(0), muscleGroup = s.getText(1),
                        notes = if (s.isNull(2)) null else s.getText(2),
                        updatedAtMs = s.getLong(3),
                        deletedAtMs = if (s.isNull(4)) null else s.getLong(4),
                        dirty = s.getLong(5) != 0L
                    )
                } else null
            }
        }
    }

    private fun SwonalDatabase.scalar(sql: String): String? = runBlocking {
        withDb { c -> c.prepare(sql).useStmt { s -> if (s.step() && !s.isNull(0)) s.getText(0) else null } }
    }

    private fun SwonalDatabase.insertExercise(
        id: String, name: String, muscleGroup: String, notes: String,
        updatedAtMs: Long, deletedAtMs: Long? = null, dirty: Boolean
    ) = exec(
        "INSERT INTO exercises(id, name, muscle_group, notes, updated_at_ms, deleted_at_ms, dirty_sync) VALUES " +
            "('$id', '$name', '$muscleGroup', '$notes', $updatedAtMs, ${deletedAtMs ?: "NULL"}, ${if (dirty) 1 else 0})"
    )

    /** A routine, a session set and a PR that point at [exerciseId]: the remap must re-point all three. */
    private fun SwonalDatabase.insertReferences(exerciseId: String) {
        exec("INSERT INTO users(id, name, created_at, updated_at, updated_at_ms) VALUES ('u-1', 'Kev', 'x', 'x', 1)")
        exec(
            "INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) VALUES " +
                "('t-1', 'u-1', 'Pull Day', '[{\"exerciseId\":\"$exerciseId\"}]', 'x', 'x', 1)"
        )
        exec("INSERT INTO workout_sessions(id, user_id, started_at, updated_at_ms) VALUES ('s-1', 'u-1', 'x', 1)")
        exec(
            "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, timestamp, updated_at_ms) VALUES " +
                "('sl-1', 's-1', '$exerciseId', 1, 50.0, 10, 500.0, 'x', 1)"
        )
        exec(
            "INSERT INTO personal_records(id, user_id, exercise_id, one_rep_max_est, max_weight_lb, updated_at, updated_at_ms) VALUES " +
                "('pr-1', 'u-1', '$exerciseId', 66.0, 50.0, 'x', 1)"
        )
    }

    private fun SwonalDatabase.assertReferencesMovedTo(newId: String, oldId: String) {
        assertNull(row(oldId), "old row is gone")
        assertEquals(newId, scalar("SELECT exercise_id FROM set_logs WHERE id = 'sl-1'"))
        assertEquals(newId, scalar("SELECT exercise_id FROM personal_records WHERE id = 'pr-1'"))
        assertEquals("[{\"exerciseId\":\"$newId\"}]", scalar("SELECT blocks_json FROM workout_templates WHERE id = 't-1'"))
    }

    /** The server's copy of the canonical exercise, named like the local row, older than both local rows. */
    private fun staleServerCopy() = SyncPullResponse(
        serverTimeMs = 1_000,
        exercises = listOf(
            StoredExerciseSyncRecord(id = "srv-1", name = "Cable Row", muscleGroup = "Server", notes = "server", updatedAtMs = 50)
        )
    )

    // --- Pull path: the pulled row matches the local row by name, and the canonical id is already here. ---

    @Test
    fun `pull - canonical row exists and the local row is newer - local edit, deletion and dirty flag win`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            db.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 100, dirty = false)
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 300, deletedAtMs = 300, dirty = true)
            db.insertReferences("local-1")

            db.applyPulledSync(staleServerCopy())

            assertEquals(Row("Cable Row", "Local", "local edit", 300, 300, dirty = true), db.row("srv-1"))
            db.assertReferencesMovedTo("srv-1", "local-1")
        } finally {
            db.close()
        }
    }

    @Test
    fun `pull - canonical row exists and is newer - canonical kept, dirty if either row was`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            // Only the old (local) row is dirty.
            db.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 300, dirty = false)
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, deletedAtMs = 200, dirty = true)
            db.insertReferences("local-1")

            db.applyPulledSync(staleServerCopy())

            assertEquals(Row("Seated Row", "Canonical", "canonical", 300, null, dirty = true), db.row("srv-1"))
            db.assertReferencesMovedTo("srv-1", "local-1")
        } finally {
            db.close()
        }

        // Only the canonical row is dirty.
        val db2 = SwonalDatabase(":memory:")
        try {
            db2.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 300, dirty = true)
            db2.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, dirty = false)

            db2.applyPulledSync(staleServerCopy())

            assertEquals(Row("Seated Row", "Canonical", "canonical", 300, null, dirty = true), db2.row("srv-1"))
            assertNull(db2.row("local-1"))
        } finally {
            db2.close()
        }
    }

    @Test
    fun `pull - canonical row absent - local row moves to the canonical id`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, dirty = true)
            db.insertReferences("local-1")

            db.applyPulledSync(staleServerCopy())

            val moved = db.row("srv-1")!!
            assertEquals("Cable Row", moved.name)
            assertEquals("Local", moved.muscleGroup)
            assertEquals("local edit", moved.notes)
            assertEquals(200, moved.updatedAtMs)
            db.assertReferencesMovedTo("srv-1", "local-1")
        } finally {
            db.close()
        }
    }

    /** muscle_groups, place, sides and tracking as stored for [id] (null = unset). */
    private fun SwonalDatabase.fields(id: String): List<String?> = runBlocking {
        withDb { c ->
            c.prepare("SELECT muscle_groups, place, sides, tracking FROM exercises WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                check(s.step())
                (0..3).map { if (s.isNull(it)) null else s.getText(it) }
            }
        }
    }

    private fun SwonalDatabase.setFields(id: String, muscleGroups: String?, place: String?, sides: String?, tracking: String?) {
        fun q(v: String?) = v?.let { "'$it'" } ?: "NULL"
        exec("UPDATE exercises SET muscle_groups = ${q(muscleGroups)}, place = ${q(place)}, sides = ${q(sides)}, tracking = ${q(tracking)} WHERE id = '$id'")
    }

    @Test
    fun `pull - canonical row exists - muscleGroups, place, sides and tracking follow the newer row`() = runBlocking {
        val canonical = listOf("[\"Back\"]", "tonal", "together", "reps")
        val local = listOf("[\"Back\",\"Biceps\"]", "off-tonal", "alternating", "time")

        // The local row is newer: its fields win; one it has no value for (place) keeps the canonical's.
        val db = SwonalDatabase(":memory:")
        try {
            db.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 100, dirty = false)
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 300, dirty = true)
            db.setFields("srv-1", canonical[0], canonical[1], canonical[2], canonical[3])
            db.setFields("local-1", local[0], null, local[2], local[3])

            db.applyPulledSync(staleServerCopy())

            assertEquals(listOf(local[0], canonical[1], local[2], local[3]), db.fields("srv-1"))
            assertNull(db.row("local-1"))
        } finally {
            db.close()
        }

        // A newer local row written before these fields existed (all unset) keeps the canonical's values,
        // with its muscleGroup moved to the front of the list and its unilateral applied to sides.
        val db3 = SwonalDatabase(":memory:")
        try {
            db3.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 100, dirty = false)
            db3.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 300, dirty = true)
            db3.setFields("srv-1", "[\"Back\",\"Biceps\"]", "off-tonal", "alternating", "time")
            db3.setFields("local-1", null, null, null, null)

            db3.applyPulledSync(staleServerCopy())

            // muscleGroup "Local" goes in front; unilateral false turns alternating into together.
            assertEquals(listOf("[\"Local\",\"Back\",\"Biceps\"]", "off-tonal", "together", "time"), db3.fields("srv-1"))
            assertNull(db3.row("local-1"))
        } finally {
            db3.close()
        }

        // The canonical row is newer but has no value for some fields: the local row's values fill those,
        // its muscleGroup ("Canonical") goes in front of the local list, and its unilateral (false) wins over
        // the local alternating.
        val db4 = SwonalDatabase(":memory:")
        try {
            db4.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 300, dirty = false)
            db4.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, dirty = true)
            db4.setFields("srv-1", null, null, null, null)
            db4.setFields("local-1", local[0], local[1], local[2], local[3])

            db4.applyPulledSync(staleServerCopy())

            assertEquals(listOf("[\"Canonical\",\"Back\",\"Biceps\"]", local[1], "together", local[3]), db4.fields("srv-1"))
            assertNull(db4.row("local-1"))
        } finally {
            db4.close()
        }

        // The canonical row is newer: its fields stay.
        val db2 = SwonalDatabase(":memory:")
        try {
            db2.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 300, dirty = false)
            db2.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, dirty = true)
            db2.setFields("srv-1", canonical[0], canonical[1], canonical[2], canonical[3])
            db2.setFields("local-1", local[0], local[1], local[2], local[3])

            db2.applyPulledSync(staleServerCopy())

            assertEquals(canonical, db2.fields("srv-1"))
            assertNull(db2.row("local-1"))
        } finally {
            db2.close()
        }
    }

    // --- markPushedClean path: the server maps the pushed local id to a canonical id already held here. ---

    @Test
    fun `markPushedClean - canonical row exists and the local row is newer - local edit and deletion win`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            db.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 100, dirty = false)
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 300, deletedAtMs = 300, dirty = true)
            db.insertReferences("local-1")

            val pushed = db.collectSyncPushRequest()
            db.markPushedClean(pushed, mapOf("local-1" to "srv-1"))

            // The push carried this exact edit, so the merged row is clean.
            assertEquals(Row("Cable Row", "Local", "local edit", 300, 300, dirty = false), db.row("srv-1"))
            db.assertReferencesMovedTo("srv-1", "local-1")
        } finally {
            db.close()
        }

        // An edit made after the push was collected stays dirty under the canonical id.
        val db2 = SwonalDatabase(":memory:")
        try {
            db2.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 100, dirty = false)
            db2.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 300, dirty = true)

            val pushed = db2.collectSyncPushRequest()
            db2.exec("UPDATE exercises SET notes = 'later edit', deleted_at_ms = 400, updated_at_ms = 400 WHERE id = 'local-1'")
            db2.markPushedClean(pushed, mapOf("local-1" to "srv-1"))

            assertEquals(Row("Cable Row", "Local", "later edit", 400, 400, dirty = true), db2.row("srv-1"))
            assertNull(db2.row("local-1"))
        } finally {
            db2.close()
        }
    }

    @Test
    fun `markPushedClean - canonical row exists and is newer - canonical kept, dirty if either row was`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            db.insertExercise("srv-1", "Seated Row", "Canonical", "canonical", updatedAtMs = 300, dirty = false)
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, deletedAtMs = 200, dirty = true)
            db.insertReferences("local-1")

            val pushed = db.collectSyncPushRequest()
            db.markPushedClean(pushed, mapOf("local-1" to "srv-1"))

            // Newer than what was pushed, so it stays dirty.
            assertEquals(Row("Seated Row", "Canonical", "canonical", 300, null, dirty = true), db.row("srv-1"))
            db.assertReferencesMovedTo("srv-1", "local-1")
        } finally {
            db.close()
        }
    }

    @Test
    fun `markPushedClean - canonical row absent - local row moves to the canonical id`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            db.insertExercise("local-1", "Cable Row", "Local", "local edit", updatedAtMs = 200, dirty = true)
            db.insertReferences("local-1")

            val pushed = db.collectSyncPushRequest()
            db.markPushedClean(pushed, mapOf("local-1" to "srv-1"))

            assertEquals(Row("Cable Row", "Local", "local edit", 200, null, dirty = false), db.row("srv-1"))
            db.assertReferencesMovedTo("srv-1", "local-1")
        } finally {
            db.close()
        }
    }
}
