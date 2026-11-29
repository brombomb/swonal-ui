package com.swonal.kiosk.model

import java.util.Locale

/**
 * Keeps the weight off until the attachment a step, exercise or workout change needed is selected.
 *
 * Such a change never switches the attachment under load, so when the weight could not be
 * confirmed off it is skipped (and the lifter is told). The daemon then still has the old
 * attachment, so e.g. after a handles-to-bar change the bar-tilt cutout is not armed. Until the
 * daemon reports the attachment that was skipped, turning the weight on is refused. Nothing is
 * queued for later: the lifter turns the weight off and selects the attachment themselves.
 * Turning the weight off never checks this. The requirement belongs to the exercise shown, so a
 * lifter change, or finishing the workout (which keeps showing that exercise), leaves it.
 *
 * Not thread-safe: the caller guards it (the repository uses its telemetry lock).
 */
class AttachmentInterlock {
    /** The attachment the weight is waiting for, or null when nothing is required. */
    var required: String? = null
        private set

    /**
     * A change could not send [needed] (null: the change's exercise is unknown). It replaces any
     * earlier requirement, and is only recorded if the daemon reports ([reported]) a different one
     * the lifter can select on the kiosk ([SELECTABLE]: there is no pill for e.g. BODYWEIGHT, so
     * waiting for it would refuse with a message nothing on screen can satisfy).
     *
     * @return the attachment now required (what [required] holds), or null.
     */
    fun onAttachmentSkipped(needed: String?, reported: String): String? {
        required = needed?.takeUnless {
            it.equals(reported, ignoreCase = true) || it.uppercase(Locale.US) !in SELECTABLE
        }
        return required
    }

    /** A later change sent its own attachment: nothing is owed. */
    fun clear() {
        required = null
    }

    /** Every telemetry frame: the requirement is met once the daemon reports that attachment. */
    fun onTelemetry(reported: String) {
        if (required?.equals(reported, ignoreCase = true) == true) required = null
    }

    /** Non-null (the message to show) while turning the weight on must be refused. */
    fun weightOnRefusal(reported: String): String? {
        val needed = required ?: return null
        if (needed.equals(reported, ignoreCase = true)) return null
        return "Select the ${attachmentName(needed)} attachment before turning the weight on."
    }

    companion object {
        /** The attachments the kiosk has a pill for (MainActivity's attachment buttons). */
        val SELECTABLE: Set<String> = setOf("HANDLES", "BAR", "ROPE")

        /** How an attachment is named in messages, e.g. "BAR" -> "bar". */
        fun attachmentName(accessory: String): String = accessory.lowercase(Locale.US).replace('_', ' ')
    }
}
