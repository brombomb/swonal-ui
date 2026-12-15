package com.swonal.kiosk.audio

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DeviceVolumePolicyTest {

    @Test
    fun `a bar position maps to the nearest stream step, clamped`() {
        assertEquals(0, DeviceVolumePolicy.indexForPercent(0, 15))
        assertEquals(8, DeviceVolumePolicy.indexForPercent(50, 15))
        assertEquals(15, DeviceVolumePolicy.indexForPercent(100, 15))
        assertEquals(0, DeviceVolumePolicy.indexForPercent(-5, 15))
        assertEquals(15, DeviceVolumePolicy.indexForPercent(150, 15))
        // A reported maximum of 0 is treated as 1, never a division by 0.
        assertEquals(1, DeviceVolumePolicy.indexForPercent(60, 0))
    }

    @Test
    fun `a stream step maps to the bar's percent, clamped`() {
        assertEquals(0, DeviceVolumePolicy.percentForIndex(0, 15))
        assertEquals(47, DeviceVolumePolicy.percentForIndex(7, 15))
        assertEquals(100, DeviceVolumePolicy.percentForIndex(15, 15))
        assertEquals(100, DeviceVolumePolicy.percentForIndex(20, 15))
        assertEquals(0, DeviceVolumePolicy.percentForIndex(-3, 15))
        assertEquals(100, DeviceVolumePolicy.percentForIndex(1, 1))
    }

    @Test
    fun `the system stream follows the music level, rounded`() {
        assertEquals(0, DeviceVolumePolicy.systemIndexFor(0, 15, 7))
        assertEquals(3, DeviceVolumePolicy.systemIndexFor(7, 15, 7))
        assertEquals(4, DeviceVolumePolicy.systemIndexFor(8, 15, 7))
        assertEquals(7, DeviceVolumePolicy.systemIndexFor(15, 15, 7))
        assertEquals(7, DeviceVolumePolicy.systemIndexFor(30, 15, 7))
    }

    @Test
    fun `the state's effective level is 0 while muted`() {
        val audible = DeviceVolumeState(savedIndex = 9, maxIndex = 15, muted = false)
        assertEquals(9, audible.effectiveIndex)
        assertEquals(60, audible.effectivePercent)
        assertFalse(audible.isSilent)

        val muted = audible.copy(muted = true)
        assertEquals(0, muted.effectiveIndex)
        assertEquals(0, muted.effectivePercent)
        assertTrue(muted.isSilent)

        assertTrue(DeviceVolumeState(savedIndex = 0, maxIndex = 15, muted = false).isSilent)
    }

    @Test
    fun `a tap mutes an audible Tonal and keeps its level`() {
        val next = DeviceVolumePolicy.toggled(DeviceVolumeState(9, 15, muted = false), lastAudibleIndex = 4)
        assertEquals(DeviceVolumeState(9, 15, muted = true), next)
    }

    @Test
    fun `a tap unmutes back to the level from before`() {
        val next = DeviceVolumePolicy.toggled(DeviceVolumeState(9, 15, muted = true), lastAudibleIndex = 4)
        assertEquals(DeviceVolumeState(9, 15, muted = false), next)
    }

    @Test
    fun `a tap on a level of 0 goes to the last audible level`() {
        val next = DeviceVolumePolicy.toggled(DeviceVolumeState(0, 15, muted = false), lastAudibleIndex = 4)
        assertEquals(DeviceVolumeState(4, 15, muted = false), next)

        val fromMuted = DeviceVolumePolicy.toggled(DeviceVolumeState(0, 15, muted = true), lastAudibleIndex = 4)
        assertEquals(DeviceVolumeState(4, 15, muted = false), fromMuted)
    }

    @Test
    fun `a tap on a level of 0 with no audible level ever goes to half volume`() {
        val next = DeviceVolumePolicy.toggled(
            DeviceVolumeState(0, 15, muted = false),
            lastAudibleIndex = DeviceVolumePolicy.NONE
        )
        assertEquals(DeviceVolumeState(8, 15, muted = false), next)
    }

    @Test
    fun `unmuting a level of 0 never lands on 0 or past the maximum`() {
        assertEquals(1, DeviceVolumePolicy.unmuteIndex(DeviceVolumePolicy.NONE, 1))
        assertEquals(15, DeviceVolumePolicy.unmuteIndex(20, 15))
        assertEquals(4, DeviceVolumePolicy.unmuteIndex(4, 15))
    }

    @Test
    fun `the last audible level only follows levels above 0`() {
        assertEquals(6, DeviceVolumePolicy.nextLastAudible(4, 6))
        assertEquals(4, DeviceVolumePolicy.nextLastAudible(4, 0))
    }

    @Test
    fun `speech stays silent while muted and raises an unmuted 0 to 60 percent`() {
        assertNull(DeviceVolumePolicy.speechIndex(DeviceVolumeState(9, 15, muted = true)))
        assertNull(DeviceVolumePolicy.speechIndex(DeviceVolumeState(0, 15, muted = true)))
        assertEquals(9, DeviceVolumePolicy.speechIndex(DeviceVolumeState(0, 15, muted = false)))
        assertEquals(3, DeviceVolumePolicy.speechIndex(DeviceVolumeState(3, 15, muted = false)))
    }

    @Test
    fun `the speech fallback keeps the coach's 60 percent formula, at least 1`() {
        assertEquals(9, DeviceVolumePolicy.speechFallbackIndex(15))
        assertEquals(1, DeviceVolumePolicy.speechFallbackIndex(1))
        assertEquals(1, DeviceVolumePolicy.speechFallbackIndex(0))
    }
}
