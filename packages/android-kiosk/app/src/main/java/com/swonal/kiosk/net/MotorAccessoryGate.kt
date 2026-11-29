package com.swonal.kiosk.net

/**
 * Decides when an attachment change reaches the motor.
 *
 * The daemon only runs the bar-tilt cutout while its accessory is BAR, so an automatic change
 * (next routine step, a new lifter's default, ...) must not land while resistance is engaged.
 * [apply] holds such a change back until [canSendNow] is true again, and [flush] sends it then.
 * An explicit pick by the lifter ([sendNow]) goes out at once and replaces anything held back.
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
     * Whether a telemetry frame has reported [target] since it was last set. Until then the daemon
     * may not have it yet (in flight, or lost with a dropped link), so a restore after a restart
     * sends [target] rather than whatever the daemon reported before. Telemetry arrival order can't
     * say whether a report came before or after a set, but a report of the value itself can.
     */
    @Volatile
    var targetAcknowledged: Boolean = true
        private set

    /** Bumped by every [sendNow] and [apply], so a slow caller can tell whether anything changed since it began. */
    @Volatile
    var generation: Long = 0L
        private set

    /**
     * The lifter picked [accessory]: send it now; it replaces any change still waiting. If no link
     * accepted it (daemon link down), it is held instead and goes out on the next idle frame.
     */
    fun sendNow(accessory: String) {
        synchronized(lock) {
            setTarget(accessory)
            pending = if (send(accessory)) null else accessory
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
            if (!canSendNow()) {
                pending = accessory
                return
            }
            pending = if (send(accessory)) null else accessory
        }
    }

    /** A telemetry frame reported [accessory]: if that is [target], the daemon has it. */
    fun noteReported(accessory: String) {
        synchronized(lock) {
            if (target?.equals(accessory, ignoreCase = true) == true) targetAcknowledged = true
        }
    }

    /**
     * The first frame on a link to the daemon that just (re)connected reports [reported]; before the
     * link went away the daemon last reported [lastSeen]. If it now shows its boot default, it may
     * have restarted and lost its attachment, so send the newest intent again (held like [apply]):
     * this Kiosk's [target] if no frame has reported it yet (e.g. a tap while the link was down), else
     * what the daemon had, whoever picked it. Nothing is sent if that already matches, and a change
     * this Kiosk is holding wins (it goes out on the next idle frame). One step under the lock, so a
     * concurrent [sendNow] is never overwritten.
     */
    fun restoreAfterReconnect(reported: String, lastSeen: String?) {
        synchronized(lock) {
            if (pending != null) return
            if (!reported.equals(DAEMON_BOOT_ACCESSORY, ignoreCase = true)) return
            val mine = target
            val restoreTo = if (mine != null && !targetAcknowledged) mine else (lastSeen ?: mine)
            if (restoreTo == null || restoreTo.equals(reported, ignoreCase = true)) return
            apply(restoreTo)
        }
    }

    /**
     * Resistance is about to be engaged: send a held change first, then run [engage] (which sends
     * the enable) while still holding the lock, so no automatic change can slip in between and the
     * set starts on the held attachment rather than on what the motor had. Weight is off at this
     * point (the caller is turning it on), so the flush cannot switch attachments under load.
     * Returns false, without calling [engage], if a held change couldn't be delivered: engaging then
     * could let it land just after the load comes on. [engage] must not block or take other locks.
     */
    fun engageAfterFlush(engage: () -> Unit): Boolean {
        synchronized(lock) {
            val accessory = pending
            if (accessory != null) {
                if (!send(accessory)) return false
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
            pending = if (send(accessory)) null else accessory
        }
    }

    private fun setTarget(accessory: String) {
        target = accessory
        targetAcknowledged = false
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
         * Whether an automatic change may go out now: the Kiosk is unlocked, and a recent frame that
         * arrived after the last engage request says resistance is off, with at least
         * [ENGAGE_SETTLE_MS] since that request (telemetry can still say "off" until the daemon acts
         * on it). Fails closed: before the first frame, when frames stop, after an engage with no
         * newer frame, or when the clock steps back, "off" is unknown and the change waits for the
         * next idle frame.
         */
        fun allowsAutomaticSend(
            authRequired: Boolean,
            engaged: Boolean,
            nowMs: Long,
            lastFrameAtMs: Long,
            lastEngageRequestAtMs: Long = 0L
        ): Boolean =
            !authRequired && !engaged &&
                lastFrameAtMs > 0L && (nowMs - lastFrameAtMs) in 0L..TELEMETRY_FRESH_MS &&
                (lastEngageRequestAtMs <= 0L ||
                    (lastFrameAtMs > lastEngageRequestAtMs && (nowMs - lastEngageRequestAtMs) !in 0L..ENGAGE_SETTLE_MS))
    }
}
