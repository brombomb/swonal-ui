package com.swonal.kiosk.util

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What Restart / Shut Down do with the answers to their daemon maintenance-lock request.
 *
 * Once Swonal has taken the motor over at boot, the local motor software (the daemon) is what
 * commands the motor board, and every daemon start turns resistance off. A daemon that gives no
 * answer at all is in the middle of a supervised restart (which clears up by itself), hung, or not
 * running (its supervisor gave up, or it can't start); for the last two a reboot is what starts it
 * again. So after a second Restart tap within [RESTART_ANYWAY_WINDOW_MS], the kiosk keeps asking
 * for the lock and restarts without confirming the weight is off only once every request sent in
 * the last [UNANSWERED_GRACE_MS] since that tap went unanswered (longer than a supervised restart):
 * rebooting in the middle of one would cut off the start that turns the weight off. Any answer
 * ends that: an acknowledged lock takes the usual confirm-off path, an error answer the usual
 * refusal. Restart is refused instead while the kiosk's own telemetry still reports the weight on
 * (the power switch releases it at once; a reboot would hold it until the daemon starts again).
 * Shut Down stays refused: it turns off Android only, which would leave nothing to turn the weight
 * off. Without the motor takeover (stock Tonal owns the motor), no answer keeps the usual refusal.
 */
object PowerActionLockPolicy {

    /** How long a Restart waits for its second tap after the lock request got no answer. */
    const val RESTART_ANYWAY_WINDOW_MS = 30_000L

    /**
     * How long after the second tap the daemon must have given no answer before Restart goes
     * ahead without a weight-off confirmation: well past a supervised daemon restart
     * (`supervise-daemon.sh` starts it again 2 s after it exits, and it answers once its start,
     * which turns resistance off, is done; about 7.5 s from kill to "resistance off" when measured
     * on a V1).
     */
    const val UNANSWERED_GRACE_MS = 20_000L

    /** Pause between lock requests while waiting out [UNANSWERED_GRACE_MS]. */
    const val LOCK_RETRY_INTERVAL_MS = 1_000L

    enum class LockAnswer {
        /** The daemon took the lock. */
        ACKNOWLEDGED,

        /** The daemon answered with an error status or a malformed response, or the call failed otherwise. */
        ERROR,

        /** No answer: connection refused, timed out, or dropped before a response. */
        NO_ANSWER
    }

    enum class Step {
        /** Lock taken: confirm the weight is off as usual. */
        CONFIRM_OFF,

        /** Refuse with the usual "couldn't confirm weight is off" message. */
        REFUSE,

        /** Shut Down got no answer: refuse with [SHUT_DOWN_UNANSWERED_MESSAGE]. */
        REFUSE_SHUT_DOWN_UNANSWERED,

        /** Restart got no answer while the weight reads on: refuse with [RESTART_WEIGHT_ON_MESSAGE]. */
        REFUSE_RESTART_WEIGHT_ON,

        /** Restart got no answer: show [RESTART_UNANSWERED_MESSAGE] and wait for a second Restart tap. */
        ASK_TO_CONFIRM_RESTART,

        /** Confirmed Restart, still no answer, but not for [UNANSWERED_GRACE_MS] yet: ask again shortly. */
        RETRY_LOCK,

        /** Confirmed Restart, and no answer for [UNANSWERED_GRACE_MS]: restart without confirming off. */
        RESTART_WITHOUT_CONFIRMATION
    }

    /** What the kiosk knows besides the lock answer. */
    data class Context(
        /** This boot handed the motor to Swonal's daemon (`MotorBootOutcome.TAKEN_OVER`). */
        val daemonOwnsMotor: Boolean,
        /** The kiosk's own telemetry reports the weight engaged (`isWeightCurrentlyEngaged()`). */
        val weightReportedOn: Boolean,
        /** A second Restart tap came inside the window (see [RestartConfirmation]). */
        val restartConfirmed: Boolean,
        /** How long since the first unanswered request sent after that tap was sent; 0 if none. */
        val unansweredForMs: Long
    )

    fun afterLockRequest(action: DevicePower.Action, answer: LockAnswer, context: Context): Step = when (answer) {
        LockAnswer.ACKNOWLEDGED -> Step.CONFIRM_OFF
        LockAnswer.ERROR -> Step.REFUSE
        LockAnswer.NO_ANSWER -> when {
            !context.daemonOwnsMotor -> Step.REFUSE
            action == DevicePower.Action.SHUT_DOWN -> Step.REFUSE_SHUT_DOWN_UNANSWERED
            context.weightReportedOn -> Step.REFUSE_RESTART_WEIGHT_ON
            !context.restartConfirmed -> Step.ASK_TO_CONFIRM_RESTART
            context.unansweredForMs < UNANSWERED_GRACE_MS -> Step.RETRY_LOCK
            else -> Step.RESTART_WITHOUT_CONFIRMATION
        }
    }

    /** Whether a Restart tap at [nowMs] confirms a request armed at [armedAtMs] (both monotonic). */
    fun confirmsInWindow(armedAtMs: Long, nowMs: Long): Boolean =
        nowMs >= armedAtMs && nowMs - armedAtMs <= RESTART_ANYWAY_WINDOW_MS

    enum class Outcome {
        /** Lock taken: confirm the weight is off, then go ahead as usual. */
        CONFIRM_OFF,

        /** Refuse with the usual "couldn't confirm weight is off" message. */
        REFUSE,

        /** Refuse with [SHUT_DOWN_UNANSWERED_MESSAGE]. */
        REFUSE_SHUT_DOWN_UNANSWERED,

        /** Refuse with [RESTART_WEIGHT_ON_MESSAGE]. */
        REFUSE_RESTART_WEIGHT_ON,

        /** Restart wasn't tapped again in time: tell the lifter with [RESTART_NOT_CONFIRMED_MESSAGE]. */
        RESTART_NOT_CONFIRMED,

        /** Restart now, without a weight-off confirmation. */
        RESTART_WITHOUT_CONFIRMATION
    }

    /**
     * Requests the maintenance lock for [action] and follows [afterLockRequest] until it settles.
     *
     * @param requestLock one lock request to the daemon
     * @param daemonOwnsMotor see [Context.daemonOwnsMotor]
     * @param weightReportedOn read before every decision; see [Context.weightReportedOn]
     * @param nowMs monotonic clock
     * @param onAskToConfirmRestart called when a Restart starts waiting for its second tap
     * @param onRestartConfirmed called when the second tap came in time, before the lock is asked again
     */
    suspend fun resolveLock(
        action: DevicePower.Action,
        requestLock: suspend () -> LockAnswer,
        daemonOwnsMotor: Boolean,
        weightReportedOn: () -> Boolean,
        confirmation: RestartConfirmation,
        nowMs: () -> Long,
        onAskToConfirmRestart: () -> Unit,
        onRestartConfirmed: () -> Unit
    ): Outcome {
        var restartConfirmed = false
        // Silence counts only from requests sent after the second tap: none go out while it waits.
        var firstUnansweredSentAtMs: Long? = null
        while (true) {
            val sentAtMs = nowMs()
            val answer = requestLock()
            if (answer == LockAnswer.NO_ANSWER && restartConfirmed && firstUnansweredSentAtMs == null) {
                firstUnansweredSentAtMs = sentAtMs
            }
            val context = Context(
                daemonOwnsMotor = daemonOwnsMotor,
                weightReportedOn = weightReportedOn(),
                restartConfirmed = restartConfirmed,
                unansweredForMs = firstUnansweredSentAtMs?.let { nowMs() - it } ?: 0L
            )
            when (afterLockRequest(action, answer, context)) {
                Step.CONFIRM_OFF -> return Outcome.CONFIRM_OFF
                Step.REFUSE -> return Outcome.REFUSE
                Step.REFUSE_SHUT_DOWN_UNANSWERED -> return Outcome.REFUSE_SHUT_DOWN_UNANSWERED
                Step.REFUSE_RESTART_WEIGHT_ON -> return Outcome.REFUSE_RESTART_WEIGHT_ON
                Step.RESTART_WITHOUT_CONFIRMATION -> return Outcome.RESTART_WITHOUT_CONFIRMATION
                Step.ASK_TO_CONFIRM_RESTART -> {
                    onAskToConfirmRestart()
                    if (!confirmation.await()) return Outcome.RESTART_NOT_CONFIRMED
                    restartConfirmed = true
                    onRestartConfirmed()
                }
                Step.RETRY_LOCK -> delay(LOCK_RETRY_INTERVAL_MS)
            }
        }
    }

    private const val WINDOW_S = RESTART_ANYWAY_WINDOW_MS / 1_000L
    private const val GRACE_S = UNANSWERED_GRACE_MS / 1_000L

    const val RESTART_UNANSWERED_MESSAGE =
        "Swonal's motor software isn't answering, so it can't confirm the weight is off. Open Quick " +
            "Preferences and tap Restart again within $WINDOW_S s to restart anyway — the motor software " +
            "turns the weight off when it starts. If the weight is on now, use the power switch on the " +
            "back of the Tonal."

    const val RESTART_CONFIRMED_MESSAGE =
        "Restart confirmed. Tonal restarts in about $GRACE_S s if the motor software still isn't answering."

    const val RESTART_NOT_CONFIRMED_MESSAGE =
        "Restart cancelled: it wasn't tapped again within $WINDOW_S s."

    const val RESTART_WEIGHT_ON_MESSAGE =
        "Swonal's motor software isn't answering and Tonal last reported the weight on, so it won't " +
            "restart. Use the power switch on the back of the Tonal."

    const val SHUT_DOWN_UNANSWERED_MESSAGE =
        "Swonal's motor software isn't answering, so Tonal won't shut down: Shut Down would leave nothing " +
            "to turn the weight off. Use Restart instead, or if the weight is on, the power switch on the " +
            "back of the Tonal."
}

/**
 * The second Restart tap a Restart waits for after its lock request got no answer. Main thread
 * only (power actions and their taps both run there).
 *
 * @param nowMs monotonic clock (`SystemClock.elapsedRealtime()` on the device)
 */
class RestartConfirmation(private val nowMs: () -> Long) {

    private var pending: CompletableDeferred<Boolean>? = null
    private var armedAtMs = 0L

    /**
     * Waits up to [PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS] for [answer]; true if a Restart
     * tap came inside the window. Only one Restart can wait at a time.
     */
    suspend fun await(): Boolean {
        check(pending == null) { "A Restart is already waiting for its second tap" }
        val deferred = CompletableDeferred<Boolean>()
        pending = deferred
        armedAtMs = nowMs()
        return try {
            withTimeoutOrNull(PowerActionLockPolicy.RESTART_ANYWAY_WINDOW_MS) { deferred.await() } == true
        } finally {
            if (pending === deferred) pending = null
        }
    }

    /**
     * A Restart tap. If a Restart is waiting, answers it (confirmed only inside the window, by the
     * monotonic clock; a late tap ends the wait unconfirmed) and returns true: the tap is used up.
     * Returns false if nothing is waiting.
     */
    fun answer(): Boolean {
        val deferred = pending ?: return false
        pending = null
        deferred.complete(PowerActionLockPolicy.confirmsInWindow(armedAtMs, nowMs()))
        return true
    }
}
