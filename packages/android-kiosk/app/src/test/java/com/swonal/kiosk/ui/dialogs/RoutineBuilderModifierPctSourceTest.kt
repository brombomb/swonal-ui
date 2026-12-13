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
    fun `assist button changes only the mode, so the percent stays`() {
        val assistClick = source.substringAfter("makeStepperButton(assistLabel, assistDescription) {")
            .substringBefore("}.apply {")
        assertTrue(assistClick.contains("item.mode = RoutineStepModes.nextAssistMode(item.mode)"))
        assertFalse(assistClick.contains("modifierPct"))
    }

    @Test
    fun `assist button is dimmed, not hidden, when the mode takes no assist`() {
        val assistButton = source.substringAfter("makeStepperButton(assistLabel, assistDescription) {")
            .substringBefore("if (showsModifierPct) {\n                    paramsRow.addView")
        assertTrue(assistButton.contains("if (!takesAssist) {\n                        isEnabled = false"))
        assertTrue(assistButton.contains("alpha = DISABLED_STEPPER_ALPHA"))
    }

    @Test
    fun `save keeps the percent with routineItemModifierPct`() {
        assertTrue(source.contains("modifierPct = Units.routineItemModifierPct(item.mode, item.modifierPct),"))
    }
}
