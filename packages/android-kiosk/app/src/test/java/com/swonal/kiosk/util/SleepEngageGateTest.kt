package com.swonal.kiosk.util

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SleepEngageGateTest {

    private var blocked = false
    private val gate = SleepEngageGate { blocked = it }

    @Test
    fun `engaging stays blocked while the waking overlay is still on screen`() {
        gate.overlayShown()
        assertTrue(blocked)
        val token = gate.wakeStarted()
        assertTrue(blocked, "the overlay still hides WEIGHT OFF while the backlight comes back")
        gate.overlayDismissed(token)
        assertFalse(blocked)
    }

    @Test
    fun `a wake with no overlay releases the block`() {
        blocked = true // sleepNow blocked engaging, then a stop interrupted it before the overlay
        gate.releaseWithoutOverlay()
        assertFalse(blocked)
    }

    @Test
    fun `a wake with no overlay waits for an overlay that is still being dismissed`() {
        gate.overlayShown()
        val token = gate.wakeStarted()
        gate.releaseWithoutOverlay() // e.g. the kiosk stops during the restore wait
        assertTrue(blocked)
        gate.overlayDismissed(token)
        assertFalse(blocked)
    }

    @Test
    fun `a late dismissal doesn't release the block of a newer overlay`() {
        gate.overlayShown()
        val old = gate.wakeStarted()
        gate.overlayShown() // asleep again before the old overlay went away
        gate.overlayDismissed(old)
        assertTrue(blocked)
        val current = gate.wakeStarted()
        gate.overlayDismissed(current)
        assertFalse(blocked)
    }
}
