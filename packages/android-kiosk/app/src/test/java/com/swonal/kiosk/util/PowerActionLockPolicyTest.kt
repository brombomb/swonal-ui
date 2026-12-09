package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.BootPlanner
import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorStateCheck
import com.swonal.kiosk.receiver.StockServiceState
import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.PowerActionLockPolicy.Outcome
import com.swonal.kiosk.util.PowerActionLockPolicy.Step
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PowerActionLockPolicyTest {

    private val restart = DevicePower.Action.RESTART
    private val shutDown = DevicePower.Action.SHUT_DOWN
    private val grace = PowerActionLockPolicy.UNANSWERED_GRACE_MS

    // --- afterLockRequest -------------------------------------------------------------------

    private fun ctx(
        owns: Boolean = true,
        weightOn: Boolean = false,
        silent: Boolean = false
    ) = PowerActionLockPolicy.Context(owns, weightOn, silent)

    /** Every context, for answers that must not depend on it. */
    private fun allContexts() = listOf(true, false).flatMap { owns ->
        listOf(true, false).flatMap { weightOn ->
            listOf(true, false).map { silent -> ctx(owns, weightOn, silent) }
        }
    }

    @Test
    fun `an acknowledged lock confirms the weight is off, whatever else holds`() {
        for (action in DevicePower.Action.values()) {
            for (c in allContexts()) {
                assertEquals(Step.CONFIRM_OFF, PowerActionLockPolicy.afterLockRequest(action, LockAnswer.ACKNOWLEDGED, c))
            }
        }
    }

    @Test
    fun `an error answer keeps today's refusal, whatever else holds`() {
        for (action in DevicePower.Action.values()) {
            for (c in allContexts()) {
                assertEquals(Step.REFUSE, PowerActionLockPolicy.afterLockRequest(action, LockAnswer.ERROR, c))
            }
        }
    }

    @Test
    fun `unless a live check shows Swonal owns the motor, no answer keeps today's refusal for both actions`() {
        for (action in DevicePower.Action.values()) {
            for (c in allContexts().filter { !it.swonalOwnsMotor }) {
                assertEquals(Step.REFUSE, PowerActionLockPolicy.afterLockRequest(action, LockAnswer.NO_ANSWER, c))
            }
        }
    }

    @Test
    fun `no answer never lets Shut Down through`() {
        for (c in allContexts().filter { it.swonalOwnsMotor }) {
            assertEquals(
                Step.REFUSE_SHUT_DOWN_UNANSWERED,
                PowerActionLockPolicy.afterLockRequest(shutDown, LockAnswer.NO_ANSWER, c)
            )
        }
    }

    @Test
    fun `no answer while the weight reads on refuses Restart, before the second tap or after`() {
        for (c in allContexts().filter { it.swonalOwnsMotor && it.weightReportedOn }) {
            assertEquals(
                Step.REFUSE_RESTART_WEIGHT_ON,
                PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, c)
            )
        }
    }

    @Test
    fun `no answer on a first Restart asks for a second tap, and only silence since it restarts`() {
        assertEquals(
            Step.ASK_TO_CONFIRM_RESTART,
            PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, ctx(silent = false))
        )
        assertEquals(
            Step.RESTART_WITHOUT_CONFIRMATION,
            PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, ctx(silent = true))
        )
    }

    // --- swonalOwnsMotor --------------------------------------------------------------------

    @Test
    fun `Swonal owns the motor only when its daemon is installed and stock's motor service is disabled`() {
        fun check(stock: StockServiceState, portRootOnly: Boolean = true) = MotorStateCheck(stock, portRootOnly)
        assertTrue(PowerActionLockPolicy.swonalOwnsMotor(DaemonPresence.INSTALLED, check(StockServiceState.DISABLED)))
        // USB re-enumeration can reset the port's permissions; stock still can't drive it.
        assertTrue(PowerActionLockPolicy.swonalOwnsMotor(DaemonPresence.INSTALLED, check(StockServiceState.DISABLED, false)))
        // Handed to stock Tonal (since boot or right now), or can't tell: not Swonal's.
        assertFalse(PowerActionLockPolicy.swonalOwnsMotor(DaemonPresence.INSTALLED, check(StockServiceState.ENABLED)))
        assertFalse(PowerActionLockPolicy.swonalOwnsMotor(DaemonPresence.INSTALLED, check(StockServiceState.UNKNOWN)))
        assertFalse(PowerActionLockPolicy.swonalOwnsMotor(DaemonPresence.INSTALLED, null))
        for (daemon in listOf(DaemonPresence.NOT_FOUND, DaemonPresence.UNKNOWN)) {
            assertFalse(PowerActionLockPolicy.swonalOwnsMotor(daemon, check(StockServiceState.DISABLED)))
        }
    }

    @Test
    fun `the live check reads the boot hook's root probes`() {
        // The same read-only probes the boot hook records its outcome from.
        val installed = BootPlanner.parseDaemonProbe(0, "swonal-daemon-probe:found:/data/x")
        assertEquals(DaemonPresence.INSTALLED, installed)
        val disabled = BootPlanner.parseMotorStateCheck(
            0,
            "swonal-motor-check:stock=disabled\nswonal-motor-check:port=missing\nswonal-motor-check:done"
        )
        assertTrue(PowerActionLockPolicy.swonalOwnsMotor(installed, disabled))
        val enabled = BootPlanner.parseMotorStateCheck(
            0,
            "swonal-motor-check:stock=enabled\nswonal-motor-check:port=missing\nswonal-motor-check:done"
        )
        assertFalse(PowerActionLockPolicy.swonalOwnsMotor(installed, enabled))
        // A check cut short (or not root) can't tell.
        assertFalse(PowerActionLockPolicy.swonalOwnsMotor(installed, BootPlanner.parseMotorStateCheck(2, "")))
    }

    @Test
    fun `the window is 30 s, inclusive, on the monotonic clock`() {
        assertEquals(30_000L, PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS)
        val armedAt = 1_000_000L
        assertTrue(PowerActionLockPolicy.confirmsInWindow(armedAt, armedAt))
        assertTrue(PowerActionLockPolicy.confirmsInWindow(armedAt, armedAt + 30_000L))
        assertFalse(PowerActionLockPolicy.confirmsInWindow(armedAt, armedAt + 30_001L))
        // A clock that went backwards is not a tap inside the window.
        assertFalse(PowerActionLockPolicy.confirmsInWindow(armedAt, armedAt - 1L))
    }

    // --- messages ---------------------------------------------------------------------------

    @Test
    fun `the Restart message says why, how long to tap again, and names the power switch`() {
        val msg = PowerActionLockPolicy.RESTART_UNANSWERED_MESSAGE
        assertTrue(msg.startsWith("Swonal's motor software isn't answering"))
        // The popup's tap-to-confirm stays: tap Restart, then tap again, inside the window.
        assertTrue(msg.contains("open Quick Preferences and tap Restart, then tap again to confirm, within 30 s"))
        // Tries, not promises; the power switch if it still feels on.
        assertTrue(msg.contains("tries to turn the weight off when it starts"))
        assertTrue(msg.contains("if the weight still feels on after the restart, or is on now, use the power switch on the back of the Tonal"))
        assertFalse(msg.contains("turns the weight off"))
        // The dial can't be trusted with the daemon gone: never send the lifter to WEIGHT OFF here.
        assertFalse(msg.contains("WEIGHT OFF"))
    }

    @Test
    fun `the Shut Down message refuses, says why, and points to Restart and the power switch`() {
        val msg = PowerActionLockPolicy.SHUT_DOWN_UNANSWERED_MESSAGE
        assertTrue(msg.contains("won't shut down"))
        assertTrue(msg.contains("nothing to turn the weight off"))
        assertTrue(msg.contains("Use Restart instead"))
        assertTrue(msg.contains("power switch on the back of the Tonal"))
        assertFalse(msg.contains("WEIGHT OFF"))
    }

    @Test
    fun `the weight-on refusal names the power switch and the confirmed message the wait`() {
        val weightOn = PowerActionLockPolicy.RESTART_WEIGHT_ON_MESSAGE
        assertTrue(weightOn.contains("won't restart"))
        assertTrue(weightOn.contains("power switch on the back of the Tonal"))
        assertFalse(weightOn.contains("WEIGHT OFF"))
        assertEquals(
            "Restart confirmed. Tonal restarts within about 40 s if the motor software still isn't answering.",
            PowerActionLockPolicy.RESTART_CONFIRMED_MESSAGE
        )
    }

    @Test
    fun `the cancelled message names the 30 s window`() {
        assertEquals(
            "Restart cancelled: it wasn't tapped again within 30 s.",
            PowerActionLockPolicy.RESTART_NOT_CONFIRMED_MESSAGE
        )
    }

    // --- RestartConfirmation ----------------------------------------------------------------

    @Test
    fun `a second Restart tap inside the window confirms`() = runTest {
        var now = 5_000L
        val confirmation = RestartConfirmation { now }
        val result = async { confirmation.await() }
        runCurrent()
        now += 29_999L
        assertTrue(confirmation.answer())
        assertTrue(result.await())
    }

    @Test
    fun `no second tap within the window means no restart`() = runTest {
        val confirmation = RestartConfirmation { 0L }
        val result = async { confirmation.await() }
        runCurrent()
        advanceTimeBy(PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS + 1L)
        assertFalse(result.await())
        // The wait is over, so a later tap starts a new attempt instead of answering this one.
        assertFalse(confirmation.answer())
    }

    @Test
    fun `a tap the monotonic clock puts past the window does not confirm`() = runTest {
        var now = 5_000L
        val confirmation = RestartConfirmation { now }
        val result = async { confirmation.await() }
        runCurrent()
        // Coroutine time can lag the monotonic clock (e.g. deep sleep); the monotonic clock decides.
        now += PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS + 1L
        assertTrue(confirmation.answer())
        assertFalse(result.await())
    }

    @Test
    fun `a tap with no Restart waiting is not used up, and a waiting Restart takes only one tap`() = runTest {
        val confirmation = RestartConfirmation { 0L }
        assertFalse(confirmation.answer())
        val result = async { confirmation.await() }
        runCurrent()
        assertTrue(confirmation.answer())
        assertFalse(confirmation.answer())
        assertTrue(result.await())
    }

    // --- resolveLock ------------------------------------------------------------------------

    /**
     * A fake daemon: answers in the order requests are sent (the last one repeats), each after
     * [answerDelayMs]; requests may overlap.
     */
    private class FakeDaemon(private val answers: List<LockAnswer>, private val answerDelayMs: Long = 0L) {
        var requests = 0
        var inFlight = 0
        var maxInFlight = 0
        suspend fun request(): LockAnswer {
            val index = requests++
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            try {
                if (answerDelayMs > 0L) delay(answerDelayMs)
                return answers[minOf(index, answers.size - 1)]
            } finally {
                inFlight--
            }
        }
    }

    private class Run(val daemon: FakeDaemon, val confirmation: RestartConfirmation) {
        var asked = 0
        var confirmed = 0
        var ownershipChecks = 0
        var weightOnToldAtMs = -1L
        var outcome: Outcome? = null
        var settledAtMs = -1L
        var inFlightAtSettle = -1
    }

    /**
     * Runs [PowerActionLockPolicy.resolveLock] on the test clock; [tapAtMs] taps Restart then,
     * [weightOnFromMs] makes the weight read on from then, and [ownsAt] is the live ownership check.
     */
    private fun TestScope.resolve(
        action: DevicePower.Action,
        daemon: FakeDaemon,
        tapAtMs: Long? = null,
        ownsAt: (Long) -> Boolean = { true },
        ownershipCheckMs: Long = 0L,
        weightOnFromMs: Long = Long.MAX_VALUE,
        weightOnUntilMs: Long = Long.MAX_VALUE,
        weightReportedOn: () -> Boolean = { testScheduler.currentTime in weightOnFromMs until weightOnUntilMs },
        ownershipUncertain: () -> Boolean = { false }
    ): Run {
        val confirmation = RestartConfirmation { testScheduler.currentTime }
        val run = Run(daemon, confirmation)
        val job = async {
            PowerActionLockPolicy.resolveLock(
                action = action,
                requestLock = { daemon.request() },
                swonalOwnsMotor = {
                    run.ownershipChecks++
                    if (ownershipCheckMs > 0L) delay(ownershipCheckMs)
                    ownsAt(testScheduler.currentTime)
                },
                weightReportedOn = weightReportedOn,
                ownershipUncertain = ownershipUncertain,
                confirmation = confirmation,
                nowMs = { testScheduler.currentTime },
                onAskToConfirmRestart = { run.asked++ },
                onRestartConfirmed = { run.confirmed++ },
                onWeightReadOnAfterTap = { run.weightOnToldAtMs = testScheduler.currentTime }
            ).also {
                run.settledAtMs = testScheduler.currentTime
                run.inFlightAtSettle = daemon.inFlight
            }
        }
        if (tapAtMs != null) {
            advanceTimeBy(tapAtMs - testScheduler.currentTime)
            runCurrent()
            assertTrue(confirmation.answer(), "a Restart should be waiting for its second tap")
        }
        advanceTimeBy(10 * PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS)
        runCurrent()
        assertTrue(job.isCompleted, "resolveLock should have settled")
        run.outcome = job.getCompleted()
        // No lock request may still be out once it returns: the caller may release the lock next.
        assertEquals(0, run.inFlightAtSettle)
        return run
    }

    @Test
    fun `while ownership is uncertain a no-answer Restart is refused at once, without asking for a second tap`() = runTest {
        val daemon = FakeDaemon(listOf(LockAnswer.NO_ANSWER))
        val run = resolve(restart, daemon, ownershipUncertain = { true })
        assertEquals(Outcome.REFUSE_OWNERSHIP_UNCERTAIN, run.outcome)
        assertEquals(1, daemon.requests)
        assertEquals(0, run.asked)
        assertEquals(0, run.ownershipChecks)
        // Shut Down without an answer keeps its own refusal.
        val shutDown = resolve(DevicePower.Action.SHUT_DOWN, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), ownershipUncertain = { true })
        assertEquals(Outcome.REFUSE_SHUT_DOWN_UNANSWERED, shutDown.outcome)
    }

    @Test
    fun `the marker doesn't touch the paths where the daemon answers`() = runTest {
        for (action in listOf(restart, DevicePower.Action.SHUT_DOWN)) {
            val acknowledged = resolve(action, FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED)), ownershipUncertain = { true })
            assertEquals(Outcome.CONFIRM_OFF, acknowledged.outcome, "$action")
            val error = resolve(action, FakeDaemon(listOf(LockAnswer.ERROR)), ownershipUncertain = { true })
            assertEquals(Outcome.REFUSE, error.outcome, "$action")
        }
    }

    @Test
    fun `an acknowledgement after the second tap isn't refused by a marker set meanwhile`() = runTest {
        val answers = List(4) { LockAnswer.NO_ANSWER } + LockAnswer.ACKNOWLEDGED
        val late = resolve(restart, FakeDaemon(answers), tapAtMs = 3_000L, ownershipUncertain = { testScheduler.currentTime >= 4_000L })
        assertEquals(Outcome.CONFIRM_OFF, late.outcome)
    }

    @Test
    fun `a no-answer Restart is refused if ownership became uncertain while it waited`() = runTest {
        val run = resolve(
            restart,
            FakeDaemon(listOf(LockAnswer.NO_ANSWER)),
            tapAtMs = 3_000L,
            ownershipUncertain = { testScheduler.currentTime >= 10_000L }
        )
        assertEquals(Outcome.REFUSE_OWNERSHIP_UNCERTAIN, run.outcome)
    }

    // prepareCommand: the bookkeeping before the command (marker I/O, here 50 ms), still listening.

    private fun TestScope.prepare(
        listening: Boolean = true,
        daemon: FakeDaemon = FakeDaemon(listOf(LockAnswer.NO_ANSWER)),
        weightReportedOn: () -> Boolean = { false },
        ownershipUncertain: () -> Boolean = { false },
        prepareMs: Long = 50L,
        keeper: LockReplyLog? = null,
        keeperMark: Long = 0L,
        recordSaved: Boolean = true
    ): Pair<PowerActionLockPolicy.BeforeCommand, Long> {
        var doneAtMs = -1L
        val job = async {
            PowerActionLockPolicy.prepareCommand(
                listening = listening,
                requestLock = { daemon.request() },
                weightReportedOn = weightReportedOn,
                ownershipUncertain = ownershipUncertain,
                otherReplies = keeper,
                otherRepliesMark = keeperMark,
                prepare = { delay(prepareMs); recordSaved }
            ).also { doneAtMs = testScheduler.currentTime }
        }
        advanceTimeBy(60_000L)
        runCurrent()
        return job.getCompleted() to doneAtMs
    }

    @Test
    fun `a weight-on pulse while the marker is written refuses the restart`() = runTest {
        val frames = TelemetryFrameCounter()
        val mark = frames.snapshot()
        val sender = launch {
            for (t in 0L until 50L step 10L) {
                frames.record(t in 20L until 30L)
                delay(10L)
            }
        }
        val (next, _) = prepare(weightReportedOn = { TelemetryFrameCounter.weightOnBetween(mark, frames.snapshot()) })
        sender.cancel()
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_WEIGHT_ON, next)
    }

    @Test
    fun `a daemon that answers while the marker is written takes the confirm-off path, or refuses on an error`() = runTest {
        val (ack, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED), answerDelayMs = 10L))
        assertEquals(PowerActionLockPolicy.BeforeCommand.CONFIRM_OFF_FIRST, ack)
        val (error, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.ERROR), answerDelayMs = 10L))
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE, error)
    }

    @Test
    fun `during a slow preparation only one request is out at a time, and an unfinished one is waited for, not taken as silence`() = runTest {
        // A hung daemon: each request gives up, with no reply byte, after the 10 s read timeout.
        val daemon = FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 10_000L)
        val (next, doneAtMs) = prepare(daemon = daemon, prepareMs = 2_500L)
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, next)
        // The one sent at 0 s is still out when preparation ends: no second one, and it is waited for until 10 s.
        assertEquals(1, daemon.requests)
        assertEquals(1, daemon.maxInFlight)
        assertEquals(10_000L, doneAtMs)
    }

    @Test
    fun `during a long preparation the next request goes out a second after the previous one finished`() = runTest {
        // Each request takes 3 s: sent at 0, 4, 8 and 12 s; the last is waited for until 15 s.
        val daemon = FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 3_000L)
        val (next, doneAtMs) = prepare(daemon = daemon, prepareMs = 12_500L)
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, next)
        assertEquals(4, daemon.requests)
        assertEquals(1, daemon.maxInFlight)
        assertEquals(15_000L, doneAtMs)
    }

    @Test
    fun `a daemon that sends a byte during preparation and then stalls doesn't get the restart`() = runTest {
        // A reply byte makes the request an answer (an error, as nothing complete came) once its read
        // gives up 10 s later; the decision waits for it instead of cancelling it.
        val daemon = FakeDaemon(listOf(LockAnswer.ERROR), answerDelayMs = 10_000L)
        val (next, doneAtMs) = prepare(daemon = daemon)
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE, next)
        assertEquals(10_000L, doneAtMs)
    }

    @Test
    fun `a lock keeper reply during preparation counts as the daemon answering`() = runTest {
        // Our own requests to a hung daemon all go unanswered; the keeper's request is answered.
        for ((keeperAnswer, expected) in listOf(
            LockAnswer.ACKNOWLEDGED to PowerActionLockPolicy.BeforeCommand.CONFIRM_OFF_FIRST,
            LockAnswer.ERROR to PowerActionLockPolicy.BeforeCommand.REFUSE
        )) {
            val keeper = LockReplyLog()
            val mark = keeper.mark()
            val keeperJob = launch {
                delay(20L)
                keeper.record { delay(10L); keeperAnswer }
            }
            val (next, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 10_000L), keeper = keeper, keeperMark = mark)
            keeperJob.cancel()
            assertEquals(expected, next, "keeper $keeperAnswer")
        }
    }

    @Test
    fun `an error from either source refuses, even when an acknowledgement comes before or after it`() = runTest {
        val refuse = PowerActionLockPolicy.BeforeCommand.REFUSE

        // An earlier keeper error, then a keeper acknowledgement.
        run {
            val keeper = LockReplyLog()
            val mark = keeper.mark()
            val keeperJob = launch {
                delay(10L)
                keeper.record { LockAnswer.ERROR }
                delay(10L)
                keeper.record { LockAnswer.ACKNOWLEDGED }
            }
            val (next, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 10_000L), keeper = keeper, keeperMark = mark)
            keeperJob.cancel()
            assertEquals(refuse, next, "keeper error then keeper ack")
        }
        // An earlier keeper error, then our own acknowledgement.
        run {
            val keeper = LockReplyLog()
            val mark = keeper.mark()
            val keeperJob = launch {
                delay(10L)
                keeper.record { LockAnswer.ERROR }
            }
            val (next, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED), answerDelayMs = 40L), keeper = keeper, keeperMark = mark)
            keeperJob.cancel()
            assertEquals(refuse, next, "keeper error then own ack")
        }
        // Our own acknowledgement, then a keeper error.
        run {
            val keeper = LockReplyLog()
            val mark = keeper.mark()
            val keeperJob = launch {
                delay(30L)
                keeper.record { LockAnswer.ERROR }
            }
            val (next, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED), answerDelayMs = 10L), keeper = keeper, keeperMark = mark)
            keeperJob.cancel()
            assertEquals(refuse, next, "own ack then keeper error")
        }
        // Our own requests go one at a time, so the first answer stops them: nothing of ours is still
        // out to follow it.
        for ((answers, expected) in listOf(
            listOf(LockAnswer.ERROR, LockAnswer.ACKNOWLEDGED) to refuse,
            listOf(LockAnswer.ACKNOWLEDGED, LockAnswer.ERROR) to PowerActionLockPolicy.BeforeCommand.CONFIRM_OFF_FIRST
        )) {
            val daemon = FakeDaemon(answers, answerDelayMs = 2_500L)
            val (next, _) = prepare(daemon = daemon, prepareMs = 3_000L)
            assertEquals(1, daemon.requests, "own $answers")
            assertEquals(expected, next, "own $answers")
        }
    }

    /** Runs [PowerActionLockPolicy.recordDispatchAndRecheck] with [duringWrite] happening inside the dispatch write. */
    private suspend fun recheckAfterDispatchWrite(
        listening: Boolean = true,
        saved: Boolean = true,
        keeper: LockReplyLog = LockReplyLog(),
        duringWrite: suspend (weightOn: () -> Unit) -> Unit = {}
    ): Pair<PowerActionLockPolicy.BeforeCommand, Int> {
        var weightLatched = false
        var writes = 0
        val mark = keeper.mark()
        val next = PowerActionLockPolicy.recordDispatchAndRecheck(
            listening = listening,
            recordDispatch = {
                writes++
                duringWrite { weightLatched = true }
                saved
            },
            weightReportedOn = { weightLatched },
            ownershipUncertain = { false },
            otherReplies = keeper,
            otherRepliesMark = mark
        )
        return next to writes
    }

    @Test
    fun `a weight-on pulse during the dispatch write refuses before the command`() = runTest {
        // The pulse is over by the time the write ends: the latch still has it.
        val (next, writes) = recheckAfterDispatchWrite { weightOn -> weightOn() }
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_WEIGHT_ON, next)
        assertEquals(1, writes)
        // The confirm-off path checks the weight again too.
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_WEIGHT_ON, recheckAfterDispatchWrite(listening = false) { it() }.first)
    }

    @Test
    fun `a lock keeper acknowledgement or error during the dispatch write stops the no-answer command`() = runTest {
        val acked = LockReplyLog()
        val (afterAck, _) = recheckAfterDispatchWrite(keeper = acked) { acked.record { LockAnswer.ACKNOWLEDGED } }
        assertEquals(PowerActionLockPolicy.BeforeCommand.CONFIRM_OFF_FIRST, afterAck)
        val errored = LockReplyLog()
        val (afterError, _) = recheckAfterDispatchWrite(keeper = errored) { errored.record { LockAnswer.ERROR } }
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE, afterError)
        // An error wins over an acknowledgement, in either order.
        val both = LockReplyLog()
        val (afterBoth, _) = recheckAfterDispatchWrite(keeper = both) {
            both.record { LockAnswer.ACKNOWLEDGED }
            both.record { LockAnswer.ERROR }
        }
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE, afterBoth)
        // On the confirm-off path the daemon already answered: keeper replies don't stop it.
        val answered = LockReplyLog()
        val (confirmOff, _) = recheckAfterDispatchWrite(listening = false, keeper = answered) { answered.record { LockAnswer.ERROR } }
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, confirmOff)
    }

    @Test
    fun `nothing landing during the dispatch write goes ahead, and an unsaved write refuses`() = runTest {
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, recheckAfterDispatchWrite().first)
        // A keeper reply from before the mark doesn't count.
        val earlier = LockReplyLog()
        earlier.record { LockAnswer.ERROR }
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, recheckAfterDispatchWrite(keeper = earlier).first)
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_RECORD_NOT_SAVED, recheckAfterDispatchWrite(saved = false).first)
        // Not saved and weight on: nothing is sent either way; the record refusal comes first.
        assertEquals(
            PowerActionLockPolicy.BeforeCommand.REFUSE_RECORD_NOT_SAVED,
            recheckAfterDispatchWrite(saved = false) { it() }.first
        )
    }

    @Test
    fun `a pending-power record that wasn't saved refuses the no-answer restart`() = runTest {
        val (silent, _) = prepare(recordSaved = false)
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_RECORD_NOT_SAVED, silent)
        // Even when the daemon answers meanwhile: nothing goes ahead on an unsaved record.
        val (answered, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED)), recordSaved = false)
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_RECORD_NOT_SAVED, answered)
        // A weight-on reading still takes its own refusal first.
        val (weightOn, _) = prepare(recordSaved = false, weightReportedOn = { true })
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_WEIGHT_ON, weightOn)
        // The confirm-off path (the daemon acknowledged and the weight was confirmed off) is unchanged.
        val (confirmed, _) = prepare(listening = false, recordSaved = false)
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, confirmed)
    }

    @Test
    fun `a lock keeper request still out when preparation ends is waited for`() = runTest {
        val keeper = LockReplyLog()
        val mark = keeper.mark()
        // Sent at 40 ms, answered 5 s later: well after the 50 ms preparation and our own answers.
        val keeperJob = launch {
            delay(40L)
            keeper.record { delay(5_000L); LockAnswer.ACKNOWLEDGED }
        }
        val (next, doneAtMs) = prepare(keeper = keeper, keeperMark = mark)
        keeperJob.cancel()
        assertEquals(PowerActionLockPolicy.BeforeCommand.CONFIRM_OFF_FIRST, next)
        assertEquals(5_040L, doneAtMs)
    }

    @Test
    fun `a lock keeper reply from before the attempt doesn't count, and the confirm-off path ignores the keeper`() = runTest {
        val keeper = LockReplyLog()
        keeper.record { LockAnswer.ACKNOWLEDGED }
        val (silent, _) = prepare(keeper = keeper, keeperMark = keeper.mark())
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, silent)
        val (confirmed, _) = prepare(listening = false, keeper = keeper, keeperMark = 0L)
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, confirmed)
    }

    @Test
    fun `a reply that lands right as preparation ends is honoured`() = runTest {
        // The acknowledgement arrives at 50 ms, the same moment the marker write finishes.
        val (next, _) = prepare(daemon = FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED), answerDelayMs = 50L), prepareMs = 50L)
        assertEquals(PowerActionLockPolicy.BeforeCommand.CONFIRM_OFF_FIRST, next)
    }

    @Test
    fun `on the confirm-off path nothing is asked again, and the marker refuses only the no-answer path`() = runTest {
        val daemon = FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED))
        val (next, _) = prepare(listening = false, daemon = daemon)
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, next)
        assertEquals(0, daemon.requests)
        val (confirmed, _) = prepare(listening = false, ownershipUncertain = { true })
        assertEquals(PowerActionLockPolicy.BeforeCommand.GO, confirmed)
        val (silent, _) = prepare(listening = true, ownershipUncertain = { true })
        assertEquals(PowerActionLockPolicy.BeforeCommand.REFUSE_OWNERSHIP_UNCERTAIN, silent)
    }

    @Test
    fun `an answering daemon takes the usual confirm-off path at once`() = runTest {
        for (action in DevicePower.Action.values()) {
            val run = resolve(action, FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED)))
            assertEquals(Outcome.CONFIRM_OFF, run.outcome)
            assertEquals(1, run.daemon.requests)
            assertEquals(0, run.asked)
            assertEquals(0, run.ownershipChecks)
        }
    }

    @Test
    fun `an error answer refuses at once`() = runTest {
        for (action in DevicePower.Action.values()) {
            val run = resolve(action, FakeDaemon(listOf(LockAnswer.ERROR)))
            assertEquals(Outcome.REFUSE, run.outcome)
            assertEquals(1, run.daemon.requests)
            assertEquals(0, run.asked)
            assertEquals(0, run.ownershipChecks)
        }
    }

    @Test
    fun `when stock Tonal owns the motor now, or the check can't tell, no answer refuses at once`() = runTest {
        for (action in DevicePower.Action.values()) {
            val run = resolve(action, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), ownsAt = { false })
            assertEquals(Outcome.REFUSE, run.outcome)
            assertEquals(1, run.daemon.requests)
            assertEquals(0, run.asked)
            assertEquals(1, run.ownershipChecks)
        }
    }

    @Test
    fun `Shut Down with no answer is refused without asking for a second tap`() = runTest {
        val run = resolve(shutDown, FakeDaemon(listOf(LockAnswer.NO_ANSWER)))
        assertEquals(Outcome.REFUSE_SHUT_DOWN_UNANSWERED, run.outcome)
        assertEquals(1, run.daemon.requests)
        assertEquals(0, run.asked)
    }

    @Test
    fun `Restart with no answer while the weight reads on is refused without asking`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), weightOnFromMs = 0L)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, run.outcome)
        assertEquals(1, run.daemon.requests)
        assertEquals(0, run.asked)
    }

    @Test
    fun `a weight that reads on after the second tap stops the restart`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 3_000L, weightOnFromMs = 10_000L)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, run.outcome)
        assertEquals(10_000L, run.settledAtMs)
        assertEquals(10_000L, run.weightOnToldAtMs)
    }

    @Test
    fun `with a hung daemon the lifter hears about the weight at once, and a late answer doesn't undo the refusal`() = runTest {
        // Every request takes 10 s; the one sent at the tap (12 s) is acknowledged at 22 s, after the
        // weight read on at 15 s.
        val answers = listOf(LockAnswer.NO_ANSWER, LockAnswer.ACKNOWLEDGED)
        val run = resolve(
            restart,
            FakeDaemon(answers, answerDelayMs = 10_000L),
            tapAtMs = 12_000L,
            weightOnFromMs = 15_000L
        )
        assertEquals(15_000L, run.weightOnToldAtMs)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, run.outcome)
        // Still waits for the request out (sent at 12 s, ends at 22 s).
        assertEquals(22_000L, run.settledAtMs)
    }

    @Test
    fun `Restart with no answer and no second tap is cancelled after the window, with one request`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)))
        assertEquals(Outcome.RESTART_NOT_CONFIRMED, run.outcome)
        assertEquals(1, run.daemon.requests)
        assertEquals(1, run.asked)
        assertEquals(0, run.confirmed)
        assertEquals(PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS, run.settledAtMs)
    }

    @Test
    fun `a confirmed Restart goes ahead only after the grace period of requests sent after the tap`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 3_000L)
        assertEquals(Outcome.RESTART_WITHOUT_CONFIRMATION, run.outcome)
        assertEquals(1, run.asked)
        assertEquals(1, run.confirmed)
        // Silence counted from the first request after the tap (t=3 s): the grace request goes out
        // at 23 s with the ownership check, and one more once that check is done (24 s).
        assertEquals(3_000L + grace + 1_000L, run.settledAtMs)
        // The first request, then one per second from t=3 s to t=24 s.
        assertEquals(1 + 22, run.daemon.requests)
        // Checked live before asking, and again at the end of the grace period.
        assertEquals(2, run.ownershipChecks)
    }

    @Test
    fun `a hand-off to stock Tonal while the Restart waits stops it`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 3_000L, ownsAt = { it < 5_000L })
        assertEquals(Outcome.REFUSE, run.outcome)
        assertEquals(2, run.ownershipChecks)
    }

    @Test
    fun `silence before the second tap doesn't count, since nothing was asked while it waited`() = runTest {
        // A crash-looping daemon may have answered unseen during the wait: tap at 25 s, then still
        // a full grace period of requests before restarting.
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 25_000L)
        assertEquals(Outcome.RESTART_WITHOUT_CONFIRMATION, run.outcome)
        assertEquals(25_000L + grace + 1_000L, run.settledAtMs)
    }

    @Test
    fun `a daemon in the middle of a supervised restart is caught by the requests and confirm-off runs`() = runTest {
        // Refused for 8 requests (restart delay + start), then it answers.
        val answers = List(8) { LockAnswer.NO_ANSWER } + LockAnswer.ACKNOWLEDGED
        val run = resolve(restart, FakeDaemon(answers), tapAtMs = 3_000L)
        assertEquals(Outcome.CONFIRM_OFF, run.outcome)
        assertEquals(1, run.asked)
        assertEquals(1, run.confirmed)
        // The first request, then t=3..10 s; the answer at 10 s stops any more going out.
        assertEquals(9, run.daemon.requests)
        assertEquals(11_000L, run.settledAtMs)
    }

    @Test
    fun `an error answer after the second tap still refuses`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER, LockAnswer.ERROR)), tapAtMs = 5_000L)
        assertEquals(Outcome.REFUSE, run.outcome)
        assertEquals(2, run.daemon.requests)
        // An answer means the daemon is up: no second ownership check needed.
        assertEquals(1, run.ownershipChecks)
    }

    @Test
    fun `a hung daemon gets one request at a time, and every request finishes before it settles`() = runTest {
        // Each request takes the daemon client's 10 s read timeout: first no-answer at t=10 s.
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 10_000L), tapAtMs = 12_000L)
        assertEquals(Outcome.RESTART_WITHOUT_CONFIRMATION, run.outcome)
        // After the tap: sent at 12, 22 and 32 s, each once the previous one gave up; the final
        // ownership check runs from 32 s (20 s after the tap); the last one goes out after it, at 42 s.
        assertEquals(1 + 4, run.daemon.requests)
        assertEquals(1, run.daemon.maxInFlight)
        // The last one gives up at 52 s; resolveLock waits for it.
        assertEquals(52_000L, run.settledAtMs)
    }

    @Test
    fun `a hand-off to stock Tonal before the final ownership check is caught with a hung daemon`() = runTest {
        // The final check runs at 32 s (20 s after the tap); stock took the motor at 30 s.
        val run = resolve(
            restart,
            FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 10_000L),
            tapAtMs = 12_000L,
            ownsAt = { it < 30_000L }
        )
        assertEquals(Outcome.REFUSE, run.outcome)
        assertEquals(2, run.ownershipChecks)
        assertEquals(1, run.daemon.maxInFlight)
        assertEquals(52_000L, run.settledAtMs)
    }

    // A slow final ownership check (5 s each): the first delays the ask to 5 s; tap at 8 s; the
    // grace request at 28 s starts the final check, which ends at 33 s. Requests #k go out at 7+k s.

    @Test
    fun `requests keep going out while a slow final ownership check runs, the last one after it`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 8_000L, ownershipCheckMs = 5_000L)
        assertEquals(Outcome.RESTART_WITHOUT_CONFIRMATION, run.outcome)
        assertEquals(33_000L, run.settledAtMs)
        // The first request, then one per second from t=8 s to t=33 s.
        assertEquals(1 + 26, run.daemon.requests)
    }

    @Test
    fun `a daemon that answers during a slow final ownership check takes the confirm-off path`() = runTest {
        // #23 (sent at 30 s, during the check) is acknowledged.
        val answers = List(23) { LockAnswer.NO_ANSWER } + LockAnswer.ACKNOWLEDGED
        val run = resolve(restart, FakeDaemon(answers), tapAtMs = 8_000L, ownershipCheckMs = 5_000L)
        assertEquals(Outcome.CONFIRM_OFF, run.outcome)
        assertEquals(24, run.daemon.requests)
        // The check isn't cut short: it is waited for before returning.
        assertEquals(33_000L, run.settledAtMs)
    }

    @Test
    fun `an error answer during a slow final ownership check refuses`() = runTest {
        val answers = List(23) { LockAnswer.NO_ANSWER } + LockAnswer.ERROR
        val run = resolve(restart, FakeDaemon(answers), tapAtMs = 8_000L, ownershipCheckMs = 5_000L)
        assertEquals(Outcome.REFUSE, run.outcome)
        assertEquals(24, run.daemon.requests)
    }

    @Test
    fun `a transient weight-on reading during a slow final ownership check is latched and refuses`() = runTest {
        // On for one second only (30-31 s), off again by the time the check ends at 33 s.
        val run = resolve(
            restart,
            FakeDaemon(listOf(LockAnswer.NO_ANSWER)),
            tapAtMs = 8_000L,
            ownershipCheckMs = 5_000L,
            weightOnFromMs = 30_000L,
            weightOnUntilMs = 31_000L
        )
        assertEquals(30_000L, run.weightOnToldAtMs)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, run.outcome)
    }

    @Test
    fun `a sub-second weight-on pulse between two readings is latched from the frame count`() = runTest {
        // The caller's reading: any frame since the attempt began that read the weight on. Frames
        // every 100 ms; on from 30.2 s to 30.5 s only, between the readings at 30 s and 31 s.
        val frames = TelemetryFrameCounter()
        val mark = frames.snapshot()
        var onNow = false
        val sender = launch {
            while (testScheduler.currentTime < 40_000L) {
                onNow = testScheduler.currentTime in 30_200L until 30_500L
                frames.record(onNow)
                delay(100L)
            }
        }
        val samples = ArrayList<Pair<Long, Boolean>>()
        val run = resolve(
            restart,
            FakeDaemon(listOf(LockAnswer.NO_ANSWER)),
            tapAtMs = 8_000L,
            ownershipCheckMs = 5_000L,
            weightReportedOn = {
                samples += testScheduler.currentTime to onNow
                TelemetryFrameCounter.weightOnBetween(mark, frames.snapshot())
            }
        )
        sender.cancel()
        // Sampling the current state alone would have missed it: off at every reading.
        assertTrue(samples.none { it.second })
        assertEquals(31_000L, run.weightOnToldAtMs)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, run.outcome)
    }

    @Test
    fun `the final ownership check doesn't run when the daemon answered`() = runTest {
        val answered = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER, LockAnswer.ACKNOWLEDGED)), tapAtMs = 3_000L)
        assertEquals(Outcome.CONFIRM_OFF, answered.outcome)
        assertEquals(1, answered.ownershipChecks)
    }

    @Test
    fun `the final ownership check doesn't run when the weight read on`() = runTest {
        val weightOn = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 3_000L, weightOnFromMs = 6_000L)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, weightOn.outcome)
        assertEquals(1, weightOn.ownershipChecks)
    }

    @Test
    fun `a weight that reads on while the last requests finish is told at once, and latched`() = runTest {
        // Hung daemon, one request at a time: sent at 12, 22 and 32 s; the last (#4) is acknowledged
        // at 42 s; weight on from 36 s. The late acknowledgement must not turn the refusal into confirm-off.
        val answers = List(3) { LockAnswer.NO_ANSWER } + LockAnswer.ACKNOWLEDGED
        val run = resolve(
            restart,
            FakeDaemon(answers, answerDelayMs = 10_000L),
            tapAtMs = 12_000L,
            weightOnFromMs = 36_000L
        )
        assertEquals(36_000L, run.weightOnToldAtMs)
        assertEquals(Outcome.REFUSE_RESTART_WEIGHT_ON, run.outcome)
        assertEquals(4, run.daemon.requests)
        assertEquals(42_000L, run.settledAtMs)
    }

    @Test
    fun `after the second tap, the first answer ends the requests, so nothing is still out to contradict it`() = runTest {
        // One request at a time: the one sent at 12 s is answered at 22 s, and no other is out.
        val acked = resolve(
            restart,
            FakeDaemon(listOf(LockAnswer.NO_ANSWER, LockAnswer.ACKNOWLEDGED, LockAnswer.ERROR), answerDelayMs = 10_000L),
            tapAtMs = 12_000L
        )
        assertEquals(Outcome.CONFIRM_OFF, acked.outcome)
        assertEquals(2, acked.daemon.requests)
        assertEquals(1, acked.daemon.maxInFlight)
    }

    @Test
    fun `after the second tap, a first answer that is an error refuses, with nothing else out`() = runTest {
        val errored = resolve(
            restart,
            FakeDaemon(listOf(LockAnswer.NO_ANSWER, LockAnswer.ERROR, LockAnswer.ACKNOWLEDGED), answerDelayMs = 10_000L),
            tapAtMs = 12_000L
        )
        assertEquals(Outcome.REFUSE, errored.outcome)
        assertEquals(2, errored.daemon.requests)
    }

    @Test
    fun `a hung daemon that answers late still counts as an answer`() = runTest {
        // The third request (sent at t=22 s, once the second gave up) is answered 10 s later:
        // confirm-off, not a blind restart.
        val answers = listOf(LockAnswer.NO_ANSWER, LockAnswer.NO_ANSWER, LockAnswer.ACKNOWLEDGED, LockAnswer.NO_ANSWER)
        val run = resolve(restart, FakeDaemon(answers, answerDelayMs = 10_000L), tapAtMs = 12_000L)
        assertEquals(Outcome.CONFIRM_OFF, run.outcome)
    }
}
