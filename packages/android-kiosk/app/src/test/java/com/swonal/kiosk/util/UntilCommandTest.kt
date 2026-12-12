package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.BeforeCommand
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.PowerActionLockPolicy.UntilCommand
import com.swonal.kiosk.util.WeightOffConfirmation.Result
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The Restart / Shut Down wiring from the lock outcome to the command
 * ([PowerActionLockPolicy.untilCommand]), as `MainActivity.runPowerAction` runs it, over a real
 * [LockChannel] with a fake daemon behind it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UntilCommandTest {

    private val url = "http://127.0.0.1:8765"

    /** Telemetry frames as the repository latches them: a mark is a frame count. */
    private class Weight {
        private val frames = ArrayList<Boolean>()
        var on = false
            private set

        fun frame(on: Boolean) {
            this.on = on
            frames += on
        }

        /** Weight on for one frame, off again by the next. */
        fun pulse() {
            frame(true)
            frame(false)
        }

        fun mark(): Int = frames.size
        fun onSince(mark: Int): Boolean = frames.drop(mark).any { it }
    }

    /** One attempt's fakes, and what happened to them. */
    private inner class Attempt(val scope: TestScope, val startWithConfirmOff: Boolean) {
        val weight = Weight()
        val events = ArrayList<String>()

        /** What the daemon answers each request with (and how long it takes): a silent daemon by default. */
        var daemon: suspend (locked: Boolean) -> LockChannel.Sent = {
            delay(10_000L)
            LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
        }
        var requestsSent = 0

        /**
         * What the daemon answers the lock request right before the command (after the dispatch
         * record), on both paths. By default as the attempt found it: an acknowledgement once the
         * weight was confirmed off, silence on the no-answer path. Counted apart, in [gateRequests].
         */
        var gate: suspend (locked: Boolean) -> LockChannel.Sent = {
            if (confirmOffCalls > 0) {
                LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
            } else {
                LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
            }
        }
        var gateRequests = 0
        private var atGate = false
        val channel = LockChannel { _, locked ->
            if (atGate) {
                gateRequests++
                gate(locked)
            } else {
                requestsSent++
                daemon(locked)
            }
        }

        /** The request on the wire when the attempt takes the channel (cancelled then). */
        var onTheWire: kotlinx.coroutines.Job? = null
        var confirmOff: suspend () -> Result = { Result.CONFIRMED_OFF }
        var confirmOffCalls = 0
        var endpointChanged = false
        var recordSaved = true

        /** [confirmOff] with the mark at the confirming reading; by default taken once it returns. */
        var confirmOffMarked: suspend () -> PowerActionLockPolicy.OffConfirmation<Int> = {
            val result = confirmOff()
            PowerActionLockPolicy.OffConfirmation(result, weight.mark())
        }
        var duringPrepare: suspend () -> Unit = {}
        var duringRecordDispatch: suspend () -> Unit = {}
        var duringDispatch: suspend () -> Unit = {}
        var recordDispatchCalls = 0
        var undoCalls = 0
        var dispatched = false
        val attemptMark = weight.mark()

        suspend fun run(): UntilCommand = PowerActionLockPolicy.untilCommand(
            startWithConfirmOff = startWithConfirmOff,
            stopKeeper = { events += "stop keeper" },
            takeChannel = {
                events += "take channel"
                channel.takeOwnership { onTheWire?.cancel() }
            },
            requestLock = { owner -> owner.request(url, locked = true) },
            confirmOff = { confirmOffCalls++; confirmOffMarked() },
            weightEngagedNow = { weight.on },
            weightOnFrameSince = { weight.onSince(it) },
            attemptWeightMark = attemptMark,
            ownershipUncertain = { false },
            endpointChanged = { endpointChanged },
            prepare = { duringPrepare(); true },
            recordDispatch = { recordDispatchCalls++; duringRecordDispatch(); atGate = recordSaved; recordSaved },
            undo = { undoCalls++ },
            dispatch = {
                atGate = false
                events += "dispatch"
                assertTrue(channel.isOwned, "the channel is held through the command")
                duringDispatch()
                dispatched = true
            }
        )
    }

    private fun assertRefused(expected: BeforeCommand, confirmedOff: Boolean, actual: UntilCommand) {
        assertTrue(actual is UntilCommand.Refused, "$actual")
        actual as UntilCommand.Refused
        assertEquals(expected, actual.reason)
        assertEquals(confirmedOff, actual.confirmedOff)
    }

    // --- weight on the confirm-off path ----------------------------------------------------------

    @Test
    fun `confirm-off path - an on-then-off weight pulse during the dispatch write refuses, and nothing is sent`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        attempt.duringRecordDispatch = { attempt.weight.pulse() }
        assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = true, attempt.run())
        assertFalse(attempt.dispatched)
        assertEquals(1, attempt.undoCalls)
        assertFalse(attempt.weight.on, "the pulse was over by the time of the check")
    }

    @Test
    fun `confirm-off path - an on-then-off pulse during the bookkeeping refuses too`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        attempt.duringPrepare = { attempt.weight.pulse() }
        assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = true, attempt.run())
        assertEquals(0, attempt.recordDispatchCalls)
        assertFalse(attempt.dispatched)
    }

    @Test
    fun `confirm-off path - weight read on before it was confirmed off doesn't count`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        // The weight was on when the attempt began; confirming it off turned it off.
        attempt.weight.frame(true)
        attempt.confirmOff = { attempt.weight.frame(false); Result.CONFIRMED_OFF }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertTrue(attempt.dispatched)
        assertEquals(0, attempt.undoCalls)
        assertEquals(0, attempt.requestsSent, "the confirm-off path asks nothing again while it prepares")
        assertEquals(1, attempt.gateRequests, "it asks once more, right before the command")
    }

    @Test
    fun `confirm-off path - weight that didn't confirm off is refused with the confirmation result`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        attempt.confirmOff = { Result.STILL_ENGAGED }
        val result = attempt.run()
        assertTrue(result is UntilCommand.NotConfirmedOff && result.result == Result.STILL_ENGAGED, "$result")
        assertFalse(attempt.dispatched)
    }

    @Test
    fun `no-answer path - an on-then-off pulse during the dispatch write refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.duringRecordDispatch = { attempt.weight.pulse() }
        assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = false, attempt.run())
        assertFalse(attempt.dispatched)
    }

    // --- the attempt owns the lock channel --------------------------------------------------------

    @Test
    fun `the keeper stops before the attempt takes the channel, and a silent daemon gets the restart`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertEquals(listOf("stop keeper", "take channel", "dispatch"), attempt.events)
        assertTrue(attempt.requestsSent >= 1)
    }

    @Test
    fun `a reply to a request from before the attempt can't steer it - its connection is closed`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        // The keeper's request from before is on the wire; the daemon would acknowledge it in 5 s.
        var staleAnswered = false
        var staleClosed = false
        attempt.daemon = { locked ->
            if (attempt.requestsSent == 1) {
                try {
                    delay(5_000L)
                    staleAnswered = true
                    LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
                } catch (e: CancellationException) {
                    staleClosed = true
                    throw e
                }
            } else {
                delay(10_000L)
                LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
            }
        }
        val stale = async { runCatching { attempt.channel.request(url, locked = true) } }
        attempt.onTheWire = stale
        runCurrent()
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertTrue(staleClosed, "taking the channel closed the old connection")
        assertFalse(staleAnswered)
    }

    @Test
    fun `another caller waits while the attempt owns the channel, through the command`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        var otherSent = false
        attempt.duringPrepare = {
            // An update (or the keeper) asks for the lock mid-attempt.
            async { attempt.channel.request(url, locked = true); otherSent = true }
            runCurrent()
        }
        attempt.duringRecordDispatch = {
            assertFalse(otherSent)
            assertEquals(1, attempt.requestsSent, "only the attempt's own request went out")
        }
        var sentByCommandEnd = 0
        val asked = ArrayList<Boolean>()
        val silent = attempt.daemon
        attempt.daemon = { locked -> asked += locked; silent(locked) }
        attempt.duringDispatch = {
            // Not even during the command: nothing slips in between the final check and it. The
            // only request is the attempt's own re-assertion of the lock.
            runCurrent()
            assertFalse(otherSent)
            assertEquals(2, attempt.requestsSent, "the attempt re-asserts the lock during the command")
            assertEquals(listOf(true, true), asked, "both requests ask for the lock")
            sentByCommandEnd = attempt.requestsSent
        }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        // Released once the command returned: it goes now.
        runCurrent()
        assertTrue(attempt.requestsSent > sentByCommandEnd)
        advanceTimeBy(30_000L)
        runCurrent()
        assertTrue(otherSent)
    }

    @Test
    fun `a reply with no complete status refuses the no-answer restart`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        // H, then a stall: an error once the read gives up, never an acknowledgement.
        attempt.daemon = { delay(10_000L); LockChannel.Sent(LockAnswer.ERROR, abandoned = false) }
        assertRefused(BeforeCommand.REFUSE, confirmedOff = false, attempt.run())
        assertEquals(0, attempt.recordDispatchCalls)
        assertFalse(attempt.dispatched)
        assertEquals(1, attempt.undoCalls)
    }

    @Test
    fun `only the attempt's own completed acknowledgement takes the confirm-off path`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.daemon = { delay(10L); LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false) }
        var confirmations = 0
        attempt.confirmOff = { confirmations++; Result.CONFIRMED_OFF }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        // One confirm-off pass: confirmed off before it prepares, and again after the final
        // acknowledgement right before the command.
        assertEquals(2, confirmations)
        assertEquals(1, attempt.undoCalls)
        assertEquals(1, attempt.recordDispatchCalls, "no dispatch record before the confirm-off pass")
    }

    // --- the channel is released on every way out -------------------------------------------------

    @Test
    fun `the channel is released on every way out`() = runTest {
        // Refused before the dispatch write.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringPrepare = { attempt.weight.pulse() }
            assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = false, attempt.run())
            assertFalse(attempt.channel.isOwned)
        }
        // Refused on a reply.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.daemon = { LockChannel.Sent(LockAnswer.ERROR, abandoned = false) }
            assertRefused(BeforeCommand.REFUSE, confirmedOff = false, attempt.run())
            assertFalse(attempt.channel.isOwned)
        }
        // Not confirmed off.
        Attempt(this, startWithConfirmOff = true).also { attempt ->
            attempt.confirmOff = { Result.NO_RESPONSE }
            assertTrue(attempt.run() is UntilCommand.NotConfirmedOff)
            assertFalse(attempt.channel.isOwned)
        }
        // The command threw.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringDispatch = { throw IllegalStateException("su crashed") }
            assertThrows<IllegalStateException> { attempt.run() }
            assertFalse(attempt.channel.isOwned)
        }
        // The bookkeeping threw.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringPrepare = { throw IllegalStateException("disk") }
            assertThrows<IllegalStateException> { attempt.run() }
            assertFalse(attempt.channel.isOwned)
        }
    }

    @Test
    fun `while the command runs, the attempt re-asserts the lock itself, so a daemon restart is locked again`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        // The daemon's in-memory lock: a restart drops it.
        var daemonLocked = false
        attempt.daemon = { locked ->
            delay(10L)
            daemonLocked = locked
            LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
        }
        var sentDuringCommand = 0
        var lockedAgainDuringCommand = false
        attempt.duringDispatch = {
            val before = attempt.requestsSent
            delay(3_000L)
            // The daemon restarts while the command runs: it comes back unlocked.
            daemonLocked = false
            delay(6_000L)
            lockedAgainDuringCommand = daemonLocked
            sentDuringCommand = attempt.requestsSent - before
        }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertTrue(lockedAgainDuringCommand, "re-asserted through the attempt's own ownership while the command ran")
        assertTrue(sentDuringCommand >= 2, "sent $sentDuringCommand")
        assertFalse(attempt.channel.isOwned, "let go once the command returned")
        // And it stops with the command.
        val after = attempt.requestsSent
        delay(20_000L)
        assertEquals(after, attempt.requestsSent)
    }

    // --- round 25: the lock right before the command, and the confirming reading ----------------

    @Test
    fun `confirm-off path - a daemon that restarted during the dispatch write and doesn't answer refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        // The daemon restarts while the dispatch record is written: it is down at the gate.
        attempt.gate = {
            delay(10_000L)
            LockChannel.Sent(LockAnswer.NO_ANSWER, abandoned = true)
        }
        assertRefused(BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED, confirmedOff = true, actual = attempt.run())
        assertFalse(attempt.dispatched, "no command without the lock acknowledged after the record write")
        assertEquals(1, attempt.gateRequests)
        assertEquals(1, attempt.undoCalls)
    }

    @Test
    fun `confirm-off path - a daemon that restarted during the dispatch write is locked again before the command`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        var daemonLocked = true
        attempt.duringRecordDispatch = { daemonLocked = false } // restarted: its in-memory lock is gone
        attempt.gate = { locked ->
            daemonLocked = locked
            LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
        }
        var lockedAtCommand = false
        attempt.duringDispatch = { lockedAtCommand = daemonLocked }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertTrue(lockedAtCommand, "the lock was acknowledged again before the command")
    }

    @Test
    fun `confirm-off path - an error at the lock check right before the command refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        attempt.gate = { LockChannel.Sent(LockAnswer.ERROR, abandoned = false) }
        assertRefused(BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED, confirmedOff = true, actual = attempt.run())
        assertFalse(attempt.dispatched)
    }

    @Test
    fun `confirm-off path - the weight is checked again after the lock check right before the command`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        attempt.gate = {
            attempt.weight.pulse()
            LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false)
        }
        assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = true, actual = attempt.run())
        assertFalse(attempt.dispatched)
    }

    @Test
    fun `the no-answer path asks once more right before the command, and goes on while the daemon stays silent`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertEquals(1, attempt.gateRequests)
        assertEquals(0, attempt.confirmOffCalls, "still silent: nothing to confirm")
    }

    @Test
    fun `confirm-off path - a pulse after the reading that confirmed off, before the policy looks, refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        attempt.confirmOffMarked = {
            // The reading that confirms the weight off...
            val confirmedAt = attempt.weight.mark()
            // ...then the telemetry reader records an on frame and an off frame before it returns.
            attempt.weight.pulse()
            PowerActionLockPolicy.OffConfirmation(Result.CONFIRMED_OFF, confirmedAt)
        }
        assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = true, actual = attempt.run())
        assertFalse(attempt.dispatched)
    }

    // --- round 26: the lock answer right before the command, on both paths ---------------------

    @Test
    fun `confirm-off path - an acknowledgement right before the command still needs the weight confirmed off again`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        // The first confirmation holds; the one after the final acknowledgement gets no fresh frames.
        var calls = 0
        attempt.confirmOff = { if (++calls == 1) Result.CONFIRMED_OFF else Result.NO_RESPONSE }
        val result = attempt.run()
        assertTrue(result is UntilCommand.NotConfirmedOff, "$result")
        assertEquals(Result.NO_RESPONSE, (result as UntilCommand.NotConfirmedOff).result)
        assertFalse(attempt.dispatched)
        assertEquals(1, attempt.undoCalls)
        assertEquals(2, attempt.confirmOffCalls)
    }

    @Test
    fun `confirm-off path - the weight is confirmed off again after the final acknowledgement, before the command`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = true)
        var confirmedAfterGate = false
        attempt.confirmOff = {
            if (attempt.gateRequests > 0) confirmedAfterGate = true
            Result.CONFIRMED_OFF
        }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertTrue(confirmedAfterGate, "a confirmation after the acknowledgement")
        assertEquals(2, attempt.confirmOffCalls)
    }

    @Test
    fun `no-answer path - a daemon that came back during the dispatch write is asked, and its acknowledgement needs the weight confirmed off`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.gate = { LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false) }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertEquals(1, attempt.gateRequests)
        assertEquals(1, attempt.confirmOffCalls, "confirmed off after the acknowledgement")

        val unconfirmed = Attempt(this, startWithConfirmOff = false)
        unconfirmed.gate = { LockChannel.Sent(LockAnswer.ACKNOWLEDGED, abandoned = false) }
        unconfirmed.confirmOff = { Result.STILL_ENGAGED }
        val result = unconfirmed.run()
        assertTrue(result is UntilCommand.NotConfirmedOff, "$result")
        assertEquals(Result.STILL_ENGAGED, (result as UntilCommand.NotConfirmedOff).result)
        assertFalse(unconfirmed.dispatched)
        assertEquals(1, unconfirmed.undoCalls)
    }

    @Test
    fun `no-answer path - an error right before the command refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.gate = { LockChannel.Sent(LockAnswer.ERROR, abandoned = false) }
        assertRefused(BeforeCommand.REFUSE, confirmedOff = false, actual = attempt.run())
        assertFalse(attempt.dispatched)
        assertEquals(1, attempt.undoCalls)
    }

    @Test
    fun `a dispatch record that wasn't saved refuses before the final lock request`() = runTest {
        for (confirmOff in listOf(true, false)) {
            val attempt = Attempt(this, startWithConfirmOff = confirmOff)
            attempt.recordSaved = false
            assertRefused(BeforeCommand.REFUSE_RECORD_NOT_SAVED, confirmedOff = confirmOff, actual = attempt.run())
            assertEquals(0, attempt.gateRequests, "confirmOff=$confirmOff")
            assertFalse(attempt.dispatched)
        }
    }

    @Test
    fun `a daemon address changed during the attempt refuses right before the command, on both paths`() = runTest {
        for (confirmOff in listOf(true, false)) {
            val attempt = Attempt(this, startWithConfirmOff = confirmOff)
            // Diagnostics saves another loopback port while the dispatch record is written.
            attempt.duringRecordDispatch = { attempt.endpointChanged = true }
            assertRefused(BeforeCommand.REFUSE_ENDPOINT_CHANGED, confirmedOff = confirmOff, actual = attempt.run())
            assertFalse(attempt.dispatched, "confirmOff=$confirmOff")
            assertEquals(1, attempt.undoCalls)
        }
    }
}
