package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What the routine builder keeps of an item's modifier % (RoutineBuilderDialog.saveRoutine), the
 * choices its % button steps through and the % a mode switch leaves (RoutineBuilderDialog.renderBlocks),
 * and the per-mode caps they share with the motor command.
 */
class RoutineModifierPctTest {

    private val experimentalModes = listOf(
        "bell_eccentric",
        "reverse_chains_eccentric",
        "chains_eccentric",
        "quadratic_eccentric",
        "perturbation",
        "reverse_chains",
        "eccentric_reduction"
    )

    @Test
    fun `smart flex keeps its modifier like eccentric and chains`() {
        // Before: only chains and eccentric kept it, so a Smart Flex item saved at 0% (no added load).
        assertEquals(30, Units.routineItemModifierPct("smart_flex", 30))
        assertEquals(30, Units.routineItemModifierPct("SMART_FLEX", 30))
        assertEquals(30, Units.routineItemModifierPct("eccentric", 30))
        assertEquals(30, Units.routineItemModifierPct("chains", 30))
    }

    @Test
    fun `experimental modes keep their modifier when the routine is saved`() {
        // Before: the builder showed and edited the % for these modes but saved them at 0%.
        experimentalModes.forEach { mode ->
            assertEquals(30, Units.routineItemModifierPct(mode, 30), mode)
            assertEquals(30, Units.routineItemModifierPct(mode.uppercase(), 30), mode)
            assertEquals(25, Units.routineItemModifierPct(mode, Units.dynamicModeDefaultPct(mode)), mode)
            // Within 0-100 like the other modes; the motor command caps it at the mode's 60%.
            assertEquals(100, Units.routineItemModifierPct(mode, 150), mode)
            assertEquals(0, Units.routineItemModifierPct(mode, -5), mode)
            assertEquals(60, Units.effectiveModifierPct(mode, Units.routineItemModifierPct(mode, 80)), mode)
        }
    }

    @Test
    fun `modes without an added percentage save 0`() {
        assertEquals(0, Units.routineItemModifierPct("standard", 30))
        assertEquals(0, Units.routineItemModifierPct("spotter", 30))
        assertEquals(0, Units.routineItemModifierPct("burnout", 30))
        assertEquals(0, Units.routineItemModifierPct("unknown_mode", 30))
    }

    @Test
    fun `saved modifier stays within 0-100 and the motor command applies the mode cap`() {
        assertEquals(100, Units.routineItemModifierPct("smart_flex", 150))
        assertEquals(0, Units.routineItemModifierPct("smart_flex", -5))
        assertEquals(0, Units.routineItemModifierPct("smart_flex", 0))
        // The load sent for a saved 80% Smart Flex item is capped at 60%, as for eccentric.
        assertEquals(60, Units.effectiveModifierPct("smart_flex", Units.routineItemModifierPct("smart_flex", 80)))
    }

    @Test
    fun `save keeps a modifier for exactly the modes modeSupportsModifier accepts`() {
        // The builder shows the % button for these modes (RoutineBuilderDialog.renderBlocks).
        (listOf("standard", "chains", "eccentric", "spotter", "burnout", "smart_flex") + experimentalModes)
            .forEach { mode ->
                val shown = Units.modeSupportsModifier(mode)
                assertEquals(if (shown) 40 else 0, Units.routineItemModifierPct(mode, 40), mode)
            }
        assertFalse(Units.modeSupportsModifier("standard"))
        assertFalse(Units.modeSupportsModifier("spotter"))
        assertFalse(Units.modeSupportsModifier("burnout"))
    }

    @Test
    fun `percent choices match the range the motor command accepts for each mode`() {
        val fiveToSixty = (5..60 step 5).toList()
        listOf("eccentric", "smart_flex").plus(experimentalModes).forEach { mode ->
            assertEquals(fiveToSixty, Units.routineModifierPctSteps(mode), mode)
        }
        assertEquals(fiveToSixty + listOf(70, 80, 90, 100), Units.routineModifierPctSteps("chains"))
        assertEquals(fiveToSixty + listOf(70, 80, 90, 100), Units.routineModifierPctSteps("CHAINS"))
        assertTrue(Units.routineModifierPctSteps("standard").isEmpty())
        assertTrue(Units.routineModifierPctSteps("spotter").isEmpty())
        // Every choice is a value the motor command sends as is.
        (listOf("eccentric", "smart_flex", "chains") + experimentalModes).forEach { mode ->
            Units.routineModifierPctSteps(mode).forEach { pct ->
                assertEquals(pct, Units.clampModifierPctForMode(mode, pct), "$mode $pct")
                assertEquals(pct, Units.effectiveModifierPct(mode, pct), "$mode $pct")
            }
        }
    }

    @Test
    fun `percent button steps from a grid value to the next one`() {
        assertEquals(10, Units.nextRoutineModifierPct("eccentric", 5))
        assertEquals(30, Units.nextRoutineModifierPct("smart_flex", 25))
        assertEquals(55, Units.nextRoutineModifierPct("perturbation", 50))
        assertEquals(60, Units.nextRoutineModifierPct("bell_eccentric", 55))
        assertEquals(35, Units.nextRoutineModifierPct("chains", 30))
    }

    @Test
    fun `percent button steps from an off-grid value to the next grid value above it`() {
        // Before: 0 went to 10 (skipping 5) and 57 wrapped to 10.
        assertEquals(5, Units.nextRoutineModifierPct("eccentric", 0))
        assertEquals(5, Units.nextRoutineModifierPct("eccentric", -3))
        assertEquals(35, Units.nextRoutineModifierPct("smart_flex", 33))
        assertEquals(60, Units.nextRoutineModifierPct("reverse_chains", 57))
        assertEquals(70, Units.nextRoutineModifierPct("chains", 63))
        assertEquals(90, Units.nextRoutineModifierPct("chains", 85))
    }

    @Test
    fun `percent button wraps to the lowest choice from the top of the mode's range or above it`() {
        // Before: 50 was the highest choice, so 55 and 60 wrapped to 10.
        listOf("eccentric", "smart_flex").plus(experimentalModes).forEach { mode ->
            assertEquals(60, Units.nextRoutineModifierPct(mode, 55), mode)
            assertEquals(5, Units.nextRoutineModifierPct(mode, 60), mode)
            // Above the mode's range (e.g. a step saved at 80% by another client): back to the lowest.
            assertEquals(5, Units.nextRoutineModifierPct(mode, 80), mode)
        }
        assertEquals(70, Units.nextRoutineModifierPct("chains", 60))
        assertEquals(100, Units.nextRoutineModifierPct("chains", 90))
        assertEquals(5, Units.nextRoutineModifierPct("chains", 100))
    }

    @Test
    fun `percent button gives 0 for modes without a modifier`() {
        assertEquals(0, Units.nextRoutineModifierPct("standard", 25))
        assertEquals(0, Units.nextRoutineModifierPct("burnout", 0))
    }

    @Test
    fun `switching mode keeps the step's percent within the new mode's range`() {
        // Before: chains at 80% switched to eccentric kept 80%, shown as +80% while the motor got 60%.
        assertEquals(60, Units.routineModifierPctForModeChange("eccentric", 80))
        experimentalModes.forEach { mode ->
            assertEquals(60, Units.routineModifierPctForModeChange(mode, 100), mode)
        }
        assertEquals(80, Units.routineModifierPctForModeChange("chains", 80))
        assertEquals(30, Units.routineModifierPctForModeChange("smart_flex", 30))
        assertEquals(5, Units.routineModifierPctForModeChange("eccentric", 3))
    }

    @Test
    fun `switching mode gives the default percent when the step had none and 0 for modes without one`() {
        assertEquals(25, Units.routineModifierPctForModeChange("chains", 0))
        experimentalModes.forEach { mode ->
            assertEquals(25, Units.routineModifierPctForModeChange(mode, 0), mode)
        }
        assertEquals(0, Units.routineModifierPctForModeChange("spotter", 40))
        assertEquals(0, Units.routineModifierPctForModeChange("standard", 0))
    }

    @Test
    fun `mode maximum percent matches the motor command's caps`() {
        assertEquals(100, Units.maxModifierPctForMode("chains"))
        (listOf("eccentric", "smart_flex", "SMART_FLEX") + experimentalModes).forEach { mode ->
            assertEquals(60, Units.maxModifierPctForMode(mode), mode)
        }
        assertEquals(0, Units.maxModifierPctForMode("standard"))
        assertEquals(0, Units.maxModifierPctForMode("burnout"))
        assertEquals(0, Units.effectiveModifierPct("burnout", 40))
        assertEquals(0, Units.clampModifierPctForMode("spotter", 40))
        // Same results as before the caps moved into maxModifierPctForMode.
        assertEquals(100, Units.effectiveModifierPct("CHAINS", 150))
        assertEquals(0, Units.effectiveModifierPct("eccentric", -5))
        assertEquals(0, Units.effectiveModifierPct("unknown_mode", -5))
        assertEquals(0, Units.effectiveModifierPct("unknown_mode", 150))
        assertEquals(60, Units.effectiveModifierPct("Smart_Flex", 61))
        assertEquals(5, Units.clampModifierPctForMode("Eccentric", -5))
        assertEquals(100, Units.clampModifierPctForMode("chains", 101))
        assertEquals(0, Units.clampModifierPctForMode("unknown_mode", -5))
        assertEquals(0, Units.clampModifierPctForMode("unknown_mode", 150))
    }
}
