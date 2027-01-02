package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccessoryCatalogTest {

    @Test
    fun `ankle straps and pilates loops are known accessories and attachment buttons`() {
        assertEquals(
            listOf("HANDLES", "BAR", "ROPE", "ANKLE_STRAPS", "PILATES_LOOPS", "BODYWEIGHT"),
            AccessoryCatalog.ALL
        )
        assertEquals(
            listOf("HANDLES", "BAR", "ROPE", "ANKLE_STRAPS", "PILATES_LOOPS"),
            AccessoryCatalog.ATTACHMENT_BUTTONS
        )
        assertFalse("BODYWEIGHT" in AccessoryCatalog.ATTACHMENT_BUTTONS)
    }

    @Test
    fun `normalize accepts typed variants and rejects unknown values`() {
        assertEquals("ANKLE_STRAPS", AccessoryCatalog.normalizeOrNull("ANKLE_STRAPS"))
        assertEquals("ANKLE_STRAPS", AccessoryCatalog.normalizeOrNull("  ankle straps "))
        assertEquals("ANKLE_STRAPS", AccessoryCatalog.normalizeOrNull("Ankle-Straps"))
        assertEquals("PILATES_LOOPS", AccessoryCatalog.normalizeOrNull("PILATES_LOOPS"))
        assertEquals("PILATES_LOOPS", AccessoryCatalog.normalizeOrNull("  pilates loops "))
        assertEquals("PILATES_LOOPS", AccessoryCatalog.normalizeOrNull("Pilates-Loops"))
        assertEquals("PILATES_LOOPS", AccessoryCatalog.normalizeOrNull("loops"))
        assertEquals("PILATES_LOOPS", AccessoryCatalog.normalizeOrNull(" LOOPS "))
        assertEquals("ROPE", AccessoryCatalog.normalizeOrNull("rope"))
        assertNull(AccessoryCatalog.normalizeOrNull("ANKLE_STRAP"))
        assertNull(AccessoryCatalog.normalizeOrNull("kettlebell"))
        assertNull(AccessoryCatalog.normalizeOrNull(""))
        assertNull(AccessoryCatalog.normalizeOrNull(null))
    }

    @Test
    fun `labels turn the value into display text`() {
        assertEquals("ANKLE STRAPS", AccessoryCatalog.label("ANKLE_STRAPS"))
        assertEquals("STRAPS", AccessoryCatalog.label("ANKLE_STRAPS", short = true))
        assertEquals("PILATES LOOPS", AccessoryCatalog.label("PILATES_LOOPS"))
        assertEquals("LOOPS", AccessoryCatalog.label("PILATES_LOOPS", short = true))
        assertEquals("HANDLES", AccessoryCatalog.label("HANDLES", short = true))
        assertEquals("BODYWEIGHT", AccessoryCatalog.label("BODYWEIGHT"))
    }

    @Test
    fun `an ankle strap exercise aligns only once straps are selected`() {
        val kickback = Exercise(
            id = "ex-kickback",
            name = "Glute Kickback",
            muscleGroup = "Legs",
            accessory = "ANKLE_STRAPS",
            recommendedHeight = 1,
            recommendedRotation = 1,
            recommendedAngle = 1,
            unilateral = true
        )
        val arms = ArmPositions(height = ArmAxis(1, 1), rotation = ArmAxis(1, 1), angle = ArmAxis(1, 1))

        val onHandles = ArmAlignmentHelper.evaluate(TelemetryFrame(accessory = "HANDLES", armPositions = arms), kickback)
        assertEquals(ArmAlignmentStatus.ADJUST, onHandles.status)
        assertTrue(onHandles.badgeText.contains("ATTACH ANKLE_STRAPS"))

        val onStraps = ArmAlignmentHelper.evaluate(TelemetryFrame(accessory = "ANKLE_STRAPS", armPositions = arms), kickback)
        assertEquals(ArmAlignmentStatus.ALIGNED, onStraps.status)
        assertTrue(onStraps.accessoryMatched)
    }

    @Test
    fun `a pilates loops exercise aligns only once loops are selected`() {
        val legCircles = Exercise(
            id = "ex-leg-circles",
            name = "Pilates Leg Circles",
            muscleGroup = "Legs",
            accessory = "PILATES_LOOPS",
            recommendedHeight = 1,
            recommendedRotation = 1,
            recommendedAngle = 1,
            unilateral = false
        )
        val arms = ArmPositions(height = ArmAxis(1, 1), rotation = ArmAxis(1, 1), angle = ArmAxis(1, 1))

        val onHandles = ArmAlignmentHelper.evaluate(TelemetryFrame(accessory = "HANDLES", armPositions = arms), legCircles)
        assertEquals(ArmAlignmentStatus.ADJUST, onHandles.status)
        assertTrue(onHandles.badgeText.contains("ATTACH PILATES_LOOPS"))

        val onLoops = ArmAlignmentHelper.evaluate(TelemetryFrame(accessory = "PILATES_LOOPS", armPositions = arms), legCircles)
        assertEquals(ArmAlignmentStatus.ALIGNED, onLoops.status)
        assertTrue(onLoops.accessoryMatched)
    }
}
