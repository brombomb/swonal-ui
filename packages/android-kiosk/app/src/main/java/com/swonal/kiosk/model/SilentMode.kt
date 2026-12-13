package com.swonal.kiosk.model

/**
 * Silent Mode: a per-lifter, kiosk-only setting (stored in this kiosk's preferences, never synced) that keeps
 * the Tonal's device volume at 0 while that lifter is active, so beeps, taps, music and voice are silent. The
 * safety-cutout cue alone still sounds, on the alarm stream (see `audio/SafetyCuePolicy`).
 *
 * In a Work-In (partner mode on with at least two partners, the same test the workout engine uses) the Tonal
 * stays silent for the whole session if the active lifter or any partner has it on. Otherwise only the active
 * lifter's own setting counts. Companion phone sounds are not affected.
 */
object SilentMode {

    /** Fewest partners that make a Work-In (matches the engine's rotation check). */
    private const val MIN_WORK_IN_PARTNERS = 2

    /** What a locked volume control says while Silent Mode holds the Tonal silent. */
    const val LOCKED_MESSAGE =
        "Silent Mode is on for this lifter or a Work-In partner. Turn it off in their Settings to hear sound."

    /**
     * Whether the Tonal must be silent now: [activeUserId]'s setting, or in a Work-In any partner's in
     * [session]. [byUser] maps user id to that lifter's setting; a missing id is Off.
     */
    fun isActive(activeUserId: String?, session: SharedSessionState, byUser: Map<String, Boolean>): Boolean {
        if (activeUserId != null && byUser[activeUserId] == true) return true
        if (!session.partnerModeEnabled || session.partnerUserIds.size < MIN_WORK_IN_PARTNERS) return false
        return session.partnerUserIds.any { byUser[it] == true }
    }

    /** The Settings row's value text. */
    fun label(on: Boolean): String = if (on) "On" else "Off"
}
