package com.swonal.kiosk.ui.dialogs

/** What a key does to [NumericKeypadDialog]'s typed number (no Android types, so it is JVM-tested). */
internal object KeypadDraft {
    /** Sets the number to 0. */
    const val CLEAR = "Clear"

    /** Removes the last character (0 when one is left). */
    const val BACKSPACE = "⌫"

    /** Decimal point, on keypads that allow one decimal digit. */
    const val DOT = "."

    /**
     * The number after [key] is pressed on [draft]. [startNew]: this is the first key on a keypad that
     * opened showing a value, and a digit (or, with [allowDecimal], a [DOT]) starts a new number
     * instead of adding to it; [CLEAR] and [BACKSPACE] act on the shown value as usual.
     */
    fun next(draft: String, key: String, allowDecimal: Boolean, maxDigits: Int, startNew: Boolean): String {
        val startsNumber = key.singleOrNull()?.isDigit() == true || (key == DOT && allowDecimal)
        val text = if (startNew && startsNumber) "0" else draft
        return when (key) {
            CLEAR -> "0"
            BACKSPACE -> if (text.length <= 1) "0" else text.dropLast(1)
            DOT -> {
                if (!allowDecimal || text.contains('.')) text
                else if (text.length < maxDigits - 1) "$text." else text
            }
            else -> {
                val dotIdx = text.indexOf('.')
                when {
                    dotIdx >= 0 && text.length - dotIdx > 1 -> text // max 1 decimal digit
                    text == "0" -> key
                    text.length < maxDigits -> text + key
                    else -> text
                }
            }
        }
    }
}

/**
 * The number a keypad shows: it opens on [initial], the first key may start a new number
 * ([KeypadDraft.next] `startNew`), and later keys edit it.
 */
internal class KeypadEntry(initial: String, private val allowDecimal: Boolean, private val maxDigits: Int) {
    var text: String = initial
        private set

    private var keyPressed = false

    /** Applies [key] and returns the new [text]. */
    fun press(key: String): String {
        text = KeypadDraft.next(text, key, allowDecimal, maxDigits, startNew = !keyPressed)
        keyPressed = true
        return text
    }

    /**
     * Whether [value] is the number the lifter typed: a key was pressed and [text] reads [value]. Not the value it
     * opened on untouched, nor a preset for another number (presets never write into [text]).
     */
    fun isTyped(value: Double): Boolean = keyPressed && text.toDoubleOrNull() == value

    /**
     * Whether the keypad closes after [value] was chosen: always when [set]. When held ([set] false), unless [value]
     * is the number the lifter typed ([isTyped]) and the lifter shown is still the one it opened for ([sameLifter]:
     * the keypad's unit is theirs). The opening draft (possibly a previous lifter's load), a preset, and a number
     * typed for a lifter no longer shown close; only a number typed for the lifter shown stays.
     */
    fun closesOn(value: Double, set: Boolean, sameLifter: Boolean): Boolean = set || !sameLifter || !isTyped(value)
}
