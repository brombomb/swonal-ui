package com.swonal.kiosk.audio

import androidx.annotation.MainThread

/**
 * Decides whether a hardware volume key changed the device volume, so only a real change becomes the
 * lifter's level ([DeviceVolumeController.adoptCurrentLevel]). A key that changed nothing (at the top
 * or bottom of the range, or a key-up) must not replace a saved mute with whatever the stream holds.
 *
 * The stream is compared with its level when the press started, not just before each event, so a
 * change that lands a moment after the key-down is still caught by a later event of the same press.
 * One per window that receives keys: the kiosk screen and each Swonal dialog.
 */
@MainThread
class VolumeKeyAdoption(private val volume: DeviceVolumeController) {
    private var levelBeforePress: Int? = null

    /**
     * Call before the window handles a volume key event. [pressStart] is true for the first key-down
     * of a press (`ACTION_DOWN` with `repeatCount == 0`).
     */
    fun beforeKey(pressStart: Boolean) {
        if (pressStart || levelBeforePress == null) levelBeforePress = volume.currentStreamIndex()
    }

    /**
     * Call after the window handled the event (posted, so the key's change has landed). Adopts the
     * stream's level when the key moved it. [pressEnded] is true for the key-up. The press keeps its
     * starting level until an adoption succeeds, so a later event of the press retries one Android
     * refused.
     */
    fun afterKey(pressEnded: Boolean) {
        val before = levelBeforePress
        val now = volume.currentStreamIndex()
        if (before != null && now != null && now != before && volume.adoptCurrentLevel()) {
            levelBeforePress = now
        }
        if (pressEnded) levelBeforePress = null
    }

    /**
     * Forgets the press's starting level. Call when Silent Mode's hold consumes a volume key: the next
     * event that reaches [beforeKey] (after the hold ends) records the stream's level then, so a 0 the
     * hold left behind (a refused restore write) is never adopted as the lifter's level.
     */
    fun cancelPress() {
        levelBeforePress = null
    }
}
