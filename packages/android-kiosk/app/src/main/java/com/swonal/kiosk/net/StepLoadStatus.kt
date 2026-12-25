package com.swonal.kiosk.net

/**
 * The kiosk's answer to a Companion's step_load (the next step's attachment and weight), sent to that
 * Companion only as a `step_load_status` frame (the web client's StepLoadStatus type): [state] is
 * sent, owed (it goes out once the weight is off), superseded (something newer replaced it), dropped
 * or refused; [reason] says why it isn't loaded now.
 */
class StepLoadStatus(
    /** The Companion's id for its step_load; null when it sent no usable one. */
    val id: String?,
    val state: String,
    val reason: String?,
    val message: String
) {
    companion object {
        const val SENT = "sent"
        const val OWED = "owed"
        const val SUPERSEDED = "superseded"
        const val DROPPED = "dropped"
        const val REFUSED = "refused"

        const val REASON_ENGAGED = "ENGAGED"
        const val REASON_LINK_LOST = "LINK_LOST"
        const val REASON_NO_MOTOR = "NO_MOTOR"
        const val REASON_SESSION_CHANGED = "SESSION_CHANGED"
        const val REASON_USER_CHANGED = "USER_CHANGED"
        const val REASON_INVALID = "INVALID"

        /** Reps are counted on the set shown, which is logged at the load it was lifted at first. */
        const val REASON_SET_UNLOGGED = "SET_UNLOGGED"

        /** The kiosk is locked, as a locked set_weight's error code. */
        const val REASON_LOCKED = "LOCKED"

        /**
         * An AUTO routine step's weight for its lifter isn't known on the kiosk yet (their Auto-Adjust setting or records
         * still loading): nothing is sent, rather than the step's own weight.
         */
        const val REASON_AUTO_UNKNOWN = "AUTO_UNKNOWN"

        /** The longest id a Companion may give its step_load. */
        const val ID_MAX = 64

        const val MESSAGE_SENT = "Step load sent"
        const val MESSAGE_SUPERSEDED = "A newer load replaced this step load"

        /** A step load refused ([REASON_INVALID]), attachment and weight, because its mode is experimental and they are off. */
        const val MESSAGE_EXPERIMENTAL_MODES_OFF =
            "Experimental resistance modes are off on the kiosk, so this step's attachment and weight were not loaded. " +
                "Set another mode for this step, or turn them on under Settings > Admin & System."

        /** What the Companion shows for [reason]. */
        fun reasonMessage(reason: String): String = when (reason) {
            REASON_ENGAGED -> "Next weight loads when you turn the weight off"
            REASON_LINK_LOST -> "Next weight loads once the motor board reconnects and the weight is off"
            REASON_NO_MOTOR -> "Motor not connected: the step load was not sent"
            REASON_SESSION_CHANGED -> "The workout changed, so the step load was dropped"
            REASON_USER_CHANGED -> "The lifter changed, so the step load was dropped"
            REASON_LOCKED -> "Kiosk is locked: the step load was not sent"
            REASON_SET_UNLOGGED -> "Next weight loads once this set is logged"
            REASON_AUTO_UNKNOWN -> "The kiosk was still loading this lifter's AUTO weight, so this step's attachment and weight were not loaded. Go to the step again in a moment, or set them yourself before lifting."
            else -> "Invalid step load"
        }
    }
}
