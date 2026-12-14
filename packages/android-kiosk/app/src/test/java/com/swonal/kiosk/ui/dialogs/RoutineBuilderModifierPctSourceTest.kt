package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the routine builder, so these guard its source: the % button, the mode
 * button and the save all go through the Units helpers that RoutineModifierPctTest covers.
 */
class RoutineBuilderModifierPctSourceTest {

    private val source =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/RoutineBuilderDialog.kt").readText().replace("\r\n", "\n")

    @Test
    fun `percent button steps with nextRoutineModifierPct`() {
        assertTrue(source.contains("item.modifierPct = Units.nextRoutineModifierPct(item.mode, item.modifierPct)"))
        // Before: the button stepped through its own list, 10..50.
        assertFalse(source.contains("pctSteps"))
    }

    @Test
    fun `mode button sets the percent with routineModifierPctForModeChange`() {
        assertTrue(source.contains("item.modifierPct = Units.routineModifierPctForModeChange(nextMode, item.modifierPct)"))
    }

    @Test
    fun `save keeps the percent with routineItemModifierPct`() {
        assertTrue(source.contains("modifierPct = Units.routineItemModifierPct(item.mode, item.modifierPct),"))
    }
}
