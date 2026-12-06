package com.swonal.kiosk.util

/**
 * When [com.swonal.kiosk.ui.ScreenSleepController] releases the "asleep" engage block.
 *
 * The block must stay in force for as long as the sleep overlay is on screen: the overlay hides
 * WEIGHT OFF and swallows every touch. On wake the overlay can stay up for a while (it waits for
 * the backlight restore, see [BacklightOffPolicy.RESTORE_WAIT_MS]), so the block is released only
 * once that overlay is gone, and only if no newer overlay has been shown since.
 *
 * Main thread only. No android.* imports, so it runs in JVM unit tests.
 */
class SleepEngageGate(private val setBlocked: (Boolean) -> Unit) {
    private var overlayGeneration = 0

    /** Generation of an overlay that is waking but still on screen, else null. */
    private var dismissing: Int? = null

    /** A sleep overlay is now on screen: block engaging. */
    fun overlayShown() {
        overlayGeneration++
        dismissing = null
        setBlocked(true)
    }

    /** Waking with the overlay still up: the block stays. Pass the result to [overlayDismissed]. */
    fun wakeStarted(): Int {
        dismissing = overlayGeneration
        return overlayGeneration
    }

    /** The overlay from [wakeStarted] is gone: release the block unless a newer overlay is up. */
    fun overlayDismissed(token: Int) {
        if (token != overlayGeneration) return
        dismissing = null
        setBlocked(false)
    }

    /**
     * Waking (or giving up on sleeping) with no overlay, e.g. a stop that interrupted sleepNow:
     * release the block, unless an earlier overlay is still on screen waiting to be dismissed
     * (then [overlayDismissed] releases it).
     */
    fun releaseWithoutOverlay() {
        if (dismissing == null) setBlocked(false)
    }
}
