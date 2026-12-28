package com.swonal.kiosk.net

import com.swonal.kiosk.util.DeepSleepPolicy

/**
 * Pairs a Smart Handle / Bar press the daemon held with the `handle_event` that follows it. While the daemon holds
 * button engages ([SwonalRepository.ACCESSORY_PENDING]: an attachment declared for the step shown hasn't landed;
 * [SwonalRepository.STEP_LOAD_PENDING]: a Companion's step load waits for the set shown to be logged;
 * [SwonalRepository.OFF_TONAL_STEP]: the exercise shown is done off the Tonal;
 * [SwonalRepository.MODE_SWITCH_IN_PROGRESS]: a switch to Custom or Stock is handing the motor over;
 * [DeepSleepPolicy.MOTOR_STATE_SLEEPING]: the motor is in deep sleep or waking), it refuses a
 * press that would turn the weight on, broadcasts that `safety_event`, then the press's `handle_event`
 * (`toggle_weight`) as for any press. Nothing was toggled, so that press is no engage request: it must not close
 * the "No reps counted" prompt or delay an owed load as one would.
 *
 * Fed with messages in the order they arrived. A `toggle_weight` counts as held only if it came on the same socket
 * as a held press's `safety_event` (the `socket` both are given: the server link has one matcher for all its
 * sockets and passes each; the local link has one per socket and passes null), is the first handle event after it, with no other `safety_event` between
 * them, and arrives within [HANDLE_EVENT_WINDOW_MS] of it. So a `handle_event` that never came, or a socket that
 * closed before sending it, can't mark a later press.
 */
internal class HeldButtonPressMatcher {
    private var heldAtMs = NONE

    /** The socket the held press's `safety_event` came on (compared by identity), while one is held. */
    private var heldSocket: Any? = null

    /** A `safety_event` with [reason] arrived at [nowMs] (monotonic ms) on [socket]. */
    @Synchronized
    fun onSafetyEvent(reason: String, nowMs: Long, socket: Any?) {
        heldAtMs = if (isHeldButtonPress(reason)) nowMs else NONE
        heldSocket = if (heldAtMs != NONE) socket else null
    }

    /**
     * Whether a `handle_event` [action] arriving at [nowMs] on [socket] is the press the daemon just held there.
     * Consumes the match, whichever socket the event came on.
     */
    @Synchronized
    fun isHeldToggle(action: String, nowMs: Long, socket: Any?): Boolean {
        val at = heldAtMs
        val sameSocket = heldSocket === socket
        heldAtMs = NONE
        heldSocket = null
        return action == TOGGLE_WEIGHT && at != NONE && sameSocket && nowMs - at in 0L..HANDLE_EVENT_WINDOW_MS
    }

    companion object {
        /** The daemon sends the held press's handle_event right after its safety_event; this bounds the pairing. */
        const val HANDLE_EVENT_WINDOW_MS = 1_000L
        private const val TOGGLE_WEIGHT = "toggle_weight"
        private const val NONE = Long.MIN_VALUE

        /**
         * What the kiosk says for a `safety_event` [reason] that is a button press the daemon held (no cutout: nothing
         * engaged or was cut), or null if it is not one.
         */
        fun heldPressMessage(reason: String): String? = when (reason) {
            SwonalRepository.ACCESSORY_PENDING -> ACCESSORY_PENDING_MESSAGE
            SwonalRepository.STEP_LOAD_PENDING -> STEP_LOAD_PENDING_MESSAGE
            SwonalRepository.OFF_TONAL_STEP -> com.swonal.kiosk.model.OffTonal.BUTTON_HELD_MESSAGE
            SwonalRepository.MODE_SWITCH_IN_PROGRESS -> MODE_SWITCH_IN_PROGRESS_MESSAGE
            DeepSleepPolicy.MOTOR_STATE_SLEEPING -> MOTOR_ASLEEP_MESSAGE
            else -> null
        }

        private fun isHeldButtonPress(reason: String): Boolean = heldPressMessage(reason) != null
    }
}
