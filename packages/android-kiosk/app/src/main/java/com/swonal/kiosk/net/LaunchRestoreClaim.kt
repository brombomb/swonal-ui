package com.swonal.kiosk.net

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Who goes first between the launch restore (reopen the lifter's last Free Lift exercise with its remembered
 * settings) and anything the lifter does at the same moment. The restore runs on a background coroutine while
 * an exercise pick, step change, workout start or another client's exercise runs elsewhere, so it claims its
 * turn against the change request it looked at:
 * - [observed] is the repository's exerciseChangeSeq, read before the restore looks at anything. Every change
 *   of what is on screen claims the next value, so one made since makes the claim fail;
 * - takeovers that move no change request (a lifter switch, a Work-In rotation, an engage) set the one-shot
 *   [restored] flag instead;
 * - the restore takes the flag first, then the change request right after [observed] (compare-and-set), and
 *   goes through applyExerciseChange with it, which checks it is still the latest as it applies.
 *
 * So whatever set the flag first wins (the restore then claims nothing and never moves the counter, so it
 * can't make anyone else's claim fail), a change made since [observed] wins (the restore gives up for good:
 * that was the lifter taking over), and a change made after the claim makes the restore's request stale.
 * Two restores at once: only the one that took the flag runs.
 *
 * A claimed attempt can still fail to apply for a reason that passes: the weight came on or an engage is
 * unresolved, no link carried the send, or the motor refused it. It then [release]s its claim so a later
 * weight-off frame or reconnect tries again ([retryable]), but only while nothing else happened since: no
 * takeover (a separate flag that is never cleared) and no newer change request. Its own request becomes
 * the new base the next attempt compares against.
 *
 * Pure (besides the counters it claims) so it can be unit-tested without Android.
 */
object LaunchRestoreClaim {
    /** @return the claimed change request to restore under, or null when someone else went first. */
    fun claim(observed: Long, exerciseChangeSeq: AtomicLong, restored: AtomicBoolean): Long? {
        if (!restored.compareAndSet(false, true)) return null
        val next = observed + 1
        return if (exerciseChangeSeq.compareAndSet(observed, next)) next else null
    }

    /**
     * Whether a claimed attempt that didn't apply may try again: it had something to restore
     * ([nothingToSend] false) and its send didn't go out ([sent] null when it never ran: the weight
     * was on or an engage unresolved; or NO_LINK / REFUSED). One that went out but no longer applied
     * lost to a change of the screen, which is the lifter's.
     */
    fun retryable(nothingToSend: Boolean, sent: MotorSend?): Boolean = !nothingToSend && sent != MotorSend.SENT

    /**
     * Gives back the claim of [request] so the restore runs again: only while [request] is still the
     * latest change request and no takeover was flagged ([takenOver], set before [restored] by every
     * takeover). [baseSeq] becomes [request], the value the next attempt's observed must still match.
     * @return whether the restore is pending again.
     */
    fun release(
        request: Long,
        exerciseChangeSeq: AtomicLong,
        baseSeq: AtomicLong,
        restored: AtomicBoolean,
        takenOver: AtomicBoolean
    ): Boolean {
        if (takenOver.get() || exerciseChangeSeq.get() != request) return false
        baseSeq.set(request)
        if (!restored.compareAndSet(true, false)) return false
        // A takeover or a change that landed meanwhile still wins: the restore stays done
        if (takenOver.get() || exerciseChangeSeq.get() != request) {
            restored.set(true)
            return false
        }
        return true
    }
}
