package com.swonal.kiosk.net

/**
 * Decides when an attachment change reaches the motor.
 *
 * The daemon only runs the bar-tilt cutout while its accessory is BAR, so an automatic change
 * (next routine step, a new lifter's default, ...) must not land while resistance is engaged.
 * [apply] holds such a change back until [canSendNow] is true again, and [flush] sends it then.
 * An explicit pick by the lifter ([sendNow]) replaces anything held back and is held the same way:
 * an attachment never changes while resistance may be on.
 *
 * Every read-and-send of the held-back value runs under one lock, so a flush on the telemetry
 * thread can never send a stale value after a lifter's tap on the main thread.
 * [send] returns whether a link to the daemon accepted the message; one that reached nothing (link
 * down) stays held and goes out on the next idle frame, so a change made during an outage isn't
 * lost. [send] must not block or take other locks: it runs while the lock is held.
 */
class MotorAccessoryGate(
    private val canSendNow: () -> Boolean,
    private val send: (String) -> Boolean
) {
    private val lock = Any()

    /** A change waiting for [canSendNow], or null. */
    @Volatile
    var pending: String? = null
        private set

    /** The attachment this Kiosk last asked the motor to end up on: the last one sent or held back. */
    @Volatile
    var target: String? = null
        private set

    /**
     * Whether telemetry has shown the daemon on [target] since this Kiosk last set or sent it. While
     * false, a send of it may still be in flight (or lost with a dropped socket); once true, a later
     * change in what the daemon reports came from another client (see [noteReported]).
     */
    @Volatile
    var targetConfirmed: Boolean = false
        private set

    /**
     * Bumped by every [sendNow] and [apply] (not by [restoreAfterReconnect], which only re-sends an
     * earlier intent), so a slow caller can tell whether anything changed since it began.
     */
    @Volatile
    var generation: Long = 0L
        private set

    /**
     * The lifter picked [accessory]: it becomes the newest intent and replaces any change still
     * waiting. It goes out at once if [canSendNow] confirms resistance is off; otherwise (weight on,
     * no fresh telemetry, or no link accepted it) it is held and goes out on the next idle frame, or
     * just before the next engage.
     */
    fun sendNow(accessory: String) {
        synchronized(lock) {
            setTarget(accessory)
            deliverOrHold(accessory)
        }
    }

    /**
     * [apply] [accessory] unless a pick or another automatic change happened after [sinceGeneration]
     * (read from [generation] when the caller started). Lets slow work, like loading a new lifter's
     * data, apply its result without overriding a tap the lifter made meanwhile. Returns whether it applied.
     */
    fun applyIfUnchangedSince(accessory: String, sinceGeneration: Long): Boolean {
        synchronized(lock) {
            if (generation != sinceGeneration) return false
            apply(accessory)
            return true
        }
    }

    /** Send [accessory] now if allowed, otherwise hold it until [flush] can. */
    fun apply(accessory: String) {
        synchronized(lock) {
            setTarget(accessory)
            deliverOrHold(accessory)
        }
    }

    private fun deliverOrHold(accessory: String) {
        if (!canSendNow()) {
            pending = accessory
            return
        }
        targetConfirmed = false
        pending = if (send(accessory)) null else accessory
    }

    /**
     * Every telemetry frame, from either link: the daemon reports [reported], and that same link last
     * reported [previous]. Showing [target] confirms it. Once it is confirmed, a change in what this
     * link reports, with nothing held here, was made by another client (e.g. the web app picked BAR),
     * so it becomes the target: this Kiosk never re-sends an attachment someone else replaced. A
     * frame that merely lags behind (e.g. the server's copy of the daemon state) reports no change,
     * so it is ignored. Doesn't bump [generation].
     */
    fun noteReported(reported: String, previous: String?) {
        val t = target ?: return
        if (targetConfirmed && reported.equals(t, ignoreCase = true)) return
        synchronized(lock) {
            val own = target ?: return
            if (reported.equals(own, ignoreCase = true)) {
                if (pending == null) targetConfirmed = true
                return
            }
            if (!targetConfirmed || pending != null) return
            if (previous == null || previous.equals(reported, ignoreCase = true)) return
            target = reported
        }
    }

    /**
     * The first frame on a link to the daemon that just (re)connected reports [reported]; before the
     * link went away the daemon last reported [lastSeen]. A socket accepting a message only means it
     * was queued, so a change sent just before the link dropped may never have arrived, and a
     * daemon that restarted is back on its boot default. So if the daemon reports something other
     * than this Kiosk's [target], send the target again (held like [apply]) when it was never
     * confirmed or the daemon shows its HANDLES boot default. A confirmed target the daemon now
     * reports differently was changed by another client, so that becomes the target instead. If this Kiosk
     * never set one and the daemon shows its boot default, restore what the daemon had before.
     * Nothing is sent if the report already matches, and a change this Kiosk is holding wins (it
     * goes out on the next idle frame). One step under the lock, so a concurrent [sendNow] is never
     * overwritten; it doesn't bump [generation].
     */
    fun restoreAfterReconnect(reported: String, lastSeen: String?) {
        synchronized(lock) {
            if (pending != null) return
            val own = target
            if (own == null) {
                if (!reported.equals(DAEMON_BOOT_ACCESSORY, ignoreCase = true)) return
                val restoreTo = lastSeen ?: return
                if (restoreTo.equals(reported, ignoreCase = true)) return
                target = restoreTo
                deliverOrHold(restoreTo)
                return
            }
            if (own.equals(reported, ignoreCase = true)) {
                targetConfirmed = true
                return
            }
            if (!targetConfirmed || reported.equals(DAEMON_BOOT_ACCESSORY, ignoreCase = true)) {
                // Never confirmed (a send may have been lost with the old socket), or the daemon
                // restarted on its boot default: send this Kiosk's intent again.
                deliverOrHold(own)
            } else {
                // The daemon had it, and another client changed it while this link was down.
                target = reported
            }
        }
    }

    /**
     * Resistance is about to be engaged: send this Kiosk's [target] (a held change, or one sent but
     * not yet confirmed by telemetry) first, then run [engage] (which sends the enable) while still holding the lock, so no
     * automatic change can slip in between and the set starts on the intended attachment rather
     * than on what the motor had. The caller must have confirmed resistance is off (see
     * [confirmsWeightOff]), so this send cannot switch attachments under load.
     *
     * An unconfirmed target goes out again even when nothing is held: the earlier send may have gone
     * out on the other link (the server) and still be in flight, and only a copy on [engage]'s own
     * ordered connection is sure to reach the daemon before the enable (the daemon ignores a set to
     * the attachment it already has). A confirmed one isn't re-sent, so a pick made by another
     * client since then (see [noteReported]) is never overridden. [sendHeld] sends it (defaults to the gate's own [send]); pass one
     * bound to the link [engage] will use. Returns false, without calling [engage], if it couldn't be
     * sent: the change stays held. Neither may block or take other locks.
     */
    fun engageAfterFlush(sendHeld: (String) -> Boolean = send, engage: () -> Unit): Boolean {
        synchronized(lock) {
            val accessory = pending ?: target?.takeIf { !targetConfirmed }
            if (accessory != null) {
                if (!sendHeld(accessory)) {
                    pending = accessory
                    return false
                }
                targetConfirmed = false
                pending = null
            }
            engage()
            return true
        }
    }

    /** Send the held-back change, if there is one and it is allowed now. */
    fun flush() {
        // Runs on every idle telemetry frame (30 Hz), so skip the lock when nothing is waiting.
        if (pending == null) return
        synchronized(lock) {
            val accessory = pending ?: return
            if (!canSendNow()) return
            targetConfirmed = false
            pending = if (send(accessory)) null else accessory
        }
    }

    private fun setTarget(accessory: String) {
        target = accessory
        targetConfirmed = false
        generation++
    }

    companion object {
        /** How old the latest telemetry frame may be for its weight state to count. */
        const val TELEMETRY_FRESH_MS = 1_000L

        /** What tonal-daemon's motor bridge sets as `active_accessory` when it starts. */
        const val DAEMON_BOOT_ACCESSORY = "HANDLES"

        /** How long after an engage request automatic changes wait for telemetry to catch up. */
        const val ENGAGE_SETTLE_MS = 750L

        /**
         * Whether telemetry shows resistance is off: a recent frame that arrived after the last
         * engage request says so, with at least [ENGAGE_SETTLE_MS] since that request (telemetry can
         * still say "off" until the daemon acts on it). Fails closed: before the first frame, when
         * frames stop, after an engage with no newer frame, or when the clock steps back, "off" is
         * unknown.
         */
        fun confirmsWeightOff(
            engaged: Boolean,
            nowMs: Long,
            lastFrameAtMs: Long,
            lastEngageRequestAtMs: Long = 0L
        ): Boolean =
            !engaged &&
                lastFrameAtMs > 0L && (nowMs - lastFrameAtMs) in 0L..TELEMETRY_FRESH_MS &&
                (lastEngageRequestAtMs <= 0L ||
                    (lastFrameAtMs > lastEngageRequestAtMs && (nowMs - lastEngageRequestAtMs) !in 0L..ENGAGE_SETTLE_MS))

        /**
         * Whether a change may go out now: the Kiosk is unlocked and [confirmsWeightOff]. Otherwise
         * it waits for the next idle frame.
         */
        fun allowsAutomaticSend(
            authRequired: Boolean,
            engaged: Boolean,
            nowMs: Long,
            lastFrameAtMs: Long,
            lastEngageRequestAtMs: Long = 0L
        ): Boolean = !authRequired && confirmsWeightOff(engaged, nowMs, lastFrameAtMs, lastEngageRequestAtMs)
    }
}
