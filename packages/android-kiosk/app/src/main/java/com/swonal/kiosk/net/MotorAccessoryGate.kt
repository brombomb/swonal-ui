package com.swonal.kiosk.net

/**
 * Decides when an attachment change reaches the motor.
 *
 * The daemon only runs the bar-tilt cutout while its accessory is BAR, so an automatic change
 * (next routine step, a new lifter's default, ...) must not land while resistance is engaged.
 * [apply] holds such a change back until [canSendNow] is true again, and [flush] sends it then.
 * An explicit pick by the lifter ([sendNow]) replaces anything held back and is held the same way:
 * an attachment never changes while resistance may be on. A step, exercise or workout change sends
 * its own attachment ([sendWithChange]) once its caller has seen the weight read off, and doesn't
 * show the step unless it went out; it replaces anything held back too.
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
 * [send] returns the connection that accepted the message (any object that identifies one socket
 * to the daemon, e.g. the WebSocket), or null if none did (link down): then the change stays held
 * and goes out on the next idle frame, so a change made during an outage isn't lost. [send] must not
 * block or take other locks: it runs while the lock is held.
 *
 * Ordering: a socket accepting a message only means it was queued. Until telemetry shows a change
 * this Kiosk sent, everything this Kiosk sends next (another change, or the enable) goes out on that
 * same connection ([route]), so it reaches the daemon after the change, never before. If that
 * connection closes first, the change may still arrive later (e.g. the server already forwarded it on
 * its own connection to the daemon), so it is [stranded]: engaging is refused until telemetry shows
 * it arrived or the lifter picks an attachment again ([sendNow]). Nothing is re-sent on its behalf.
 *
 * Automatic changes ([apply], [sendWithChange], [restoreAfterReconnect], and [flush] of one of
 * those) go out with [sendAutomatic], which the daemon refuses while the weight is engaged or its
 * motor board link is down (`require_disengaged`), so a change this Kiosk makes by itself never
 * lands on the lift in hand; [noteRefused] settles one it refused. A lifter's pick ([sendNow]) and
 * the change an engage carries ([engageAfterFlush]) go out with [send], which the daemon applies
 * (turning the weight off first if it is on). A Companion's pick flagged require_disengaged
 * ([sendNowIfAllowed]) goes out with [sendAutomatic] too, and only at once. If the daemon refuses
 * it, the caller may owe it again ([apply] with `companion`): then it is held, but marked
 * ([heldForCompanion]) so no engage carries it unflagged; only [flush] sends it, flagged.
 */
class MotorAccessoryGate(
    private val canSendNow: () -> Boolean,
    /** Sends a change; must use [route] when one is given. Returns the connection used, or null. */
    private val send: (accessory: String, route: Any?) -> Any?,
    /** Whether [route] (a connection [send] returned) is still open. */
    private val isRouteOpen: (route: Any) -> Boolean,
    /** Monotonic milliseconds. */
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Sends an automatic change, like [send] but with `require_disengaged`. */
    private val sendAutomatic: (accessory: String, route: Any?) -> Any? = send,
    /** Whether an automatic change may go out now (at most when [canSendNow] would allow it). */
    private val canSendAutomaticNow: () -> Boolean = canSendNow
) {
    private val lock = Any()

    /** A change waiting for [canSendNow] (or [canSendAutomaticNow]), or null. */
    @Volatile
    var pending: String? = null
        private set

    /** Whether [pending] is an automatic change ([sendAutomatic]) rather than a lifter's pick. */
    private var pendingAutomatic = false

    /**
     * Whether [pending] is a Companion's attachment the daemon refused and the Kiosk owes again
     * ([apply] with `companion`): it goes out only flagged, so an engage must not carry it ([heldForCompanion]).
     * An automatic re-hold of the same attachment (an [apply] without `companion`) keeps it.
     */
    private var pendingCompanion = false

    /**
     * [pending] if it is a Companion's attachment owed again ([pendingCompanion]), else null. An engage
     * ([engageAfterFlush]) would send it without `require_disengaged`: the caller refuses the engage instead,
     * and [flush] sends it flagged on a weight-off frame. Read it inside [engageAfterFlush]'s handoff.
     */
    val heldForCompanion: String?
        get() = synchronized(lock) { pending?.takeIf { pendingCompanion } }

    /**
     * The attachment the motor should end up on: this Kiosk's last change (sent or held back), or,
     * once that has settled, what the daemon reports.
     */
    @Volatile
    var target: String? = null
        private set

    /**
     * Bumped by every explicit pick ([sendNow]) only, so a slow caller (a lifter switch, a default
     * saved in settings) can tell whether the lifter picked an attachment since it began. Automatic
     * changes don't bump it: each slow caller resolves its attachment from the current state when
     * it commits, so a routine step advanced meanwhile is already taken into account.
     */
    @Volatile
    var generation: Long = 0L
        private set

    /**
     * What this Kiosk last sent, and when (0 = never), and whether telemetry has shown it since.
     * After a refusal of it behind other changes of this Kiosk's ([Refusal.afterOther]), the last
     * of those instead: the change the daemon took last.
     */
    private var lastSent: String? = null
    private var lastSentAtMs: Long = 0L
    private var shown = false

    /**
     * Whether [lastSent] went out with [sendAutomatic] and its refusal hasn't been noted yet
     * ([noteRefused]), and the connection it went out on.
     */
    private var lastSentAutomatic = false
    private var lastSentVia: Any? = null

    /** Whether [lastSent] was a Companion's ([sendNowIfAllowed], or a held one of [pendingCompanion]): see [Refusal.companion]. */
    private var lastSentCompanion = false

    /** What the daemon last reported, on either link. */
    private var lastReported: String? = null

    /** The connection a change not yet shown by telemetry went out on, or null. */
    private var openRoute: Any? = null

    /**
     * A change whose connection closed before telemetry showed it arriving, or null. It may still
     * reach the daemon, so no engage goes out until it shows up or the lifter picks again.
     */
    @Volatile
    var stranded: String? = null
        private set

    /** Whether telemetry showing [stranded] settles it (see [showingProvesArrival]). */
    private var strandedAlone = false

    /** The connection [stranded] was cut off on (see [noteRefused]). */
    private var strandedRoute: Any? = null

    /** The changes sent on [openRoute] since it was last free, and what the daemon reported then. */
    private val routeValues = mutableListOf<String>()
    private var routeBaseline: String? = null

    /**
     * Whether telemetry showing [lastSent] proves it arrived: only when the daemon wasn't on it when
     * [openRoute] was taken and no earlier change on that route had the same value. Otherwise the
     * frame could predate it, or come from that earlier change with others still queued behind it
     * (A, B, A), so the route stays until it closes or a later such change is shown.
     */
    private var showingProvesArrival = false

    /**
     * The connection this Kiosk's next message to the daemon must use, or null for any: the one a
     * change telemetry hasn't shown arriving went out on, while it is still open.
     */
    val route: Any?
        get() = synchronized(lock) { currentRoute() }

    private fun currentRoute(): Any? {
        val r = openRoute ?: return null
        if (!isRouteOpen(r)) {
            // One change the daemon now reports anyway: a late copy of it changes nothing. Anything
            // else could still land and change the attachment, so it is stranded.
            val harmless = routeValues.size == 1 && lastReported?.equals(lastSent, ignoreCase = true) == true
            if (!harmless) {
                if (stranded == null) {
                    stranded = lastSent
                    strandedAlone = showingProvesArrival
                    strandedRoute = r
                } else {
                    // A second cut-off change while an earlier one is still unresolved: keep the
                    // earlier one, and since either could land last, only a new pick settles them.
                    strandedAlone = false
                }
            }
            freeRoute()
            return null
        }
        return r
    }

    /** Within [SEND_RESOLVE_MS] of a send telemetry hasn't shown yet: other reports are ignored. */
    private fun settling(now: Long): Boolean =
        lastSentAtMs > 0L && !shown && (now - lastSentAtMs) in 0L..SEND_RESOLVE_MS

    /**
     * The lifter picked [accessory]: it becomes the newest intent and replaces any change still
     * waiting. It goes out at once if [canSendNow] confirms resistance is off; otherwise (weight on,
     * no fresh telemetry, or no link accepted it) it is held and goes out on the next idle frame, or
     * just before the next engage. Returns whether it went out now.
     */
    fun sendNow(accessory: String): Boolean {
        synchronized(lock) {
            target = accessory
            generation++
            // Notice a closed route first, so the pick below settles a change stranded by it
            // whether or not anything noticed the closure before.
            currentRoute()
            // A new pick settles a stranded change: the lifter has chosen again with the attachment
            // in hand. (Proving the old command can't still land needs a daemon acknowledgment.)
            clearStranded()
            return deliverOrHold(accessory, automatic = false)
        }
    }

    /**
     * Another client's pick that must never change anything under load (a Companion set_accessory
     * with `require_disengaged`): like [sendNow] (the newest intent, replacing any change still
     * held), but only if it can go out right now, and with [sendAutomatic], so the daemon refuses
     * it too if the weight came on before it runs ([noteRefused]). Never held: a held pick would
     * later go out with [send] ([flush], or an engage's [engageAfterFlush]), which the daemon
     * applies under load by turning the weight off. Returns whether it went out; if not
     * ([canSendAutomaticNow] doesn't allow it, or no link took it), nothing of this pick is
     * recorded: [target], [generation] and [pending] stay as they were (noticing a closed route can
     * still strand its last change, as any send does: [currentRoute]).
     */
    fun sendNowIfAllowed(accessory: String): Boolean {
        synchronized(lock) {
            if (!canSendAutomaticNow()) return false
            val used = sendAutomatic(accessory, currentRoute()) ?: return false
            target = accessory
            generation++
            // A new pick settles a stranded change, as in sendNow.
            clearStranded()
            noteSent(accessory, used, automatic = true, companion = true)
            return true
        }
    }

    /**
     * A step, exercise or workout change sends its own [accessory] before it shows the step that
     * needs it (or sends the attachment it owes the step shown, after a reconnect). The caller has
     * checked the Kiosk is unlocked and the weight reads off, and doesn't show the step if this
     * doesn't go out, so it doesn't wait for [canSendNow]: it goes out now, on [route] if there is
     * one, as the newest intent. It replaces any change still held and becomes [target]. Returns
     * the connection that accepted it, or null: then nothing changes here (the step isn't shown,
     * or the caller holds what it owes). Doesn't bump [generation]: it is no pick. Goes out with
     * [sendAutomatic]: the daemon refuses it if the weight came on before it runs ([noteRefused]).
     */
    fun sendWithChange(accessory: String): Any? {
        synchronized(lock) {
            val used = sendAutomatic(accessory, currentRoute()) ?: return null
            setTarget(accessory)
            noteSent(accessory, used, automatic = true)
            return used
        }
    }

    /**
     * Whether [accessory] is already on its way: it is this Kiosk's last send, nothing is held, and
     * telemetry hasn't shown that send arriving on its still-open connection ([route]). Sending it
     * again would change nothing once it lands, but would keep that connection pinned.
     */
    fun isInFlight(accessory: String): Boolean {
        synchronized(lock) {
            return pending == null && currentRoute() != null && accessory.equals(lastSent, ignoreCase = true)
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

    /**
     * Send [accessory] (an automatic change) now if allowed, otherwise hold it until [flush] can.
     * [companion]: a Companion's attachment the daemon refused, owed again ([heldForCompanion]).
     */
    fun apply(accessory: String, companion: Boolean = false) {
        synchronized(lock) {
            setTarget(accessory)
            deliverOrHold(accessory, automatic = true, companion = companion)
        }
    }

    /**
     * Sends [accessory] now if allowed and a link takes it (true), otherwise holds it (false).
     * [automatic]: a change this Kiosk makes by itself ([sendAutomatic]), not a lifter's pick.
     */
    private fun deliverOrHold(accessory: String, automatic: Boolean, companion: Boolean = false): Boolean {
        if (!mayDeliver(automatic)) {
            hold(accessory, automatic, companion)
            return false
        }
        val used = sender(automatic)(accessory, currentRoute())
        if (used == null) {
            hold(accessory, automatic, companion)
            return false
        }
        noteSent(accessory, used, automatic, companion)
        return true
    }

    private fun hold(accessory: String, automatic: Boolean, companion: Boolean = false) {
        // An automatic re-hold of the Companion's held attachment (a reconnect's resend, a declaration) is still
        // the Companion's; a lifter's pick or another attachment clears the marker.
        val keepCompanion = automatic && pendingCompanion && accessory.equals(pending, ignoreCase = true)
        pending = accessory
        pendingAutomatic = automatic
        pendingCompanion = (companion && automatic) || keepCompanion
    }

    private fun mayDeliver(automatic: Boolean): Boolean = if (automatic) canSendAutomaticNow() else canSendNow()

    private fun sender(automatic: Boolean): (String, Any?) -> Any? = if (automatic) sendAutomatic else send

    private fun noteSent(accessory: String, via: Any, automatic: Boolean, companion: Boolean = false) {
        // A send of the Companion's held attachment (another path's, flagged) is still the Companion's.
        lastSentCompanion = automatic && (companion || (pendingCompanion && accessory.equals(pending, ignoreCase = true)))
        pending = null
        pendingCompanion = false
        lastSent = accessory
        lastSentAtMs = clockMs()
        lastSentAutomatic = automatic
        lastSentVia = via
        shown = false
        if (openRoute == null || via !== openRoute) {
            // Nothing queued ahead of it, and the daemon already has this attachment: it changes
            // nothing whenever it lands, so it needn't hold the connection (e.g. the first sync, or
            // a tap on the attachment already shown).
            if (lastReported?.equals(accessory, ignoreCase = true) == true) {
                freeRoute()
                showingProvesArrival = false
                return
            }
            freeRoute()
            openRoute = via
            routeBaseline = lastReported
        }
        showingProvesArrival = routeValues.none { it.equals(accessory, ignoreCase = true) } &&
            routeBaseline?.equals(accessory, ignoreCase = true) != true
        routeValues += accessory
    }

    private fun freeRoute() {
        openRoute = null
        routeValues.clear()
        routeBaseline = null
    }

    /**
     * Every telemetry frame, from either link: the daemon reports [reported], and that same link last
     * reported [previous] (null on a connection's first frame).
     * - Showing this Kiosk's last send settles it, and frees the [route] when that proves it
     *   arrived.
     * - Within [SEND_RESOLVE_MS] of a send not shown yet, other values are ignored (they can be
     *   older frames, or the slower link lagging behind).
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
            lastReported = reported
            // A lone stranded change now in telemetry: it arrived, or a late copy would change nothing.
            if (strandedAlone && reported.equals(stranded, ignoreCase = true)) clearStranded()
            if (lastSentAtMs > 0L && reported.equals(lastSent, ignoreCase = true)) {
                shown = true
                // Frees this route only: a stranded change from an earlier connection is settled
                // by its own arrival (above) or a new pick, not by a different change showing up.
                if (showingProvesArrival) freeRoute()
            }
            if (settling(now)) return
            val held = pending
            if (held != null) {
                val changedHere = previous != null && !previous.equals(reported, ignoreCase = true)
                val ownSend = reported.equals(lastSent, ignoreCase = true) &&
                    (now - lastSentAtMs) in 0L..SEND_RESOLVE_MS
                if (changedHere && !ownSend && !reported.equals(held, ignoreCase = true)) {
                    pending = null
                    pendingCompanion = false
                    target = reported
                }
                return
            }
            // Just after this Kiosk's own change, a transition on the slower link is that link
            // catching up, not another client.
            if (lastSentAtMs > 0L && (now - lastSentAtMs) in 0L..SEND_RESOLVE_MS) return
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
            deliverOrHold(restoreTo, automatic = true)
        }
    }

    /** What an engage's [handoff] did: the connection it used, and which of its two sends it made. */
    data class Handoff(val via: Any?, val attachmentSent: Boolean, val enableSent: Boolean) {
        companion object {
            val NOT_SENT = Handoff(null, attachmentSent = false, enableSent = false)
        }
    }

    /**
     * Resistance is about to be engaged. [handoff] gets the held change (or null) and the [route]
     * that must carry it (or null for any), and sends both the change and the enable on ONE
     * connection, the change first and the enable only if the change was accepted. That runs while
     * the gate's lock is held, so no automatic change can slip in between, and the set starts on the
     * held attachment rather than on what the motor had. The caller must have confirmed resistance
     * is off (see [confirmsWeightOff]), so the change cannot switch attachments under load.
     *
     * Using the route keeps the enable behind any change of this Kiosk's still on its way, whatever
     * time has passed. If the change went out but the enable didn't, the change counts as sent (and
     * its connection becomes the route); if it didn't go out, it stays held. Refused without calling
     * [handoff] while a change is [stranded]. Returns whether the enable went out. [handoff] must
     * not block or take other locks. It sends the held change as a lifter's pick would ([send]),
     * not [sendAutomatic]: the daemon then has it before the enable behind it, whatever happened
     * meanwhile, and a refusal could only let that enable start the set on the old attachment.
     */
    fun engageAfterFlush(handoff: (held: String?, route: Any?) -> Handoff): Boolean {
        synchronized(lock) {
            val route = currentRoute()
            if (stranded != null) return false
            val held = pending
            val result = handoff(held, route)
            if (held != null) {
                val via = result.via
                if (!result.attachmentSent || via == null) return false
                noteSent(held, via, automatic = false)
            }
            return result.enableSent
        }
    }

    /** Send the held-back change, if there is one and it is allowed now. */
    fun flush() {
        // Runs on every idle telemetry frame (30 Hz), so skip the lock when nothing is waiting.
        if (pending == null) return
        synchronized(lock) {
            val accessory = pending ?: return
            val automatic = pendingAutomatic
            if (!mayDeliver(automatic)) return
            val used = sender(automatic)(accessory, currentRoute())
            if (used != null) noteSent(accessory, used, automatic, pendingCompanion)
        }
    }

    /**
     * A refusal [noteRefused] matched: the [accessory] this Kiosk's last change asked for, and
     * whether a change of this Kiosk's to another attachment went out ahead of it on the same
     * connection without telemetry showing it arrive ([afterOther]). The daemon applied that one
     * before it refused this one, so its last report may predate it: the motor may no longer have
     * the attachment that report shows.
     */
    data class Refusal(val accessory: String, val afterOther: Boolean, val companion: Boolean = false)

    /**
     * The daemon refused a set_accessory this Kiosk sent with `require_disengaged` on [via]: the
     * weight was engaged, or its motor board link was down, when it ran, so the motor kept its
     * attachment. The reply names no attachment and no request, so it counts only for this Kiosk's
     * last change, and only if that went out with [sendAutomatic], on [via], within
     * [REFUSAL_MATCH_MS] of the reply: after a later change (a pick, an engage's, an automatic one
     * on another connection) the reply is moot, since the later change's own outcome (or telemetry)
     * settles what the motor has, and a reply to another client's command on a shared connection
     * isn't this Kiosk's. Each send counts once. Returns the refusal, or null.
     *
     * The daemon answers a connection's commands in order, so all this Kiosk sent on [via] up to that
     * change has been processed and can no longer land: the [route] is free, a change [stranded] on
     * it is settled, and nothing of this Kiosk's is on its way. Telemetry may still have to show the
     * last of the changes ahead of it arriving, though ([Refusal.afterOther]): that one is then
     * waited for as for a send ([settling], [noteReported]), so its arrival isn't taken for another
     * client's change, which a change held for the step shown would give way to. [target] and
     * [pending] stay as they are: the caller decides what is owed for what it shows, and applies it.
     */
    fun noteRefused(via: Any): Refusal? {
        synchronized(lock) {
            val refused = lastSent ?: return null
            if (!lastSentAutomatic || lastSentVia !== via) return null
            if (lastSentAtMs <= 0L || (clockMs() - lastSentAtMs) !in 0L..REFUSAL_MATCH_MS) return null
            lastSentAutomatic = false
            val companion = lastSentCompanion
            // This Kiosk's changes ahead of it on that connection that telemetry hasn't shown yet.
            val ahead = if (openRoute === via) routeValues.dropLast(1) else emptyList()
            val afterOther = ahead.any { !it.equals(refused, ignoreCase = true) }
            if (afterOther) {
                // The last of them is the one the daemon took last.
                lastSent = ahead.last()
                shown = false
                showingProvesArrival = false
            } else {
                lastSentAtMs = 0L // nothing in flight any more: not "settling" either
            }
            if (openRoute === via) freeRoute()
            if (strandedRoute === via) clearStranded()
            return Refusal(refused, afterOther, companion)
        }
    }

    private fun clearStranded() {
        stranded = null
        strandedRoute = null
    }

    private fun setTarget(accessory: String) {
        target = accessory
    }

    companion object {
        /** How old the latest telemetry frame may be for its weight state to count. */
        const val TELEMETRY_FRESH_MS = 1_000L

        /** What tonal-daemon's motor bridge sets as `active_accessory` when it starts. */
        const val DAEMON_BOOT_ACCESSORY = "HANDLES"

        /** How long after an engage request automatic changes wait for telemetry to catch up. */
        const val ENGAGE_SETTLE_MS = 750L

        /**
         * How long a send gets to show up in telemetry before [MotorAccessoryGate.target] stops
         * waiting for it and follows what the daemon reports (frames come at 30 Hz, so this is many
         * frames). Ordering doesn't depend on it: see [MotorAccessoryGate.route].
         */
        const val SEND_RESOLVE_MS = 1_500L

        /**
         * How long after an automatic change went out a refusal can still be its own
         * ([noteRefused]). The daemon checks before the command queues and again under its command
         * lock, so a refusal normally comes back within milliseconds; this covers one that waited
         * behind a slow command (an engage, a board reconnect) without matching a stale send.
         */
        const val REFUSAL_MATCH_MS = 10_000L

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
                !enableUnresolved(nowMs, lastFrameAtMs, lastEngageRequestAtMs)

        /**
         * Whether the last engage request (made at [lastEngageRequestAtMs], 0 for none) may still
         * turn the weight on without telemetry having shown it yet: no frame has arrived since it
         * ([lastFrameAtMs], 0 for none), or it was made no more than [ENGAGE_SETTLE_MS] ago. The
         * engage-request part of [confirmsWeightOff], unchanged; only telemetry resolves it (a
         * `disable_weight` sent since proves nothing about what the motor does, as it may travel on
         * another socket than the enable). A request stamped after [nowMs] was sampled (a negative
         * age: the caller read the clock before the stamps) counts as unresolved, as it is newer than
         * the settle window.
         */
        fun enableUnresolved(nowMs: Long, lastFrameAtMs: Long, lastEngageRequestAtMs: Long): Boolean =
            lastEngageRequestAtMs > 0L &&
                !(lastFrameAtMs > lastEngageRequestAtMs && nowMs - lastEngageRequestAtMs > ENGAGE_SETTLE_MS)

        /**
         * The attachment a lifter switch should apply when it commits, or null for none, given
         * [after] (resolved for the new lifter now). If the routine step is unchanged since the
         * switch began, compare with [before] (resolved when it began), so a hand pick made before
         * the switch survives a new lifter whose default doesn't change the attachment. If the step
         * moved on meanwhile ([stepChanged]), its advance already applied the old lifter's
         * attachment, so compare with what the motor was last told ([target]).
         */
        fun switchCommitChange(before: String?, after: String?, stepChanged: Boolean, target: String?): String? {
            if (after == null) return null
            val against = if (stepChanged) target else before
            return if (after.equals(against, ignoreCase = true)) null else after
        }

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
