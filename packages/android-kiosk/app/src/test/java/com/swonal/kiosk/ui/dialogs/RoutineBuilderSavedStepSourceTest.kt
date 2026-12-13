package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the routine builder, so these guard its source: a saved step opens with
 * its saved lb and the % the motor command applies, and the save sends canonical lb through
 * [com.swonal.kiosk.model.Units.routineStepWeightLbToSave] (RoutineStepWeightTest covers it).
 */
class RoutineBuilderSavedStepSourceTest {

    private val source =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/RoutineBuilderDialog.kt").readText().replace("\r\n", "\n")

    @Test
    fun `a saved step opens with its saved lb`() {
        assertTrue(source.contains("savedWeightLb = item.targetWeightLb,"))
    }

    @Test
    fun `a saved step opens with the percent the motor command applies`() {
        assertTrue(source.contains("modifierPct = Units.effectiveModifierPct(item.mode, item.modifierPct),"))
        assertFalse(source.contains("modifierPct = item.modifierPct,"))
    }

    @Test
    fun `save sends each fixed weight in canonical lb`() {
        assertTrue(
            source.contains(
                "Units.routineStepWeightLbToSave(item.targetWeightDisplay, unit, item.savedWeightLb)"
            )
        )
        assertTrue(source.contains("private const val CANONICAL_UNIT = \"LB\""))
        // Both the update and the create pass canonical lb; before, they passed the lifter's unit.
        assertEquals(2, Regex("""unit = CANONICAL_UNIT,""").findAll(source).count())
        assertFalse(source.contains("unit = unit,"))
        // AUTO items store 45 lb directly, not a kg round trip.
        assertTrue(Regex("""AutoAdjust\.FIXED_DEFAULT_WEIGHT_LB\s*}\s*else\s*\{""").containsMatchIn(source))
    }

    @Test
    fun `mode buttons offer the shared mode lists`() {
        // RoutineStepModes.weightModes adds Units.EXPERIMENTAL_DYNAMIC_MODES (RoutineStepModesTest).
        assertTrue(source.contains("RoutineStepModes.nextWeightMode(item.mode, ui.experimentalModesEnabled)"))
        assertFalse(source.contains("\"bell_eccentric\""))
        // Before: one button cycled spotter and burnout as modes of their own.
        assertTrue(source.contains("RoutineStepModes.nextAssistMode(item.mode)"))
        assertFalse(source.contains("\"spotter\""))
        assertFalse(source.contains("\"burnout\""))
    }

    @Test
    fun `a step opens and saves with its own mode string, as before`() {
        // A composite ("chains+burnout"), a legacy "spotter" or a mode the builder doesn't know is
        // kept as it is until a mode button changes it; the buttons read its parts.
        assertEquals(2, Regex("""\bmode = item\.mode,""").findAll(source).count())
    }
}
