package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What the routine builder keeps of an item's modifier % (RoutineBuilderDialog.saveRoutine). */
class RoutineModifierPctTest {

    @Test
    fun `smart flex keeps its modifier like eccentric and chains`() {
        // Before: only chains and eccentric kept it, so a Smart Flex item saved at 0% (no added load).
        assertEquals(30, Units.routineItemModifierPct("smart_flex", 30))
        assertEquals(30, Units.routineItemModifierPct("SMART_FLEX", 30))
        assertEquals(30, Units.routineItemModifierPct("eccentric", 30))
        assertEquals(30, Units.routineItemModifierPct("chains", 30))
    }

    @Test
    fun `modes without an added percentage save 0`() {
        assertEquals(0, Units.routineItemModifierPct("standard", 30))
        assertEquals(0, Units.routineItemModifierPct("spotter", 30))
        assertEquals(0, Units.routineItemModifierPct("burnout", 30))
    }

    @Test
    fun `saved modifier stays within 0-100 and the motor command applies the mode cap`() {
        assertEquals(100, Units.routineItemModifierPct("smart_flex", 150))
        assertEquals(0, Units.routineItemModifierPct("smart_flex", -5))
        // The load sent for a saved 80% Smart Flex item is capped at 60%, as for eccentric.
        assertEquals(60, Units.effectiveModifierPct("smart_flex", Units.routineItemModifierPct("smart_flex", 80)))
    }

    @Test
    fun `builder shows the percent stepper for every mode that adds load`() {
        assertTrue(Units.supportsModifierPct("smart_flex"))
        assertTrue(Units.supportsModifierPct("eccentric"))
        assertTrue(Units.supportsModifierPct("chains"))
        assertFalse(Units.supportsModifierPct("standard"))
        assertFalse(Units.supportsModifierPct("spotter"))
        assertFalse(Units.supportsModifierPct("burnout"))
    }
}
