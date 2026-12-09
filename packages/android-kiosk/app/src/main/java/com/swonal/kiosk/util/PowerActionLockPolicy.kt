package com.swonal.kiosk.util

import com.swonal.kiosk.receiver.DaemonPresence
import com.swonal.kiosk.receiver.MotorStateCheck
import com.swonal.kiosk.receiver.StockServiceState
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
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

        /** Refuse with [RECORD_NOT_SAVED_MESSAGE]: the no-answer path's pending-power record isn't on disk. */
        REFUSE_RECORD_NOT_SAVED,

        /** The daemon acknowledged the lock after all: confirm the weight is off first, as usual. */
        CONFIRM_OFF_FIRST,

        /** The daemon answered with an error after all: refuse as usual. */
        REFUSE
    }

    /**
     * Runs [prepare] (the bookkeeping before the command, which does I/O) and then decides, right
     * before the command, whether to issue it. When [listening] (the no-answer path), a lock request
     * keeps going out while [prepare] runs, one at a time: the next [LOCK_RETRY_INTERVAL_MS] after
     * the previous one finished, so the kiosk is still listening until the command without piling
     * up acquisitions at a hung daemon. Once [prepare] ends no more go out, and the request still
     * out is waited for before deciding: one still unfinished is never taken as silence, and any reply
     * byte makes it an answer ([LockAnswer] from [requestLock]), which wins over the restart without
     * confirmation. Requests sent by others meanwhile (the lock keeper's, [otherReplies]) count the
     * same way: those still out are waited for, and a reply to one since the attempt began
     * ([otherRepliesMark]) is an answer too. An error from either source refuses, even if an
     * acknowledgement came before or after it. A hung daemon can therefore hold the command back by
     * up to one request's read timeout. [weightReportedOn] should latch any weight-on reading since the
     * attempt began. [prepare] returns whether the pending-power record was saved to disk; on the
     * no-answer path a restart goes ahead only if it was ([BeforeCommand.REFUSE_RECORD_NOT_SAVED]).
     * [onRequestsStopped] runs (when [listening]) once this attempt's own requests are done and
     * before [otherReplies] are drained: [untilCommand] closes admission there, so no other request
     * can start between the drain and the command.
     */
    suspend fun prepareCommand(
        listening: Boolean,
        requestLock: suspend () -> LockAnswer,
        weightReportedOn: () -> Boolean,
        ownershipUncertain: () -> Boolean,
        otherReplies: LockReplyLog? = null,
        otherRepliesMark: Long = 0L,
        onRequestsStopped: () -> Unit = {},
        prepare: suspend () -> Boolean
    ): BeforeCommand = coroutineScope {
        val outer = this
        val ownAck = AtomicBoolean(false)
        val ownError = AtomicBoolean(false)
        val sent = java.util.Collections.synchronizedList(ArrayList<Deferred<LockAnswer>>())
        // Requests are siblings of the sending loop (in [outer]), so stopping the loop doesn't cancel
        // them. One at a time: the next only after the previous one finished.
        val sender = if (listening) {
            launch {
                while (!ownAck.get() && !ownError.get()) {
                    val request = outer.async {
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
        if (listening) {
            onRequestsStopped()
            otherReplies?.awaitNoneOut()
        }
        // Any error from either source refuses, whatever came before or after it.
        val keeper = if (listening) otherReplies?.replySince(otherRepliesMark) else null
        val late = when {
            ownError.get() || keeper == LockAnswer.ERROR -> LockAnswer.ERROR
            ownAck.get() || keeper == LockAnswer.ACKNOWLEDGED -> LockAnswer.ACKNOWLEDGED
            else -> null
        }
        when {
            // The marker gates only the no-answer path (see resolveLock).
            listening && ownershipUncertain() -> BeforeCommand.REFUSE_OWNERSHIP_UNCERTAIN
            weightReportedOn() -> BeforeCommand.REFUSE_WEIGHT_ON
            listening && !recordSaved -> BeforeCommand.REFUSE_RECORD_NOT_SAVED
            late == LockAnswer.ACKNOWLEDGED -> BeforeCommand.CONFIRM_OFF_FIRST
            late == LockAnswer.ERROR -> BeforeCommand.REFUSE
            else -> BeforeCommand.GO
        }
    }

    /**
     * Immediately before the command, after [prepareCommand] said [BeforeCommand.GO]: drains any
     * request still out in [otherReplies] (none can start while [untilCommand] holds admission
     * closed), runs [recordDispatch] (the durable "the command may be running" record, which does
     * I/O) and then checks again, because a weight-on frame or a reply byte (a request still on the
     * wire after its caller stopped waiting) can land during that write. [weightReportedOn] should
     * latch any weight-on reading from the point the weight was confirmed off, or on the no-answer
     * path since the attempt began. When [listening] (the no-answer path), a reply since
     * [otherRepliesMark] means the daemon answered after all ([BeforeCommand.CONFIRM_OFF_FIRST]),
     * an error refuses, and the ownership marker refuses too. Anything but [BeforeCommand.GO]
     * means nothing was dispatched. [recordDispatch] returning false gives
     * [BeforeCommand.REFUSE_RECORD_NOT_SAVED].
     */
    suspend fun recordDispatchAndRecheck(
        listening: Boolean,
        recordDispatch: suspend () -> Boolean,
        weightReportedOn: () -> Boolean,
        ownershipUncertain: () -> Boolean,
        otherReplies: LockReplyLog? = null,
        otherRepliesMark: Long = 0L
    ): BeforeCommand {
        if (listening) otherReplies?.awaitNoneOut()
        if (!recordDispatch()) return BeforeCommand.REFUSE_RECORD_NOT_SAVED
        val keeper = if (listening) otherReplies?.replySince(otherRepliesMark) else null
        return when {
            listening && ownershipUncertain() -> BeforeCommand.REFUSE_OWNERSHIP_UNCERTAIN
            weightReportedOn() -> BeforeCommand.REFUSE_WEIGHT_ON
            keeper == LockAnswer.ERROR -> BeforeCommand.REFUSE
            keeper == LockAnswer.ACKNOWLEDGED -> BeforeCommand.CONFIRM_OFF_FIRST
            else -> BeforeCommand.GO
        }
    }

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
     * Starts on the confirm-off path ([startWithConfirmOff]: [confirmOff] must report the weight
     * confirmed off) or the no-answer path. Then [prepareCommand] (with [prepare], given whether
     * this pass listens for an answer) and, on [BeforeCommand.GO], [recordDispatchAndRecheck] (with
     * [recordDispatch]), and only then [dispatch]. A weight-on frame counts from the point the
     * weight was confirmed off ([weightOnMark] taken right after [confirmOff]), or on the no-answer
     * path from [attemptWeightMark]: so an on-then-off pulse during the bookkeeping or the dispatch
     * write refuses on either path, even if it's over by the next reading ([weightEngagedNow] is
     * checked too).
     *
     * On the no-answer path, admission to [replies] closes once this attempt's own requests are
     * done, before the requests others sent are drained, and stays closed through [dispatch]: no
     * lock request (the keeper's included) can start between the final decision and the command,
     * and a reply byte to one still on the wire is recorded in [replies] as it arrives. Admission
     * reopens on every way out.
     *
     * Anything but [BeforeCommand.GO] runs [undo] (nothing was sent: drop the pending-power
     * record and stop the lock keeper). [BeforeCommand.CONFIRM_OFF_FIRST] (the daemon answered
     * after all) then goes round again on the confirm-off path.
     */
    suspend fun <M> untilCommand(
        startWithConfirmOff: Boolean,
        confirmOff: suspend () -> WeightOffConfirmation.Result,
        requestLock: suspend () -> LockAnswer,
        weightEngagedNow: () -> Boolean,
        weightOnMark: () -> M,
        weightOnFrameSince: (M) -> Boolean,
        attemptWeightMark: M,
        ownershipUncertain: () -> Boolean,
        replies: LockReplyLog,
        repliesMark: Long,
        prepare: suspend (listening: Boolean) -> Boolean,
        recordDispatch: suspend () -> Boolean,
        undo: suspend () -> Unit,
        dispatch: suspend () -> Unit
    ): UntilCommand {
        var confirmingOff = startWithConfirmOff
        while (true) {
            var weightMark = attemptWeightMark
            if (confirmingOff) {
                val confirmation = confirmOff()
                if (confirmation != WeightOffConfirmation.Result.CONFIRMED_OFF) {
                    return UntilCommand.NotConfirmedOff(confirmation)
                }
                // From here the weight must stay off: a frame reading it on refuses, even if off again.
                weightMark = weightOnMark()
            }
            val listening = !confirmingOff
            val mark = weightMark
            val weightReportedOn = { weightEngagedNow() || weightOnFrameSince(mark) }
            var admission: LockReplyLog.Admission? = null
            try {
                val prepared = prepareCommand(
                    listening = listening,
                    requestLock = requestLock,
                    weightReportedOn = weightReportedOn,
                    ownershipUncertain = ownershipUncertain,
                    otherReplies = replies,
                    otherRepliesMark = repliesMark,
                    onRequestsStopped = { admission = replies.closeAdmission() },
                    prepare = { prepare(listening) }
                )
                val next = if (prepared != BeforeCommand.GO) {
                    prepared
                } else {
                    recordDispatchAndRecheck(
                        listening = listening,
                        recordDispatch = recordDispatch,
                        weightReportedOn = weightReportedOn,
                        ownershipUncertain = ownershipUncertain,
                        otherReplies = replies,
                        otherRepliesMark = repliesMark
                    )
                }
                if (next == BeforeCommand.GO) {
                    dispatch()
                    return UntilCommand.Dispatched
                }
                undo()
                if (next != BeforeCommand.CONFIRM_OFF_FIRST) return UntilCommand.Refused(next, confirmedOff = confirmingOff)
                confirmingOff = true
            } finally {
                admission?.reopen()
            }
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

    /** The daemon client's read timeout (`AppUpdateManager`): how long the last request can take. */
    private const val DAEMON_READ_TIMEOUT_MS = 10_000L

    /**
     * About how long after the second tap a still-silent daemon gets the restart: the grace, plus
     * up to two requests' timeouts with a hung daemon (one may still be out when the ownership
     * check ends, and the last one goes out after it; the check runs alongside them).
     */
    private const val CONFIRMED_RESTART_WITHIN_S = (UNANSWERED_GRACE_MS + 2 * DAEMON_READ_TIMEOUT_MS) / 1_000L

    const val RESTART_UNANSWERED_MESSAGE =
        "Swonal's motor software isn't answering, so it can't confirm the weight is off. To restart " +
            "anyway, open Quick Preferences and tap Restart, then tap again to confirm, within $WINDOW_S s. " +
            "The motor software tries to turn the weight off when it starts; if the weight still feels " +
            "on after the restart, or is on now, use the power switch on the back of the Tonal."

    const val RESTART_CONFIRMED_MESSAGE =
        "Restart confirmed. Tonal restarts within about $CONFIRMED_RESTART_WITHIN_S s if the motor software still isn't answering."

    const val RESTART_NOT_CONFIRMED_MESSAGE =
        "Restart cancelled: it wasn't tapped again within $WINDOW_S s."

    const val RECORD_NOT_SAVED_MESSAGE =
        "Swonal couldn't save its restart record to storage, so Tonal won't restart. Check free storage " +
            "and try again, or use the power switch on the back of the Tonal."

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
