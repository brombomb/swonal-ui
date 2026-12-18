package com.swonal.kiosk.ui.dialogs

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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
    fun `only a number the lifter typed counts as typed, never the value it opened on`() {
        val entry = KeypadEntry("150", allowDecimal = false, maxDigits = 5)
        // Opened on the dial's 150: submitting it, or a preset, typed nothing.
        assertFalse(entry.isTyped(150.0))
        assertFalse(entry.isTyped(95.0))
        entry.press("7")
        entry.press("0")
        assertTrue(entry.isTyped(70.0))
        // A preset tapped after typing isn't the number typed.
        assertFalse(entry.isTyped(95.0))
        // Typed back to the value it opened on: that is what the lifter typed.
        val retyped = KeypadEntry("150", allowDecimal = false, maxDigits = 5)
        listOf("1", "5", "0").forEach { retyped.press(it) }
        assertTrue(retyped.isTyped(150.0))
    }

    @Test
    fun `a held weight keeps the keypad open only on a number typed for the lifter still shown`() {
        val untouched = KeypadEntry("150", allowDecimal = false, maxDigits = 5)
        // Set (or answered as before): closes, typed or not.
        assertTrue(untouched.closesOn(150.0, set = true, sameLifter = true))
        // Held: the opening draft (a previous lifter's load) and a preset close; never left for the next tap.
        assertTrue(untouched.closesOn(150.0, set = false, sameLifter = true))
        assertTrue(untouched.closesOn(95.0, set = false, sameLifter = true))
        val typed = KeypadEntry("150", allowDecimal = false, maxDigits = 5)
        typed.press("7")
        typed.press("0")
        assertTrue(typed.closesOn(70.0, set = true, sameLifter = true))
        assertFalse(typed.closesOn(70.0, set = false, sameLifter = true))
        // A preset for another number isn't the number typed (one for the same number is the same call as a submit).
        assertTrue(typed.closesOn(95.0, set = false, sameLifter = true))
        // Typed before another lifter was shown: in that lifter's unit, so it closes.
        assertTrue(typed.closesOn(70.0, set = false, sameLifter = false))
        // KG, one decimal: the number shown is the number compared.
        val kg = KeypadEntry("68.5", allowDecimal = true, maxDigits = 5)
        listOf("3", "2", ".", "5").forEach { kg.press(it) }
        assertEquals("32.5", kg.text)
        assertFalse(kg.closesOn(32.5, set = false, sameLifter = true))
        // Cleared, then a preset: not the number typed. Cleared and typed again: it is.
        val cleared = KeypadEntry("150", allowDecimal = false, maxDigits = 5)
        cleared.press(clear)
        assertTrue(cleared.closesOn(150.0, set = false, sameLifter = true))
        listOf("1", "5", "0").forEach { cleared.press(it) }
        assertFalse(cleared.closesOn(150.0, set = false, sameLifter = true))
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
