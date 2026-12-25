package com.swonal.kiosk.ui.views

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [dialTapAction]: what a tap on the load dial does, with and without motor status. */
class DialTapActionTest {

    @Test
    fun `a press begun on TAP WEIGHT OFF stays WEIGHT OFF when frames come back before it ends`() {
        // Fresh frames read the weight off before the finger lifts: that must not become an engage.
        assertEquals(DialTap.WEIGHT_OFF, dialTapAction(startedForWeightOff = true, statusUnknown = false, weightEnabled = false, editTap = false))
        assertEquals(DialTap.WEIGHT_OFF, dialTapAction(startedForWeightOff = true, statusUnknown = false, weightEnabled = true, editTap = false))
    }

    @Test
    fun `with no motor status every tap is WEIGHT OFF`() {
        // Status lost during the press, the last frame read off, the tap ended on the number: still WEIGHT OFF.
        assertEquals(DialTap.WEIGHT_OFF, dialTapAction(startedForWeightOff = false, statusUnknown = true, weightEnabled = false, editTap = true))
        assertEquals(DialTap.WEIGHT_OFF, dialTapAction(startedForWeightOff = false, statusUnknown = true, weightEnabled = true, editTap = false))
    }

    @Test
    fun `with motor status a tap toggles, or opens the keypad on the number with the weight off`() {
        assertEquals(DialTap.TOGGLE, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = false, editTap = false))
        assertEquals(DialTap.TOGGLE, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = true, editTap = false))
        assertEquals(DialTap.EDIT_WEIGHT, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = false, editTap = true))
        // Weight on: the number is WEIGHT OFF's target too, never the keypad.
        assertEquals(DialTap.TOGGLE, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = true, editTap = true))
    }

    @Test
    fun `off the Tonal the number is the move's target, not the keypad, and WEIGHT OFF still wins`() {
        // The tap is the toggle, which the repository refuses there with its message.
        assertEquals(DialTap.TOGGLE, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = false, editTap = true, offTonal = true))
        assertEquals(DialTap.TOGGLE, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = false, editTap = false, offTonal = true))
        assertEquals(DialTap.TOGGLE, dialTapAction(startedForWeightOff = false, statusUnknown = false, weightEnabled = true, editTap = true, offTonal = true))
        assertEquals(DialTap.WEIGHT_OFF, dialTapAction(startedForWeightOff = false, statusUnknown = true, weightEnabled = false, editTap = true, offTonal = true))
        assertEquals(DialTap.WEIGHT_OFF, dialTapAction(startedForWeightOff = true, statusUnknown = false, weightEnabled = false, editTap = true, offTonal = true))
    }
}
