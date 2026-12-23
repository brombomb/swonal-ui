package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/** The "Done off the Tonal" card's weight entry ([RepCountDialog]): whole numbers in the lifter's unit. */
class OffTonalEntryTest {

    @Test
    fun `a weight entry is a whole number of at least 1`() {
        assertEquals(25, RepCountDialog.parseEnteredWeight("25"))
        assertEquals(1, RepCountDialog.parseEnteredWeight(" 1 "))
        assertNull(RepCountDialog.parseEnteredWeight(""))
        assertNull(RepCountDialog.parseEnteredWeight("0"))
        assertNull(RepCountDialog.parseEnteredWeight("2.5"))
    }

    @Test
    fun `the keypad replaces the prefill first, then appends up to three digits`() {
        assertEquals("3", RepCountDialog.editedText("40", "3", replaceOnNextDigit = true))
        assertEquals("35", RepCountDialog.editedText("3", "5", replaceOnNextDigit = false))
        assertEquals("135", RepCountDialog.editedText("13", "5", replaceOnNextDigit = false))
        assertEquals("135", RepCountDialog.editedText("135", "7", replaceOnNextDigit = false))
        assertEquals("13", RepCountDialog.editedText("135", "⌫", replaceOnNextDigit = false))
        assertEquals("", RepCountDialog.editedText("135", "Clear", replaceOnNextDigit = false))
        assertEquals("7", RepCountDialog.editedText("0", "7", replaceOnNextDigit = false))
    }

    @Test
    fun `a weight outside 5-200 lb is refused, never changed to fit`() {
        assertEquals(25.0, RepCountDialog.enteredWeightLb("25", "LB"))
        assertEquals(5.0, RepCountDialog.enteredWeightLb("5", "LB"))
        assertEquals(200.0, RepCountDialog.enteredWeightLb("200", "LB"))
        assertNull(RepCountDialog.enteredWeightLb("1", "LB"), "1 lb must not log as 5 lb")
        assertNull(RepCountDialog.enteredWeightLb("4", "LB"))
        assertNull(RepCountDialog.enteredWeightLb("250", "LB"), "250 lb must not log as 200 lb")
        assertNull(RepCountDialog.enteredWeightLb("", "LB"))
        // In kg: 2 kg is 4.4 lb (refused), 3 kg 6.5 lb; 90 kg 198.5 lb, 91 kg 200.5 lb (refused).
        assertNull(RepCountDialog.enteredWeightLb("2", "KG"))
        assertEquals(6.5, RepCountDialog.enteredWeightLb("3", "KG"))
        assertEquals(198.5, RepCountDialog.enteredWeightLb("90", "KG"))
        assertNull(RepCountDialog.enteredWeightLb("91", "KG"))
        assertEquals("Enter 5 to 200 LB.", RepCountDialog.weightRangeHint("LB"))
        assertEquals("Enter 3 to 90 KG.", RepCountDialog.weightRangeHint("KG"))
    }

    @Test
    fun `the range hint shows whenever the weight entered can't be logged, blank and 0 included`() {
        for (text in listOf("", "0", "1", "250")) {
            assertTrue(RepCountDialog.showsWeightHint(text, "LB"), "hint for \"$text\" lb")
        }
        assertFalse(RepCountDialog.showsWeightHint("25", "LB"))
        assertTrue(RepCountDialog.showsWeightHint("0", "KG"))
        assertFalse(RepCountDialog.showsWeightHint("3", "KG"))
    }

    @Test
    fun `the prefill is a whole number the card will log`() {
        assertEquals(40, RepCountDialog.prefillWeight(40.0, "LB"))
        assertEquals(5, RepCountDialog.prefillWeight(5.0, "LB"))
        // The lowest weight, 5 lb, is 2.3 kg: shown as 3 kg (2 kg would be refused), not as a number Log Set refuses.
        assertEquals(3, RepCountDialog.prefillWeight(5.0, "KG"))
        assertEquals(18, RepCountDialog.prefillWeight(40.0, "KG"))
    }

    @Test
    fun `the prefill left as shown logs its own weight, a changed entry is converted`() {
        // KG lifter, 40 lb prefill shown as 18: changing only the reps logs 40, not 18 kg converted back (39.5).
        assertEquals(40.0, RepCountDialog.loggedWeightLb("18", "KG", 40.0))
        // 5 lb shown as 3 kg (the lowest whole kg that can be logged) logs 5 lb, not 6.5.
        assertEquals(5.0, RepCountDialog.loggedWeightLb("3", "KG", 5.0))
        // A different entry is converted as before.
        assertEquals(RepCountDialog.enteredWeightLb("19", "KG"), RepCountDialog.loggedWeightLb("19", "KG", 40.0))
        // LB lifters see no difference; no prefill falls back to the entry.
        assertEquals(40.0, RepCountDialog.loggedWeightLb("40", "LB", 40.0))
        assertEquals(25.0, RepCountDialog.loggedWeightLb("25", "LB", null))
        assertNull(RepCountDialog.loggedWeightLb("", "KG", null))
        // Edited back to the same number (the dialog then passes no prefill): logs the entry, e.g. a 3 kg dumbbell.
        assertEquals(RepCountDialog.enteredWeightLb("3", "KG"), RepCountDialog.loggedWeightLb("3", "KG", null))
        // A prefill outside what a set can be logged at isn't kept: the shown (coerced) number is converted.
        assertEquals(RepCountDialog.enteredWeightLb("90", "KG"), RepCountDialog.loggedWeightLb("90", "KG", 250.0))
    }

    @Test
    fun `the dialog drops the prefill's own weight once the weight box is edited, and keeps that across a rotation`() {
        val src = File("src/main/java/com/swonal/kiosk/ui/dialogs/RepCountDialog.kt").readText()
        assertTrue(src.contains("prefillLb.takeUnless { weightEdited }"))
        assertTrue(src.contains("replaceWeightOnNextDigit = false\n            weightEdited = true"))
        assertTrue(src.contains("outState.putBoolean(STATE_WEIGHT_EDITED, weightEdited)"))
        assertTrue(src.contains("weightEdited = savedInstanceState?.getBoolean(STATE_WEIGHT_EDITED, false) ?: false"))
    }

    @Test
    fun `the selected box's number and unit use the accent's text color, the other box the usual ones`() {
        // Unit tests can't build the dialog's views (no Robolectric), so this guards the source of refreshDraft.
        val src = File("src/main/java/com/swonal/kiosk/ui/dialogs/RepCountDialog.kt").readText()
        val from = src.indexOf("private fun refreshDraft()")
        val body = src.substring(from, src.indexOf("companion object", from))
        for (line in listOf(
            "draftDisplay.setTextColor(if (repsSelected) p.accentTextColor else p.textPrimary)",
            "repsUnitLabel?.setTextColor(if (repsSelected) p.accentTextColor else p.textMuted)",
            "weightDisplay?.setTextColor(if (editingWeight) p.accentTextColor else p.textPrimary)",
            "weightUnitLabel?.setTextColor(if (editingWeight) p.accentTextColor else p.textMuted)"
        )) {
            assertTrue(body.contains(line), "refreshDraft must set: $line")
        }
        // Log Set is off for a weight outside the range, and the range is shown.
        assertTrue(body.contains("val weightOk = weightDisplay == null || enteredWeightLb() != null"), body)
        assertTrue(body.contains("weightHint?.visibility"), body)
        assertTrue(body.contains("showsWeightHint(weightText, "), body)
    }
}
