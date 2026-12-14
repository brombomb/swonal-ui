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
        runCurrent()
        // The acquisition was abandoned, so the daemon answering reconciles: the release once more.
        assertEquals(listOf(true, false, false), wire.sent)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, release.await())
    }

    @Test
    fun `a waiter superseded while the first request is pending never sends, in either direction`() = runTest {
        for (first in listOf(true, false)) {
            val wire = FakeWire()
            val pending = async { wire.channel.request(url, locked = first) }
            runCurrent()
            // first, then the other state, then first again, all while the first request is out.
            val middle = async { wire.channel.request(url, locked = !first) }
            runCurrent()
            val last = async { wire.channel.request(url, locked = first) }
            runCurrent()
            wire.answer(LockAnswer.ACKNOWLEDGED)
            runCurrent()
            assertEquals(LockAnswer.NO_ANSWER, middle.await(), "$first -> ${!first} -> $first")
            wire.answer(LockAnswer.ACKNOWLEDGED)
            assertEquals(LockAnswer.ACKNOWLEDGED, last.await())
            assertEquals(LockAnswer.ACKNOWLEDGED, pending.await())
            runCurrent()
            // The superseded state never reached the wire, before or after the newer one.
            assertEquals(listOf(first, first), wire.sent, "$first -> ${!first} -> $first")
        }
    }

    /**
     * A daemon whose handlers survive the kiosk giving up: a request that hangs is applied later,
     * when the daemon recovers, after the newer request that it overtook ([_cmd_lock] order).
     */
    private class SurvivingDaemon {
        var locked = false
        val history = ArrayList<Boolean>()
        var sends = 0
        private val stale = ArrayList<Boolean>()
        var hangNext = 0

        val channel = LockChannel { _, wanted ->
            sends++
            if (hangNext > 0) {
                hangNext--
                stale += wanted
                LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
            } else {
                apply(wanted)
                // The surviving stale handlers run now, after the newer one.
                stale.forEach { apply(it) }
                stale.clear()
                LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
            }
        }

        private fun apply(state: Boolean) {
            locked = state
            history += state
        }
    }

    @Test
    fun `a stale acquisition landing after a newer release is reconciled to the release`() = runTest {
        val daemon = SurvivingDaemon()
        daemon.hangNext = 1
        assertEquals(LockAnswer.NO_ANSWER, daemon.channel.request(url, locked = true))
        assertTrue(daemon.channel.abandonedAcquisitionUnreleased())
        assertEquals(LockAnswer.ACKNOWLEDGED, daemon.channel.request(url, locked = false))
        // The release, then the stale acquisition landing late, then the reconciliation.
        assertEquals(listOf(false, true, false), daemon.history)
        assertFalse(daemon.locked)
        assertFalse(daemon.channel.abandonedAcquisitionUnreleased())
        assertEquals(3, daemon.sends)
    }

    @Test
    fun `a stale release landing after a newer acquisition is reconciled to the acquisition`() = runTest {
        val daemon = SurvivingDaemon()
        daemon.hangNext = 1
        assertEquals(LockAnswer.NO_ANSWER, daemon.channel.request(url, locked = false))
        assertEquals(LockAnswer.ACKNOWLEDGED, daemon.channel.request(url, locked = true))
        assertEquals(listOf(true, false, true), daemon.history)
        assertTrue(daemon.locked)
        assertEquals(3, daemon.sends)
    }

    @Test
    fun `reconciliation happens once, only after something was abandoned`() = runTest {
        val daemon = SurvivingDaemon()
        daemon.channel.request(url, locked = true)
        daemon.channel.request(url, locked = false)
        assertEquals(2, daemon.sends, "nothing abandoned: nothing re-sent")
        daemon.hangNext = 2
        daemon.channel.request(url, locked = true)
        daemon.channel.request(url, locked = false)
        daemon.channel.request(url, locked = true)
        // Two abandoned, then one answer and one reconciliation; later answers don't re-send.
        assertEquals(6, daemon.sends)
        daemon.channel.request(url, locked = false)
        assertEquals(7, daemon.sends)
        assertFalse(daemon.locked)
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
        runCurrent()
        // The owner's request was abandoned: the daemon answering reconciles once.
        assertEquals(4, wire.sent.size)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, other.await())
    }

    @Test
    fun `a caller already queued for the wire when an owner takes over waits for the release`() = runTest {
        val wire = FakeWire()
        val mark = wire.channel.mark()
        val first = async { wire.channel.request(url, locked = true) }
        runCurrent()
        val queued = async { wire.channel.request(url, locked = true) }
        runCurrent()
        val ownerJob = async { wire.channel.takeOwnership { first.cancel() } }
        runCurrent()
        val owner = ownerJob.await()
        runCurrent()
        assertEquals(1, wire.sent.size, "the queued caller didn't slip in ahead of the owner")
        // The takeover cancelled the first request while it was out: recorded as possibly landing later.
        assertEquals(1, wire.cancelled)
        assertTrue(wire.channel.acquisitionAbandonedSince(mark), "the cancelled request is recorded as abandoned")
        owner.release()
        runCurrent()
        assertEquals(2, wire.sent.size)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        runCurrent()
        // The takeover cancelled the first request while it was out, so it may still land: the
        // queued caller's answer reconciles to the newest state asked for.
        assertEquals(listOf(true, true, true), wire.sent)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, queued.await())
    }

    @Test
    fun `an owner cancelled while waiting for the wire leaves the channel open to others`() = runTest {
        val wire = FakeWire()
        val first = async { wire.channel.request(url, locked = true) }
        runCurrent()
        // The request on the wire isn't cancellable from here, so taking the channel waits for it.
        val taking = async { wire.channel.takeOwnership { } }
        runCurrent()
        assertTrue(wire.channel.isOwned)
        taking.cancel()
        runCurrent()
        assertFalse(wire.channel.isOwned)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, first.await())
        val next = async { wire.channel.request(url, locked = true) }
        runCurrent()
        assertEquals(2, wire.sent.size)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, next.await())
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
        assertTrue(wire.channel.abandonedAcquisitionUnreleased())
        // Even a release the daemon acknowledges afterwards doesn't retire it.
        val release = async { wire.channel.request(url, locked = false) }
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED)
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED) // the reconciliation
        assertEquals(LockAnswer.ACKNOWLEDGED, release.await())
        assertTrue(wire.channel.acquisitionAbandonedSince(mark))
        // But it is no longer newer than the last acknowledged release.
        assertFalse(wire.channel.abandonedAcquisitionUnreleased())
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

    @Test
    fun `no reconciliation while the channel is owned - it waits for the next answer after the release`() = runTest {
        val daemon = SurvivingDaemon()
        daemon.hangNext = 1
        daemon.channel.request(url, locked = true)
        val owner = daemon.channel.takeOwnership { }
        // The owner's own answered request: nothing extra goes out on its behalf.
        assertEquals(LockAnswer.ACKNOWLEDGED, owner.request(url, locked = true))
        assertEquals(2, daemon.sends)
        owner.release()
        // The next answer after the release reconciles.
        assertEquals(LockAnswer.ACKNOWLEDGED, daemon.channel.request(url, locked = false))
        assertEquals(4, daemon.sends)
        assertFalse(daemon.locked)
    }

    @Test
    fun `a reconciliation that isn't acknowledged makes the answer an error - the lock state is unknown`() = runTest {
        for (reconciled in listOf(
            LockChannel.Sent(LockAnswer.ERROR, abandoned = false),
            LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true),
            LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = false)
        )) {
            val replies = ArrayDeque(
                listOf(
                    LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true),
                    LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false),
                    reconciled
                )
            )
            val channel = LockChannel { _, _ -> replies.removeFirst() }
            channel.request(url, locked = false)
            // Acknowledged, but the reconciliation after it wasn't: ERROR, never ACKNOWLEDGED.
            assertEquals(LockAnswer.ERROR, channel.request(url, locked = true), "$reconciled")
            assertTrue(replies.isEmpty())
        }
        // An acknowledged reconciliation keeps the first answer.
        val replies = ArrayDeque(
            listOf(
                LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true),
                LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false),
                LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
            )
        )
        val channel = LockChannel { _, _ -> replies.removeFirst() }
        channel.request(url, locked = false)
        assertEquals(LockAnswer.ACKNOWLEDGED, channel.request(url, locked = true))
    }

    @Test
    fun `a caller cancelled while its request is out records it as abandoned`() = runTest {
        val wire = FakeWire()
        val mark = wire.channel.mark()
        // The update dialog's cancel, or the keeper being stopped, while its acquisition is out.
        val caller = async { wire.channel.request(url, locked = true) }
        runCurrent()
        assertEquals(1, wire.sent.size)
        caller.cancel()
        runCurrent()
        assertEquals(1, wire.cancelled)
        // It may have reached the daemon and still land there.
        assertTrue(wire.channel.acquisitionAbandonedSince(mark))
        assertTrue(wire.channel.abandonedAcquisitionUnreleased())
        // So the next answer reconciles to the newest state asked for.
        val release = async { wire.channel.request(url, locked = false) }
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED)
        runCurrent()
        assertEquals(listOf(true, false, false), wire.sent)
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, release.await())
    }

    @Test
    fun `a caller cancelled while it waited for the wire isn't counted`() = runTest {
        val wire = FakeWire()
        val mark = wire.channel.mark()
        val first = async { wire.channel.request(url, locked = true) }
        runCurrent()
        val waiting = async { wire.channel.request(url, locked = true) }
        runCurrent()
        waiting.cancel()
        runCurrent()
        wire.answer(LockAnswer.ACKNOWLEDGED)
        assertEquals(LockAnswer.ACKNOWLEDGED, first.await())
        assertEquals(listOf(true), wire.sent, "the cancelled waiter never sent")
        assertFalse(wire.channel.acquisitionAbandonedSince(mark))
    }
}
