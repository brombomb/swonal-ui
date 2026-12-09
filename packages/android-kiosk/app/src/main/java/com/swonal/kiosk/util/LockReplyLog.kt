package com.swonal.kiosk.util

import com.swonal.kiosk.util.PowerActionLockPolicy.LockAnswer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/**
 * Records what a stream of maintenance-lock requests heard back, so a decision that needs silence
 * from the daemon can see replies to requests it didn't send itself (the lock keeper's). A reply
 * is any [LockAnswer] but [LockAnswer.NO_ANSWER]: any byte, an acknowledgement or an error.
 */
class LockReplyLog {
    private val lock = Any()
    private var replies = 0L

    /** The number of the latest reply that was an error (replies are numbered from 1), or 0. */
    private var lastErrorAt = 0L
    private val inFlight = MutableStateFlow(0)

    /** Runs one request, counting it as out until it finishes, and records its reply. */
    suspend fun record(request: suspend () -> LockAnswer): LockAnswer {
        synchronized(lock) { inFlight.value = inFlight.value + 1 }
        try {
            val answer = request()
            if (answer != LockAnswer.NO_ANSWER) {
                synchronized(lock) {
                    replies++
                    if (answer == LockAnswer.ERROR) lastErrorAt = replies
                }
            }
            return answer
        } finally {
            synchronized(lock) { inFlight.value = inFlight.value - 1 }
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
}
