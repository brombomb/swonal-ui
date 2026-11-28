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
    private val send: (String) -> Boolean,
    private val clock: () -> Long = ::monotonicNowMs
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
     * When [target] last changed or a held change was finally sent, so a restore can tell whether
     * it is newer than the daemon's report.
     */
    @Volatile
    private var targetSetAtMs: Long = 0L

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
            target = accessory
            targetSetAtMs = clock()
            generation++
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
            target = accessory
            targetSetAtMs = clock()
            generation++
            if (!canSendNow()) {
                pending = accessory
                return
            }
            pending = if (send(accessory)) null else accessory
        }
    }

    /**
     * The first frame on a link to the daemon that just (re)connected reports [reported]. Before the
     * link went away, the daemon last reported [lastSeen], at [lastSeenAtMs]. If it now shows its boot
     * default, it may have restarted and lost its attachment, so send the newest intent again (held
     * like [apply]): this Kiosk's [target] if it changed after that report (e.g. a tap while the link
     * was down, which couldn't be delivered), else what the daemon had, whoever picked it. Nothing is
     * sent if that already matches, and a change this Kiosk is holding wins (it goes out on the next
     * idle frame). One step under the lock, so a concurrent [sendNow] is never overwritten.
     */
    fun restoreAfterReconnect(reported: String, lastSeen: String?, lastSeenAtMs: Long) {
        synchronized(lock) {
            if (pending != null) return
            if (!reported.equals(DAEMON_BOOT_ACCESSORY, ignoreCase = true)) return
            val mine = target
            val restoreTo = if (mine != null && (lastSeen == null || targetSetAtMs > lastSeenAtMs)) mine else lastSeen
            if (restoreTo == null || restoreTo.equals(reported, ignoreCase = true)) return
            apply(restoreTo)
        }
    }

    /**
     * Resistance is about to be engaged: send a held change now, ahead of the engage on the same
     * ordered connection, so the set starts on it rather than on what the motor had. Weight is off
     * at this point (the caller is turning it on), so this cannot switch attachments under load.
     * Returns false if a change is still held because no link accepted it: the caller must not
     * engage then, or the change could reach the motor just after the load comes on.
     */
    fun flushBeforeEngage(): Boolean {
        synchronized(lock) {
            val accessory = pending ?: return true
            pending = if (send(accessory)) null else accessory
            if (pending == null) targetSetAtMs = clock()
            return pending == null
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
            // Sent now, not when it was held: newer than any daemon report that came before it.
            if (pending == null) targetSetAtMs = clock()
        }
    }

    companion object {
        /**
         * Milliseconds on a clock that never steps (unlike wall time), for ordering this Kiosk's
         * picks against the daemon's reports. Every timestamp passed to [restoreAfterReconnect]
         * must come from here.
         */
        fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

        /** How old the latest telemetry frame may be for its weight state to count. */
        const val TELEMETRY_FRESH_MS = 1_000L

        /** What tonal-daemon's motor bridge sets as `active_accessory` when it starts. */
        const val DAEMON_BOOT_ACCESSORY = "HANDLES"

        /**
         * Whether an automatic change may go out now: the Kiosk is unlocked, no engage was requested in
         * the last [ENGAGE_SETTLE_MS] (telemetry can still say "off" until the daemon acts on it), and a
         * recent frame says resistance is off. Fails closed: before the first frame (or when frames
         * stop, or the clock steps back) "off" is unknown, so the change waits for the next idle frame.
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
                (lastEngageRequestAtMs <= 0L || (nowMs - lastEngageRequestAtMs) !in 0L..ENGAGE_SETTLE_MS)

        /** How long after an engage request automatic changes wait for telemetry to catch up. */
        const val ENGAGE_SETTLE_MS = 750L
    }
}
