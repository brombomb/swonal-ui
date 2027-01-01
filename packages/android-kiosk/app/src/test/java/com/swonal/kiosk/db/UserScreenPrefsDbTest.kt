package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.CardMode
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutCard
import com.swonal.kiosk.model.WorkoutLayoutCodec
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Per-profile Workout Screen layout in the users table: the migration, edits with their own revision,
 * the one-time move from SharedPreferences, sync push/pull (merged by the layout's own revision; an
 * older peer never wipes it; an unrelated profile edit never reverts it) and the restore bundle.
 */
class UserScreenPrefsDbTest {

    @TempDir
    lateinit var tempDir: Path

    private val hidden = """{"v":1,"cards":{"upNext":{"mode":"hidden"}}}"""
    private val compact = """{"v":1,"cards":{"upNext":{"mode":"compact"},"audio":{"mode":"button"}}}"""

    private data class Row(val dirty: Boolean, val revision: Long, val layoutRevision: Long?)

    private fun row(db: SwonalDatabase, id: String): Row = runBlocking {
        db.withDb { c ->
            c.prepare("SELECT dirty_sync, updated_at_ms, screen_prefs_updated_at_ms FROM users WHERE id = ?").useStmt { s ->
                s.bindText(1, id)
                s.step()
                Row(s.getInt(0) != 0, s.getLong(1), db.getNullableLong(s, 2))
            }
        }
    }

    private fun clean(db: SwonalDatabase) = runBlocking { db.withDb { c -> c.execSQL("UPDATE users SET dirty_sync = 0") } }

    /** A server's pull with one profile; [supported] = the server keeps the field (screenPrefsSync). */
    private fun pull(
        id: String,
        updatedAtMs: Long,
        name: String = "Server",
        screenPrefs: String? = null,
        layoutAt: Long? = null,
        supported: Boolean = true
    ): SyncPullResponse {
        val field = (screenPrefs?.let { ""","screenPrefs":$it""" } ?: "") + (layoutAt?.let { ""","screenPrefsUpdatedAtMs":$it""" } ?: "")
        return SwonalJson.decodeFromString(
            SyncPullResponse.serializer(),
            """{"serverTimeMs":1,"screenPrefsSync":$supported,"users":[{"id":"$id","name":"$name","avatarColor":"#111111","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#111111","weightUnit":"LB","createdAt":"","updatedAt":"","updatedAtMs":$updatedAtMs$field}]}"""
        )
    }

    @Test
    fun `an older install gets the columns empty, and an edit stores it`() = runBlocking {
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
                    deleted_at_ms INTEGER, dirty_sync INTEGER NOT NULL DEFAULT 0, week_start INTEGER
                );
                """.trimIndent()
            )
            execSQL("INSERT INTO users(id, name, created_at, updated_at, updated_at_ms) VALUES ('u-old', 'Old', 'x', 'x', 1)")
            close()
        }
        val db = SwonalDatabase(path)
        try {
            assertNull(db.getScreenPrefsJson("u-old"))
            assertTrue(db.screenPrefsJsonByUser().isEmpty())
            assertEquals(hidden, db.updateScreenPrefsJson("u-old") { hidden })
            assertEquals(mapOf("u-old" to hidden), db.screenPrefsJsonByUser())
            assertTrue(row(db, "u-old").layoutRevision!! > 1)
        } finally {
            db.close()
        }
    }

    @Test
    fun `newly created lifters start with cableBars hidden while legacy profiles keep them shown`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val newId = db.createUser("New Lifter").id
            val stored = db.getScreenPrefsJson(newId)
            assertEquals("""{"v":1,"cards":{"cableBars":{"mode":"hidden"}}}""", stored)
            assertEquals(CardMode.HIDDEN, WorkoutLayoutCodec.decode(stored).modeOf(WorkoutCard.CABLE_BARS))
            assertTrue(row(db, newId).layoutRevision!! > 0L)

            val legacyId = db.createUser("Legacy Lifter", screenPrefsJson = null).id
            assertNull(db.getScreenPrefsJson(legacyId))
            assertEquals(CardMode.SHOWN, WorkoutLayoutCodec.decode(db.getScreenPrefsJson(legacyId)).modeOf(WorkoutCard.CABLE_BARS))
        } finally {
            db.close()
        }
    }

    @Test
    fun `an edit gets its own later revision and is marked for sync, the profile's revision untouched`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val id = db.createUser("Lifter", screenPrefsJson = null).id
            clean(db)
            val before = row(db, id)

            assertEquals(hidden, db.updateScreenPrefsJson(id) { stored -> assertNull(stored); hidden })
            val first = row(db, id)
            assertTrue(first.dirty)
            assertEquals(before.revision, first.revision)
            assertTrue(first.layoutRevision!! >= System.currentTimeMillis() - 60_000)

            // A stored revision ahead of this clock (a server's, or a clock that jumped back): the next is still later.
            val ahead = System.currentTimeMillis() + 3_600_000
            db.withDb { c -> c.execSQL("UPDATE users SET screen_prefs_updated_at_ms = $ahead") }
            db.updateScreenPrefsJson(id) { compact }
            assertEquals(ahead + 1, row(db, id).layoutRevision)

            // The same value again: no new revision.
            clean(db)
            assertEquals(compact, db.updateScreenPrefsJson(id) { compact })
            assertEquals(Row(false, before.revision, ahead + 1), row(db, id))

            // Not a Workout Screen value, or no such profile: nothing stored.
            assertNull(db.updateScreenPrefsJson(id) { """{"cards":{}}""" })
            assertNull(db.updateScreenPrefsJson("nobody") { hidden })
            assertEquals(compact, db.getScreenPrefsJson(id))

            // Reset is stored as an empty value (not NULL), so it reaches the other devices.
            assertEquals("""{"v":1,"cards":{}}""", db.updateScreenPrefsJson(id) { """{"v":1,"cards":{}}""" })
        } finally {
            db.close()
        }
    }

    @Test
    fun `it syncs both ways by its own revision, and a pull without it keeps the local value`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val id = db.createUser("Lifter", screenPrefsJson = null).id
            // Never set: pushed as missing (no revision either), so the server keeps whatever it has.
            db.collectSyncPushRequest().users.single { it.id == id }.let {
                assertNull(it.screenPrefs)
                assertNull(it.screenPrefsUpdatedAtMs)
            }

            db.updateScreenPrefsJson(id) { hidden }
            val local = row(db, id).layoutRevision!!
            val pushed = db.collectSyncPushRequest().users.single { it.id == id }
            assertEquals(hidden, pushed.screenPrefs.toString())
            assertEquals(local, pushed.screenPrefsUpdatedAtMs)
            // On the wire it is a JSON object, not a string.
            val wire = SwonalJson.parseToJsonElement(SwonalJson.encodeToString(db.collectSyncPushRequest())).jsonObject
            assertTrue(wire.toString().contains(""""screenPrefs":$hidden"""), wire.toString())

            // Older server: a newer copy of the profile without the field. Its other fields win, the layout stays.
            val newer = Long.MAX_VALUE / 4
            db.applyPulledSync(pull(id, newer, name = "Renamed", supported = false))
            assertEquals("Renamed", db.getUserById(id)!!.name)
            assertEquals(hidden, db.getScreenPrefsJson(id))

            // A newer layout revision wins, whatever the profile's revision; an older one doesn't.
            db.applyPulledSync(pull(id, 5, screenPrefs = compact, layoutAt = local + 1))
            assertEquals(compact, db.getScreenPrefsJson(id))
            assertEquals("Renamed", db.getUserById(id)!!.name, "an older copy of the profile doesn't win")
            db.applyPulledSync(pull(id, newer + 1, name = "Again", screenPrefs = hidden, layoutAt = local))
            assertEquals("Again", db.getUserById(id)!!.name)
            assertEquals(compact, db.getScreenPrefsJson(id))
            // Equal revisions, different values (two writers stamped the same one): the server's copy wins, so both
            // sides settle on it (the server refuses an equal-revision push).
            db.applyPulledSync(pull(id, newer + 2, screenPrefs = hidden, layoutAt = local + 1))
            assertEquals(hidden, db.getScreenPrefsJson(id))
            assertEquals(local + 1, row(db, id).layoutRevision)
            assertFalse(row(db, id).dirty, "settled on the server's copy: nothing to send")
            db.applyPulledSync(pull(id, newer + 3, screenPrefs = compact, layoutAt = local + 1))
            assertEquals(compact, db.getScreenPrefsJson(id))

            // A value that isn't a Workout Screen value (wrong shape, a string, too big) is ignored, the rest applies.
            db.applyPulledSync(pull(id, newer + 4, name = "Odd", screenPrefs = """{"v":1,"cards":[]}""", layoutAt = newer))
            db.applyPulledSync(pull(id, newer + 4, name = "Odd", screenPrefs = SwonalJson.encodeToString(hidden), layoutAt = newer))
            db.applyPulledSync(pull(id, newer + 5, name = "Odd", screenPrefs = """{"v":1,"cards":{"x":"${"a".repeat(5000)}"}}""", layoutAt = newer))
            assertEquals("Odd", db.getUserById(id)!!.name)
            assertEquals(compact, db.getScreenPrefsJson(id))

            // A pulled value a little over the server's cap (the two sides can count the same value differently) is
            // still taken: the kiosk allows headroom over MAX_CHARS on pull.
            val nearCap = """{"v":1,"cards":{"x":"${"é".repeat(4050)}"},"pad":"${"/".repeat(60)}"}"""
            assertTrue(nearCap.length in (WorkoutLayoutCodec.MAX_CHARS + 1)..WorkoutLayoutCodec.MAX_WIRE_CHARS)
            db.applyPulledSync(pull(id, newer + 6, screenPrefs = nearCap, layoutAt = local + 10))
            assertEquals(nearCap, db.getScreenPrefsJson(id))

            // Cards and modes this version doesn't know pass through: stored, pushed back and exported as they came.
            val newerKiosk = """{"v":1,"cards":{"heartRate":{"mode":"compact","slot":"topBar"},"upNext":{"mode":"hidden"}}}"""
            db.applyPulledSync(pull(id, newer + 7, screenPrefs = newerKiosk, layoutAt = local + 20))
            assertEquals(newerKiosk, db.getScreenPrefsJson(id))
            db.withDb { c -> c.execSQL("UPDATE users SET dirty_sync = 1 WHERE id = '$id'") }
            assertEquals(newerKiosk, db.collectSyncPushRequest().users.single { it.id == id }.screenPrefs.toString())
            db.exportRestoreBundle().users.single { it.id == id }.let {
                assertEquals(newerKiosk, it.screenPrefs.toString())
                assertEquals(local + 20, it.screenPrefsUpdatedAtMs)
            }

            // A profile new to this kiosk comes with its layout; without one it has none.
            db.applyPulledSync(pull("srv-user", 5, screenPrefs = hidden, layoutAt = 7))
            assertEquals(hidden, db.getScreenPrefsJson("srv-user"))
            assertEquals(7L, row(db, "srv-user").layoutRevision)
            db.applyPulledSync(pull("srv-plain", 5))
            assertNull(db.getScreenPrefsJson("srv-plain"))
            assertNull(db.exportRestoreBundle().users.single { it.id == "srv-plain" }.screenPrefs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `an unrelated profile edit never sends an old layout over a newer one`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val id = db.createUser("Lifter").id
            db.updateScreenPrefsJson(id) { hidden }
            val kioskAt = row(db, id).layoutRevision!!
            clean(db)
            // The Companion changed the layout on the server (a later revision); the kiosk pulls it.
            db.applyPulledSync(pull(id, 10, screenPrefs = compact, layoutAt = kioskAt + 1))
            assertEquals(compact, db.getScreenPrefsJson(id))
            // Then the lifter changes their theme on the kiosk: the push carries the layout with the server's revision,
            // which the server compares with its own and keeps (equal, not newer).
            db.updateUser(id, themeMode = "light")
            val pushed = db.collectSyncPushRequest().users.single { it.id == id }
            assertEquals(compact, pushed.screenPrefs.toString())
            assertEquals(kioskAt + 1, pushed.screenPrefsUpdatedAtMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a newer layout here is sent again when a server that keeps the field has an older one`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val id = db.createUser("Lifter").id
            db.updateScreenPrefsJson(id) { hidden }
            val local = row(db, id).layoutRevision!!
            // A newer copy of the profile marks the row clean, but the server's layout is older: dirty again.
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4, screenPrefs = compact, layoutAt = local - 1))
            assertEquals(hidden, db.getScreenPrefsJson(id))
            assertTrue(row(db, id).dirty)
            // The push went out, but the server still has the older revision (it refused it, or its value doesn't read
            // here): not sent again for the same revision, so the profile doesn't churn every sync.
            clean(db)
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4 + 1, screenPrefs = """{"v":1,"cards":"unreadable"}""", layoutAt = local - 1))
            assertFalse(row(db, id).dirty)
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4 + 2))
            assertFalse(row(db, id).dirty)
            // A new change here is a new revision: sent again once more if the server shows an older one (here none).
            db.updateScreenPrefsJson(id) { compact }
            val changed = row(db, id).layoutRevision!!
            clean(db)
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4 + 3))
            assertTrue(row(db, id).dirty)
            // The server has this revision: nothing to send. Its revision counts even when its value doesn't read here.
            clean(db)
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4 + 4, screenPrefs = compact, layoutAt = changed))
            assertFalse(row(db, id).dirty)
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4 + 5, screenPrefs = """{"v":1,"cards":"unreadable"}""", layoutAt = changed + 5))
            assertFalse(row(db, id).dirty)
            assertEquals(compact, db.getScreenPrefsJson(id))
            // A server that drops the field: never sent again from a pull, or push, poke, pull, push would never end.
            db.updateScreenPrefsJson(id) { hidden }
            clean(db)
            db.applyPulledSync(pull(id, Long.MAX_VALUE / 4 + 6, supported = false))
            assertFalse(row(db, id).dirty)

            // A layout change made while a push was in flight keeps the row dirty when that push is marked done.
            db.updateScreenPrefsJson(id) { compact }
            val inFlight = db.collectSyncPushRequest()
            db.updateScreenPrefsJson(id) { """{"v":1,"cards":{}}""" }
            db.markPushedClean(inFlight)
            assertTrue(row(db, id).dirty)
            db.markPushedClean(db.collectSyncPushRequest())
            assertFalse(row(db, id).dirty)

            // A change is stamped on the server's time from the last pull, carried forward on the monotonic clock,
            // so a wall-clock jump after the pull (this clock isn't read at all) doesn't change the stamp.
            var elapsed = 50_000L
            db.elapsedClock = { elapsed }
            val serverAt = System.currentTimeMillis() + 3_600_000L
            db.noteServerTime(serverAt, receivedAtElapsedMs = elapsed)
            elapsed += 1_234L
            db.updateScreenPrefsJson(id) { hidden }
            assertEquals(serverAt + 1_234L, row(db, id).layoutRevision)
            // Cleared (sync stopped, another server): this clock again.
            db.clearServerTime()
            db.updateScreenPrefsJson(id) { compact }
            assertEquals(serverAt + 1_235L, row(db, id).layoutRevision, "still after the stored revision")
            assertTrue(db.serverNowMs() < serverAt)

            // Once a server is first seen keeping the field, every layout is marked to be sent again.
            assertEquals(1, db.markScreenPrefsForResend())
            assertTrue(row(db, id).dirty)
        } finally {
            db.close()
        }
    }

    @Test
    fun `the move from SharedPreferences fills empty live profiles only, as the oldest revision`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val empty = db.createUser("Empty", screenPrefsJson = null).id
            val newer = db.createUser("Newer", screenPrefsJson = null).id
            val corrupt = db.createUser("Corrupt", screenPrefsJson = null).id
            val deleted = db.createUser("Deleted", screenPrefsJson = null).id
            db.updateScreenPrefsJson(newer) { compact }
            db.deleteUser(deleted)
            clean(db)
            val before = row(db, empty)

            val done = db.importLegacyScreenPrefs(
                mapOf(empty to hidden, newer to hidden, corrupt to "{broken", deleted to hidden, "gone-profile" to hidden)
            )

            assertEquals(setOf(empty, newer, corrupt, deleted), done)
            assertEquals(hidden, db.getScreenPrefsJson(empty))
            val moved = row(db, empty)
            assertTrue(moved.dirty)
            assertEquals(before.revision, moved.revision)
            assertEquals(LEGACY_SCREEN_PREFS_REVISION, moved.layoutRevision)
            // Already in the database: the stored (newer) value stays.
            assertEquals(compact, db.getScreenPrefsJson(newer))
            assertFalse(row(db, newer).dirty)
            // Unreadable: it showed today's screen, so nothing is stored.
            assertNull(db.getScreenPrefsJson(corrupt))
            // Deleted: nothing stored (its entry still goes).
            assertNull(row(db, deleted).layoutRevision)
            assertFalse(row(db, deleted).dirty)
            // Moving it again changes nothing.
            assertEquals(setOf(empty), db.importLegacyScreenPrefs(mapOf(empty to compact)))
            assertEquals(hidden, db.getScreenPrefsJson(empty))

            // Pushed with the move, and a newer server copy of the profile without it keeps it in place.
            assertEquals(hidden, db.collectSyncPushRequest().users.single { it.id == empty }.screenPrefs.toString())
            db.applyPulledSync(pull(empty, before.revision + 1_000, name = "Renamed on the server"))
            assertEquals("Renamed on the server", db.getUserById(empty)!!.name)
            assertEquals(hidden, db.getScreenPrefsJson(empty))
            // A layout the server already has for this lifter wins over the moved one, however old the server's is.
            db.applyPulledSync(pull(empty, before.revision + 2_000, screenPrefs = compact, layoutAt = 5_000))
            assertEquals(compact, db.getScreenPrefsJson(empty))
        } finally {
            db.close()
        }
    }

    @Test
    fun `a stored value that doesn't read is pushed without a revision and doesn't stay waiting`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val id = db.createUser("Odd").id
            db.withDb { c ->
                c.execSQL("UPDATE users SET screen_prefs_json = '{broken', screen_prefs_updated_at_ms = 1000 WHERE id = '$id'")
            }
            val push = db.collectSyncPushRequest()
            val sent = push.users.single { it.id == id }
            assertNull(sent.screenPrefs)
            assertNull(sent.screenPrefsUpdatedAtMs)
            assertNull(db.exportRestoreBundle().users.single { it.id == id }.screenPrefsUpdatedAtMs)
            db.markPushedClean(push)
            assertFalse(row(db, id).dirty)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a revision that isn't a whole number in range never fails a pull`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            for ((n, bad) in listOf("1234.5", "1e20", "9223372036854775807", "99999999999999999999", "-5", "\"7\"").withIndex()) {
                val response = SwonalJson.decodeFromString(
                    SyncPullResponse.serializer(),
                    """{"serverTimeMs":1,"screenPrefsSync":true,"users":[{"id":"bad-$n","name":"Bad $n","avatarColor":"#111111","preferredMusicProvider":"spotify","themeMode":"dark","accentColor":"#111111","weightUnit":"LB","createdAt":"","updatedAt":"","updatedAtMs":5,"screenPrefs":$hidden,"screenPrefsUpdatedAtMs":$bad}]}"""
                )
                assertNull(response.users.single().screenPrefsUpdatedAtMs, bad)
                db.applyPulledSync(response)
                assertEquals(0L, row(db, "bad-$n").layoutRevision, bad)
            }
            // A stored revision out of range doesn't pin the layout there.
            db.withDb { c -> c.execSQL("UPDATE users SET screen_prefs_updated_at_ms = 9223372036854775807 WHERE id = 'bad-0'") }
            db.updateScreenPrefsJson("bad-0") { compact }
            assertTrue(row(db, "bad-0").layoutRevision!! <= MAX_SCREEN_PREFS_REVISION)
        } finally {
            db.close()
        }
    }

    @Test
    fun `a layout set elsewhere for an unedited starter profile arrives, and nothing else of it`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val starter = "11111111-1111-4111-8111-111111111111"
            val other = "22222222-2222-4222-8222-222222222222"
            db.createUser("Someone")
            db.withDb { c ->
                for (id in listOf(starter, other)) {
                    c.execSQL(
                        "INSERT INTO users(id, name, created_at, updated_at, updated_at_ms, dirty_sync) " +
                            "VALUES ('$id', 'Starter', '', '', 1, 0)"
                    )
                }
            }
            clean(db)

            // As the server sends it: the profile untouched (updatedAtMs 0), with the Companion's layout.
            db.applyPulledSync(pull(starter, 0, name = "Server copy", screenPrefs = hidden, layoutAt = 9_000), preferRemoteOnInitialImport = true)
            assertEquals(hidden, db.getScreenPrefsJson(starter))
            assertEquals("Starter", db.getUserById(starter)!!.name)
            assertFalse(row(db, starter).dirty)
            assertEquals(1L, row(db, starter).revision)
            // Only starter layouts came: that is no sign the server has profiles, so nothing local is pruned.
            assertEquals("Starter", db.getUserById(other)!!.name)

            // An older one is ignored, and a pull without one doesn't leave it waiting to be sent.
            db.applyPulledSync(pull(starter, 0, screenPrefs = compact, layoutAt = 8_000))
            db.applyPulledSync(pull(starter, 0))
            assertEquals(hidden, db.getScreenPrefsJson(starter))
            assertEquals(0, db.countDirtySyncRows())
        } finally {
            db.close()
        }
    }

    @Test
    fun `a starter profile nobody edited is sent for its layout only, and is clean afterwards`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val starter = "11111111-1111-4111-8111-111111111111"
            val moved = "22222222-2222-4222-8222-222222222222"
            db.createUser("Someone")
            db.withDb { c ->
                for (id in listOf(starter, moved)) {
                    c.execSQL(
                        "INSERT INTO users(id, name, created_at, updated_at, updated_at_ms, dirty_sync) " +
                            "VALUES ('$id', '$id', '', '', 1, 0)"
                    )
                }
            }
            clean(db)
            // Without a layout it is never sent.
            db.withDb { c -> c.execSQL("UPDATE users SET dirty_sync = 1 WHERE id = '$starter'") }
            assertTrue(db.collectSyncPushRequest().users.none { it.id == starter })

            assertEquals(hidden, db.updateScreenPrefsJson(starter) { hidden })
            assertEquals(setOf(moved), db.importLegacyScreenPrefs(mapOf(moved to hidden)))
            val push = db.collectSyncPushRequest()
            assertEquals(setOf(starter, moved), push.users.map { it.id }.filter { it == starter || it == moved }.toSet())
            db.markPushedClean(push)
            assertEquals(0, db.countDirtySyncRows())
            // Sent again once a server that keeps the layout is seen, and clean again after that push.
            db.markScreenPrefsForResend()
            db.markPushedClean(db.collectSyncPushRequest())
            assertEquals(0, db.countDirtySyncRows())
            // The pull's own resend of a layout newer than the server's ends the same way.
            db.applyPulledSync(pull(starter, 0, screenPrefs = compact, layoutAt = 5))
            db.markPushedClean(db.collectSyncPushRequest())
            assertEquals(0, db.countDirtySyncRows())
        } finally {
            db.close()
        }
    }

    @Test
    fun `an untouched starter profile with an unsent layout is still pruned on the first import`() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val starter = "11111111-1111-4111-8111-111111111111"
            db.createUser("Someone")
            db.withDb { c ->
                c.execSQL(
                    "INSERT INTO users(id, name, created_at, updated_at, updated_at_ms, dirty_sync) " +
                        "VALUES ('$starter', 'Starter', '', '', 1, 0)"
                )
            }
            db.updateScreenPrefsJson(starter) { hidden }
            db.applyPulledSync(pull("srv-user", 5), preferRemoteOnInitialImport = true)
            assertNull(db.getUserById(starter))
        } finally {
            db.close()
        }
    }
}
