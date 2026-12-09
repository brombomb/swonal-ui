package com.swonal.kiosk.net

/**
 * Pairs a Smart Handle / Bar press the daemon held with the `handle_event` that follows it. While the daemon holds
 * button engages ([SwonalRepository.ACCESSORY_PENDING]: an attachment declared for the step shown hasn't landed;
 * [SwonalRepository.STEP_LOAD_PENDING]: a Companion's step load waits for the set shown to be logged), it refuses a
 * press that would turn the weight on, broadcasts that `safety_event`, then the press's `handle_event`
 * (`toggle_weight`) as for any press. Nothing was toggled, so that press is no engage request: it must not close
 * the "No reps counted" prompt or delay an owed load as one would.
 *
 * Fed with one socket's messages in the order they arrived (the server link feeds only its current socket's). A
 * `toggle_weight` counts as held
 * only if it is the first handle event after a held press's `safety_event`, with no other `safety_event` between
 * them, and within [HANDLE_EVENT_WINDOW_MS] of it, so a `handle_event` that never came can't mark a later press.
 */
internal class HeldButtonPressMatcher {
    private var heldAtMs = NONE

    /** A `safety_event` with [reason] arrived at [nowMs] (monotonic ms). */
    @Synchronized
    fun onSafetyEvent(reason: String, nowMs: Long) {
        heldAtMs = if (isHeldButtonPress(reason)) nowMs else NONE
    }

    /** Whether a `handle_event` [action] arriving at [nowMs] is the press the daemon just held. Consumes the match. */
    @Synchronized
    fun isHeldToggle(action: String, nowMs: Long): Boolean {
        val at = heldAtMs
        heldAtMs = NONE
        return action == TOGGLE_WEIGHT && at != NONE && nowMs - at in 0L..HANDLE_EVENT_WINDOW_MS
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
            else -> null
        }

        private fun isHeldButtonPress(reason: String): Boolean = heldPressMessage(reason) != null
    }
}
