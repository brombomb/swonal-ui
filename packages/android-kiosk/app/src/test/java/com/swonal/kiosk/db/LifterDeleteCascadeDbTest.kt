package com.swonal.kiosk.db

import androidx.sqlite.execSQL
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files

/**
 * Removing a lifter takes their saved routines and friends with them, on every path: the kiosk's own
 * delete, rows left behind by older versions (swept at open), and a lifter's deletion arriving by pull.
 */
class LifterDeleteCascadeDbTest {

    private data class Row(val deletedAtMs: Long?, val updatedAtMs: Long, val dirty: Boolean)

    private fun SwonalDatabase.exec(sql: String) = runBlocking { withTx { c -> c.execSQL(sql) } }

    private fun SwonalDatabase.row(table: String, id: String): Row? = runBlocking {
        withDb { c ->
            c.prepare("SELECT deleted_at_ms, updated_at_ms, dirty_sync FROM $table WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                if (s.step()) Row(if (s.isNull(0)) null else s.getLong(0), s.getLong(1), s.getLong(2) != 0L) else null
            }
        }
    }

    private fun SwonalDatabase.insertUser(id: String, deletedAtMs: Long? = null) = exec(
        "INSERT INTO users(id, name, created_at, updated_at, updated_at_ms, deleted_at_ms) VALUES " +
            "('$id', '$id', 'x', 'x', 1, ${deletedAtMs ?: "NULL"})"
    )

    /** A clean (already synced) live routine and friend for [userId]. */
    private fun SwonalDatabase.insertOwnedRows(userId: String) {
        exec(
            "INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) VALUES " +
                "('t-$userId', '$userId', 'Routine of $userId', '[]', 'x', 'x', 1)"
        )
        exec(
            "INSERT INTO friends(id, user_id, npub, pubkey_hex, display_name, created_at, updated_at, updated_at_ms) VALUES " +
                "('f-$userId', '$userId', 'npub-$userId', 'hex-$userId', 'Friend of $userId', 'x', 'x', 1)"
        )
    }

    private fun memoryDb() = SwonalDatabase(":memory:")

    private fun templateIds(db: SwonalDatabase) = runBlocking { db.listTemplates().map { it.id }.toSet() }

    @Test
    fun `deleteUser flags only that lifter's routines and friends, and the next push carries them`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone")
        db.insertOwnedRows("u-keep")
        db.insertOwnedRows("u-gone")

        assertTrue(db.deleteUser("u-gone"))

        for ((table, id) in listOf("workout_templates" to "t-u-gone", "friends" to "f-u-gone")) {
            val r = db.row(table, id)!!
            assertNotNull(r.deletedAtMs, "$table row of the removed lifter is deleted")
            assertTrue(r.dirty, "$table row is marked for sync")
            assertTrue(r.updatedAtMs > 1, "$table row's stamp moved so the deletion wins on the peer")
        }
        assertEquals(Row(null, 1, false), db.row("workout_templates", "t-u-keep"), "the other lifter's routine is untouched")
        assertEquals(Row(null, 1, false), db.row("friends", "f-u-keep"), "the other lifter's friend is untouched")
        assertEquals(setOf("t-u-keep"), templateIds(db))

        val push = db.collectSyncPushRequest()
        assertEquals(listOf("t-u-gone"), push.templates.map { it.id })
        assertNotNull(push.templates.single().deletedAtMs)
        assertEquals(listOf("f-u-gone"), push.friends.map { it.id })
        assertNotNull(push.friends.single().deletedAtMs)
        db.close()
    }

    @Test
    fun `the routine list hides a removed lifter's routines even before the sweep`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone", deletedAtMs = 5)
        db.insertOwnedRows("u-keep")
        db.insertOwnedRows("u-gone")

        assertEquals(setOf("t-u-keep"), templateIds(db))
        assertTrue(db.listTemplates("u-gone").isEmpty())
        assertNull(db.row("workout_templates", "t-u-gone")!!.deletedAtMs, "listing alone changes nothing")
        db.close()
    }

    @Test
    fun `the orphan sweep flags left-behind rows once and is idempotent`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone", deletedAtMs = 5)
        db.insertOwnedRows("u-keep")
        db.insertOwnedRows("u-gone")

        assertEquals(2, db.sweepOrphanedLifterRows())
        val tpl = db.row("workout_templates", "t-u-gone")!!
        val friend = db.row("friends", "f-u-gone")!!
        assertNotNull(tpl.deletedAtMs)
        assertTrue(tpl.dirty)
        assertNotNull(friend.deletedAtMs)
        assertTrue(friend.dirty)
        assertEquals(Row(null, 1, false), db.row("workout_templates", "t-u-keep"))

        assertEquals(0, db.sweepOrphanedLifterRows(), "a second sweep finds nothing")
        assertEquals(tpl, db.row("workout_templates", "t-u-gone"), "and leaves the flagged rows as they were")
        assertEquals(friend, db.row("friends", "f-u-gone"))
        db.close()
    }

    @Test
    fun `opening the database sweeps routines a lifter removed by an older version left behind`() = runBlocking {
        val dir = Files.createTempDirectory("swonal-orphan-sweep-").toFile()
        try {
            val path = dir.resolve("swonal.db").path
            val old = SwonalDatabase(path)
            old.insertUser("u-keep")
            old.insertUser("u-gone", deletedAtMs = 5)
            old.insertOwnedRows("u-keep")
            old.insertOwnedRows("u-gone")
            old.close()

            val reopened = SwonalDatabase(path)
            val tpl = reopened.row("workout_templates", "t-u-gone")!!
            assertNotNull(tpl.deletedAtMs)
            assertTrue(tpl.dirty)
            assertNotNull(reopened.row("friends", "f-u-gone")!!.deletedAtMs)
            assertEquals(Row(null, 1, false), reopened.row("workout_templates", "t-u-keep"))
            assertEquals(listOf("t-u-gone"), reopened.collectSyncPushRequest().templates.map { it.id })
            reopened.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a pull bringing a lifter's deletion and their live routine ends with the routine deleted`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone")
        db.insertOwnedRows("u-keep")

        val pulledUser = StoredUserSyncRecord(
            id = "u-gone", name = "u-gone", avatarColor = "#3B82F6", preferredMusicProvider = "spotify",
            themeMode = "dark", accentColor = "#00F0FF", weightUnit = "LB",
            createdAt = "x", updatedAt = "x", updatedAtMs = 100, deletedAtMs = 100
        )
        // A peer without the cascade still has the routine and friend live.
        db.applyPulledSync(
            SyncPullResponse(
                serverTimeMs = 200,
                users = listOf(pulledUser),
                templates = listOf(StoredTemplateSyncRecord(id = "t-u-gone", userId = "u-gone", name = "Old", updatedAtMs = 90)),
                friends = listOf(
                    StoredFriendRecord(
                        id = "f-u-gone", userId = "u-gone", npub = "npub-x", pubkeyHex = "hex-x",
                        displayName = "Friend", updatedAtMs = 90
                    )
                )
            )
        )

        assertEquals(setOf("t-u-keep"), templateIds(db))
        val tpl = db.row("workout_templates", "t-u-gone")!!
        assertNotNull(tpl.deletedAtMs, "the pulled routine is deleted, not just hidden")
        assertTrue(tpl.dirty, "and goes back to the peer as deleted")
        assertNotNull(db.row("friends", "f-u-gone")!!.deletedAtMs)
        assertEquals(Row(null, 1, false), db.row("workout_templates", "t-u-keep"))
        db.close()
    }

    @Test
    fun `a pulled lifter deletion that loses to a newer unsynced local edit leaves their routines and friends live`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-edited")
        db.insertOwnedRows("u-edited")
        // Renamed here after the peer deleted the lifter, not pushed yet: the local row wins.
        db.exec("UPDATE users SET name = 'Renamed', updated_at_ms = 500, dirty_sync = 1 WHERE id = 'u-edited'")

        db.applyPulledSync(
            SyncPullResponse(
                serverTimeMs = 600,
                users = listOf(
                    StoredUserSyncRecord(
                        id = "u-edited", name = "u-edited", avatarColor = "#3B82F6", preferredMusicProvider = "spotify",
                        themeMode = "dark", accentColor = "#00F0FF", weightUnit = "LB",
                        createdAt = "x", updatedAt = "x", updatedAtMs = 100, deletedAtMs = 100
                    )
                )
            )
        )

        assertNull(db.row("users", "u-edited")!!.deletedAtMs, "the newer local lifter row wins")
        assertEquals(Row(null, 1, false), db.row("workout_templates", "t-u-edited"), "their routine stays live and untouched")
        assertEquals(Row(null, 1, false), db.row("friends", "f-u-edited"), "their friend stays live and untouched")
        assertEquals(setOf("t-u-edited"), templateIds(db))
        db.close()
    }

    /** Every stored value of [table], row by row. */
    private fun SwonalDatabase.dump(table: String): List<List<String?>> = runBlocking {
        withDb { c ->
            c.prepare("SELECT * FROM $table ORDER BY id").useStmt { s ->
                buildList { while (s.step()) add(List(s.getColumnCount()) { i -> if (s.isNull(i)) null else s.getText(i) }) }
            }
        }
    }

    @Test
    fun `a lifter's deletion still waiting to be pushed is not swept, only hidden`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone", deletedAtMs = 5)
        db.exec("UPDATE users SET dirty_sync = 1 WHERE id = 'u-gone'")
        db.insertOwnedRows("u-gone")

        assertEquals(0, db.sweepOrphanedLifterRows(), "a server may still keep this lifter")
        assertEquals(Row(null, 1, false), db.row("workout_templates", "t-u-gone"))
        assertEquals(Row(null, 1, false), db.row("friends", "f-u-gone"))
        assertTrue(templateIds(db).isEmpty())

        db.exec("UPDATE users SET dirty_sync = 0 WHERE id = 'u-gone'")
        assertEquals(2, db.sweepOrphanedLifterRows(), "swept once the deletion is pushed")
        db.close()
    }

    @Test
    fun `rows whose owner is not on this kiosk are neither deleted nor hidden`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone", deletedAtMs = 5)
        // No way in under foreign keys; a damaged or hand-edited database must still lose nothing.
        db.withDb { c -> c.execSQL("PRAGMA foreign_keys = OFF") }
        db.insertOwnedRows("u-unknown")
        db.withDb { c -> c.execSQL("PRAGMA foreign_keys = ON") }

        assertEquals(0, db.sweepOrphanedLifterRows())
        assertEquals(Row(null, 1, false), db.row("workout_templates", "t-u-unknown"))
        assertEquals(Row(null, 1, false), db.row("friends", "f-u-unknown"))
        assertEquals(setOf("t-u-unknown"), templateIds(db))
        db.close()
    }

    @Test
    fun `the deletion of a routine stamped ahead of this clock still wins`() = runBlocking {
        val db = memoryDb()
        val ahead = System.currentTimeMillis() + 3_600_000
        db.insertUser("u-keep")
        db.insertUser("u-gone")
        db.insertUser("u-old", deletedAtMs = 5)
        db.insertOwnedRows("u-gone")
        db.insertOwnedRows("u-old")
        db.exec("UPDATE workout_templates SET updated_at_ms = $ahead")

        assertTrue(db.deleteUser("u-gone"))
        db.sweepOrphanedLifterRows()

        assertEquals(ahead + 1, db.row("workout_templates", "t-u-gone")!!.updatedAtMs)
        assertEquals(ahead + 1, db.row("workout_templates", "t-u-old")!!.updatedAtMs)
        db.close()
    }

    @Test
    fun `removing a lifter leaves workout history as it was`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone")
        db.insertOwnedRows("u-gone")
        db.exec(
            "INSERT INTO exercises(id, name, muscle_group, updated_at_ms) VALUES ('ex', 'Press', 'Chest', 1)"
        )
        // The removed lifter's workout from their routine, with a set of their Work-In partner in it.
        db.exec(
            "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, total_volume, updated_at_ms) " +
                "VALUES ('s', 'u-gone', 't-u-gone', 'x', 'x', 100, 1)"
        )
        for ((id, lifter) in listOf("l-own" to "u-gone", "l-partner" to "u-keep")) {
            db.exec(
                "INSERT INTO set_logs(id, session_id, exercise_id, set_number, weight_lb, reps_completed, volume_lb, " +
                    "timestamp, updated_at_ms, user_id) VALUES ('$id', 's', 'ex', 1, 10, 5, 50, 'x', 1, '$lifter')"
            )
        }
        val sessions = db.dump("workout_sessions")
        val sets = db.dump("set_logs")

        assertTrue(db.deleteUser("u-gone"))
        db.exec("UPDATE users SET dirty_sync = 0")
        db.sweepOrphanedLifterRows()

        assertEquals(sessions, db.dump("workout_sessions"))
        assertEquals(sets, db.dump("set_logs"))
        db.close()
    }

    @Test
    fun `a removed lifter's training program is kept, and still restores with its deleted workouts`() = runBlocking {
        val db = memoryDb()
        db.insertUser("u-keep")
        db.insertUser("u-gone")
        db.insertOwnedRows("u-gone")
        val program = db.createProgram(TrainingProgram("u-gone", "Block", listOf(listOf("t-u-gone"))))
        val before = db.dump("training_programs")

        assertTrue(db.deleteUser("u-gone"))

        assertEquals(before, db.dump("training_programs"))
        val push = db.collectSyncPushRequest()
        assertEquals(listOf(program.id), push.programs.map { it.id })
        assertNotNull(push.templates.single { it.id == "t-u-gone" }.deletedAtMs)

        // Onto an empty database, as a new kiosk or a restored server would get it.
        val other = memoryDb()
        other.applyPulledSync(
            SyncPullResponse(serverTimeMs = 1, users = push.users, templates = push.templates, programs = push.programs)
        )
        assertEquals(listOf(program.id), other.listPrograms("u-gone").map { it.id })
        other.close()
        db.close()
    }
}
