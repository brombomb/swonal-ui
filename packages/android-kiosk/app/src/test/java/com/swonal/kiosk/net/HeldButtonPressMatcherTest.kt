package com.swonal.kiosk.net

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HeldButtonPressMatcherTest {
    private val window = HeldButtonPressMatcher.HANDLE_EVENT_WINDOW_MS

    @Test
    fun `the toggle right after a held press's safety_event is the held press, once`() {
        listOf(
            SwonalRepository.STEP_LOAD_PENDING,
            SwonalRepository.ACCESSORY_PENDING,
            SwonalRepository.OFF_TONAL_STEP,
            SwonalRepository.MODE_SWITCH_IN_PROGRESS,
        ).forEach { reason ->
            val matcher = HeldButtonPressMatcher()
            matcher.onSafetyEvent(reason, 1_000L, null)
            assertTrue(matcher.isHeldToggle("toggle_weight", 1_005L, null), reason)
            assertFalse(matcher.isHeldToggle("toggle_weight", 1_010L, null), "a second press is a new one ($reason)")
        }
    }

    @Test
    fun `a toggle with no held press before it, or after a cutout, is a real press`() {
        val matcher = HeldButtonPressMatcher()
        assertFalse(matcher.isHeldToggle("toggle_weight", 0L, null))
        matcher.onSafetyEvent(SwonalRepository.STEP_LOAD_PENDING, 1_000L, null)
        matcher.onSafetyEvent("BAR_TILT", 1_001L, null)
        assertFalse(matcher.isHeldToggle("toggle_weight", 1_002L, null))
    }

    @Test
    fun `a handle_event that came too late, or another action, never marks a later press`() {
        val matcher = HeldButtonPressMatcher()
        matcher.onSafetyEvent(SwonalRepository.STEP_LOAD_PENDING, 1_000L, null)
        assertFalse(matcher.isHeldToggle("toggle_weight", 1_000L + window + 1, null))

        matcher.onSafetyEvent(SwonalRepository.STEP_LOAD_PENDING, 5_000L, null)
        assertFalse(matcher.isHeldToggle("spotify_next", 5_001L, null))
        assertFalse(matcher.isHeldToggle("toggle_weight", 5_002L, null), "the next handle event after it ends the pairing")
    }

    @Test
    fun `a held press on one socket never marks a press on another`() {
        val matcher = HeldButtonPressMatcher()
        val closed = Any()
        val replacement = Any()
        matcher.onSafetyEvent(SwonalRepository.STEP_LOAD_PENDING, 1_000L, closed)
        assertFalse(matcher.isHeldToggle("toggle_weight", 1_005L, replacement), "a press on the replacement socket")
        assertFalse(matcher.isHeldToggle("toggle_weight", 1_010L, closed), "the match was consumed")

        matcher.onSafetyEvent(SwonalRepository.STEP_LOAD_PENDING, 2_000L, replacement)
        assertTrue(matcher.isHeldToggle("toggle_weight", 2_005L, replacement), "the same socket's press is held")
    }

    @Test
    fun `held presses have their own messages and nothing else is one`() {
        assertEquals(STEP_LOAD_PENDING_MESSAGE, HeldButtonPressMatcher.heldPressMessage(SwonalRepository.STEP_LOAD_PENDING))
        assertEquals(ACCESSORY_PENDING_MESSAGE, HeldButtonPressMatcher.heldPressMessage(SwonalRepository.ACCESSORY_PENDING))
        assertEquals(
            com.swonal.kiosk.model.OffTonal.BUTTON_HELD_MESSAGE,
            HeldButtonPressMatcher.heldPressMessage(SwonalRepository.OFF_TONAL_STEP),
        )
        assertEquals(
            MODE_SWITCH_IN_PROGRESS_MESSAGE,
            HeldButtonPressMatcher.heldPressMessage(SwonalRepository.MODE_SWITCH_IN_PROGRESS),
        )
        assertEquals(MOTOR_ASLEEP_MESSAGE, HeldButtonPressMatcher.heldPressMessage("SLEEPING"))
        assertNull(HeldButtonPressMatcher.heldPressMessage("BAR_TILT"))
        // A held press whose weight off wasn't confirmed is a cutout, whichever hold held it.
        assertNull(HeldButtonPressMatcher.heldPressMessage("HELD_PRESS_NOT_CONFIRMED_OFF"))
        assertNull(HeldButtonPressMatcher.heldPressMessage("UNCOMMANDED_HARDWARE_ENGAGE"))
    }
}
