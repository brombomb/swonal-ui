package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the routine builder, so these guard its source: the % button, the
 * weight-mode button and the save ([RoutineStepDraft.toBlockItem]) go through the Units helpers
 * that RoutineModifierPctTest covers; the assist button changes only the mode string
 * (RoutineStepModesTest covers its rules).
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
        assertTrue(source.contains(ASSIST_BUTTON))
        val assistClick = source.substringAfter(ASSIST_BUTTON).substringBefore("}.apply {")
        assertTrue(assistClick.contains("item.mode = RoutineStepModes.nextAssistMode(item.mode)"))
        assertFalse(assistClick.contains("modifierPct"))
    }

    @Test
    fun `assist button is dimmed, not hidden, when the mode takes no assist`() {
        // Added whatever the mode, so the row keeps its layout.
        assertTrue(source.contains("paramsRow.addView($ASSIST_BUTTON"))
        assertFalse(source.substringAfter("val takesAssist").substringBefore(ASSIST_BUTTON).contains("if ("))
        val assistButton = source.substringAfter(ASSIST_BUTTON).substringBefore("paramsRow.addView")
        assertTrue(
            Regex("""if \(!takesAssist\) \{\s*isEnabled = false\s*alpha = DISABLED_STEPPER_ALPHA\s*}""")
                .containsMatchIn(assistButton)
        )
    }

    @Test
    fun `save keeps the percent with routineItemModifierPct`() {
        // The save builds each step with RoutineStepDraft.toBlockItem.
        val draft = File("src/main/java/com/swonal/kiosk/ui/dialogs/RoutineStepDraft.kt").readText().replace("\r\n", "\n")
        assertTrue(source.contains(".map { it.toBlockItem() }"))
        assertTrue(draft.contains("modifierPct = Units.routineItemModifierPct(mode, modifierPct),"))
    }

    private companion object {
        const val ASSIST_BUTTON = "makeStepperButton(assistLabel, RoutineStepModes.assistDescription(item.mode)) {"
    }
}
