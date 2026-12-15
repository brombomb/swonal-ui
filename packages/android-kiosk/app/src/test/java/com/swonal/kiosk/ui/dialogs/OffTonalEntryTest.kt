package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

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
}
