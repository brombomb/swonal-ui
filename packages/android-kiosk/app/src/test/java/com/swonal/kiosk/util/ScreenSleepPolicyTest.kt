package com.swonal.kiosk.util

import com.swonal.kiosk.util.ScreenSleepPolicy.Decision
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScreenSleepPolicyTest {

    private val minute = 60_000L

    @Test
    fun `off by default and for values outside 0 to 120`() {
        assertEquals(0, ScreenSleepPolicy.normalizeTimeout(0))
        assertEquals(0, ScreenSleepPolicy.normalizeTimeout(-5))
        assertEquals(0, ScreenSleepPolicy.normalizeTimeout(121))
        assertEquals(0, ScreenSleepPolicy.normalizeTimeout(999))
        assertEquals(Decision.Disabled, ScreenSleepPolicy.decide(0, 10 * 60 * minute, blocked = false))
        assertEquals(Decision.Disabled, ScreenSleepPolicy.decide(121, 10 * 60 * minute, blocked = false))
    }

    @Test
    fun `any whole number of minutes from 1 to 120 is kept`() {
        assertEquals(1, ScreenSleepPolicy.normalizeTimeout(1))
        assertEquals(7, ScreenSleepPolicy.normalizeTimeout(7))
        assertEquals(120, ScreenSleepPolicy.normalizeTimeout(120))
        // Every value the old fixed choices could store survives the upgrade.
        listOf(5, 10, 15, 30, 60).forEach { assertEquals(it, ScreenSleepPolicy.normalizeTimeout(it)) }
        assertEquals(Decision.Awake, ScreenSleepPolicy.decide(7, 0L, blocked = false))
    }

    @Test
    fun `keypad value is saved as whole minutes, capped at 120`() {
        assertEquals(0, ScreenSleepPolicy.chooseTimeout(0.0))
        assertEquals(1, ScreenSleepPolicy.chooseTimeout(1.0))
        assertEquals(7, ScreenSleepPolicy.chooseTimeout(7.0))
        assertEquals(120, ScreenSleepPolicy.chooseTimeout(120.0))
        assertEquals(120, ScreenSleepPolicy.chooseTimeout(121.0))
        assertEquals(120, ScreenSleepPolicy.chooseTimeout(999.0))
    }

    @Test
    fun `keypad rejects negative or non-finite values`() {
        assertNull(ScreenSleepPolicy.chooseTimeout(-1.0))
        assertNull(ScreenSleepPolicy.chooseTimeout(Double.NaN))
        assertNull(ScreenSleepPolicy.chooseTimeout(Double.POSITIVE_INFINITY))
        assertNull(ScreenSleepPolicy.chooseTimeout(Double.NEGATIVE_INFINITY))
    }

    @Test
    fun `quick choices start with Off and stay in range`() {
        val choices = ScreenSleepPolicy.QUICK_CHOICES_MINUTES
        assertEquals(listOf(0, 5, 10, 15, 30, 45, 60, 120), choices)
        choices.forEach { assertEquals(it, ScreenSleepPolicy.normalizeTimeout(it)) }
    }

    @Test
    fun `labels`() {
        assertEquals("Off", ScreenSleepPolicy.label(0))
        assertEquals("15 min", ScreenSleepPolicy.label(15))
        assertEquals("7 min", ScreenSleepPolicy.label(7))
        assertEquals("120 min", ScreenSleepPolicy.label(120))
        assertEquals("Off", ScreenSleepPolicy.label(121))
    }

    @Test
    fun `a 1 minute timeout warns at 30 seconds idle and sleeps at 60`() {
        assertEquals(Decision.Awake, ScreenSleepPolicy.decide(1, 29_999L, blocked = false))
        assertEquals(Decision.Warning(30), ScreenSleepPolicy.decide(1, 30_000L, blocked = false))
        assertEquals(Decision.Sleep, ScreenSleepPolicy.decide(1, minute, blocked = false))
        assertEquals(Decision.Blocked, ScreenSleepPolicy.decide(1, minute, blocked = true))
    }

    @Test
    fun `stays awake before the warning window`() {
        assertEquals(Decision.Awake, ScreenSleepPolicy.decide(5, 0L, blocked = false))
        assertEquals(Decision.Awake, ScreenSleepPolicy.decide(5, 4 * minute, blocked = false))
        assertEquals(Decision.Awake, ScreenSleepPolicy.decide(5, 5 * minute - 30_001L, blocked = false))
    }

    @Test
    fun `warns during the last 30 seconds with a rounded-up countdown`() {
        assertEquals(Decision.Warning(30), ScreenSleepPolicy.decide(5, 5 * minute - 30_000L, blocked = false))
        assertEquals(Decision.Warning(30), ScreenSleepPolicy.decide(5, 5 * minute - 29_500L, blocked = false))
        assertEquals(Decision.Warning(1), ScreenSleepPolicy.decide(5, 5 * minute - 1L, blocked = false))
    }

    @Test
    fun `sleeps once the timeout is reached`() {
        assertEquals(Decision.Sleep, ScreenSleepPolicy.decide(5, 5 * minute, blocked = false))
        assertEquals(Decision.Sleep, ScreenSleepPolicy.decide(60, 3 * 60 * minute, blocked = false))
    }

    @Test
    fun `never warns or sleeps while blocked`() {
        assertEquals(Decision.Blocked, ScreenSleepPolicy.decide(5, 5 * minute - 10_000L, blocked = true))
        assertEquals(Decision.Blocked, ScreenSleepPolicy.decide(5, 99 * minute, blocked = true))
    }

    @Test
    fun `negative idle time is treated as just active`() {
        assertEquals(Decision.Awake, ScreenSleepPolicy.decide(5, -1_000L, blocked = false))
    }

    @Test
    fun `tick gap detects suspended CPU or stopped activity`() {
        assertFalse(ScreenSleepPolicy.isTickGap(null, 1_000_000L))
        assertFalse(ScreenSleepPolicy.isTickGap(1_000L, 2_000L))
        assertFalse(ScreenSleepPolicy.isTickGap(1_000L, 5_999L))
        assertTrue(ScreenSleepPolicy.isTickGap(1_000L, 6_000L))
        // e.g. screen off + deep sleep for two hours, then the power button
        assertTrue(ScreenSleepPolicy.isTickGap(1_000L, 1_000L + 2 * 60 * minute))
    }

    @Test
    fun `manual sleep stays asleep until new activity or a blocking condition`() {
        val sleptAt = 100_000L
        // Last activity was the tap on "Sleep" itself (just before the screen blanked)
        assertFalse(ScreenSleepPolicy.shouldWakeFromManualSleep(sleptAt, sleptAt, idleMs = 0L, blocked = false))
        assertFalse(
            ScreenSleepPolicy.shouldWakeFromManualSleep(sleptAt, sleptAt + 2 * 60 * minute, idleMs = 2 * 60 * minute, blocked = false)
        )
        // Cable / arm / Companion activity noted 1s ago, after the screen blanked
        assertTrue(ScreenSleepPolicy.shouldWakeFromManualSleep(sleptAt, sleptAt + 10_000L, idleMs = 1_000L, blocked = false))
        // Weight engaged from a phone, a rest timer, or an update always wakes
        assertTrue(ScreenSleepPolicy.shouldWakeFromManualSleep(sleptAt, sleptAt + 10_000L, idleMs = 10_000L, blocked = true))
    }

    @Test
    fun `cable movement uses the daemon's 2 unit threshold`() {
        assertFalse(ScreenSleepPolicy.cableMoved(null, null, 50.0, 50.0, 0.0, 0.0))
        assertFalse(ScreenSleepPolicy.cableMoved(10.0, 10.0, 11.9, 8.1, 1.9, -1.9))
        assertTrue(ScreenSleepPolicy.cableMoved(10.0, 10.0, 12.0, 10.0, 0.0, 0.0))
        assertTrue(ScreenSleepPolicy.cableMoved(10.0, 10.0, 10.0, 7.5, 0.0, 0.0))
        assertTrue(ScreenSleepPolicy.cableMoved(10.0, 10.0, 10.0, 10.0, 0.0, -2.5))
    }
}
