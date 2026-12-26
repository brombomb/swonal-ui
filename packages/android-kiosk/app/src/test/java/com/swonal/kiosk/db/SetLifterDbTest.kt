package com.swonal.kiosk.db

import androidx.sqlite.execSQL
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Each set records its own lifter (partner "work-in" mode logs several lifters into one session). */
class SetLifterDbTest {

    @TempDir
    lateinit var tempDir: Path

    private class Fixture(val db: SwonalDatabase, val alex: String, val taylor: String, val exerciseId: String, val sessionId: String)

    private fun fixture(db: SwonalDatabase): Fixture = runBlocking {
        val alex = db.createUser("Alex").id
        val taylor = db.createUser("Taylor").id
        val ex = db.createExercise("Lifter Test Press", "Chest").id
        val sess = db.createSession(alex, null).id
        Fixture(db, alex, taylor, ex, sess)
    }

    private suspend fun Fixture.logSet(lifter: String, weightLb: Double, setNumber: Int = 1) =
        db.insertSetAndEvaluatePr(sessionId, lifter, exerciseId, setNumber, "standard", 0, weightLb, 5, weightLb * 5, null, weightLb)!!

    /** set id -> (user_id, dirty_sync) as stored. */
    private fun SwonalDatabase.storedLifters(): Map<String, Pair<String?, Int>> = runBlocking {
        withDb { c ->
            c.prepare("SELECT id, user_id, dirty_sync FROM set_logs").useStmt { s ->
                val out = mutableMapOf<String, Pair<String?, Int>>()
                while (s.step()) out[s.getText(0)] = (if (s.isNull(1)) null else s.getText(1)) to s.getInt(2)
                out
            }
        }
    }

    private fun SwonalDatabase.exec(sql: String) = runBlocking { withDb { it.execSQL(sql) } }

    @Test
    fun `partner sets in the starter's session record their own lifter`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            val a = f.logSet(f.alex, 60.0)
            val t = f.logSet(f.taylor, 40.0)
            assertEquals(f.alex, a.setLog.userId)
            assertEquals(f.taylor, t.setLog.userId)

            val stored = f.db.storedLifters()
            assertEquals(f.alex, stored[a.setLog.id]!!.first)
            assertEquals(f.taylor, stored[t.setLog.id]!!.first)

            val listed = f.db.getSessionWithLogs(f.sessionId)!!.setLogs.associate { it.id to it.userId }
            assertEquals(mapOf(a.setLog.id to f.alex, t.setLog.id to f.taylor), listed)

            // Sync push carries the set's lifter.
            val pushed = f.db.collectSyncPushRequest().setLogs.associate { it.id to it.userId }
            assertEquals(f.taylor, pushed[t.setLog.id])
            assertEquals(f.alex, pushed[a.setLog.id])
            // ...and so does the restore bundle.
            val bundled = f.db.exportRestoreBundle().setLogs.associate { it.id to it.userId }
            assertEquals(f.taylor, bundled[t.setLog.id])
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `overload hint lists only the asked lifter's sets, not the session owner's`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            val a = f.logSet(f.alex, 60.0)
            val t = f.logSet(f.taylor, 40.0)
            assertEquals(listOf(t.setLog.id), f.db.getRecentSetLogsForExercise(f.taylor, f.exerciseId).map { it.id })
            assertEquals(listOf(a.setLog.id), f.db.getRecentSetLogsForExercise(f.alex, f.exerciseId).map { it.id })
            assertEquals(f.taylor, f.db.getRecentSetLogsForExercise(f.taylor, f.exerciseId).single().userId)
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `upgrade back-fills the session owner without marking rows dirty, once`() = runBlocking {
        val path = tempDir.resolve("lifter.db").toFile().absolutePath
        val f = fixture(SwonalDatabase(path))
        val setId: String
        try {
            setId = f.logSet(f.taylor, 40.0).setLog.id
            // As an install from before the column: no lifter stored, already synced.
            f.db.exec("UPDATE set_logs SET user_id = NULL, dirty_sync = 0")
        } finally {
            f.db.close()
        }

        val reopened = SwonalDatabase(path)
        try {
            // Old data goes to its session's owner, marked as inferred.
            assertEquals(f.alex to 0, reopened.storedLifters()[setId])
            assertEquals(f.alex, reopened.getSessionWithLogs(f.sessionId)!!.setLogs.single().userId)
            assertEquals(null, reopened.exportRestoreBundle().setLogs.single().userId)
            // A later pull (or full restore) carrying the real lifter replaces the back-filled owner.
            reopened.applyPulledSync(
                SyncPullResponse(setLogs = listOf(f.pulledSet(setId, f.taylor, updatedAtMs = newer)))
            )
            assertEquals(f.taylor to 0, reopened.storedLifters()[setId])
        } finally {
            reopened.close()
        }

        // Idempotent: a lifter set after the back-fill is left alone on the next open.
        SwonalDatabase(path).apply { exec("UPDATE set_logs SET user_id = '${f.taylor}'"); close() }
        val again = SwonalDatabase(path)
        try {
            assertEquals(f.taylor to 0, again.storedLifters()[setId])
        } finally {
            again.close()
        }
    }

    /** Far newer than any local row, so a kept lifter can't be explained by an older record losing. */
    private val newer = System.currentTimeMillis() + 86_400_000L

    private fun Fixture.pulledSet(id: String, userId: String?, updatedAtMs: Long = 1_000L) = StoredSetLogSyncRecord(
        id = id, sessionId = sessionId, exerciseId = exerciseId, setNumber = 1, weightLb = 50.0,
        repsCompleted = 5, volumeLb = 250.0, timestamp = "2026-12-01T10:00:00.000Z", updatedAtMs = updatedAtMs,
        userId = userId
    )

    @Test
    fun `pull - the local lifter wins, a new set without one goes to the session owner`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            val local = f.logSet(f.taylor, 40.0).setLog
            f.db.exec("UPDATE set_logs SET dirty_sync = 0")

            f.db.applyPulledSync(
                SyncPullResponse(
                    setLogs = listOf(
                        f.pulledSet(local.id, null), // older server/kiosk: no lifter
                        f.pulledSet("pulled-old", null),
                        f.pulledSet("pulled-partner", f.taylor)
                    )
                )
            )

            val stored = f.db.storedLifters()
            assertEquals(f.taylor to 0, stored[local.id])
            assertEquals(f.alex to 0, stored["pulled-old"])
            assertEquals(f.taylor to 0, stored["pulled-partner"])

            // A pulled/restored lifter never replaces a known one (it may be another kiosk's
            // session-owner fallback) ...
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet(local.id, f.alex, updatedAtMs = newer))))
            assertEquals(f.taylor to 0, f.db.storedLifters()[local.id])

            // ... but replaces one inferred from the session owner: "pulled-old" came without a lifter,
            // and a later pull carries the real one. Pulling never marks rows dirty.
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("pulled-old", f.taylor))))
            assertEquals(f.taylor to 0, f.db.storedLifters()["pulled-old"])
            // A pulled record naming another session isn't this set: it doesn't take its lifter.
            f.db.exec("UPDATE set_logs SET user_id_inferred = 1 WHERE id = 'pulled-old'")
            f.db.applyPulledSync(
                SyncPullResponse(setLogs = listOf(f.pulledSet("pulled-old", f.alex).copy(sessionId = "another-session")))
            )
            assertEquals(f.taylor, f.db.storedLifters()["pulled-old"]!!.first)
            f.db.exec("UPDATE set_logs SET user_id_inferred = 0 WHERE id = 'pulled-old'")

            // Once recorded, it's final.
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("pulled-old", f.alex, updatedAtMs = newer))))
            assertEquals(f.taylor to 0, f.db.storedLifters()["pulled-old"])

            // A row with no lifter at all is filled in too.
            f.db.exec("UPDATE set_logs SET user_id = NULL, user_id_inferred = 0 WHERE id = 'pulled-partner'")
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("pulled-partner", f.taylor))))
            assertEquals(f.taylor to 0, f.db.storedLifters()["pulled-partner"])
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `an inferred lifter is exported as unknown, a recorded one as itself`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            val logged = f.logSet(f.taylor, 40.0).setLog
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("pulled-no-lifter", null))))
            assertEquals(f.alex to 0, f.db.storedLifters()["pulled-no-lifter"])

            val bundled = f.db.exportRestoreBundle().setLogs.associate { it.id to it.userId }
            assertEquals(f.taylor, bundled[logged.id])
            assertTrue("pulled-no-lifter" in bundled, "the inferred set is exported")
            assertEquals(null, bundled["pulled-no-lifter"])
            // Read paths still show the session owner.
            val listed = f.db.getSessionWithLogs(f.sessionId)!!.setLogs.associate { it.id to it.userId }
            assertEquals(f.alex, listed["pulled-no-lifter"])
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a push carries the unchanged profile of every set's recorded lifter as a lifter profile`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            val partner = f.logSet(f.taylor, 40.0).setLog
            // Isolate the inferred set from the session owner's independent profile dependency.
            f.db.exec("UPDATE workout_sessions SET dirty_sync = 0")
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("pulled-inferred", null))))
            f.db.exec("UPDATE users SET dirty_sync = 0")
            f.db.exec("UPDATE set_logs SET dirty_sync = 1 WHERE id = 'pulled-inferred'")

            val push = f.db.collectSyncPushRequest()
            assertEquals(setOf(partner.id, "pulled-inferred"), push.setLogs.map { it.id }.toSet())
            // Taylor's profile is clean, but the server needs it to store Taylor as the set's lifter. It
            // goes as a lifter profile (create-only on the server), not as a changed user.
            assertEquals(listOf(f.taylor), push.lifterProfiles.map { it.id })
            val withParent = f.db.collectSyncPushRequest(includeLogParents = true)
            assertEquals(setOf(f.alex, f.taylor), withParent.lifterProfiles.map { it.id }.toSet())
            assertEquals(emptyList<String>(), push.users.map { it.id })
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a restored lifter that names no profile is stored as the inferred owner`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("ghost-lifter", "no-such-profile"))))
            val stored = f.db.storedLifters()["ghost-lifter"]!!.first
            assertEquals(f.alex, stored)
            val inferred = runBlocking {
                f.db.withDb { c ->
                    c.prepare("SELECT user_id_inferred FROM set_logs WHERE id = 'ghost-lifter'").useStmt { s -> s.step(); s.getInt(0) }
                }
            }
            assertEquals(1, inferred)
            // Never exported or pushed as a recorded lifter.
            assertEquals(null, f.db.exportRestoreBundle().setLogs.first { it.id == "ghost-lifter" }.userId)
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `an empty pulled or restored lifter counts as none`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("empty-lifter", ""))))
            // Stored as the inferred owner, so reads fall back and a later pulled lifter replaces it.
            assertEquals(f.alex, f.db.storedLifters()["empty-lifter"]!!.first)
            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("empty-lifter", f.taylor, newer))))
            assertEquals(f.taylor, f.db.storedLifters()["empty-lifter"]!!.first)
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `a legacy JSON backup without lifters is restored as inferred, and a later pull replaces it`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            // A backup written before sets carried a lifter: the setLogs entries have no "userId" key.
            val bundle = RestoreBundleDto(setLogs = listOf(f.pulledSet("legacy-set", null)))
            val legacyJson = SwonalJson.encodeToString(RestoreBundleDto.serializer(), bundle)
                .replace(Regex(",?\"userId\":null"), "")
            check("userId" !in legacyJson)
            val restored = SwonalJson.decodeFromString(RestoreBundleDto.serializer(), legacyJson)
            // The same path as the kiosk's JSON restore (EmbeddedApiRouter) and the server restore.
            f.db.applyPulledSync(SyncPullResponse(setLogs = restored.setLogs))
            assertEquals(f.alex to 0, f.db.storedLifters()["legacy-set"])
            assertEquals(null, f.db.exportRestoreBundle().setLogs.single { it.id == "legacy-set" }.userId)

            f.db.applyPulledSync(SyncPullResponse(setLogs = listOf(f.pulledSet("legacy-set", f.taylor))))
            assertEquals(f.taylor to 0, f.db.storedLifters()["legacy-set"])
        } finally {
            f.db.close()
        }
    }

    @Test
    fun `initial import keeps a partner whose only sets are in someone else's session`() = runBlocking {
        val f = fixture(SwonalDatabase(":memory:"))
        try {
            f.logSet(f.taylor, 40.0)
            f.db.exec("UPDATE users SET dirty_sync = 0")
            f.db.exec("UPDATE set_logs SET dirty_sync = 0")
            val alexRecord = f.db.exportRestoreBundle().users.first { it.id == f.alex }
            // The server knows only Alex; Taylor has no session, template or friend of their own.
            f.db.applyPulledSync(SyncPullResponse(users = listOf(alexRecord)), preferRemoteOnInitialImport = true)
            val ids = f.db.storedUserIds()
            assertEquals(true, f.taylor in ids)
        } finally {
            f.db.close()
        }
    }

    private fun SwonalDatabase.storedUserIds(): Set<String> = runBlocking {
        withDb { c -> c.prepare("SELECT id FROM users").useStmt { s -> buildSet { while (s.step()) add(s.getText(0)) } } }
    }
}
