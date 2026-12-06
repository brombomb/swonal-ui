package com.swonal.kiosk.social

import androidx.sqlite.execSQL
import com.swonal.kiosk.db.ExerciseCatalogTest
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.getNostrCredentials
import com.swonal.kiosk.db.history.HistoryEditStatus
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.db.history.undoHistoryEdit
import com.swonal.kiosk.db.listNostrDeletions
import com.swonal.kiosk.db.saveNostrIdentity
import com.swonal.kiosk.db.useStmt
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Retracting workout posts (NIP-09): on delete, for orphans, retries, and keeping them out of the feed. */
class SwocialRetractTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var db: SwonalDatabase
    private lateinit var social: LocalNostrSwocialEngine
    private lateinit var alex: User
    private lateinit var selfPub: String

    // Closed local ports: publishWorkout's own (unseamed) send fails at once.
    private val r1 = "ws://127.0.0.1:1"
    private val r2 = "ws://127.0.0.1:2"

    /** Fake relays: what each was sent, how each answers, what each serves. */
    private val sends = CopyOnWriteArrayList<Pair<String, NostrSignedEvent>>()
    private var answer: (String, NostrSignedEvent) -> String = { relay, _ -> if (relay == r1) "ok" else "rejected: no" }
    private var serves: (String) -> List<NostrSignedEvent> = { emptyList() }
    private val queryCalls = AtomicInteger()
    private var now = 1_800_000_000_000L

    private val friendPriv = NostrCrypto.generateSecretKeyHex()
    private val friendPub = NostrCrypto.getPublicKeyHex(friendPriv)

    @BeforeEach
    fun setUp() = runBlocking<Unit> {
        db = SwonalDatabase(tempDir.resolve("swocial_retract.db").toFile().absolutePath)
        val engine = LocalWorkoutEngine(db = db, daemonSetWeight = { _, _, _ -> }, daemonResetReps = { })
        engine.initialize(
            File("src/main/assets/seed/seed_catalog.json").readText(),
            includeDemoUsersAndRoutines = true,
            catalog = ExerciseCatalogTest.builtIn()
        )
        social = LocalNostrSwocialEngine(db)
        alex = engine.listUsers()[0]
        selfPub = social.updateIdentitySettings(alex.id, shareWorkouts = true, relays = listOf(r1, r2)).pubkeyHex
        social.publishOverrideForTest = { relay, ev -> sends += relay to ev; answer(relay, ev) }
        social.queryOverrideForTest = { relay, _ -> queryCalls.incrementAndGet(); serves(relay) }
        social.clock = { now }
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private val published: List<NostrSignedEvent> get() = sends.map { it.second }.distinctBy { it.id }

    private fun sentTo(eventId: String) = sends.filter { it.second.id == eventId }.map { it.first }.sorted()

    private suspend fun storedSession(): WorkoutSession = db.createSession(alex.id, null)

    private fun session(id: String = UUID.randomUUID().toString()) = WorkoutSession(
        id = id, userId = alex.id, startedAt = IsoTime.nowIso(), completedAt = IsoTime.nowIso(), totalVolume = 1200.0
    )

    private suspend fun post(s: WorkoutSession): NostrSignedEvent = social.publishWorkout(s)!!

    private suspend fun feedIds() = social.getFeed(alex.id).map { it.id }.toSet()

    private fun tagValues(ev: NostrSignedEvent, name: String) = ev.tags.filter { it[0] == name }.map { it[1] }

    private suspend fun myPriv() = db.getNostrCredentials(alex.id)!!.privKeyHex!!

    private suspend fun relayOnlyPost(sessionId: String, routine: String = "Old Test") = NostrCrypto.signEvent(
        myPriv(), 30101,
        listOf(listOf("d", "swonal-session-$sessionId")),
        """{"type":"workout_completion","sessionId":"$sessionId","routineName":"$routine"}"""
    )

    @Test
    fun `retracting a session's post sends a signed kind 5 and drops it from the feed`() = runBlocking<Unit> {
        val gone = post(session())
        val kept = post(session())
        assertEquals(setOf(gone.id, kept.id), feedIds())

        val res = social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))!!
        assertEquals(1, published.size)
        val req = published[0]
        assertEquals(5, req.kind)
        assertEquals(selfPub, req.pubkey)
        assertTrue(NostrCrypto.verifyEvent(req))
        assertEquals(listOf(gone.id), tagValues(req, "e"))
        assertEquals(listOf("30101:$selfPub:swonal-session-${sessionIdOf(gone)}"), tagValues(req, "a"))
        assertEquals(listOf("30101"), tagValues(req, "k"))
        assertEquals(req.id, res.deletionEventId)
        assertEquals(mapOf(r1 to "ok", r2 to "rejected: no"), res.relayResults)
        assertEquals(1, res.relaysOk)
        assertEquals(setOf(kept.id), feedIds())
    }

    @Test
    fun `a session with no post is skipped and nothing is sent`() = runBlocking<Unit> {
        assertNull(social.retractWorkoutPosts(alex.id, listOf("never-shared")))
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a retracted post served again by a relay that ignores deletions stays out of the feed`() = runBlocking<Unit> {
        val gone = post(session())
        social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))
        serves = { listOf(gone) } // the relay kept it and does not serve our kind 5
        social.syncFeed(alex.id)
        assertFalse(gone.id in feedIds())
    }

    @Test
    fun `a friend's deletion request hides their post, a stranger's request does not`() = runBlocking<Unit> {
        social.addFriend(alex.id, friendPub, "Pat")
        val p1 = friendPost("f1")
        val p2 = friendPost("f2")
        serves = { listOf(p1, p2) }
        social.syncFeed(alex.id)
        assertEquals(setOf(p1.id, p2.id), feedIds())

        val stranger = NostrCrypto.generateSecretKeyHex()
        val forged = NostrDeletions.signDeletion(stranger, listOf(NostrDeletions.Target(p2.id, 30101, null)), "")
        val real = NostrDeletions.signDeletion(friendPriv, listOf(NostrDeletions.Target(p1.id, 30101, "swonal-session-f1")), "deleted workout")
        serves = { listOf(p1, p2, forged, real) }
        social.syncFeed(alex.id)
        assertEquals(setOf(p2.id), feedIds())
    }

    @Test
    fun `orphan scan lists only own posts whose session is gone, and a dry run sends nothing`() = runBlocking<Unit> {
        val today = storedSession()
        val todayPost = post(today.copy(completedAt = IsoTime.nowIso()))
        val orphanInFeed = post(session("gone-1"))
        val relayOnly = relayOnlyPost("gone-2")
        social.addFriend(alex.id, friendPub, "Pat")
        val friendsOrphan = friendPost("not-here-either")
        serves = { listOf(relayOnly, todayPost, friendsOrphan) }

        val dry = social.retractOrphanWorkoutPosts(alex.id)
        assertTrue(dry.dryRun)
        assertEquals(selfPub, dry.pubkeyHex)
        assertEquals(NostrCrypto.npubEncode(selfPub), dry.npub)
        assertEquals(listOf("gone-1", "gone-2"), dry.orphans.map { it.sessionId }.sorted())
        assertEquals(listOf(today.id), dry.keptSessionIds)
        val g2 = dry.orphans.single { it.sessionId == "gone-2" }
        assertEquals("Old Test", g2.routineName)
        assertTrue(g2.seenOnRelays)
        assertFalse(g2.inLocalFeed)
        assertNull(dry.retraction)
        assertTrue(sends.isEmpty(), "dry run sends nothing")

        // A real run limited to one listed id (plus one that is not an orphan) retracts only that.
        val real = social.retractOrphanWorkoutPosts(alex.id, dryRun = false, onlySessionIds = setOf("gone-2", today.id))
        assertEquals(listOf("gone-2"), real.retraction!!.sessionIds)
        assertEquals(listOf(today.id), real.ignoredSessionIds)
        assertEquals("session still exists on this Tonal", real.ignoredReasons[today.id])
        assertEquals(1, published.size)
        assertEquals(listOf(relayOnly.id), tagValues(published[0], "e"))
        assertTrue(todayPost.id in feedIds())
        assertTrue(orphanInFeed.id in feedIds())

        // Once retracted it is no longer an orphan, even while a relay still serves it; the report
        // shows the earlier retraction and which relays still serve the post.
        val again = social.retractOrphanWorkoutPosts(alex.id)
        assertEquals(listOf("gone-1"), again.orphans.map { it.sessionId })
        val status = again.retracted.single()
        assertEquals(listOf("gone-2"), status.sessionIds)
        assertEquals(mapOf(relayOnly.id to listOf(r1, r2)), status.stillServedBy)
        val again2 = social.retractOrphanWorkoutPosts(alex.id, dryRun = false, onlySessionIds = setOf("gone-2"))
        assertNull(again2.retraction)
        assertEquals("already retracted (see retracted)", again2.ignoredReasons["gone-2"])
    }

    @Test
    fun `a real run without session ids is refused and sends nothing`() = runBlocking<Unit> {
        post(session("gone-1"))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { social.retractOrphanWorkoutPosts(alex.id, dryRun = false) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { social.retractOrphanWorkoutPosts(alex.id, dryRun = false, onlySessionIds = emptySet()) }
        }
        assertTrue(sends.isEmpty())
        assertEquals(0, db.listNostrDeletions().size)
    }

    @Test
    fun `a real run given the dry run's event ids does not query the relays again`() = runBlocking<Unit> {
        val today = storedSession()
        val todayPost = post(today.copy(completedAt = IsoTime.nowIso()))
        val relayOnly = relayOnlyPost("gone-2")
        serves = { listOf(relayOnly, todayPost) }
        val dry = social.retractOrphanWorkoutPosts(alex.id)
        assertEquals(listOf("gone-2"), dry.orphans.map { it.sessionId })

        serves = { emptyList() } // the relays are slow now: nothing would come back
        queryCalls.set(0)
        val unknownId = "ab".repeat(32)
        val real = social.retractOrphanWorkoutPosts(
            alex.id, dryRun = false,
            onlySessionIds = setOf("gone-2", today.id),
            knownEventIds = dry.orphans.flatMap { it.eventIds }.toSet() + todayPost.id + unknownId
        )
        assertEquals(0, queryCalls.get())
        assertEquals(listOf("gone-2"), real.retraction!!.sessionIds)
        assertEquals(listOf(relayOnly.id), tagValues(published.single(), "e"))
        assertEquals(listOf(today.id), real.ignoredSessionIds)
        assertEquals(listOf(unknownId, todayPost.id).sorted(), real.ignoredEventIds)
        assertTrue(todayPost.id in feedIds())
    }

    @Test
    fun `partial acceptance is resent only to the relays that did not accept, after backoff`() = runBlocking<Unit> {
        val gone = post(session())
        answer = { relay, _ -> if (relay == r1) "ok" else "unreachable" }
        val res = social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))!!
        assertEquals(listOf(r1, r2), sentTo(res.deletionEventId))

        // Right away: backoff not passed, nothing resent.
        social.syncFeed(alex.id)
        assertEquals(listOf(r1, r2), sentTo(res.deletionEventId))

        // The dry run shows the gap.
        serves = { relay -> if (relay == r2) listOf(gone) else emptyList() }
        val dry = social.retractOrphanWorkoutPosts(alex.id)
        val st = dry.retracted.single()
        assertEquals(mapOf(r1 to "ok", r2 to "unreachable"), st.relayStatus)
        assertEquals(listOf(r2), st.pendingRelays)
        assertEquals(mapOf(gone.id to listOf(r2)), st.stillServedBy)
        assertNotNull(st.nextRetryAt)
        assertEquals(listOf(r1, r2), sentTo(res.deletionEventId), "dry run sends nothing")

        // After the backoff, only r2 gets it; once it accepts, no more sends.
        now += LocalNostrSwocialEngine.RESEND_BASE_MS + 1
        answer = { _, _ -> "ok" }
        social.syncFeed(alex.id)
        assertEquals(listOf(r1, r2, r2), sentTo(res.deletionEventId))
        now += LocalNostrSwocialEngine.RESEND_MAX_MS
        social.syncFeed(alex.id)
        assertEquals(listOf(r1, r2, r2), sentTo(res.deletionEventId))
        assertEquals(2, db.listNostrDeletions().single().relaysOk)
    }

    @Test
    fun `feed syncs stop resending after the attempt cap, a real run still can`() = runBlocking<Unit> {
        val gone = post(session())
        answer = { _, _ -> "rejected: blocked" }
        val res = social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))!!
        repeat(LocalNostrSwocialEngine.MAX_SEND_ATTEMPTS + 3) {
            now += LocalNostrSwocialEngine.RESEND_MAX_MS + 1
            social.syncFeed(alex.id)
        }
        val stored = db.listNostrDeletions().single()
        assertEquals(LocalNostrSwocialEngine.MAX_SEND_ATTEMPTS, stored.attempts)
        assertEquals(LocalNostrSwocialEngine.MAX_SEND_ATTEMPTS * 2, sentTo(res.deletionEventId).size)
        assertTrue(social.retractOrphanWorkoutPosts(alex.id).retracted.single().gaveUp)

        // An explicit real run sends it once more.
        answer = { _, _ -> "ok" }
        social.retractOrphanWorkoutPosts(alex.id, dryRun = false, onlySessionIds = setOf("anything"))
        assertEquals(2, db.listNostrDeletions().single().relaysOk)
    }

    @Test
    fun `when publishing throws, the delete hook neither throws nor loses the request`() = runBlocking<Unit> {
        val gone = post(session())
        social.publishOverrideForTest = { _, _ -> throw IllegalStateException("relays offline") }
        val res = social.retractWorkoutPostsBestEffort(alex.id, listOf(sessionIdOf(gone)))
        assertNotNull(res)
        assertEquals(0, res!!.relaysOk)
        assertTrue(res.relayResults.values.all { it.startsWith("error:") })
        assertFalse(gone.id in feedIds(), "hidden locally at once")
        assertEquals(0, db.listNostrDeletions().single().relaysOk)

        // A later feed sync, after the backoff, sends it again.
        social.publishOverrideForTest = { relay, ev -> sends += relay to ev; "ok" }
        now += LocalNostrSwocialEngine.RESEND_BASE_MS + 1
        social.syncFeed(alex.id)
        assertEquals(listOf(res.deletionEventId), published.map { it.id })
        assertEquals(2, db.listNostrDeletions().single().relaysOk)
    }

    @Test
    fun `the best-effort hook returns null instead of throwing for an unknown lifter`() = runBlocking<Unit> {
        assertNull(social.retractWorkoutPostsBestEffort("no-such-user", listOf("x")))
    }

    @Test
    fun `a stored public key that does not match the private key is refused`() = runBlocking<Unit> {
        val gone = post(session("gone-1"))
        val otherPub = NostrCrypto.getPublicKeyHex(NostrCrypto.generateSecretKeyHex())
        db.saveNostrIdentity(alex.id, null, otherPub, NostrCrypto.npubEncode(otherPub), listOf(r1, r2))
        assertThrows(IllegalStateException::class.java) {
            runBlocking { social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone))) }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { social.retractOrphanWorkoutPosts(alex.id) }
        }
        assertNull(social.retractWorkoutPostsBestEffort(alex.id, listOf(sessionIdOf(gone))))
        assertTrue(sends.isEmpty())
    }

    @Test
    fun `a table from the first build (relays_ok only) is upgraded and its requests resent`() = runBlocking<Unit> {
        val gone = post(session())
        val path = tempDir.resolve("swocial_retract.db").toFile().absolutePath
        val req = NostrDeletions.signDeletion(myPriv(), listOf(NostrDeletions.Target(gone.id, 30101, "swonal-session-${sessionIdOf(gone)}")), "deleted workout")
        val json = com.swonal.kiosk.model.SwonalJson.encodeToString(NostrSignedEvent.serializer(), req)
        db.withTx { c ->
            c.execSQL("DROP TABLE nostr_deletions")
            c.execSQL("CREATE TABLE nostr_deletions (id TEXT PRIMARY KEY, author_pubkey_hex TEXT NOT NULL, created_at_sec INTEGER NOT NULL, event_json TEXT NOT NULL, own INTEGER NOT NULL DEFAULT 0, relays_ok INTEGER NOT NULL DEFAULT 0, received_at_ms INTEGER NOT NULL)")
            c.prepare("INSERT INTO nostr_deletions VALUES (?, ?, ?, ?, 1, 1, 0)").useStmt { s ->
                s.bindText(1, req.id); s.bindText(2, selfPub); s.bindLong(3, req.created_at); s.bindText(4, json); s.step()
            }
        }
        db.close()
        db = SwonalDatabase(path)
        social = LocalNostrSwocialEngine(db).also {
            it.publishOverrideForTest = { relay, ev -> sends += relay to ev; "ok" }
            it.queryOverrideForTest = { _, _ -> emptyList() }
            it.clock = { now }
        }
        val stored = db.listNostrDeletions().single()
        assertEquals(emptyMap<String, String>(), stored.relayStatus)
        assertFalse(gone.id in feedIds())
        social.syncFeed(alex.id)
        assertEquals(listOf(r1, r2), sentTo(req.id))
    }

    @Test
    fun `retraction works with sharing turned off`() = runBlocking<Unit> {
        val gone = post(session())
        social.updateIdentitySettings(alex.id, shareWorkouts = false)
        assertNotNull(social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone))))
        assertEquals(1, published.size)
    }

    @Test
    fun `a real relay's OK is reported per relay, an unreachable one too`() = runBlocking<Unit> {
        val gone = post(session())
        val server = MockWebServer()
        val received = CopyOnWriteArrayList<String>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received += text
                val id = Regex("\"id\":\"([0-9a-f]{64})\"").find(text)!!.groupValues[1]
                webSocket.send("""["OK","$id",true,""]""")
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }))
        server.start()
        try {
            val relay = "ws://${server.hostName}:${server.port}/"
            social.updateIdentitySettings(alex.id, relays = listOf(relay, r1))
            social.publishOverrideForTest = null
            val res = social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))!!
            assertEquals(mapOf(relay to "ok", r1 to "unreachable"), res.relayResults)
            assertEquals(1, res.relaysOk)
            assertTrue(received.single().startsWith("[\"EVENT\""))
            assertTrue(res.deletionEventId in received.single())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `a workout deleted from History (deletion mark) is an orphan, and Undo makes it kept again`() = runBlocking<Unit> {
        val s = storedSession()
        val p = post(s.copy(completedAt = IsoTime.nowIso()))
        assertEquals(listOf(s.id), social.retractOrphanWorkoutPosts(alex.id).keptSessionIds)

        val deleted = db.deleteHistoryWorkout(s.id, activeSessionId = null)
        assertEquals(HistoryEditStatus.DONE, deleted.status)
        val dry = social.retractOrphanWorkoutPosts(alex.id)
        assertEquals(listOf(s.id), dry.orphans.map { it.sessionId })
        assertTrue(dry.keptSessionIds.isEmpty())
        assertTrue(sends.isEmpty(), "a History delete alone sends nothing")

        assertEquals(HistoryEditStatus.DONE, db.undoHistoryEdit(deleted.undo!!, activeSessionId = null))
        val restored = social.retractOrphanWorkoutPosts(alex.id)
        assertTrue(restored.orphans.isEmpty())
        assertEquals(listOf(s.id), restored.keptSessionIds)
        assertTrue(p.id in feedIds())
    }

    @Test
    fun `a post retracted after a History delete stays retracted when the workout is restored`() = runBlocking<Unit> {
        val s = storedSession()
        val p = post(s.copy(completedAt = IsoTime.nowIso()))
        val deleted = db.deleteHistoryWorkout(s.id, activeSessionId = null)
        val real = social.retractOrphanWorkoutPosts(alex.id, dryRun = false, onlySessionIds = setOf(s.id))
        assertEquals(listOf(s.id), real.retraction!!.sessionIds)

        // NIP-09 has no undo: restoring the workout brings back its History, not its post.
        assertEquals(HistoryEditStatus.DONE, db.undoHistoryEdit(deleted.undo!!, activeSessionId = null))
        assertFalse(p.id in feedIds())
        val after = social.retractOrphanWorkoutPosts(alex.id)
        assertTrue(after.orphans.isEmpty())
        assertEquals(listOf(s.id), after.retracted.single().sessionIds)
    }

    private fun friendPost(sessionId: String) = NostrCrypto.signEvent(
        friendPriv, 30101,
        listOf(listOf("d", "swonal-session-$sessionId")),
        """{"type":"workout_completion","sessionId":"$sessionId"}"""
    )

    private fun sessionIdOf(ev: NostrSignedEvent): String = NostrDeletions.sessionIdOf(ev.content)!!
}
