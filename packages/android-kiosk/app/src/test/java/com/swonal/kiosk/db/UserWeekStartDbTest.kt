package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Calendar

/** Per-profile week start: migration, edits, sync push/pull and the restore bundle. */
class UserWeekStartDbTest {

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `an older install gets week_start unset and keeps it unset until edited`() = runBlocking {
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
            execSQL("INSERT INTO users(id, name, created_at, updated_at, updated_at_ms) VALUES ('u-old', 'Old', 'x', 'x', 1)")
            close()
        }
        val db = SwonalDatabase(path)
        try {
            assertNull(db.getUserById("u-old")!!.weekStart)
            db.updateUser("u-old", weightUnit = "KG")
            assertNull(db.getUserById("u-old")!!.weekStart)
            val updated = db.updateUser("u-old", weekStart = Calendar.MONDAY)!!
            assertEquals(Calendar.MONDAY, updated.weekStart)
            assertEquals(Calendar.MONDAY, db.listUsers().single().weekStart)
        } finally {
            db.close()
        }
    }

    @Test
    fun `week start syncs both ways and a pull without it keeps the local value`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            // A new profile stores none, as on the server: each device shows its region's first day.
            val created = db.createUser("Lifter")
            assertNull(created.weekStart)
            assertNull(db.getUserById(created.id)!!.weekStart)
            assertNull(db.collectSyncPushRequest().users.single { it.id == created.id }.weekStart)

            db.updateUser(created.id, weekStart = Calendar.MONDAY)
            val pushed = db.collectSyncPushRequest().users.single { it.id == created.id }
            assertEquals(Calendar.MONDAY, pushed.weekStart)

            // Older server: newer row without weekStart -> other fields win, local week start kept.
            val oldServer = """{"serverTimeMs":1,"users":[{"id":"${created.id}","name":"Renamed","avatarColor":"#111111","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#111111","weightUnit":"KG","createdAt":"","updatedAt":"","updatedAtMs":${Long.MAX_VALUE / 2}}]}"""
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), oldServer))
            val kept = db.getUserById(created.id)!!
            assertEquals("Renamed", kept.name)
            assertEquals(Calendar.MONDAY, kept.weekStart)

            // Newer server copy with a week start wins.
            val newServer = oldServer.replace("\"updatedAtMs\":${Long.MAX_VALUE / 2}", "\"updatedAtMs\":${Long.MAX_VALUE / 2 + 1},\"weekStart\":1")
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), newServer))
            assertEquals(Calendar.SUNDAY, db.getUserById(created.id)!!.weekStart)

            // A new user pulled from the server, and the restore bundle carries it.
            val other = newServer.replace(created.id, "srv-user").replace("\"weekStart\":1", "\"weekStart\":2")
            db.applyPulledSync(SwonalJson.decodeFromString(SyncPullResponse.serializer(), other))
            assertEquals(Calendar.MONDAY, db.getUserById("srv-user")!!.weekStart)
            val bundle = db.exportRestoreBundle()
            assertEquals(Calendar.SUNDAY, bundle.users.single { it.id == created.id }.weekStart)
            assertEquals(Calendar.MONDAY, bundle.users.single { it.id == "srv-user" }.weekStart)
        } finally {
            db.close()
        }
    }

    @Test
    fun `an out-of-range week start from a backup is never stored or pushed`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val created = db.createUser("Lifter")
            db.updateUser(created.id, weekStart = Calendar.MONDAY)
            fun pull(id: String, weekStart: Int, updatedAtMs: Long) = SwonalJson.decodeFromString(
                SyncPullResponse.serializer(),
                """{"serverTimeMs":1,"users":[{"id":"$id","name":"Restored","avatarColor":"#111111","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#111111","weightUnit":"LB","createdAt":"","updatedAt":"","updatedAtMs":$updatedAtMs,"weekStart":$weekStart}]}"""
            )
            // A newer row with weekStart 9 (e.g. an edited JSON backup): other fields win, the local day stays.
            db.applyPulledSync(pull(created.id, 9, Long.MAX_VALUE / 2))
            assertEquals("Restored", db.getUserById(created.id)!!.name)
            assertEquals(Calendar.MONDAY, db.getUserById(created.id)!!.weekStart)
            // A new profile with weekStart 0 is created with none (the region default).
            db.applyPulledSync(pull("restored-user", 0, 1))
            assertNull(db.getUserById("restored-user")!!.weekStart)

            // An invalid value already stored (older build) is sent as missing, so the server keeps its own.
            db.withDb { c -> c.execSQL("UPDATE users SET week_start = 9 WHERE id = '${created.id}'") }
            db.updateUser(created.id, name = "Edited")
            val pushed = db.collectSyncPushRequest().users.single { it.id == created.id }
            assertEquals("Edited", pushed.name)
            assertNull(pushed.weekStart)
        } finally {
            db.close()
        }
    }
}
