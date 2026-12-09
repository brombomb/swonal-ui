package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.BeforeCommand
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.PowerActionLockPolicy.UntilCommand
import com.swonal.kiosk.util.WeightOffConfirmation.Result
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * The Restart / Shut Down wiring from the lock outcome to the command
 * ([PowerActionLockPolicy.untilCommand]), as `MainActivity.runPowerAction` runs it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UntilCommandTest {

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
    private inner class Attempt(
        val scope: TestScope,
        val startWithConfirmOff: Boolean,
        val replies: LockReplyLog = LockReplyLog(),
        val weight: Weight = Weight()
    ) {
        var confirmOff: suspend () -> Result = { Result.CONFIRMED_OFF }
        var requestLock: suspend () -> LockAnswer = { delay(10_000L); LockAnswer.NO_ANSWER }
        var duringPrepare: suspend () -> Unit = {}
        var duringRecordDispatch: suspend () -> Unit = {}
        var duringDispatch: suspend () -> Unit = {}
        var recordDispatchCalls = 0
        var undoCalls = 0
        var dispatched = false
        val repliesMark = replies.mark()
        val attemptMark = weight.mark()

        suspend fun run(): UntilCommand = PowerActionLockPolicy.untilCommand(
            startWithConfirmOff = startWithConfirmOff,
            confirmOff = { confirmOff() },
            requestLock = { requestLock() },
            weightEngagedNow = { weight.on },
            weightOnMark = { weight.mark() },
            weightOnFrameSince = { weight.onSince(it) },
            attemptWeightMark = attemptMark,
            ownershipUncertain = { false },
            replies = replies,
            repliesMark = repliesMark,
            prepare = { duringPrepare(); true },
            recordDispatch = { recordDispatchCalls++; duringRecordDispatch(); true },
            undo = { undoCalls++ },
            dispatch = { duringDispatch(); dispatched = true }
        )

        /** A lock request by someone else (the lock keeper), started now in the background. */
        fun keeperRequest(request: suspend () -> LockAnswer) {
            scope.backgroundScope.launch { replies.record(request) }
        }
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

    // --- lock replies on the no-answer path -----------------------------------------------------

    @Test
    fun `a keeper request trying to start during the dispatch write waits until after the command`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        var keeperSent = false
        attempt.duringRecordDispatch = {
            // The keeper wakes now and would send a request the daemon could answer (H, then a stall).
            attempt.keeperRequest {
                keeperSent = true
                attempt.replies.noteReply(LockAnswer.ACKNOWLEDGED)
                delay(10_000L)
                LockAnswer.ERROR
            }
            runCurrent()
            delay(500L)
        }
        attempt.duringDispatch = { assertFalse(keeperSent, "a keeper request started before the command") }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertFalse(keeperSent)
        // Admission reopened after the command: the keeper goes ahead.
        runCurrent()
        assertTrue(keeperSent)
    }

    @Test
    fun `a keeper request out at the decision that sends a byte and stalls refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.duringPrepare = {
            attempt.keeperRequest {
                delay(200L)
                // The daemon sends H, then stalls; the keeper's caller gives up 10 s later.
                attempt.replies.noteReply(LockAnswer.ACKNOWLEDGED)
                delay(10_000L)
                LockAnswer.ERROR
            }
            runCurrent()
        }
        assertRefused(BeforeCommand.REFUSE, confirmedOff = false, attempt.run())
        assertEquals(0, attempt.recordDispatchCalls)
        assertFalse(attempt.dispatched)
        assertEquals(1, attempt.undoCalls)
    }

    @Test
    fun `a reply byte to a request still on the wire, during the dispatch write, stops the no-answer command`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        // A request whose caller already gave up hears its first byte during the write.
        attempt.duringRecordDispatch = { attempt.replies.noteReply(LockAnswer.ACKNOWLEDGED) }
        // So the daemon is answering after all: confirm off first, which a stalled daemon can't.
        attempt.confirmOff = { Result.NO_RESPONSE }
        val result = attempt.run()
        assertTrue(result is UntilCommand.NotConfirmedOff && result.result == Result.NO_RESPONSE, "$result")
        assertFalse(attempt.dispatched)
        assertEquals(1, attempt.undoCalls)
    }

    @Test
    fun `an answer during the dispatch write takes the confirm-off path, then goes ahead once confirmed`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        var writes = 0
        attempt.duringRecordDispatch = { if (writes++ == 0) attempt.replies.noteReply(LockAnswer.ACKNOWLEDGED) }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertEquals(2, attempt.recordDispatchCalls)
        assertEquals(1, attempt.undoCalls)
        assertTrue(attempt.dispatched)
    }

    @Test
    fun `an error during the dispatch write refuses`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.duringRecordDispatch = { attempt.replies.noteReply(LockAnswer.ERROR) }
        assertRefused(BeforeCommand.REFUSE, confirmedOff = false, attempt.run())
        assertFalse(attempt.dispatched)
    }

    @Test
    fun `GO when a drained keeper request genuinely gets no answer`() = runTest {
        val attempt = Attempt(this, startWithConfirmOff = false)
        attempt.duringPrepare = {
            attempt.keeperRequest { delay(10_000L); LockAnswer.NO_ANSWER }
            runCurrent()
        }
        assertEquals(UntilCommand.Dispatched, attempt.run())
        assertTrue(attempt.dispatched)
        assertEquals(0, attempt.undoCalls)
    }

    // --- admission reopens on every way out ------------------------------------------------------

    @Test
    fun `admission reopens on every way out`() = runTest {
        // Dispatched.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringDispatch = { assertFalse(attempt.replies.admissionOpen, "closed through the command") }
            assertEquals(UntilCommand.Dispatched, attempt.run())
            assertTrue(attempt.replies.admissionOpen)
        }
        // Refused before the dispatch write.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringPrepare = { attempt.weight.pulse() }
            assertRefused(BeforeCommand.REFUSE_WEIGHT_ON, confirmedOff = false, attempt.run())
            assertTrue(attempt.replies.admissionOpen)
        }
        // Refused after it.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringRecordDispatch = { attempt.replies.noteReply(LockAnswer.ERROR) }
            assertRefused(BeforeCommand.REFUSE, confirmedOff = false, attempt.run())
            assertTrue(attempt.replies.admissionOpen)
        }
        // Back to confirm off, which failed.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringRecordDispatch = { attempt.replies.noteReply(LockAnswer.ACKNOWLEDGED) }
            attempt.confirmOff = { assertTrue(attempt.replies.admissionOpen); Result.NO_RESPONSE }
            assertTrue(attempt.run() is UntilCommand.NotConfirmedOff)
            assertTrue(attempt.replies.admissionOpen)
        }
        // The command threw.
        Attempt(this, startWithConfirmOff = false).also { attempt ->
            attempt.duringDispatch = { throw IllegalStateException("su crashed") }
            assertThrows<IllegalStateException> { attempt.run() }
            assertTrue(attempt.replies.admissionOpen)
        }
    }
}
