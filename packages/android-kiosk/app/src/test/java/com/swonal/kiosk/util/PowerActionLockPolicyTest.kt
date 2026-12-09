package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import com.swonal.kiosk.util.PowerActionLockPolicy.Outcome
import com.swonal.kiosk.util.PowerActionLockPolicy.Step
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

@OptIn(ExperimentalCoroutinesApi::class)
class PowerActionLockPolicyTest {

    private val restart = DevicePower.Action.RESTART
    private val shutDown = DevicePower.Action.SHUT_DOWN
    private val grace = PowerActionLockPolicy.UNANSWERED_GRACE_MS

    // --- afterLockRequest -------------------------------------------------------------------

    private fun ctx(
        owns: Boolean = true,
        weightOn: Boolean = false,
        confirmed: Boolean = false,
        unanswered: Long = 0L
    ) = PowerActionLockPolicy.Context(owns, weightOn, confirmed, unanswered)

    /** Every context, for answers that must not depend on it. */
    private fun allContexts() = listOf(true, false).flatMap { owns ->
        listOf(true, false).flatMap { weightOn ->
            listOf(true, false).flatMap { confirmed ->
                listOf(0L, grace).map { ctx(owns, weightOn, confirmed, it) }
            }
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
    fun `without the motor takeover, no answer keeps today's refusal for both actions`() {
        for (action in DevicePower.Action.values()) {
            for (c in allContexts().filter { !it.daemonOwnsMotor }) {
                assertEquals(Step.REFUSE, PowerActionLockPolicy.afterLockRequest(action, LockAnswer.NO_ANSWER, c))
            }
        }
    }

    @Test
    fun `no answer never lets Shut Down through`() {
        for (c in allContexts().filter { it.daemonOwnsMotor }) {
            assertEquals(
                Step.REFUSE_SHUT_DOWN_UNANSWERED,
                PowerActionLockPolicy.afterLockRequest(shutDown, LockAnswer.NO_ANSWER, c)
            )
        }
    }

    @Test
    fun `no answer while the weight reads on refuses Restart, first tap or second`() {
        for (c in allContexts().filter { it.daemonOwnsMotor && it.weightReportedOn }) {
            assertEquals(
                Step.REFUSE_RESTART_WEIGHT_ON,
                PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, c)
            )
        }
    }

    @Test
    fun `no answer on a first Restart asks for a second tap, however long it has been silent`() {
        for (unanswered in listOf(0L, grace, 10 * grace)) {
            assertEquals(
                Step.ASK_TO_CONFIRM_RESTART,
                PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, ctx(unanswered = unanswered))
            )
        }
    }

    @Test
    fun `a confirmed Restart keeps asking until the daemon has been silent for the grace period`() {
        assertEquals(20_000L, grace)
        assertEquals(
            Step.RETRY_LOCK,
            PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, ctx(confirmed = true, unanswered = grace - 1L))
        )
        assertEquals(
            Step.RESTART_WITHOUT_CONFIRMATION,
            PowerActionLockPolicy.afterLockRequest(restart, LockAnswer.NO_ANSWER, ctx(confirmed = true, unanswered = grace))
        )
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
        assertTrue(msg.contains("Open Quick Preferences and tap Restart again within 30 s to restart anyway"))
        assertTrue(msg.contains("turns the weight off when it starts"))
        assertTrue(msg.contains("power switch on the back of the Tonal"))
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
    fun `the weight-on refusal names the power switch and the confirmed message the grace period`() {
        val weightOn = PowerActionLockPolicy.RESTART_WEIGHT_ON_MESSAGE
        assertTrue(weightOn.contains("won't restart"))
        assertTrue(weightOn.contains("power switch on the back of the Tonal"))
        assertFalse(weightOn.contains("WEIGHT OFF"))
        assertEquals(
            "Restart confirmed. Tonal restarts in about 20 s if the motor software still isn't answering.",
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

    /** A fake daemon: answers in order (the last one repeats), each after [answerDelayMs]. */
    private class FakeDaemon(private val answers: List<LockAnswer>, private val answerDelayMs: Long = 0L) {
        var requests = 0
        suspend fun request(): LockAnswer {
            if (answerDelayMs > 0L) delay(answerDelayMs)
            return answers[minOf(requests++, answers.size - 1)]
        }
    }

    private class Run(val daemon: FakeDaemon, val confirmation: RestartConfirmation) {
        var asked = 0
        var confirmed = 0
        var outcome: Outcome? = null
        var settledAtMs = -1L
    }

    /**
     * Runs [PowerActionLockPolicy.resolveLock] on the test clock; [tapAtMs] taps Restart then, and
     * [weightOnFromMs] makes the weight read on from then.
     */
    private fun TestScope.resolve(
        action: DevicePower.Action,
        daemon: FakeDaemon,
        tapAtMs: Long? = null,
        owns: Boolean = true,
        weightOnFromMs: Long = Long.MAX_VALUE
    ): Run {
        val confirmation = RestartConfirmation { testScheduler.currentTime }
        val run = Run(daemon, confirmation)
        val job = async {
            PowerActionLockPolicy.resolveLock(
                action = action,
                requestLock = { daemon.request() },
                daemonOwnsMotor = owns,
                weightReportedOn = { testScheduler.currentTime >= weightOnFromMs },
                confirmation = confirmation,
                nowMs = { testScheduler.currentTime },
                onAskToConfirmRestart = { run.asked++ },
                onRestartConfirmed = { run.confirmed++ }
            ).also { run.settledAtMs = testScheduler.currentTime }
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
        return run
    }

    @Test
    fun `an answering daemon takes the usual confirm-off path at once`() = runTest {
        for (action in DevicePower.Action.values()) {
            val run = resolve(action, FakeDaemon(listOf(LockAnswer.ACKNOWLEDGED)))
            assertEquals(Outcome.CONFIRM_OFF, run.outcome)
            assertEquals(1, run.daemon.requests)
            assertEquals(0, run.asked)
        }
    }

    @Test
    fun `an error answer refuses at once`() = runTest {
        for (action in DevicePower.Action.values()) {
            val run = resolve(action, FakeDaemon(listOf(LockAnswer.ERROR)))
            assertEquals(Outcome.REFUSE, run.outcome)
            assertEquals(1, run.daemon.requests)
            assertEquals(0, run.asked)
        }
    }

    @Test
    fun `without the motor takeover no answer refuses at once, as before`() = runTest {
        for (action in DevicePower.Action.values()) {
            val run = resolve(action, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), owns = false)
            assertEquals(Outcome.REFUSE, run.outcome)
            assertEquals(1, run.daemon.requests)
            assertEquals(0, run.asked)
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
        // Silence counted from the first request after the tap (t=3 s): settles at t=23 s.
        assertEquals(3_000L + grace, run.settledAtMs)
        // The first request, then one per second from t=3 s to t=23 s.
        assertEquals(1 + 21, run.daemon.requests)
    }

    @Test
    fun `silence before the second tap doesn't count, since nothing was asked while it waited`() = runTest {
        // A crash-looping daemon may have answered unseen during the wait: tap at 25 s, then still
        // a full grace period of requests before restarting.
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER)), tapAtMs = 25_000L)
        assertEquals(Outcome.RESTART_WITHOUT_CONFIRMATION, run.outcome)
        assertEquals(25_000L + grace, run.settledAtMs)
    }

    @Test
    fun `a daemon in the middle of a supervised restart is caught by the retries and confirm-off runs`() = runTest {
        // Refused for 8 s (restart delay + start), then it answers.
        val answers = List(8) { LockAnswer.NO_ANSWER } + LockAnswer.ACKNOWLEDGED
        val run = resolve(restart, FakeDaemon(answers), tapAtMs = 3_000L)
        assertEquals(Outcome.CONFIRM_OFF, run.outcome)
        assertEquals(1, run.asked)
        assertEquals(1, run.confirmed)
        assertEquals(9, run.daemon.requests)
    }

    @Test
    fun `an error answer after the second tap still refuses`() = runTest {
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER, LockAnswer.ERROR)), tapAtMs = 5_000L)
        assertEquals(Outcome.REFUSE, run.outcome)
        assertEquals(2, run.daemon.requests)
    }

    @Test
    fun `a hung daemon (every request times out) still gets a confirmed Restart through`() = runTest {
        // Each request takes the daemon client's 10 s read timeout: first no-answer at t=10 s.
        val run = resolve(restart, FakeDaemon(listOf(LockAnswer.NO_ANSWER), answerDelayMs = 10_000L), tapAtMs = 12_000L)
        assertEquals(Outcome.RESTART_WITHOUT_CONFIRMATION, run.outcome)
        // Sent at t=12 s (back at 22 s: 10 s silent) → retry; sent at 23 s, back at 33 s (21 s) → restart.
        assertEquals(3, run.daemon.requests)
        assertEquals(33_000L, run.settledAtMs)
    }
}
