package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Records what a stream of maintenance-lock requests heard back, so a decision that needs silence
 * from the daemon can see replies to requests it didn't send itself (the lock keeper's, or one
 * still on the wire after its caller stopped waiting). A reply is any [LockAnswer] but
 * [LockAnswer.NO_ANSWER]: any byte, an acknowledgement or an error.
 *
 * A decision can also close admission ([closeAdmission]): from then until it reopens, no new
 * request starts through [record] (callers wait), so nothing new can go out between the decision
 * and the command it allows.
 */
class LockReplyLog {
    private val lock = Any()
    private var replies = 0L

    /** The number of the latest reply that was an error (replies are numbered from 1), or 0. */
    private var lastErrorAt = 0L
    private val inFlight = MutableStateFlow(0)

    /** How many [Admission]s are holding admission closed. */
    private val closers = MutableStateFlow(0)

    /** Holds admission closed until [reopen] (once; later calls do nothing). */
    inner class Admission internal constructor() {
        private val open = AtomicBoolean(false)

        fun reopen() {
            if (open.compareAndSet(false, true)) synchronized(lock) { closers.value = closers.value - 1 }
        }
    }

    /**
     * Runs one request, counting it as out until it finishes, and records its reply. While
     * admission is closed, waits for it to reopen before starting.
     */
    suspend fun record(request: suspend () -> LockAnswer): LockAnswer {
        while (true) {
            closers.first { it == 0 }
            val admitted = synchronized(lock) {
                (closers.value == 0).also { if (it) inFlight.value = inFlight.value + 1 }
            }
            if (admitted) break
        }
        try {
            val answer = request()
            noteReply(answer)
            return answer
        } finally {
            synchronized(lock) { inFlight.value = inFlight.value - 1 }
        }
    }

    /**
     * Records a reply heard outside [record]: a byte or an answer to a request whose caller had
     * already stopped waiting. [LockAnswer.NO_ANSWER] records nothing.
     */
    fun noteReply(answer: LockAnswer) {
        if (answer == LockAnswer.NO_ANSWER) return
        synchronized(lock) {
            replies++
            if (answer == LockAnswer.ERROR) lastErrorAt = replies
        }
    }

    /** Where the log stands now, for [replySince]. */
    fun mark(): Long = synchronized(lock) { replies }

    /**
     * What came back since [mark]: [LockAnswer.ERROR] if any reply was an error (whatever came
     * after it), [LockAnswer.ACKNOWLEDGED] if replies came and none was, or null if none came.
     */
    fun replySince(mark: Long): LockAnswer? = synchronized(lock) {
        when {
            lastErrorAt > mark -> LockAnswer.ERROR
            replies > mark -> LockAnswer.ACKNOWLEDGED
            else -> null
        }
    }

    /** Returns once no request is out (at once if none is). */
    suspend fun awaitNoneOut() {
        inFlight.first { it == 0 }
    }

    /** Stops new requests starting through [record] until the returned [Admission] reopens. */
    fun closeAdmission(): Admission = synchronized(lock) {
        closers.value = closers.value + 1
        Admission()
    }

    /** Whether a request may start through [record] now. */
    val admissionOpen: Boolean get() = closers.value == 0
}
