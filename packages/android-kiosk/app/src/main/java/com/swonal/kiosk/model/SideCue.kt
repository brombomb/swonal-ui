package com.swonal.kiosk.model

/**
 * Which side of a one-side move comes now, said where the lifter looks: on the log button and on the
 * load dial. A null side (any other move) changes nothing. Pure: no Android.
 */
object SideCue {
    /**
     * The log button's label, or null for the usual one. [awaitingSwitch]: Side 1 is logged and its step
     * is still on screen ([SideStatus.awaitingSwitch]).
     */
    fun logLabel(side: Int?, awaitingSwitch: Boolean): String? = when {
        side == null -> null
        awaitingSwitch -> "Side $side Logged ✓"
        else -> "Log Side $side"
    }

    /** The Auto-Complete countdown on the button; with a side, no longer than the usual full label. */
    fun countdownLabel(side: Int?, seconds: Int): String =
        if (side == null) "Logging set in ${seconds}s" else "Side $side logs in ${seconds}s"

    /**
     * The dial's note, or null for none: Side 2 is next and has no rep yet, or the logged Side 1 step is
     * waiting for the lifter to switch and tap Next ([PerSide.SIDE_1_DONE]).
     */
    fun dialNote(side: Int?, awaitingSwitch: Boolean, sideDone: Boolean, setReps: Int): String? = when {
        side == null -> null
        awaitingSwitch -> "SWITCH, TAP NEXT"
        side == 2 && !sideDone && setReps == 0 -> "NOW SIDE 2"
        else -> null
    }

    /** [note] as the dial shows it: only with the weight known to be off. */
    fun shownNote(note: String?, weightOn: Boolean, statusUnknown: Boolean): String? =
        note.takeUnless { weightOn || statusUnknown }
}
