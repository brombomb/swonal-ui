package com.swonal.kiosk.ui.dialogs

import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.Units
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RoutineStepModesTest {

    private fun weightTaps(start: String, taps: Int, experimental: Boolean = false): List<String> =
        generateSequence(start) { RoutineStepModes.nextWeightMode(it, experimental) }.take(taps + 1).toList()

    private fun assistTaps(start: String, taps: Int): List<String> =
        generateSequence(start) { RoutineStepModes.nextAssistMode(it) }.take(taps + 1).toList()

    @Test
    fun `weight modes are the four that take an assist, then the experimental ones when on`() {
        assertEquals(listOf("standard", "chains", "eccentric", "smart_flex"), RoutineStepModes.weightModes(false))
        assertEquals(
            listOf("standard", "chains", "eccentric", "smart_flex") + Units.EXPERIMENTAL_DYNAMIC_MODES,
            RoutineStepModes.weightModes(true)
        )
        // Every weight mode that takes an assist is offered, and only those before the experimental ones.
        assertEquals(ModeCombos.WEIGHT_MODES.toSet(), RoutineStepModes.weightModes(false).toSet())
    }

    @Test
    fun `a step without an assist cycles the weight modes as before, minus spotter and burnout`() {
        assertEquals(
            listOf("standard", "chains", "eccentric", "smart_flex", "standard"),
            weightTaps("standard", 4)
        )
    }

    @Test
    fun `the weight button keeps the assist`() {
        assertEquals(
            listOf("burnout", "chains+burnout", "eccentric+burnout", "smart_flex+burnout", "burnout"),
            weightTaps("burnout", 4)
        )
        assertEquals("eccentric+spotter", RoutineStepModes.nextWeightMode("CHAINS+SPOTTER", false))
    }

    @Test
    fun `stepping to an experimental mode turns the assist off`() {
        val experimental = Units.EXPERIMENTAL_DYNAMIC_MODES.toList()
        assertEquals(experimental.first(), RoutineStepModes.nextWeightMode("smart_flex+burnout", true))
        // Wrapping from the last experimental mode lands on Standard with no assist.
        assertEquals("standard", RoutineStepModes.nextWeightMode(experimental.last(), true))
    }

    @Test
    fun `a mode the builder doesn't offer steps to standard`() {
        assertEquals("standard", RoutineStepModes.nextWeightMode("bell_eccentric", false))
        assertEquals("standard", RoutineStepModes.nextWeightMode("mystery_mode", false))
        assertEquals("standard", RoutineStepModes.nextWeightMode("standard+spotter", false))
    }

    @Test
    fun `the assist button cycles off, spotter, burnout and keeps the weight mode`() {
        assertEquals(listOf("chains", "chains+spotter", "chains+burnout", "chains"), assistTaps("chains", 3))
        assertEquals(listOf("standard", "spotter", "burnout", "standard"), assistTaps("standard", 3))
        assertEquals("smart_flex+burnout", RoutineStepModes.nextAssistMode("SMART_FLEX+SPOTTER"))
    }

    @Test
    fun `legacy spotter and burnout steps read as standard with that assist`() {
        assertTrue(RoutineStepModes.takesAssist("spotter"))
        assertEquals("STANDARD", RoutineStepModes.weightLabel("spotter"))
        assertEquals("SPOTTER", RoutineStepModes.assistLabel("spotter"))
        assertEquals("STANDARD", RoutineStepModes.weightLabel("BURNOUT"))
        assertEquals("BURNOUT", RoutineStepModes.assistLabel("BURNOUT"))
        assertEquals("standard", RoutineStepModes.nextAssistMode("burnout"))
    }

    @Test
    fun `an experimental or unknown mode takes no assist and keeps its own value`() {
        for (mode in Units.EXPERIMENTAL_DYNAMIC_MODES + "mystery_mode" + "Standard+Spotter") {
            assertFalse(RoutineStepModes.takesAssist(mode), mode)
            assertEquals(mode, RoutineStepModes.nextAssistMode(mode), mode)
            assertEquals("ASSIST OFF", RoutineStepModes.assistLabel(mode), mode)
        }
    }

    @Test
    fun `labels show each part`() {
        assertEquals("SMART FLEX", RoutineStepModes.weightLabel("smart_flex+burnout"))
        assertEquals("BURNOUT", RoutineStepModes.assistLabel("smart_flex+burnout"))
        assertEquals("CHAINS", RoutineStepModes.weightLabel("chains"))
        assertEquals("ASSIST OFF", RoutineStepModes.assistLabel("chains"))
        // An experimental or unknown mode keeps the label it had before.
        assertEquals("REVERSE CHAINS ECCENTRIC", RoutineStepModes.weightLabel("reverse_chains_eccentric"))
        assertEquals("MYSTERY MODE", RoutineStepModes.weightLabel("Mystery_Mode"))
    }

    @Test
    fun `a chains step at 80 percent keeps it through every assist tap`() {
        // The assist button sets only the mode (RoutineBuilderModifierPctSourceTest); each mode it
        // steps to still saves, loads and shows the 80% chains step's %.
        for (mode in assistTaps("chains", 3)) {
            assertTrue(Units.modeSupportsModifier(mode), mode)
            assertEquals(80, Units.routineItemModifierPct(mode, 80), mode)
            assertEquals(80, Units.effectiveModifierPct(mode, 80), mode)
            assertEquals(90, Units.nextRoutineModifierPct(mode, 80), mode)
        }
    }

    @Test
    fun `screen reader text names each part in words`() {
        assertEquals("Weight mode: Smart Flex. Tap to change.", RoutineStepModes.weightDescription("smart_flex+burnout"))
        assertEquals("Assistive mode: Burnout. Tap to change.", RoutineStepModes.assistDescription("smart_flex+burnout"))
        assertEquals("Weight mode: Standard. Tap to change.", RoutineStepModes.weightDescription("spotter"))
        assertEquals("Assistive mode: Spotter. Tap to change.", RoutineStepModes.assistDescription("spotter"))
        assertEquals("Assistive mode: Off. Tap to change.", RoutineStepModes.assistDescription("chains"))
        assertEquals(
            "Assistive mode: not available in this weight mode.",
            RoutineStepModes.assistDescription("bell_eccentric")
        )
    }

    @Test
    fun `the weight button sets the percent for the new weight mode, assist or not`() {
        val eccentric = RoutineStepModes.nextWeightMode("chains+burnout", false)
        assertEquals("eccentric+burnout", eccentric)
        assertEquals(60, Units.routineModifierPctForModeChange(eccentric, 80))
        val standard = RoutineStepModes.nextWeightMode("smart_flex+burnout", false)
        assertEquals("burnout", standard)
        assertEquals(0, Units.routineModifierPctForModeChange(standard, 40))
    }
}
