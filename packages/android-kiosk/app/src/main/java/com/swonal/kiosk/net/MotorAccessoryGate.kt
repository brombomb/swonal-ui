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
 * [send] must not block or take other locks: it runs while the lock is held.
 */
class MotorAccessoryGate(
    private val canSendNow: () -> Boolean,
    private val send: (String) -> Unit
) {
    private val lock = Any()

    /** A change waiting for [canSendNow], or null. */
    @Volatile
    var pending: String? = null
        private set

    /**
     * The attachment the motor should end up on: the last one sent or held back. Lets a
     * reconnect restore it, since the daemon starts on HANDLES whatever it was told before.
     */
    @Volatile
    var target: String? = null
        private set

    /** The lifter picked [accessory]: send it now and drop any change still waiting. */
    fun sendNow(accessory: String) {
        synchronized(lock) {
            pending = null
            target = accessory
            send(accessory)
        }
    }

    /** Send [accessory] now if allowed, otherwise hold it until [flush] can. */
    fun apply(accessory: String) {
        synchronized(lock) {
            target = accessory
            if (!canSendNow()) {
                pending = accessory
                return
            }
            pending = null
            send(accessory)
        }
    }

    /**
     * The first frame after a link to the daemon came back reports [reported]; before the link went
     * away the daemon reported [lastSeen]. If it now shows its boot default but had something else,
     * it restarted and lost it, so send [lastSeen] again (held like [apply]). That restores what the
     * daemon had, whoever picked it. Anything else is left alone, and a change this Kiosk is already
     * holding wins (it goes out on the next idle frame). One step under the lock, so a concurrent
     * [sendNow] is never overwritten.
     */
    fun restoreAfterReconnect(reported: String, lastSeen: String?) {
        synchronized(lock) {
            if (lastSeen == null || pending != null) return
            if (!reported.equals(DAEMON_BOOT_ACCESSORY, ignoreCase = true)) return
            if (lastSeen.equals(reported, ignoreCase = true)) return
            apply(lastSeen)
        }
    }

    /**
     * Resistance is about to be engaged: send a held change now, ahead of the engage on the same
     * ordered connection, so the set starts on it rather than on what the motor had. Weight is off
     * at this point (the caller is turning it on), so this cannot switch attachments under load.
     */
    fun flushBeforeEngage() {
        synchronized(lock) {
            val accessory = pending ?: return
            pending = null
            send(accessory)
        }
    }

    /** Send the held-back change, if there is one and it is allowed now. */
    fun flush() {
        // Runs on every idle telemetry frame (30 Hz), so skip the lock when nothing is waiting.
        if (pending == null) return
        synchronized(lock) {
            val accessory = pending ?: return
            if (!canSendNow()) return
            pending = null
            send(accessory)
        }
    }

    companion object {
        /** How old the latest telemetry frame may be for its weight state to count. */
        const val TELEMETRY_FRESH_MS = 1_000L

        /** What tonal-daemon's motor bridge sets as `active_accessory` when it starts. */
        const val DAEMON_BOOT_ACCESSORY = "HANDLES"

        /**
         * Whether an automatic change may go out now: the Kiosk is unlocked and a recent frame says
         * resistance is off. Fails closed: before the first frame (or when frames stop, or the clock
         * steps back) "off" is unknown, so the change waits for the next idle frame's flush.
         */
        fun allowsAutomaticSend(authRequired: Boolean, engaged: Boolean, nowMs: Long, lastFrameAtMs: Long): Boolean =
            !authRequired && !engaged && lastFrameAtMs > 0L && (nowMs - lastFrameAtMs) in 0L..TELEMETRY_FRESH_MS
    }
}
