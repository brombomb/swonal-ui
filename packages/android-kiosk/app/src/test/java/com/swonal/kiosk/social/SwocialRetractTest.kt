package com.swonal.kiosk.social

import com.swonal.kiosk.db.ExerciseCatalogTest
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.getNostrCredentials
import com.swonal.kiosk.db.listNostrDeletions
import com.swonal.kiosk.engine.LocalWorkoutEngine
import com.swonal.kiosk.model.User
import com.swonal.kiosk.model.WorkoutSession
import com.swonal.kiosk.util.IsoTime
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.io.File
import java.nio.file.Path
import java.util.UUID

/** Retracting workout posts (NIP-09): on delete, for orphans, and keeping them out of the feed. */
class SwocialRetractTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var db: SwonalDatabase
    private lateinit var social: LocalNostrSwocialEngine
    private lateinit var alex: User
    private lateinit var selfPub: String

    /** What the fake relays were sent, and what they serve. */
    private val published = mutableListOf<NostrSignedEvent>()
    private var relayServes: List<NostrSignedEvent> = emptyList()
    private var relayAnswer: (NostrSignedEvent) -> Map<String, String> = { mapOf("wss://r1" to "ok", "wss://r2" to "rejected: no") }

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
        // publishWorkout's own send fails at once on a closed local port; the rest goes through the seams.
        selfPub = social.updateIdentitySettings(alex.id, shareWorkouts = true, relays = listOf("ws://127.0.0.1:1")).pubkeyHex
        social.publishOverrideForTest = { _, ev -> published += ev; relayAnswer(ev) }
        social.queryOverrideForTest = { _, _ -> relayServes }
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private suspend fun storedSession(): WorkoutSession = db.createSession(alex.id, null)

    private fun session(id: String = UUID.randomUUID().toString()) = WorkoutSession(
        id = id, userId = alex.id, startedAt = IsoTime.nowIso(), completedAt = IsoTime.nowIso(), totalVolume = 1200.0
    )

    private suspend fun post(s: WorkoutSession): NostrSignedEvent = social.publishWorkout(s)!!

    private suspend fun feedIds() = social.getFeed(alex.id).map { it.id }.toSet()

    private fun tagValues(ev: NostrSignedEvent, name: String) = ev.tags.filter { it[0] == name }.map { it[1] }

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
        assertEquals(1, res.relaysOk)
        assertEquals(setOf(kept.id), feedIds())
    }

    @Test
    fun `a session with no post is skipped and nothing is sent`() = runBlocking<Unit> {
        assertNull(social.retractWorkoutPosts(alex.id, listOf("never-shared")))
        assertTrue(published.isEmpty())
    }

    @Test
    fun `a retracted post served again by a relay that ignores deletions stays out of the feed`() = runBlocking<Unit> {
        val gone = post(session())
        social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))
        relayServes = listOf(gone) // the relay kept it and does not serve our kind 5
        social.syncFeed(alex.id)
        assertFalse(gone.id in feedIds())
    }

    @Test
    fun `a friend's deletion request hides their post, a stranger's request does not`() = runBlocking<Unit> {
        social.addFriend(alex.id, friendPub, "Pat")
        val p1 = friendPost("f1")
        val p2 = friendPost("f2")
        relayServes = listOf(p1, p2)
        social.syncFeed(alex.id)
        assertEquals(setOf(p1.id, p2.id), feedIds())

        val stranger = NostrCrypto.generateSecretKeyHex()
        val forged = NostrDeletions.signDeletion(stranger, listOf(NostrDeletions.Target(p2.id, 30101, null)), "")
        val real = NostrDeletions.signDeletion(friendPriv, listOf(NostrDeletions.Target(p1.id, 30101, "swonal-session-f1")), "deleted workout")
        relayServes = listOf(p1, p2, forged, real)
        social.syncFeed(alex.id)
        assertEquals(setOf(p2.id), feedIds())
    }

    @Test
    fun `orphan scan lists only own posts whose session is gone, and a dry run sends nothing`() = runBlocking<Unit> {
        val today = storedSession()
        val todayPost = post(today.copy(completedAt = IsoTime.nowIso()))
        val orphanInFeed = post(session("gone-1"))
        // On a relay only (local feed cache cleared since).
        val relayOnly = NostrCrypto.signEvent(
            db.getNostrCredentials(alex.id)!!.privKeyHex!!, 30101,
            listOf(listOf("d", "swonal-session-gone-2")),
            """{"type":"workout_completion","sessionId":"gone-2","routineName":"Old Test"}"""
        )
        social.addFriend(alex.id, friendPub, "Pat")
        val friendsOrphan = friendPost("not-here-either")
        relayServes = listOf(relayOnly, todayPost, friendsOrphan)
        published.clear()

        val dry = social.retractOrphanWorkoutPosts(alex.id)
        assertTrue(dry.dryRun)
        assertEquals(listOf("gone-1", "gone-2").sorted(), dry.orphans.map { it.sessionId }.sorted())
        assertEquals(listOf(today.id), dry.keptSessionIds)
        assertEquals("Old Test", dry.orphans.single { it.sessionId == "gone-2" }.routineName)
        assertTrue(dry.orphans.single { it.sessionId == "gone-2" }.seenOnRelays)
        assertFalse(dry.orphans.single { it.sessionId == "gone-2" }.inLocalFeed)
        assertNull(dry.retraction)
        assertTrue(published.isEmpty(), "dry run sends nothing")

        // A real run limited to one listed id (plus one that is not an orphan) retracts only that.
        val real = social.retractOrphanWorkoutPosts(alex.id, dryRun = false, onlySessionIds = setOf("gone-2", today.id))
        assertEquals(listOf("gone-2"), real.retraction!!.sessionIds)
        assertEquals(listOf(today.id), real.ignoredSessionIds)
        assertEquals(1, published.size)
        assertEquals(listOf(relayOnly.id), tagValues(published[0], "e"))
        assertTrue(todayPost.id in feedIds())
        assertTrue(orphanInFeed.id in feedIds())

        // Once retracted it is no longer an orphan, even while a relay still serves it.
        val again = social.retractOrphanWorkoutPosts(alex.id)
        assertEquals(listOf("gone-1"), again.orphans.map { it.sessionId })
    }

    @Test
    fun `when publishing throws, the delete hook neither throws nor loses the request`() = runBlocking<Unit> {
        val gone = post(session())
        social.publishOverrideForTest = { _, _ -> throw IllegalStateException("relays offline") }
        val res = social.retractWorkoutPostsBestEffort(alex.id, listOf(sessionIdOf(gone)))
        assertNotNull(res)
        assertEquals(0, res!!.relaysOk)
        assertFalse(gone.id in feedIds(), "hidden locally at once")
        assertEquals(0, db.listNostrDeletions().single().relaysOk)

        // Next feed sync sends it again.
        social.publishOverrideForTest = { _, ev -> published += ev; mapOf("wss://r1" to "ok") }
        social.syncFeed(alex.id)
        assertEquals(listOf(res.deletionEventId), published.map { it.id })
        assertEquals(1, db.listNostrDeletions().single().relaysOk)
    }

    @Test
    fun `the best-effort hook returns null instead of throwing for an unknown lifter`() = runBlocking<Unit> {
        assertNull(social.retractWorkoutPostsBestEffort("no-such-user", listOf("x")))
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
        val received = java.util.concurrent.CopyOnWriteArrayList<String>()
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
            social.updateIdentitySettings(alex.id, relays = listOf(relay, "ws://127.0.0.1:1"))
            social.publishOverrideForTest = null
            val res = social.retractWorkoutPosts(alex.id, listOf(sessionIdOf(gone)))!!
            assertEquals(mapOf(relay to "ok", "ws://127.0.0.1:1" to "unreachable"), res.relayResults)
            assertEquals(1, res.relaysOk)
            assertTrue(received.single().startsWith("[\"EVENT\""))
            assertTrue(res.deletionEventId in received.single())
        } finally {
            server.shutdown()
        }
    }

    private fun friendPost(sessionId: String) = NostrCrypto.signEvent(
        friendPriv, 30101,
        listOf(listOf("d", "swonal-session-$sessionId")),
        """{"type":"workout_completion","sessionId":"$sessionId"}"""
    )

    private fun sessionIdOf(ev: NostrSignedEvent): String = NostrDeletions.sessionIdOf(ev.content)!!
}
