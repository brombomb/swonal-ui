package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LockChannelTest {

    private val url = "http://127.0.0.1:8765"

    /** A daemon behind the channel: records what goes on the wire, answers when told to. */
    private class FakeWire {
        val sent = ArrayList<Boolean>()
        var inFlight = 0
        var maxInFlight = 0
        var cancelled = 0
        private val pending = ArrayDeque<CompletableDeferred<LockChannel.Sent>>()

        /** Answers the oldest request still waiting. */
        fun answer(answer: LockAnswer, abandoned: Boolean = false) {
            pending.removeFirst().complete(LockChannel.Sent(answer, abandoned))
        }

        val channel = LockChannel { _, locked ->
            sent += locked
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            val reply = CompletableDeferred<LockChannel.Sent>().also { pending.addLast(it) }
            try {
                reply.await()
            } catch (e: CancellationException) {
                cancelled++
                throw e
            } finally {
                inFlight--
                pending.remove(reply)
            }
        }
    }

    @Test
    fun `one request on the wire at a time, first come first served`() = runTest {
        val wire = FakeWire()
        val answers = List(3) { async { wire.channel.request(url, locked = true) } }
        runCurrent()
        assertEquals(1, wire.sent.size)
        repeat(3) {
            wire.answer(LockAnswer.ACKNOWLEDGED)
            runCurrent()
        }
        assertEquals(List(3) { LockAnswer.ACKNOWLEDGED }, answers.awaitAll())
        assertEquals(3, wire.sent.size)
        assertEquals(1, wire.maxInFlight)
    }

    @Test
    fun `a release superseded by a newer acquisition never goes out after it`() = runTest {
        val wire = FakeWire()
        val first = async { wire.channel.request(url, locked = true) }
        runCurrent()
        // The attempt is over: release. Then something asks for the lock again before the release's turn.
        val release = async { wire.channel.request(url, locked = false) }
        runCurrent()
        val again = async { wire.channel.request(url, locked = true) }
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED)
        runCurrent()
        // The superseded release returns without sending; the newer acquisition goes out.
        assertEquals(LockAnswer.NO_ANSWER, release.await())
        assertEquals(listOf(true, true), wire.sent)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, again.await())
        assertEquals(LockAnswer.ACKNOWLEDGED, first.await())
        // Nobody re-sends a state later.
        runCurrent()
        assertEquals(listOf(true, true), wire.sent)
    }

    @Test
    fun `a release nobody supersedes goes out after the acquisition ahead of it`() = runTest {
        val wire = FakeWire()
        async { wire.channel.request(url, locked = true) }
        runCurrent()
        val release = async { wire.channel.request(url, locked = false) }
        runCurrent()
        wire.answer(LockAnswer.NO_ANSWER, abandoned = true)
        runCurrent()
        assertEquals(listOf(true, false), wire.sent)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, release.await())
    }

    @Test
    fun `an owner closes the request on the wire, keeps everyone else off, and lets them back on release`() = runTest {
        val wire = FakeWire()
        // The lock keeper's request, on the wire to a silent daemon.
        val stale = async { runCatching { wire.channel.request(url, locked = true) } }
        runCurrent()
        val ownerJob = async { wire.channel.takeOwnership { stale.cancel() } }
        runCurrent()
        val owner = ownerJob.await()
        assertEquals(1, wire.cancelled, "the open connection was closed")
        assertTrue(wire.channel.isOwned)
        // Someone else (an update, the keeper again) waits while the attempt owns the channel.
        val other = async { wire.channel.request(url, locked = true) }
        runCurrent()
        assertEquals(1, wire.sent.size)
        // Only the owner's own, fresh requests go out.
        val own = async { owner.request(url, locked = true) }
        runCurrent()
        assertEquals(2, wire.sent.size)
        wire.answer(LockAnswer.NO_ANSWER, abandoned = true)
        assertEquals(LockAnswer.NO_ANSWER, own.await())
        runCurrent()
        assertEquals(2, wire.sent.size, "nobody else went while owned")
        owner.release()
        owner.release()
        assertFalse(wire.channel.isOwned)
        runCurrent()
        assertEquals(3, wire.sent.size)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, other.await())
    }

    @Test
    fun `a caller already queued for the wire when an owner takes over waits for the release`() = runTest {
        val wire = FakeWire()
        val first = async { wire.channel.request(url, locked = true) }
        runCurrent()
        val queued = async { wire.channel.request(url, locked = true) }
        runCurrent()
        val ownerJob = async { wire.channel.takeOwnership { first.cancel() } }
        runCurrent()
        val owner = ownerJob.await()
        runCurrent()
        assertEquals(1, wire.sent.size, "the queued caller didn't slip in ahead of the owner")
        owner.release()
        runCurrent()
        assertEquals(2, wire.sent.size)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, queued.await())
    }

    @Test
    fun `an abandoned acquisition is recorded as possibly landing later, not as retired`() = runTest {
        val wire = FakeWire()
        val mark = wire.channel.mark()
        assertFalse(wire.channel.acquisitionAbandonedSince(mark))
        val acquire = async { wire.channel.request(url, locked = true) }
        runCurrent()
        wire.answer(LockAnswer.NO_ANSWER, abandoned = true)
        acquire.await()
        // Even a release the daemon acknowledges afterwards doesn't retire it.
        val release = async { wire.channel.request(url, locked = false) }
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, release.await())
        assertTrue(wire.channel.acquisitionAbandonedSince(mark))
        assertFalse(wire.channel.acquisitionAbandonedSince(wire.channel.mark()))
        // Answered or refused requests aren't abandoned, and neither is an abandoned release.
        val later = wire.channel.mark()
        val answered = async { wire.channel.request(url, locked = true) }
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED)
        answered.await()
        val abandonedRelease = async { wire.channel.request(url, locked = false) }
        runCurrent()
        wire.answer(LockAnswer.NO_ANSWER, abandoned = true)
        abandonedRelease.await()
        assertFalse(wire.channel.acquisitionAbandonedSince(later))
    }

    @Test
    fun `a silent request holds the wire only until it is answered or gives up`() = runTest {
        // The send itself is bounded (the read timeout); here it gives up after 10 s.
        var sent = 0
        val channel = LockChannel { _, _ ->
            sent++
            delay(10_000L)
            LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
        }
        val first = async { channel.request(url, locked = true) }
        val second = async { channel.request(url, locked = true) }
        runCurrent()
        assertEquals(1, sent)
        assertEquals(LockAnswer.NO_ANSWER, first.await())
        runCurrent()
        assertEquals(2, sent)
        assertEquals(LockAnswer.NO_ANSWER, second.await())
        assertEquals(20_000L, testScheduler.currentTime)
    }
}
