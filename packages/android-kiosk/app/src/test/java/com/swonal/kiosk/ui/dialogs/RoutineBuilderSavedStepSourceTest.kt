package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Unit tests can't show the routine builder, so these guard its source: a saved step opens as
 * [RoutineStepDraft.fromSaved] (its saved per-arm lb and the % the motor command applies) and saves
 * as [RoutineStepDraft.toBlockItem], in canonical lb, without reading the library again
 * (RoutineStepDraftTest, BarWeightTest).
 */
class RoutineBuilderSavedStepSourceTest {

    private val dialog =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/RoutineBuilderDialog.kt").readText().replace("\r\n", "\n")
    private val draft =
        File("src/main/java/com/swonal/kiosk/ui/dialogs/RoutineStepDraft.kt").readText().replace("\r\n", "\n")

    /** The builder and its step model: what a step opens and saves with lives in the model. */
    private val source = dialog + "\n" + draft

    @Test
    fun `a saved step opens with its saved lb`() {
        assertTrue(dialog.contains("items = blk.items.map { RoutineStepDraft.fromSaved(it) }"))
        assertTrue(draft.contains("targetWeightLb = item.targetWeightLb,"))
    }

    @Test
    fun `a saved step opens with the percent the motor command applies`() {
        assertTrue(draft.contains("modifierPct = Units.effectiveModifierPct(item.mode, item.modifierPct),"))
        assertFalse(source.contains("modifierPct = item.modifierPct,"))
    }

    @Test
    fun `SAFETY save sends each step's per-arm weight as held, without reading the library`() {
        // F1: the builder once kept the number on screen (a bar total on a bar move) and decided again at save
        // whether it was a total; a move edited BAR -> HANDLES meanwhile saved the total per arm.
        assertTrue(dialog.contains(".map { it.toBlockItem() }"))
        assertFalse(source.contains("targetWeightDisplay"))
        val save = dialog.substring(dialog.indexOf("private fun saveRoutine()"))
        assertFalse(save.contains("isBarMove"), "saveRoutine must not read the bar status")
        assertFalse(draft.substring(draft.indexOf("fun toBlockItem()")).substringBefore("companion object").contains("isBarMove"))
        // The keypad is opened, labelled and read under one bar status, which its result carries back.
        assertTrue(dialog.contains("RoutineStepField.WEIGHT -> item?.shownWeight(draftUnit, bar)"))
        assertTrue(dialog.contains("barTotal = bar\n"))
        assertTrue(dialog.contains("step.applyWeightEntry(result.value, draftUnit, result.auto, result.barTotal, barNow, repo.uiStateFlow.value.weightLimits)"))
    }

    @Test
    fun `save sends each fixed weight in canonical lb`() {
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
        // Opening and saving copy the step's mode string as it is: a composite ("chains+burnout"),
        // a legacy "spotter" or a mode the builder doesn't know (RoutineStepDraftTest checks the values).
        assertEquals(1, Regex("""\bmode = item\.mode,""").findAll(draft).count())
        assertEquals(1, Regex("""\bmode = mode,""").findAll(draft).count())
        // Only the two mode buttons' taps rewrite it.
        assertEquals(
            listOf("item.mode = nextMode", "item.mode = RoutineStepModes.nextAssistMode(item.mode)"),
            Regex("""\bitem\.mode = [^\n]+""").findAll(source).map { it.value.trim() }.toList()
        )
        assertTrue(source.contains("val nextMode = RoutineStepModes.nextWeightMode(item.mode, ui.experimentalModesEnabled)"))
    }
}
