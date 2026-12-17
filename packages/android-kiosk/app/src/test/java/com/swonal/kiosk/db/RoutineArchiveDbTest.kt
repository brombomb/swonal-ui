package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.ArchivedFilter
import com.swonal.kiosk.model.RoutineSort
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Archived routines: migration, archive/restore, list filter + sort, and sync both ways. */
class RoutineArchiveDbTest {

    @TempDir
    lateinit var tempDir: Path

    private fun exec(db: SwonalDatabase, sql: String) = runBlocking { db.withTx { c -> c.execSQL(sql) } }

    /** archived_at_ms, dirty_sync and updated_at_ms as stored. */
    private fun stored(db: SwonalDatabase, id: String): Triple<Long?, Int, Long> = runBlocking {
        db.withDb { c ->
            c.prepare("SELECT archived_at_ms, dirty_sync, updated_at_ms FROM workout_templates WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                check(s.step())
                Triple(db.getNullableLong(s, 0), s.getInt(1), s.getLong(2))
            }
        }
    }

    private fun template(id: String, userId: String, extra: String = "") = SwonalJson.decodeFromString(
        StoredTemplateSyncRecord.serializer(),
        """{"id":"$id","userId":"$userId","name":"Pulled $id","blocksJson":"[]","updatedAtMs":${System.currentTimeMillis() + 60_000}$extra}"""
    )

    @Test
    fun `an older install gets archived_at_ms unset, so every routine reads as not archived`() = runBlocking {
        val path = tempDir.resolve("old.db").toFile().absolutePath
        BundledSQLiteDriver().open(path).apply {
            execSQL(
                """
                CREATE TABLE users (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, avatar_color TEXT NOT NULL DEFAULT '#3B82F6',
                    preferred_music_provider TEXT NOT NULL DEFAULT 'spotify', theme_mode TEXT NOT NULL DEFAULT 'dark',
                    accent_color TEXT NOT NULL DEFAULT '#00F0FF', weight_unit TEXT NOT NULL DEFAULT 'LB',
                    nostr_priv_key_enc TEXT, nostr_pub_key_hex TEXT, nostr_npub TEXT, nostr_relays_json TEXT,
                    share_workouts INTEGER NOT NULL DEFAULT 1, demo_pip_enabled INTEGER NOT NULL DEFAULT 1,
                    created_at TEXT NOT NULL, updated_at TEXT NOT NULL, updated_at_ms INTEGER NOT NULL,
                    deleted_at_ms INTEGER, dirty_sync INTEGER NOT NULL DEFAULT 0
                );
                """.trimIndent()
            )
            execSQL(
                """
                CREATE TABLE workout_templates (
                    id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    name TEXT NOT NULL, description TEXT, blocks_json TEXT NOT NULL, schedule_days_json TEXT,
                    created_at TEXT NOT NULL, updated_at TEXT NOT NULL, updated_at_ms INTEGER NOT NULL,
                    deleted_at_ms INTEGER, dirty_sync INTEGER NOT NULL DEFAULT 0
                );
                """.trimIndent()
            )
            execSQL("INSERT INTO users(id, name, created_at, updated_at, updated_at_ms) VALUES ('u1', 'Old', 'x', 'x', 1)")
            execSQL(
                "INSERT INTO workout_templates(id, user_id, name, blocks_json, created_at, updated_at, updated_at_ms) " +
                    "VALUES ('t-old', 'u1', 'Old routine', '[]', '2026-01-01T00:00:00.000Z', '2026-01-01T00:00:00.000Z', 1)"
            )
            close()
        }
        val db = SwonalDatabase(path)
        try {
            val tpl = db.listTemplates().single()
            assertEquals("Old routine", tpl.name)
            assertNull(tpl.archivedAt)
            assertNull(tpl.lastCompletedAt)
            assertEquals(Triple<Long?, Int, Long>(null, 0, 1L), stored(db, "t-old"))
            // The column works: archive the old routine.
            assertNotNull(db.setTemplateArchived("t-old", true)?.archivedAt)
        } finally {
            db.close()
        }
    }

    @Test
    fun `archive and restore keep the routine, mark it for sync, and keep the first archive time`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val tpl = db.createTemplate(user.id, "One-off", null, emptyList(), scheduleDays = listOf(1, 3))
            exec(db, "UPDATE workout_templates SET dirty_sync = 0, updated_at_ms = 5")

            val archived = db.setTemplateArchived(tpl.id, true)!!
            assertNotNull(archived.archivedAt)
            assertEquals(listOf(1, 3), archived.scheduleDays)
            val (archivedMs, dirty, updatedMs) = stored(db, tpl.id)
            assertNotNull(archivedMs)
            assertEquals(1, dirty)
            assertTrue(updatedMs > 5)
            // Still there for starting / queueing (getTemplateById) and for the exercise guard.
            assertEquals(archived.archivedAt, db.getTemplateById(tpl.id)?.archivedAt)

            // Archiving again changes nothing.
            exec(db, "UPDATE workout_templates SET dirty_sync = 0")
            assertEquals(archived.archivedAt, db.setTemplateArchived(tpl.id, true)?.archivedAt)
            assertEquals(archivedMs, stored(db, tpl.id).first)
            assertEquals(0, stored(db, tpl.id).second)

            val restored = db.setTemplateArchived(tpl.id, false)!!
            assertNull(restored.archivedAt)
            assertEquals(listOf(1, 3), restored.scheduleDays)
            assertNull(stored(db, tpl.id).first)
            assertEquals(1, stored(db, tpl.id).second)

            assertNull(db.setTemplateArchived("missing", true))
            db.deleteTemplate(tpl.id)
            assertNull(db.setTemplateArchived(tpl.id, true))
        } finally {
            db.close()
        }
    }

    @Test
    fun `lists filter by archive state and sort newest, recently done or by name`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val older = db.createTemplate(user.id, "older routine", null, emptyList())
            val zulu = db.createTemplate(user.id, "Zulu routine", null, emptyList())
            val newer = db.createTemplate(user.id, "Newer routine", null, emptyList())
            exec(db, "UPDATE workout_templates SET created_at = '2026-12-01T00:00:00.000Z' WHERE id = '${older.id}'")
            exec(db, "UPDATE workout_templates SET created_at = '2026-12-02T00:00:00.000Z' WHERE id = '${zulu.id}'")
            exec(db, "UPDATE workout_templates SET created_at = '2026-12-03T00:00:00.000Z' WHERE id = '${newer.id}'")
            // older done most recently, zulu earlier, newer only started (not completed).
            for ((id, tplId, done) in listOf(
                Triple("s1", older.id, "'2026-12-04T10:00:00.000Z'"),
                Triple("s2", zulu.id, "'2026-12-03T10:00:00.000Z'"),
                Triple("s3", zulu.id, "'2026-12-02T10:00:00.000Z'"),
                Triple("s4", newer.id, "NULL")
            )) {
                exec(
                    db,
                    "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms) " +
                        "VALUES ('$id', '${user.id}', '$tplId', '2026-12-01T00:00:00.000Z', $done, 1)"
                )
            }

            val all = db.listTemplates(user.id)
            assertEquals(listOf(newer.id, zulu.id, older.id), all.map { it.id })
            assertEquals("2026-12-03T10:00:00.000Z", all.first { it.id == zulu.id }.lastCompletedAt)
            assertNull(all.first { it.id == newer.id }.lastCompletedAt)

            assertEquals(
                listOf(older.id, zulu.id, newer.id),
                db.listTemplates(user.id, sort = RoutineSort.RECENT).map { it.id }
            )
            assertEquals(
                listOf("Newer routine", "older routine", "Zulu routine"),
                db.listTemplates(user.id, sort = RoutineSort.NAME).map { it.name }
            )

            db.setTemplateArchived(zulu.id, true)
            assertEquals(listOf(newer.id, older.id), db.listTemplates(user.id, ArchivedFilter.EXCLUDE).map { it.id })
            assertEquals(listOf(zulu.id), db.listTemplates(user.id, ArchivedFilter.ONLY).map { it.id })
            assertEquals(3, db.listTemplates(user.id).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a workout deleted in History isn't a routine's last finish`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val tpl = db.createTemplate(user.id, "Routine", null, emptyList())
            exec(
                db,
                "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms) " +
                    "VALUES ('kept', '${user.id}', '${tpl.id}', '2026-12-03T09:00:00.000Z', '2026-12-03T10:00:00.000Z', 1)"
            )
            exec(
                db,
                "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms, deleted_at_ms) " +
                    "VALUES ('gone', '${user.id}', '${tpl.id}', '2026-12-04T09:00:00.000Z', '2026-12-04T10:00:00.000Z', 2, 2)"
            )
            assertEquals("2026-12-03T10:00:00.000Z", db.listTemplates(user.id).single().lastCompletedAt)
            assertEquals("2026-12-03T10:00:00.000Z", db.getTemplateById(tpl.id)?.lastCompletedAt)
        } finally {
            db.close()
        }
    }

    @Test
    fun `edit and archive results keep lastCompletedAt, so a list entry replaced with one stays Recently done`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val tpl = db.createTemplate(user.id, "Done routine", null, emptyList())
            exec(
                db,
                "INSERT INTO workout_sessions(id, user_id, template_id, started_at, completed_at, updated_at_ms) " +
                    "VALUES ('s1', '${user.id}', '${tpl.id}', '2026-12-04T09:00:00.000Z', '2026-12-04T10:00:00.000Z', 1)"
            )
            val done = "2026-12-04T10:00:00.000Z"
            // A schedule change (what SwonalRepository.updateTemplateSchedule puts back in the list).
            assertEquals(done, db.updateTemplate(tpl.id, scheduleDays = listOf(1, 3))?.lastCompletedAt)
            assertEquals(done, db.setTemplateArchived(tpl.id, true)?.lastCompletedAt)
            // Already archived: returned unchanged, still with the time.
            assertEquals(done, db.setTemplateArchived(tpl.id, true)?.lastCompletedAt)
            assertEquals(done, db.setTemplateArchived(tpl.id, false)?.lastCompletedAt)
            assertEquals(done, db.getTemplateById(tpl.id)?.lastCompletedAt)
            // Never done: still null.
            val fresh = db.createTemplate(user.id, "Fresh", null, emptyList())
            assertNull(db.updateTemplate(fresh.id, name = "Fresh 2")?.lastCompletedAt)
        } finally {
            db.close()
        }
    }

    @Test
    fun `pushes and restore bundles carry the stored value, never the unknown marker`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val kept = db.createTemplate(user.id, "Kept", null, emptyList())
            val archived = db.createTemplate(user.id, "Archived", null, emptyList())
            db.setTemplateArchived(archived.id, true)

            val pushed = db.collectSyncPushRequest().templates.associateBy { it.id }
            assertNull(pushed.getValue(kept.id).archivedAtMs)
            assertEquals(stored(db, archived.id).first, pushed.getValue(archived.id).archivedAtMs)
            // On the wire: an explicit null for "not archived" (so the server un-archives), not absent.
            val wire = SwonalJson.encodeToString(StoredTemplateSyncRecord.serializer(), pushed.getValue(kept.id))
            assertTrue(wire.contains(""""archivedAtMs":null"""), wire)

            val bundle = db.exportRestoreBundle().templates.associateBy { it.id }
            assertNull(bundle.getValue(kept.id).archivedAtMs)
            assertEquals(stored(db, archived.id).first, bundle.getValue(archived.id).archivedAtMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `pulls apply archivedAtMs, but a sender that predates archiving keeps the local value`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val tpl = db.createTemplate(user.id, "Synced", null, emptyList())
            exec(db, "UPDATE workout_templates SET dirty_sync = 0, updated_at_ms = 1")
            val archivedMs = IsoTime.parseUtcMs("2026-12-04T12:00:00.000Z")

            // A newer server row that is archived.
            db.applyPulledSync(SyncPullResponse(templates = listOf(template(tpl.id, user.id, ""","archivedAtMs":$archivedMs"""))))
            assertEquals(archivedMs, stored(db, tpl.id).first)
            assertEquals("Pulled ${tpl.id}", db.getTemplateById(tpl.id)?.name)

            // An old server (no archivedAtMs) renames it: the name changes, the archive stays.
            val old = template(tpl.id, user.id).copy(name = "Renamed on an old server")
            assertEquals(StoredTemplateSyncRecord.ARCHIVED_UNKNOWN, old.archivedAtMs)
            db.applyPulledSync(SyncPullResponse(templates = listOf(old)))
            assertEquals("Renamed on an old server", db.getTemplateById(tpl.id)?.name)
            assertEquals(archivedMs, stored(db, tpl.id).first)

            // A losing (older) row changes nothing, archive included.
            db.applyPulledSync(
                SyncPullResponse(
                    templates = listOf(template(tpl.id, user.id, ""","archivedAtMs":null""").copy(updatedAtMs = 2))
                )
            )
            assertEquals(archivedMs, stored(db, tpl.id).first)

            // An explicit null from a newer row restores it.
            db.applyPulledSync(SyncPullResponse(templates = listOf(template(tpl.id, user.id, ""","archivedAtMs":null"""))))
            assertNull(stored(db, tpl.id).first)

            // A new row from an old server arrives not archived (never as the -1 marker).
            db.applyPulledSync(SyncPullResponse(templates = listOf(template("t-new", user.id))))
            assertNull(stored(db, "t-new").first)
            assertFalse(db.listTemplates().any { it.archivedAt != null })
        } finally {
            db.close()
        }
    }
}
