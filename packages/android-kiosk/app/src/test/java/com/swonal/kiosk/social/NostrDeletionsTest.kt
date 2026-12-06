package com.swonal.kiosk.social

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** NIP-09 deletion requests: how ours are built and which posts a request deletes. */
class NostrDeletionsTest {

    private val alice = NostrCrypto.generateSecretKeyHex()
    private val alicePub = NostrCrypto.getPublicKeyHex(alice)
    private val bob = NostrCrypto.generateSecretKeyHex()
    private val bobPub = NostrCrypto.getPublicKeyHex(bob)

    private fun workoutPost(priv: String, sessionId: String, createdAt: Long = 1_700_000_000L) = NostrCrypto.signEvent(
        priv, LocalNostrSwocialEngine.KIND_WORKOUT,
        listOf(listOf("d", NostrDeletions.workoutDTag(sessionId)), listOf("t", "swonal")),
        """{"type":"workout_completion","sessionId":"$sessionId"}""",
        createdAt
    )

    @Test
    fun `deletion request is a signed kind 5 with e, a and k tags`() {
        val post1 = workoutPost(alice, "s1")
        val post2 = workoutPost(alice, "s2")
        val req = NostrDeletions.signDeletion(
            alice,
            listOf(
                NostrDeletions.Target(post1.id, 30101, "swonal-session-s1"),
                NostrDeletions.Target(post2.id, 30101, "swonal-session-s2"),
                NostrDeletions.Target(null, 30101, "swonal-session-s1") // duplicate address
            ),
            "deleted workout"
        )
        assertEquals(5, req.kind)
        assertEquals(alicePub, req.pubkey)
        assertEquals("deleted workout", req.content)
        assertEquals(
            listOf(
                listOf("e", post1.id),
                listOf("e", post2.id),
                listOf("a", "30101:$alicePub:swonal-session-s1"),
                listOf("a", "30101:$alicePub:swonal-session-s2"),
                listOf("k", "30101")
            ),
            req.tags
        )
        assertTrue(NostrCrypto.verifyEvent(req))
    }

    @Test
    fun `a non-addressable target gets no a tag`() {
        val tags = NostrDeletions.deletionTags(alicePub, listOf(NostrDeletions.Target("ab".repeat(32), 7, "x")))
        assertEquals(listOf(listOf("e", "ab".repeat(32)), listOf("k", "7")), tags)
    }

    @Test
    fun `index deletes by id and by address, only for the request's author`() {
        val mine = workoutPost(alice, "s1")
        val bobsSameSession = workoutPost(bob, "s1")
        val req = NostrDeletions.signDeletion(alice, listOf(NostrDeletions.Target(mine.id, 30101, "swonal-session-s1")), "deleted workout", 1_700_000_100L)
        val index = NostrDeletions.Index(listOf(req))
        assertTrue(index.isDeleted(mine))
        assertFalse(index.isDeleted(bobsSameSession), "Alice cannot delete Bob's post")

        // Bob's request naming Alice's post (by id or address) deletes nothing of hers.
        val forged = NostrCrypto.signEvent(
            bob, 5,
            listOf(listOf("e", mine.id), listOf("a", "30101:$alicePub:swonal-session-s1")),
            "", 1_700_000_100L
        )
        assertFalse(NostrDeletions.Index(listOf(forged)).isDeleted(mine))
    }

    @Test
    fun `a later request by someone else naming the same id does not undo the author's deletion`() {
        val mine = workoutPost(alice, "s1")
        val byId = NostrCrypto.signEvent(alice, 5, listOf(listOf("e", mine.id)), "", 1_700_000_100L)
        val bobLater = NostrCrypto.signEvent(bob, 5, listOf(listOf("e", mine.id)), "", 1_700_000_200L)
        assertTrue(NostrDeletions.Index(listOf(byId, bobLater)).isDeleted(mine))
        assertTrue(NostrDeletions.Index(listOf(bobLater, byId)).isDeleted(mine))
    }

    @Test
    fun `session ids and event ids are read back from a request`() {
        val post = workoutPost(alice, "s1")
        val req = NostrDeletions.signDeletion(alice, listOf(NostrDeletions.Target(post.id, 30101, "swonal-session-s1")), "deleted workout")
        assertEquals(listOf("s1"), NostrDeletions.workoutSessionIdsIn(req))
        assertEquals(listOf(post.id), NostrDeletions.eventIdsIn(req))
        assertTrue(NostrDeletions.covers(req, post))
        assertFalse(NostrDeletions.covers(req, workoutPost(alice, "s2")))
    }

    @Test
    fun `address deletion covers older versions, not a version posted after it`() {
        val req = NostrDeletions.signDeletion(alice, listOf(NostrDeletions.Target(null, 30101, "swonal-session-s1")), "deleted workout", 1_700_000_100L)
        val index = NostrDeletions.Index(listOf(req))
        assertTrue(index.isDeleted(workoutPost(alice, "s1", 1_700_000_000L)))
        assertTrue(index.isDeleted(workoutPost(alice, "s1", 1_700_000_100L)))
        assertFalse(index.isDeleted(workoutPost(alice, "s1", 1_700_000_200L)), "re-shared after an undo")
        assertFalse(index.isDeleted(workoutPost(alice, "s2", 1_700_000_000L)))
    }

    @Test
    fun `d tag is rebuilt from cached content`() {
        assertEquals("swonal-session-abc", NostrDeletions.dTagFromContent(30101, """{"sessionId":"abc"}"""))
        assertEquals("swonal-routine-t1", NostrDeletions.dTagFromContent(30102, """{"templateId":"t1"}"""))
        assertEquals(null, NostrDeletions.dTagFromContent(30101, """{"type":"workout_completion"}"""))
        assertEquals(null, NostrDeletions.dTagFromContent(30101, "not json"))
    }
}
