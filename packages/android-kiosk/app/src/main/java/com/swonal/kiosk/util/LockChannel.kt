package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The kiosk's one channel to the daemon's maintenance lock (`POST /api/motor/maintenance`).
 *
 * - **One request on the wire at a time**, first come first served. Each request is bounded by
 *   [send] itself (the daemon client's read timeout closes its connection), so a silent daemon
 *   holds the channel for one timeout at most, never indefinitely.
 * - **The newest state asked for wins.** A caller waiting its turn sends only if its state is
 *   still the newest one asked for; a superseded caller returns [LockAnswer.NO_ANSWER] without
 *   sending, and nobody re-sends a state on a later pass. So a release queued behind an
 *   acquisition is dropped once a newer acquisition is asked for, and can't unlock after it.
 * - **A Restart / Shut Down can own it** ([takeOwnership]): the request on the wire is cancelled
 *   (its connection closed, so no stale reply byte can arrive later), everyone else waits until
 *   [Owner.release], and only the owner's own requests go out meanwhile. The owner decides on
 *   fresh answers only.
 * - **Abandoned requests are recorded, not retired**: a request that timed out or was cancelled
 *   after it may have reached the daemon can still be applied there later, after newer ones
 *   (until the daemon's generation token, follow-up D1, can retire it). Several can be out there.
 *   [acquisitionAbandonedSince] and [abandonedAcquisitionUnreleased] report them.
 * - **Reconciliation**: after any request was abandoned, the next time the daemon answers a lock
 *   request, the newest state asked for is sent once more (to the daemon that answered). A stale
 *   acquisition or release that landed after a newer one is corrected then; one landing even later
 *   than that is the window D1 closes. A late acquisition only leaves the motor locked (weight
 *   off), the safe direction. While a Restart / Shut Down owns the channel no reconciliation is
 *   sent (its requests are its own decision's); it waits for the next answer after the release.
 *   The caller whose answer triggered it gets the worse of the two: a reconciliation that wasn't
 *   acknowledged leaves the lock state unknown, which is [LockAnswer.ERROR].
 *
 * [send] returns the answer and whether the request was abandoned (sent, then neither answered nor
 * refused). It must close its connection when cancelled; a request cancelled while out is recorded
 * as abandoned too (it may have reached the daemon).
 */
class LockChannel(private val send: suspend (url: String, locked: Boolean) -> Sent) {

    /** What one request did: its [answer], and whether it was [abandoned] (may still land). */
    data class Sent(val answer: LockAnswer, val abandoned: Boolean)

    private val wire = Mutex()
    private val state = Any()
    private var generation = 0L

    /** The state the newest request asked for (null before any). */
    private var newestLocked: Boolean? = null

    /** The generation of the newest acquisition that was abandoned, or 0. */
    private var lastAbandonedAcquisition = 0L

    /** The generation of the newest release the daemon acknowledged, or 0. */
    private var lastAcknowledgedRelease = 0L

    /** A request was abandoned since the last reconciliation. */
    private var reconcilePending = false

    private val owned = MutableStateFlow(false)

    /** Holds the channel for a Restart / Shut Down until [release]. */
    inner class Owner internal constructor() {
        private val released = AtomicBoolean(false)

        /** Sends [locked] at once (nobody else is on the wire). */
        suspend fun request(url: String, locked: Boolean): LockAnswer {
            check(!released.get()) { "released" }
            return sendNow(next(locked), url, locked, mayReconcile = false)
        }

        /** Lets everyone else back on the channel (once; later calls do nothing). */
        fun release() {
            if (released.compareAndSet(false, true)) {
                owned.value = false
                wire.unlock()
            }
        }
    }

    /** Asks for [locked] (see the class comment). */
    suspend fun request(
        url: String,
        locked: Boolean,
        sendOverride: (suspend (url: String, locked: Boolean) -> Sent)? = null
    ): LockAnswer {
        val mine = next(locked)
        while (true) {
            owned.first { !it }
            wire.lock()
            if (owned.value) {
                // A Restart / Shut Down took the channel while this caller waited its turn.
                wire.unlock()
                continue
            }
            try {
                // Superseded: a newer request asked for the other state. Never send a stale state.
                if (synchronized(state) { newestLocked != locked }) return LockAnswer.NO_ANSWER
                return sendNow(mine, url, locked, mayReconcile = true, sendOverride = sendOverride)
            } finally {
                wire.unlock()
            }
        }
    }

    /**
     * Takes the channel: others wait from now on, the request on the wire (if any) is cancelled
     * through [cancelOnTheWire], and this returns once it has finished.
     */
    suspend fun takeOwnership(cancelOnTheWire: () -> Unit): Owner {
        owned.value = true
        try {
            cancelOnTheWire()
            wire.lock()
        } catch (e: Throwable) {
            // Cancelled (or failed) before it owned the wire: never leave everyone else shut out.
            owned.value = false
            throw e
        }
        return Owner()
    }

    /** Whether a Restart / Shut Down owns the channel now. */
    val isOwned: Boolean get() = owned.value

    /** A generation mark, for [acquisitionAbandonedSince]. */
    fun mark(): Long = synchronized(state) { generation }

    /**
     * Whether an acquisition sent since [mark] was abandoned: it may still be applied at the daemon
     * later, even after a release the daemon acknowledged (the daemon doesn't order connections it
     * accepts together, and can't retire a stale acquisition until D1).
     */
    fun acquisitionAbandonedSince(mark: Long): Boolean = synchronized(state) { lastAbandonedAcquisition > mark }

    /**
     * Whether an abandoned acquisition is newer than the last release the daemon acknowledged: the
     * lock may still land (or have landed) after the kiosk let go of it.
     */
    fun abandonedAcquisitionUnreleased(): Boolean = synchronized(state) { lastAbandonedAcquisition > lastAcknowledgedRelease }

    /** Tests only: forgets everything (the app's channel is process-wide). */
    internal fun resetForTest() = synchronized(state) {
        newestLocked = null
        lastAbandonedAcquisition = 0L
        lastAcknowledgedRelease = 0L
        reconcilePending = false
    }

    private fun next(locked: Boolean): Long = synchronized(state) {
        newestLocked = locked
        ++generation
    }

    /**
     * Sends one request (holding the wire), then, if [mayReconcile] (not while owned), reconciles
     * once if it is due (see the class comment), returning the worse of the two answers.
     */
    private suspend fun sendNow(
        mine: Long,
        url: String,
        locked: Boolean,
        mayReconcile: Boolean,
        sendOverride: (suspend (url: String, locked: Boolean) -> Sent)? = null
    ): LockAnswer {
        val sent = sendRecordingCancellation(mine, url, locked, sendOverride)
        val reconcile = synchronized(state) {
            note(mine, locked, sent)
            if (mayReconcile && !sent.abandoned && sent.answer != LockAnswer.NO_ANSWER && reconcilePending) {
                reconcilePending = false
                newestLocked?.let { it to ++generation }
            } else {
                null
            }
        }
        if (reconcile != null) {
            val (newest, generationOfResend) = reconcile
            val again = sendRecordingCancellation(generationOfResend, url, newest)
            synchronized(state) { note(generationOfResend, newest, again) }
            // Not acknowledged (an error, bytes without a complete status, or silence): the
            // daemon's lock state is unknown now, whatever the first answer said.
            if (again.answer != LockAnswer.ACKNOWLEDGED) return LockAnswer.ERROR
        }
        return sent.answer
    }

    /**
     * [send], but a caller cancelled while its request is out (the update dialog's cancel, the keeper
     * being stopped) is recorded as abandoned before the cancellation goes on: the request may have
     * reached the daemon and still be applied there. A caller cancelled while it waited for the wire
     * never gets here, so it is never counted.
     */
    private suspend fun sendRecordingCancellation(
        of: Long,
        url: String,
        locked: Boolean,
        sendOverride: (suspend (url: String, locked: Boolean) -> Sent)? = null
    ): Sent =
        try {
            (sendOverride ?: send)(url, locked)
        } catch (e: kotlinx.coroutines.CancellationException) {
            synchronized(state) { note(of, locked, Sent(LockAnswer.NO_ANSWER, abandoned = true)) }
            throw e
        }

    /** Records what request [of] (asking for [locked]) did. Holds [state]. */
    private fun note(of: Long, locked: Boolean, sent: Sent) {
        if (sent.abandoned) {
            reconcilePending = true
            if (locked) lastAbandonedAcquisition = maxOf(lastAbandonedAcquisition, of)
        } else if (!locked && sent.answer == LockAnswer.ACKNOWLEDGED) {
            lastAcknowledgedRelease = maxOf(lastAcknowledgedRelease, of)
        }
    }
}
