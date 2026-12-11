package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorStateCheck
import com.swonal.kiosk.receiver.StockServiceState
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What Restart / Shut Down do with the answers to their daemon maintenance-lock request.
 *
 * While Swonal's daemon owns the motor, it is what commands the motor board, and every daemon
 * start tries to turn resistance off (it stays in FAULT, and keeps trying, if it can't confirm
 * that). A daemon that gives no answer at all is in the middle of a supervised restart (which
 * clears up by itself), hung, or not running (its supervisor gave up, or it can't start); for the
 * last two a reboot is what starts it again. So after a second Restart tap within
 * [RESTART_ANYWAY_WINDOW_MS], the kiosk keeps asking for the lock and restarts without confirming
 * the weight is off only once every request sent in the [UNANSWERED_GRACE_MS] after that tap went
 * unanswered (longer than a supervised restart): rebooting in the middle of one would cut off the
 * start that tries to turn the weight off. Any answer ends that: an acknowledged lock takes the
 * usual confirm-off path, an error answer the usual refusal. Restart is refused instead while the
 * kiosk's own telemetry still reports the weight on (the power switch releases it at once; a
 * reboot would hold it until the daemon starts again). Shut Down stays refused: it turns off
 * Android only, which would leave nothing to turn the weight off.
 *
 * Who owns the motor is checked live, as root, right before asking for the second tap and again
 * at the end of the grace period, while lock requests keep going out ([swonalOwnsMotor]); the
 * kiosk can't change the owner while the attempt runs. The boot record isn't used: it goes stale
 * after a hand-off to stock Tonal, and early in a boot it is still the previous boot's. If stock Tonal owns the motor,
 * or the check can't tell, no answer keeps the usual refusal.
 */
object PowerActionLockPolicy {

    /** How long a Restart waits for its second tap after the lock request got no answer. */
    const val RESTART_ANYWAY_WINDOW_MS = 30_000L

    /**
     * How long after the second tap the daemon must have given no answer before Restart goes
     * ahead without a weight-off confirmation: well past a supervised daemon restart
     * (`supervise-daemon.sh` starts it again 2 s after it exits, and it answers once its start,
     * which tries to turn resistance off, is done; about 7.5 s from kill to "resistance off" when
     * measured on a V1).
     */
    const val UNANSWERED_GRACE_MS = 20_000L

    /**
     * How often a lock request goes out after the second tap. Each one is sent without waiting for
     * the one before (a hung daemon holds each for the client's read timeout), so the daemon is
     * asked about once a second for the whole [UNANSWERED_GRACE_MS].
     */
    const val LOCK_RETRY_INTERVAL_MS = 1_000L

    enum class LockAnswer {
        /** The daemon took the lock. */
        ACKNOWLEDGED,

        /**
         * The daemon answered with an error status, a malformed or partial response, or the call
         * failed otherwise.
         */
        ERROR,

        /** No answer: connection refused, timed out, or dropped before a single byte came back. */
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

        /** Confirmed Restart, and no answer for [UNANSWERED_GRACE_MS]: restart without confirming off. */
        RESTART_WITHOUT_CONFIRMATION
    }

    /** What the kiosk knows besides the lock answer. */
    data class Context(
        /** A live root check just now found Swonal owns the motor ([swonalOwnsMotor]). */
        val swonalOwnsMotor: Boolean,
        /** The kiosk's own telemetry reports the weight engaged (`isWeightCurrentlyEngaged()`). */
        val weightReportedOn: Boolean,
        /**
         * A second Restart tap came inside the window, and every request sent from it until
         * [UNANSWERED_GRACE_MS] after it went unanswered.
         */
        val silentSinceSecondTap: Boolean
    )

    fun afterLockRequest(action: DevicePower.Action, answer: LockAnswer, context: Context): Step = when (answer) {
        LockAnswer.ACKNOWLEDGED -> Step.CONFIRM_OFF
        LockAnswer.ERROR -> Step.REFUSE
        LockAnswer.NO_ANSWER -> when {
            !context.swonalOwnsMotor -> Step.REFUSE
            action == DevicePower.Action.SHUT_DOWN -> Step.REFUSE_SHUT_DOWN_UNANSWERED
            context.weightReportedOn -> Step.REFUSE_RESTART_WEIGHT_ON
            !context.silentSinceSecondTap -> Step.ASK_TO_CONFIRM_RESTART
            else -> Step.RESTART_WITHOUT_CONFIRMATION
        }
    }

    /**
     * Whether a live root check shows Swonal owns the motor now: its daemon is installed and stock
     * Tonal's motor service is disabled. Anything else, a check that failed included, is "no".
     * The port's permissions are not required: stock Tonal can only drive the motor through its
     * motor service, and USB re-enumeration can reset them.
     */
    fun swonalOwnsMotor(daemon: DaemonPresence, check: MotorStateCheck?): Boolean =
        daemon == DaemonPresence.INSTALLED && check?.stockService == StockServiceState.DISABLED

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
        RESTART_WITHOUT_CONFIRMATION,

        /**
         * Who owns the motor may have changed without the kiosk knowing how (see
         * [OwnershipUncertainty]): refuse with [StockTonalControl.OWNERSHIP_UNCERTAIN_MESSAGE].
         */
        REFUSE_OWNERSHIP_UNCERTAIN
    }

    /**
     * Requests the maintenance lock for [action] and follows [afterLockRequest] until it settles.
     * Returns only once every lock request it sent has finished on the kiosk's side. One that timed
     * out may still be unread or waiting in a hung daemon and take the lock after the caller
     * releases it, once the daemon runs again: that fails safe (the lock only blocks engaging,
     * until a release or a restart).
     *
     * @param stopKeeper stops the lock keeper ([DevicePower.keepLockedUntilReboot], running on a retry
     *   while locked until reboot) and waits for its request in flight, before the first request:
     *   from then on every lock reply the kiosk gets during the attempt is the attempt's own, so an
     *   error refuses and an acknowledgement takes the confirm-off path (a keeper reply would be
     *   unseen). The attempt's own requests ask for the lock meanwhile; the caller restarts the
     *   keeper when the attempt ends.
     * @param requestLock one lock request to the daemon; may be called again before an earlier
     *   call returns (after the second tap)
     * @param swonalOwnsMotor the live ownership check ([swonalOwnsMotor]); run only after no answer
     * @param weightReportedOn read before every decision; see [Context.weightReportedOn]
     * @param ownershipUncertain [OwnershipUncertainty.isUncertain]: gates only the Restart that would
     *   go ahead without the daemon's answer (checked once the first request goes unanswered, and
     *   again before it goes ahead); paths where the daemon answers don't look at it
     * @param nowMs monotonic clock
     * @param onAskToConfirmRestart called when a Restart starts waiting for its second tap
     * @param onRestartConfirmed called when the second tap came in time, before the lock is asked again
     * @param onWeightReadOnAfterTap called as soon as the weight reads on after the second tap (also
     *   while waiting for the requests still out); the outcome is then [Outcome.REFUSE_RESTART_WEIGHT_ON]
     */
    suspend fun resolveLock(
        action: DevicePower.Action,
        stopKeeper: suspend () -> Unit,
        requestLock: suspend () -> LockAnswer,
        swonalOwnsMotor: suspend () -> Boolean,
        weightReportedOn: () -> Boolean,
        ownershipUncertain: () -> Boolean,
        confirmation: RestartConfirmation,
        nowMs: () -> Long,
        onAskToConfirmRestart: () -> Unit,
        onRestartConfirmed: () -> Unit,
        onWeightReadOnAfterTap: () -> Unit = {}
    ): Outcome {
        stopKeeper()
        val outcome = resolveAnswer(
            action, requestLock, swonalOwnsMotor, weightReportedOn, ownershipUncertain, confirmation, nowMs,
            onAskToConfirmRestart, onRestartConfirmed, onWeightReadOnAfterTap
        )
        return if (outcome == Outcome.RESTART_WITHOUT_CONFIRMATION && ownershipUncertain()) {
            Outcome.REFUSE_OWNERSHIP_UNCERTAIN
        } else {
            outcome
        }
    }

    private suspend fun resolveAnswer(
        action: DevicePower.Action,
        requestLock: suspend () -> LockAnswer,
        swonalOwnsMotor: suspend () -> Boolean,
        weightReportedOn: () -> Boolean,
        ownershipUncertain: () -> Boolean,
        confirmation: RestartConfirmation,
        nowMs: () -> Long,
        onAskToConfirmRestart: () -> Unit,
        onRestartConfirmed: () -> Unit,
        onWeightReadOnAfterTap: () -> Unit
    ): Outcome {
        when (val first = requestLock()) {
            LockAnswer.NO_ANSWER -> Unit
            else -> return outcomeOf(afterLockRequest(action, first, Context(false, weightReportedOn(), false)))
        }
        // A Restart without the daemon's answer: not at all once ownership was marked uncertain.
        // (Shut Down without an answer is refused below anyway.)
        if (action == DevicePower.Action.RESTART && ownershipUncertain()) return Outcome.REFUSE_OWNERSHIP_UNCERTAIN
        // Read the weight after the ownership check, which can take a moment.
        val owns = swonalOwnsMotor()
        when (val step = afterLockRequest(action, LockAnswer.NO_ANSWER, Context(owns, weightReportedOn(), false))) {
            Step.ASK_TO_CONFIRM_RESTART -> Unit
            else -> return outcomeOf(step)
        }
        onAskToConfirmRestart()
        if (!confirmation.await()) return Outcome.RESTART_NOT_CONFIRMED
        onRestartConfirmed()
        // Silence counts only from requests sent after the second tap: none go out while it waits.
        val afterTap = askAfterSecondTap(requestLock, swonalOwnsMotor, weightReportedOn, nowMs, onWeightReadOnAfterTap)
        val answer = afterTap.answer ?: return Outcome.REFUSE_RESTART_WEIGHT_ON
        return outcomeOf(
            afterLockRequest(
                action,
                answer,
                Context(afterTap.swonalOwnsMotor, weightReportedOn(), silentSinceSecondTap = true)
            )
        )
    }

    /** What to do right before the power command, after [prepareCommand]. */
    enum class BeforeCommand {
        /** Issue the command. */
        GO,

        /** Refuse: the weight read on (latched) since the decision. */
        REFUSE_WEIGHT_ON,

        /** Refuse with [StockTonalControl.OWNERSHIP_UNCERTAIN_MESSAGE]. */
        REFUSE_OWNERSHIP_UNCERTAIN,

        /**
         * Refuse with [recordNotSavedMessage]: the pending-power record isn't on disk (see
         * [AttemptRecord]); the lock is held until reboot.
         */
        REFUSE_RECORD_NOT_SAVED,

        /** The daemon acknowledged the lock after all: confirm the weight is off first, as usual. */
        CONFIRM_OFF_FIRST,

        /** The daemon answered with an error after all: refuse as usual. */
        REFUSE,

        /**
         * Refuse with [lockNotConfirmedMessage]: on the confirm-off path the daemon didn't acknowledge
         * the lock again right before the command ([recordDispatchAndRecheck]), so it may have
         * restarted and dropped it.
         */
        REFUSE_LOCK_NOT_CONFIRMED,

        /**
         * The daemon acknowledged the lock right before the command, but the weight then couldn't be
         * confirmed off again from fresh telemetry ([recordDispatchAndRecheck]): an acknowledgement
         * isn't proof the motor is off. [untilCommand] reports it as [UntilCommand.NotConfirmedOff].
         */
        REFUSE_NOT_CONFIRMED_OFF,

        /**
         * Refuse with [endpointChangedMessage]: the daemon endpoint changed (Diagnostics) since the
         * attempt began, so its lock answers, ownership check and telemetry may not be about the
         * same daemon.
         */
        REFUSE_ENDPOINT_CHANGED
    }

    /**
     * Runs [prepare] (the bookkeeping before the command, which does I/O) and then decides, right
     * before the command, whether to issue it. When [listening] (the no-answer path), a lock request
     * keeps going out while [prepare] runs, one at a time: the next [LOCK_RETRY_INTERVAL_MS] after
     * the previous one finished, so the kiosk is still listening until the command; the first goes
     * out before [prepare] starts, so at least one fresh request is always answered or given up on
     * before the decision. Once [prepare]
     * ends no more go out, and the request still out is waited for before deciding: one still
     * unfinished is never taken as silence. An acknowledgement (a complete 2xx status) takes the
     * confirm-off path first; any other reply (an error status, or bytes that never made a
     * status) refuses, even if an acknowledgement came before or after it. A hung daemon can
     * therefore hold the command back by up to one request's read timeout. Only this attempt's own
     * requests count: [untilCommand] owns the lock channel meanwhile, so nobody else's request is
     * on the wire. [weightReportedOn] should latch any weight-on reading since the weight was
     * confirmed off, or on the no-answer path since the attempt began. [prepare] returns whether
     * the pending-power record was saved to disk; on either path the command goes ahead only if it
     * was ([BeforeCommand.REFUSE_RECORD_NOT_SAVED], which takes precedence over every other
     * refusal), so the dispatch record is never written after a failed preparation write.
     */
    suspend fun prepareCommand(
        listening: Boolean,
        requestLock: suspend () -> LockAnswer,
        weightReportedOn: () -> Boolean,
        ownershipUncertain: () -> Boolean,
        prepare: suspend () -> Boolean
    ): BeforeCommand = coroutineScope {
        val outer = this
        val ownAck = AtomicBoolean(false)
        val ownError = AtomicBoolean(false)
        val sent = java.util.Collections.synchronizedList(ArrayList<Deferred<LockAnswer>>())
        // Requests are siblings of the sending loop (in [outer]), so stopping the loop doesn't cancel
        // them. One at a time: the next only after the previous one finished. The first goes out at
        // once, before [prepare] starts, so the decision always has at least one fresh answer.
        val sender = if (listening) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                while (!ownAck.get() && !ownError.get()) {
                    val request = outer.async(start = CoroutineStart.UNDISPATCHED) {
                        requestLock().also {
                            when (it) {
                                LockAnswer.ACKNOWLEDGED -> ownAck.set(true)
                                LockAnswer.ERROR -> ownError.set(true)
                                LockAnswer.NO_ANSWER -> Unit
                            }
                        }
                    }
                    sent += request
                    request.join()
                    delay(LOCK_RETRY_INTERVAL_MS)
                }
            }
        } else {
            null
        }
        val recordSaved = try {
            prepare()
        } finally {
            sender?.cancel()
        }
        sender?.join()
        // Every request finishes on the kiosk's side first (a reply queued at the boundary included).
        synchronized(sent) { ArrayList(sent) }.awaitAll()
        when {
            // Any record-write failure refuses the attempt, on both paths ([AttemptRecord]). First:
            // it changes the recovery (the lock is held, nothing is rolled back), so that is what the
            // lifter is told, whatever else also refuses.
            !recordSaved -> BeforeCommand.REFUSE_RECORD_NOT_SAVED
            // The marker gates only the no-answer path (see resolveLock).
            listening && ownershipUncertain() -> BeforeCommand.REFUSE_OWNERSHIP_UNCERTAIN
            weightReportedOn() -> BeforeCommand.REFUSE_WEIGHT_ON
            ownError.get() -> BeforeCommand.REFUSE
            ownAck.get() -> BeforeCommand.CONFIRM_OFF_FIRST
            else -> BeforeCommand.GO
        }
    }

    /**
     * Immediately before the command, after [prepareCommand] said [BeforeCommand.GO]: runs
     * [recordDispatch] (the durable "the command may be running" record, which does I/O) and then
     * checks again, because a weight-on frame can land during that write. [weightReportedOn] latches
     * as for [prepareCommand]; on the no-answer path ([listening]) the ownership marker refuses
     * too. Only this attempt's own lock replies count: [untilCommand] owns the lock channel, and
     * every older connection was closed when it took the channel. Anything but [BeforeCommand.GO]
     * means nothing was dispatched. [recordDispatch] returning false gives
     * [BeforeCommand.REFUSE_RECORD_NOT_SAVED], ahead of every other reason.
     *
     * Then one fresh lock request ([requestLock], bounded by the lock client's timeouts), on both
     * paths: owning the lock channel keeps other kiosk requests off it, but not the daemon's
     * in-memory lock across a daemon restart (during the write, say), and a silent daemon may have
     * come back meanwhile.
     * - An acknowledgement isn't proof the motor is off, so [confirmOffAfterLock] must confirm the
     *   weight off again from fresh telemetry, after it ([BeforeCommand.REFUSE_NOT_CONFIRMED_OFF]).
     * - An error refuses ([BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED] on the confirm-off path,
     *   [BeforeCommand.REFUSE] on the no-answer path, as an error does there).
     * - No answer refuses on the confirm-off path ([BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED]); on
     *   the no-answer path the daemon is still silent, so that path goes on.
     *
     * Last, after every wait: [endpointChanged] refuses ([BeforeCommand.REFUSE_ENDPOINT_CHANGED]),
     * then the ownership marker and the weight as above.
     */
    suspend fun recordDispatchAndRecheck(
        listening: Boolean,
        recordDispatch: suspend () -> Boolean,
        weightReportedOn: () -> Boolean,
        ownershipUncertain: () -> Boolean,
        requestLock: suspend () -> LockAnswer,
        confirmOffAfterLock: suspend () -> Boolean,
        endpointChanged: () -> Boolean
    ): BeforeCommand {
        if (!recordDispatch()) return BeforeCommand.REFUSE_RECORD_NOT_SAVED
        when (requestLock()) {
            LockAnswer.ACKNOWLEDGED -> if (!confirmOffAfterLock()) return BeforeCommand.REFUSE_NOT_CONFIRMED_OFF
            LockAnswer.ERROR -> return if (listening) BeforeCommand.REFUSE else BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED
            LockAnswer.NO_ANSWER -> if (!listening) return BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED
        }
        return when {
            endpointChanged() -> BeforeCommand.REFUSE_ENDPOINT_CHANGED
            listening && ownershipUncertain() -> BeforeCommand.REFUSE_OWNERSHIP_UNCERTAIN
            weightReportedOn() -> BeforeCommand.REFUSE_WEIGHT_ON
            else -> BeforeCommand.GO
        }
    }

    /**
     * A confirm-off result, with where telemetry stood at the reading that confirmed it ([mark]):
     * the weight-on veto starts there, so a pulse between that reading and the caller's next step
     * still refuses. (Not the attempt's start: valid on-frames from before the daemon disengaged
     * the weight would refuse every attempt.)
     */
    class OffConfirmation<M>(val result: WeightOffConfirmation.Result, val mark: M)

    /** How [untilCommand] ended. */
    sealed class UntilCommand {
        /** The command was issued ([untilCommand]'s `dispatch` ran). */
        object Dispatched : UntilCommand()

        /** Confirming the weight off failed with [result]; nothing was sent. */
        class NotConfirmedOff(val result: WeightOffConfirmation.Result) : UntilCommand()

        /**
         * Refused right before the command with [reason] (never [BeforeCommand.GO] or
         * [BeforeCommand.CONFIRM_OFF_FIRST]); nothing was sent. [confirmedOff] says whether the
         * weight had been confirmed off on this pass (the confirm-off path).
         */
        class Refused(val reason: BeforeCommand, val confirmedOff: Boolean) : UntilCommand()
    }

    /**
     * Everything from the lock outcome to the command: the Restart / Shut Down wiring, kept here
     * so it can be tested without Android.
     *
     * First it owns the lock channel: [stopKeeper] stops the lock keeper and waits for it, then
     * [takeChannel] closes every open lock connection (so no stale reply byte can be read after
     * this) and keeps everyone else off the channel. From then on only this attempt's own,
     * fresh requests ([requestLock], through the owner) count.
     *
     * Starts on the confirm-off path ([startWithConfirmOff]: [confirmOff] must report the weight
     * confirmed off) or the no-answer path. Then [prepareCommand] (with [prepare], given whether
     * this pass listens for an answer) and, on [BeforeCommand.GO], [recordDispatchAndRecheck] (with
     * [recordDispatch], then one fresh lock request: an acknowledgement needs the weight confirmed off
     * again from fresh telemetry ([confirmOff] once more), and on the confirm-off path anything else
     * refuses; [endpointChanged] refuses there too). A weight-on frame counts from the reading that confirmed the weight off (the
     * [OffConfirmation.mark] [confirmOff] returns), or on the no-answer path from
     * [attemptWeightMark]: so an on-then-off pulse during the bookkeeping or the dispatch write
     * refuses on either path, even if it's over by the next reading ([weightEngagedNow] is checked
     * too).
     *
     * [dispatch] is the only way to the command, and it runs only once [recordDispatchAndRecheck]
     * said [BeforeCommand.GO], so only after [recordDispatch] reported the record saved: the one
     * gate, on both paths ([AttemptRecord]). It runs with the channel still held, so no other lock
     * request can start between the final check and the command; it is let go once [dispatch]
     * returns or throws (the command failed, or returned without taking the device down). While
     * [dispatch] runs, the attempt re-asserts the lock itself through [requestLock] ([keepLocked]),
     * so a daemon that restarts meanwhile is locked again (the keeper waits for the release). Anything
     * else runs [undo] (nothing was sent: drop the pending-power record, unless [AttemptRecord]
     * keeps holding); [BeforeCommand.CONFIRM_OFF_FIRST] (this attempt's own
     * acquisition was acknowledged) then goes round again on the confirm-off path. The channel is
     * released on every way out.
     */
    suspend fun <M> untilCommand(
        startWithConfirmOff: Boolean,
        stopKeeper: suspend () -> Unit,
        takeChannel: suspend () -> LockChannel.Owner,
        requestLock: suspend (LockChannel.Owner) -> LockAnswer,
        confirmOff: suspend () -> OffConfirmation<M>,
        weightEngagedNow: () -> Boolean,
        weightOnFrameSince: (M) -> Boolean,
        attemptWeightMark: M,
        ownershipUncertain: () -> Boolean,
        endpointChanged: () -> Boolean,
        prepare: suspend (listening: Boolean) -> Boolean,
        recordDispatch: suspend () -> Boolean,
        undo: suspend () -> Unit,
        dispatch: suspend () -> Unit
    ): UntilCommand {
        stopKeeper()
        val owner = takeChannel()
        try {
            var confirmingOff = startWithConfirmOff
            while (true) {
                var weightMark = attemptWeightMark
                if (confirmingOff) {
                    val confirmation = confirmOff()
                    if (confirmation.result != WeightOffConfirmation.Result.CONFIRMED_OFF) {
                        return UntilCommand.NotConfirmedOff(confirmation.result)
                    }
                    // From the reading that confirmed it the weight must stay off: a frame reading it
                    // on refuses, even if off again.
                    weightMark = confirmation.mark
                }
                val listening = !confirmingOff
                val mark = weightMark
                val weightReportedOn = { weightEngagedNow() || weightOnFrameSince(mark) }
                val prepared = prepareCommand(
                    listening = listening,
                    requestLock = { requestLock(owner) },
                    weightReportedOn = weightReportedOn,
                    ownershipUncertain = ownershipUncertain,
                    prepare = { prepare(listening) }
                )
                // After the dispatch record: one fresh lock request, and an acknowledgement needs the
                // weight confirmed off again (from fresh telemetry, after it). The veto's mark stays
                // where it was: a weight-on frame since then still refuses.
                var lateConfirmation: WeightOffConfirmation.Result? = null
                val next = if (prepared != BeforeCommand.GO) {
                    prepared
                } else {
                    recordDispatchAndRecheck(
                        listening = listening,
                        recordDispatch = recordDispatch,
                        weightReportedOn = weightReportedOn,
                        ownershipUncertain = ownershipUncertain,
                        requestLock = { requestLock(owner) },
                        confirmOffAfterLock = {
                            val result = confirmOff().result
                            lateConfirmation = result
                            result == WeightOffConfirmation.Result.CONFIRMED_OFF
                        },
                        endpointChanged = endpointChanged
                    )
                }
                if (next == BeforeCommand.GO) {
                    // Still owned: released below, once the command returned or failed. Meanwhile the
                    // attempt keeps re-asserting the lock through its own ownership, as the keeper
                    // does (the keeper can't send while the attempt owns the channel): a daemon that
                    // restarts while the command runs comes back unlocked, and is locked again as
                    // soon as it answers.
                    coroutineScope {
                        val keeping = launch { keepLocked { requestLock(owner) } }
                        try {
                            dispatch()
                        } finally {
                            keeping.cancel()
                        }
                    }
                    return UntilCommand.Dispatched
                }
                undo()
                if (next == BeforeCommand.REFUSE_NOT_CONFIRMED_OFF) {
                    return UntilCommand.NotConfirmedOff(lateConfirmation ?: WeightOffConfirmation.Result.NO_RESPONSE)
                }
                if (next != BeforeCommand.CONFIRM_OFF_FIRST) return UntilCommand.Refused(next, confirmedOff = confirmingOff)
                confirmingOff = true
            }
        } finally {
            owner.release()
        }
    }

    /** How soon the lock is asked for again after a request that wasn't acknowledged. */
    const val LOCK_KEEP_RETRY_MS = 1_000L

    /** How soon the lock is asked for again after an acknowledged request. */
    const val LOCK_KEEP_ACKNOWLEDGED_MS = 5_000L

    /**
     * Re-asserts the maintenance lock (idempotent at the daemon) until cancelled: [request], then
     * again [LOCK_KEEP_RETRY_MS] after an answer that wasn't an acknowledgement, or
     * [LOCK_KEEP_ACKNOWLEDGED_MS] after one that was. The daemon holds the lock in memory only, so
     * this locks a daemon that restarted again as soon as it answers.
     */
    suspend fun keepLocked(request: suspend () -> LockAnswer): Nothing {
        while (true) {
            val answer = request()
            delay(if (answer == LockAnswer.ACKNOWLEDGED) LOCK_KEEP_ACKNOWLEDGED_MS else LOCK_KEEP_RETRY_MS)
        }
    }

    /**
     * The pending-power record bookkeeping of one Restart / Shut Down attempt: [untilCommand]'s
     * `prepare`, `recordDispatch` and `undo`, and the rollback after a quick failure (MainActivity
     * wires these, so they are tested with [untilCommand]).
     *
     * The one invariant: nothing is dispatched without a confirmed, durable
     * [PendingPowerRecord.Phase.DISPATCH_POSSIBLE] record. [recordDispatch], the record write of
     * [untilCommand]'s one gate ([recordDispatchAndRecheck]), is true only if that write was saved,
     * on every path: Restart and Shut Down, confirm-off and no-answer, and a retry while locked until
     * reboot. Otherwise a later kiosk process in this boot could discard an older record and release
     * the lock while the command may be running.
     *
     * Any record write that fails (failing storage), the preparation write or the dispatch write, on
     * either path, refuses the attempt ([BeforeCommand.REFUSE_RECORD_NOT_SAVED]; a failed
     * preparation write never reaches [recordDispatch], see [prepareCommand]). Nothing is rolled
     * back then, and this kiosk process holds the lock until reboot. Whether a later kiosk process
     * in this boot keeps holding it depends only on the record on disk. A
     * [PendingPowerRecord.Phase.PREPARING] record (a first attempt; or a retry that started from
     * one, after an earlier attempt's rollback couldn't clear it, and whose own write failed:
     * AttemptRecordGateTest) is discarded and the lock released, which is safe because no command
     * was sent. A [PendingPowerRecord.Phase.DISPATCH_POSSIBLE] record keeps the lock until the
     * device reboots, whether or not a command went out: a retry writes it before anything else
     * ([prepare]), so a retry that saved it and was then refused, even one that started from
     * PREPARING with no command ever sent, still holds across a kiosk restart (fail closed: the
     * record can't tell). So on failing storage the kiosk can't restart the device and the owner
     * must power-cycle it: fail-closed by design (AGENTS.md §2.2).
     */
    class AttemptRecord(
        /** A retry from the locked-until-reboot state: an earlier command may still be pending. */
        private val retryWhileLocked: Boolean,
        /** Writes the record in a phase; returns whether it was saved (synced, read back, nothing left over). */
        private val write: suspend (PendingPowerRecord.Phase) -> Boolean,
        /** Removes the record; returns whether it is gone from the disk. */
        private val clear: suspend () -> Boolean
    ) {
        /** Whether the motor lock must be held until reboot when the attempt ends. */
        var lockedUntilReboot = retryWhileLocked
            private set

        /** The last rollback couldn't remove the record from the disk (the lock is held until reboot). */
        var recordNotCleared = false
            private set

        /** A record write failed on this attempt: nothing is rolled back. */
        var writeFailed = false
            private set

        /**
         * Before the command: [PendingPowerRecord.Phase.PREPARING] on a first attempt (a kiosk that
         * dies before the command left nothing pending). A retry writes
         * [PendingPowerRecord.Phase.DISPATCH_POSSIBLE] straight away, because an earlier command may
         * still be pending. It may also start from a PREPARING record (an earlier attempt's rollback
         * couldn't clear it, and no command went out); once its DISPATCH_POSSIBLE is saved, a later
         * kiosk process in this boot holds the lock until reboot even if this retry is refused
         * before its command. Returns whether it was saved.
         */
        suspend fun prepare(): Boolean {
            lockedUntilReboot = true
            val phase = if (retryWhileLocked) PendingPowerRecord.Phase.DISPATCH_POSSIBLE else PendingPowerRecord.Phase.PREPARING
            return saved(write(phase))
        }

        /** Immediately before the command: true only if [PendingPowerRecord.Phase.DISPATCH_POSSIBLE] was saved. */
        suspend fun recordDispatch(): Boolean = saved(write(PendingPowerRecord.Phase.DISPATCH_POSSIBLE))

        /** Nothing was sent: roll back, unless this is a retry or a record write failed (then keep holding). */
        suspend fun undo() {
            if (!retryWhileLocked && !writeFailed) rollBack()
        }

        /** The command was issued: a refused earlier pass's record was written over by this one's. */
        fun dispatched() {
            recordNotCleared = false
        }

        /**
         * Nothing is pending (nothing was sent, or the command failed quickly): removes the record,
         * and the lock may be released only once it is gone from the disk. Returns whether it is.
         */
        suspend fun rollBack(): Boolean {
            if (clear()) {
                lockedUntilReboot = false
                // An earlier pass's failed clear is moot now: the record is gone.
                recordNotCleared = false
                return true
            }
            recordNotCleared = true
            return false
        }

        private fun saved(saved: Boolean): Boolean {
            if (!saved) writeFailed = true
            return saved
        }
    }

    /** What [askAfterSecondTap] found. */
    private class AfterTap(
        /** The first answer, [LockAnswer.NO_ANSWER] if none came, or null if the weight read on first. */
        val answer: LockAnswer?,
        /** The ownership check made at the end of the grace period (false if it didn't run). */
        val swonalOwnsMotor: Boolean
    )

    private fun outcomeOf(step: Step): Outcome = when (step) {
        Step.CONFIRM_OFF -> Outcome.CONFIRM_OFF
        Step.REFUSE -> Outcome.REFUSE
        Step.REFUSE_SHUT_DOWN_UNANSWERED -> Outcome.REFUSE_SHUT_DOWN_UNANSWERED
        Step.REFUSE_RESTART_WEIGHT_ON -> Outcome.REFUSE_RESTART_WEIGHT_ON
        Step.RESTART_WITHOUT_CONFIRMATION -> Outcome.RESTART_WITHOUT_CONFIRMATION
        // Unreachable: only the first request asks, and resolveLock handles that.
        Step.ASK_TO_CONFIRM_RESTART -> Outcome.REFUSE
    }

    /**
     * After the second tap: every [LOCK_RETRY_INTERVAL_MS] it checks the weight and sends a lock
     * request, but only once the previous one has finished: at most one is out at a time, so a
     * hung daemon doesn't collect a pile of acquisitions that could land late. From
     * [UNANSWERED_GRACE_MS] after the tap it checks again who owns the motor, and keeps sending, and
     * checking the weight, until that check is done and a request has gone out after it, so the
     * kiosk is still listening while it runs. Stops sending at the first answer, or as soon as the
     * weight reads on (calling [onWeightReadOn] at once), then waits for the request still out,
     * still checking the weight every [LOCK_RETRY_INTERVAL_MS] meanwhile (a hung daemon can hold it
     * for seconds). An error
     * from any of them is latched too: it refuses even if an acknowledgement came before or after
     * it. A weight-on reading is latched: an answer after it doesn't change the refusal (the lifter
     * was already told). The kiosk can't change who owns the motor while the attempt runs
     * ([StockTonalControl.ownershipChangeInProgress]), so the check stays valid through that wait.
     */
    private suspend fun askAfterSecondTap(
        requestLock: suspend () -> LockAnswer,
        swonalOwnsMotor: suspend () -> Boolean,
        weightReportedOn: () -> Boolean,
        nowMs: () -> Long,
        onWeightReadOn: () -> Unit
    ): AfterTap = coroutineScope {
        val acknowledged = AtomicBoolean(false)
        val errored = AtomicBoolean(false)
        fun answered() = acknowledged.get() || errored.get()
        val sent = ArrayList<Deferred<LockAnswer>>()
        var ownership: Deferred<Boolean>? = null
        val startMs = nowMs()
        var weightOn = false
        fun checkWeight() {
            if (!weightOn && !answered() && weightReportedOn()) {
                weightOn = true
                onWeightReadOn()
            }
        }
        while (!answered()) {
            checkWeight()
            if (weightOn) break
            val tickMs = nowMs()
            val previous = sent.lastOrNull()
            if (previous == null || previous.isCompleted) {
                sent += async {
                    requestLock().also {
                        // The first answer ends the checks (answered()): latch any weight-on frame
                        // from the unanswered interval first, so an acknowledgement can't drop it.
                        if (it != LockAnswer.NO_ANSWER) checkWeight()
                        when (it) {
                            LockAnswer.ACKNOWLEDGED -> acknowledged.set(true)
                            LockAnswer.ERROR -> errored.set(true)
                            LockAnswer.NO_ANSWER -> Unit
                        }
                    }
                }
                // This one went out after the final ownership check finished: the last one.
                val check = ownership
                if (check != null && check.isCompleted) break
            }
            if (ownership == null && tickMs - startMs >= UNANSWERED_GRACE_MS) ownership = async { swonalOwnsMotor() }
            delay(LOCK_RETRY_INTERVAL_MS)
        }
        // Every request finishes on the kiosk's side first, so its answer still counts.
        while (withTimeoutOrNull(LOCK_RETRY_INTERVAL_MS) { sent.awaitAll() } == null) checkWeight()
        // Not cancelled even when an answer or the weight already settled it: a cancelled root
        // command isn't stopped, so it finishes (within its timeout) instead.
        val owns = ownership?.await() ?: false
        // After the drain, any error overrides an acknowledgement.
        val answer = when {
            weightOn -> null
            errored.get() -> LockAnswer.ERROR
            acknowledged.get() -> LockAnswer.ACKNOWLEDGED
            else -> LockAnswer.NO_ANSWER
        }
        AfterTap(answer, owns)
    }

    private const val WINDOW_S = RESTART_ANYWAY_WINDOW_MS / 1_000L

    const val RESTART_UNANSWERED_MESSAGE =
        "Swonal's motor software isn't answering, so it can't confirm the weight is off. To restart " +
            "anyway, open Quick Preferences and tap Restart, then tap again to confirm, within $WINDOW_S s. " +
            "The motor software tries to turn the weight off when it starts; if the weight still feels " +
            "on after the restart, or is on now, use the power switch on the back of the Tonal."

    const val RESTART_CONFIRMED_MESSAGE =
        "Restart confirmed. Swonal is still checking the motor software, and restarts Tonal if it still isn't answering."

    const val RESTART_NOT_CONFIRMED_MESSAGE =
        "Restart cancelled: it wasn't tapped again within $WINDOW_S s."

    /**
     * [BeforeCommand.REFUSE_ENDPOINT_CHANGED] for [action]: nothing was sent, and the record is
     * handled as for any other refusal ([AttemptRecord.undo]).
     */
    fun endpointChangedMessage(action: DevicePower.Action): String =
        "The motor software's address changed in Diagnostics while Swonal was getting ready, so it " +
            "didn't ${action.failureVerb} Tonal. Try again."

    /**
     * [BeforeCommand.REFUSE_LOCK_NOT_CONFIRMED] for [action]: nothing was sent, and the record is
     * handled as for any other refusal ([AttemptRecord.undo]).
     */
    fun lockNotConfirmedMessage(action: DevicePower.Action): String =
        "Swonal's motor software didn't confirm the motor lock right before the command, so Swonal " +
            "didn't ${action.failureVerb} Tonal. Try again in a moment."

    /**
     * [BeforeCommand.REFUSE_RECORD_NOT_SAVED] for [action]: nothing was sent by this attempt. This
     * kiosk process holds the lock until reboot. Whether a kiosk restart releases it depends on the
     * record on disk ([AttemptRecord]): a retry may have saved DISPATCH_POSSIBLE with no command
     * sent, and that holds until the device reboots. So the message promises nothing sooner.
     */
    fun recordNotSavedMessage(action: DevicePower.Action): String =
        "Swonal couldn't save its power-action record to storage, so it didn't ${action.failureVerb} Tonal. " +
            "Weight may stay locked until Tonal restarts. Check free storage and try again, or use " +
            "the power switch on the back of the Tonal."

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
