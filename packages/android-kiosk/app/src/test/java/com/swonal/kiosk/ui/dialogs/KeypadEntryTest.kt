package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class KeypadEntryTest {

    private val clear = KeypadDraft.CLEAR
    private val back = KeypadDraft.BACKSPACE
    private val dot = KeypadDraft.DOT

    /** Opens a keypad on [initial], presses [keys] in order and returns the shown number after each key. */
    private fun type(
        initial: String,
        vararg keys: String,
        allowDecimal: Boolean = false,
        maxDigits: Int = 5
    ): List<String> {
        val entry = KeypadEntry(initial, allowDecimal, maxDigits)
        return keys.map { key ->
            val shown = entry.press(key)
            assertEquals(shown, entry.text)
            shown
        }
    }

    @Test
    fun `it shows the value it opened on until a key is pressed`() {
        assertEquals("45", KeypadEntry("45", allowDecimal = false, maxDigits = 5).text)
        assertEquals("20.5", KeypadEntry("20.5", allowDecimal = true, maxDigits = 5).text)
        assertEquals("", KeypadEntry("", allowDecimal = false, maxDigits = 5).text)
    }

    @Test
    fun `the first digit replaces the opened value and later digits add to it`() {
        // Main weight keypad on 45: 5 is 5, not 455
        assertEquals(listOf("5", "50"), type("45", "5", "0"))
        assertEquals(listOf("1", "13", "135"), type("45", "1", "3", "5"))
        // A timer opened on 0 (Off)
        assertEquals(listOf("7"), type("0", "7"))
    }

    @Test
    fun `in kg, a first point starts 0 point and a first digit replaces a decimal value`() {
        assertEquals(listOf("0.", "0.5"), type("20.5", dot, "5", allowDecimal = true))
        assertEquals(listOf("3", "30"), type("20.5", "3", "0", allowDecimal = true))
    }

    @Test
    fun `backspace and Clear edit the shown value and count as the first key`() {
        assertEquals(listOf("4", "45"), type("45", back, "5"))
        assertEquals(listOf("0", "5"), type("45", clear, "5"))
    }

    @Test
    fun `an empty draft (an AUTO step) takes digits`() {
        assertEquals(listOf("1", "13"), type("", "1", "3"))
    }

    @Test
    fun `maxDigits still holds after the first key`() {
        assertEquals(listOf("1", "12", "123", "123"), type("90", "1", "2", "3", "4", maxDigits = 3))
        assertEquals(listOf("6", "60", "60"), type("15", "6", "0", "0", maxDigits = 2))
    }
}
