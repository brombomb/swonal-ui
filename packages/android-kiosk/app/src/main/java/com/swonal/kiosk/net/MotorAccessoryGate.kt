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
 * The gate never re-sends an intent blindly: it can't tell a send that was lost from one another
 * client (e.g. the web app) replaced afterwards, and re-sending in the second case would silently
 * put the motor back on an attachment the lifter no longer holds. Instead, once this Kiosk's last
 * send has had [SEND_RESOLVE_MS] to show up in telemetry, [target] follows what the daemon reports
 * (see [noteReported]); the Kiosk shows that attachment, so a change that didn't take is visible.
 * Only a daemon restart on its boot default gets the attachment back ([restoreAfterReconnect]).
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
    /** Monotonic milliseconds. */
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val lock = Any()

    /** A change waiting for [canSendNow], or null. */
    @Volatile
    var pending: String? = null
        private set

    /**
     * The attachment the motor should end up on: this Kiosk's last change (sent or held back), or,
     * once that has settled, what the daemon reports.
     */
    @Volatile
    var target: String? = null
        private set

    /**
     * Bumped by every [sendNow] and [apply] (not by [restoreAfterReconnect] or [noteReported]), so a
     * slow caller can tell whether this Kiosk changed anything since it began.
     */
    @Volatile
    var generation: Long = 0L
        private set

    /** What this Kiosk last sent, and when (0 = never). */
    private var lastSent: String? = null
    private var lastSentAtMs: Long = 0L

    /** True from a send until telemetry shows it, or until [SEND_RESOLVE_MS] passes. */
    private var awaitingSend = false

    /**
     * Whether this Kiosk's last send may still be on its way: sent less than [SEND_RESOLVE_MS] ago
     * and not yet shown by telemetry. An engage waits for it (see [engageAfterFlush]).
     */
    val sendInFlight: Boolean
        get() = synchronized(lock) { inFlight(clockMs()) }

    private fun inFlight(now: Long): Boolean = awaitingSend && (now - lastSentAtMs) in 0L..SEND_RESOLVE_MS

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
        trySend(accessory, send)
    }

    /** Sends [accessory] with [via]; held instead if no link accepted it. */
    private fun trySend(accessory: String, via: (String) -> Boolean): Boolean {
        if (!via(accessory)) {
            pending = accessory
            return false
        }
        pending = null
        lastSent = accessory
        lastSentAtMs = clockMs()
        awaitingSend = true
        return true
    }

    /**
     * Every telemetry frame, from either link: the daemon reports [reported], and that same link last
     * reported [previous].
     * - Showing this Kiosk's last send settles it.
     * - While a send may be in flight, other values are ignored (they can be older frames, or the
     *   slower link lagging behind).
     * - After that, [target] follows the daemon: a value that differs was set by another client, or
     *   this Kiosk's send never arrived. Either way the motor is on it, and re-sending could undo
     *   another lifter's pick.
     * - A held change gives way to a change another client makes after it was held (a change in
     *   what this link reports, to something this Kiosk didn't just send): that later pick wins.
     * Doesn't bump [generation].
     */
    fun noteReported(reported: String, previous: String?) {
        synchronized(lock) {
            val now = clockMs()
            if (awaitingSend && reported.equals(lastSent, ignoreCase = true)) awaitingSend = false
            if (inFlight(now)) return
            awaitingSend = false
            val changedHere = previous != null && !previous.equals(reported, ignoreCase = true)
            val held = pending
            if (held != null) {
                val ownSend = reported.equals(lastSent, ignoreCase = true) &&
                    (now - lastSentAtMs) in 0L..SEND_RESOLVE_MS
                if (changedHere && !ownSend && !reported.equals(held, ignoreCase = true)) {
                    pending = null
                    target = reported
                }
                return
            }
            // Just after this Kiosk's own change, a transition on the slower link is that link
            // catching up, not another client.
            if ((now - lastSentAtMs) in 0L..SEND_RESOLVE_MS && lastSentAtMs > 0L) return
            if (target == null || !reported.equals(target, ignoreCase = true)) target = reported
        }
    }

    /**
     * The first frame on a link to the daemon that just (re)connected reports [reported]; before the
     * link went away the daemon last reported [lastSeen]. If it shows its HANDLES boot default, it
     * may have restarted and lost its attachment, so send this Kiosk's [target] again (held like
     * [apply]), or, with no target, what the daemon had. Any other report is just the daemon's
     * current attachment, which [noteReported] follows. Nothing is sent if that already matches,
     * and a change this Kiosk is holding wins (it goes out on the next idle frame). One step under
     * the lock, so a concurrent [sendNow] is never overwritten; it doesn't bump [generation].
     */
    fun restoreAfterReconnect(reported: String, lastSeen: String?) {
        synchronized(lock) {
            if (pending != null) return
            if (!reported.equals(DAEMON_BOOT_ACCESSORY, ignoreCase = true)) return
            val restoreTo = target ?: lastSeen ?: return
            if (restoreTo.equals(reported, ignoreCase = true)) return
            target = restoreTo
            deliverOrHold(restoreTo)
        }
    }

    /**
     * Resistance is about to be engaged: send a held change first, then run [engage] (which sends
     * the enable) while still holding the lock, so no automatic change can slip in between and the
     * set starts on the held attachment rather than on what the motor had. The caller must have
     * confirmed resistance is off (see [confirmsWeightOff]), so this cannot switch attachments
     * under load. [sendHeld] sends it (defaults to the gate's own [send]); pass one bound to the
     * link [engage] will use, so both go out on the same ordered connection.
     *
     * Returns false, without calling [engage], if a held change couldn't be delivered (it stays
     * held), or if this Kiosk's previous send may still be on its way ([sendInFlight]): it may have
     * gone out on the other link, and the enable could reach the daemon first. Telemetry normally
     * settles that within one frame. Neither callback may block or take other locks.
     */
    fun engageAfterFlush(sendHeld: (String) -> Boolean = send, engage: () -> Unit): Boolean {
        synchronized(lock) {
            if (inFlight(clockMs())) return false
            val accessory = pending
            if (accessory != null && !trySend(accessory, sendHeld)) return false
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
            trySend(accessory, send)
        }
    }

    private fun setTarget(accessory: String) {
        target = accessory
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
         * How long a send gets to show up in telemetry before the gate stops waiting for it and
         * follows what the daemon reports (frames come at 30 Hz, so this is many frames).
         */
        const val SEND_RESOLVE_MS = 1_500L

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
