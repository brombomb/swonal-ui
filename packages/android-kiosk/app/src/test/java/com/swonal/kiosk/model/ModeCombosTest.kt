package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class ModeCombosTest {

    private val composites = listOf(
        "eccentric+spotter", "eccentric+burnout",
        "chains+spotter", "chains+burnout",
        "smart_flex+spotter", "smart_flex+burnout"
    )

    /** Every mode string that existed before combined modes. */
    private val singleModes = Units.BASE_DYNAMIC_MODES + Units.EXPERIMENTAL_DYNAMIC_MODES

    @Test
    fun `the lists hold exactly the weight modes, the assists and the six combined modes in order`() {
        assertEquals(listOf("standard", "eccentric", "chains", "smart_flex"), ModeCombos.WEIGHT_MODES)
        assertEquals(listOf("spotter", "burnout"), ModeCombos.ASSISTS)
        assertEquals(composites, ModeCombos.COMPOSITE_MODES)
    }

    @Test
    fun `a combined mode splits into its weight part and its assist, in any case`() {
        assertEquals("chains", ModeCombos.weightPart("chains+burnout"))
        assertEquals("burnout", ModeCombos.assistPart("chains+burnout"))
        assertEquals("smart_flex", ModeCombos.weightPart("SMART_FLEX+Spotter"))
        assertEquals("spotter", ModeCombos.assistPart("SMART_FLEX+Spotter"))
        for (mode in composites) {
            assertTrue(ModeCombos.isComposite(mode), mode)
            assertEquals(mode, ModeCombos.weightPart(mode) + "+" + ModeCombos.assistPart(mode))
        }
    }

    @Test
    fun `a single Spotter or Burnout is Standard with that assist, not a combined mode`() {
        for ((mode, assist) in listOf("spotter" to "spotter", "burnout" to "burnout", "BURNOUT" to "burnout")) {
            assertEquals("standard", ModeCombos.weightPart(mode), mode)
            assertEquals(assist, ModeCombos.assistPart(mode), mode)
            assertFalse(ModeCombos.isComposite(mode), mode)
        }
    }

    @Test
    fun `every other existing mode is its own weight part with no assist, as before`() {
        for (mode in singleModes - setOf("spotter", "burnout")) {
            assertEquals(mode, ModeCombos.weightPart(mode), mode)
            assertEquals(mode, ModeCombos.weightPart(mode.uppercase(Locale.US)), mode)
            assertNull(ModeCombos.assistPart(mode), mode)
            assertFalse(ModeCombos.isComposite(mode), mode)
        }
    }

    @Test
    fun `strings that are not one of the six combined modes are never split`() {
        val notCombined = listOf(
            "standard+spotter", "perturbation+spotter", "chains_eccentric+burnout", "chains+burnout+spotter",
            "chains+", "+burnout", "spotter+chains", "chains+bogus", " chains+burnout", "chains + burnout", "bogus", ""
        )
        for (mode in notCombined) {
            assertEquals(mode.lowercase(Locale.US), ModeCombos.weightPart(mode), mode)
            assertNull(ModeCombos.assistPart(mode), mode)
            assertFalse(ModeCombos.isComposite(mode), mode)
        }
    }

    @Test
    fun `compose writes the canonical lowercase string and Standard with an assist as the assist alone`() {
        assertEquals("chains+burnout", ModeCombos.compose("chains", "burnout"))
        assertEquals("smart_flex+spotter", ModeCombos.compose("SMART_FLEX", "Spotter"))
        assertEquals("spotter", ModeCombos.compose("standard", "spotter"))
        assertEquals("burnout", ModeCombos.compose("STANDARD", "BURNOUT"))
        assertEquals("standard", ModeCombos.compose("standard", null))
        assertEquals("eccentric", ModeCombos.compose("Eccentric", null))
        assertEquals("perturbation", ModeCombos.compose("PERTURBATION", null))
    }

    @Test
    fun `compose refuses an assist with an experimental or unknown mode, and an unknown assist`() {
        for (experimental in Units.EXPERIMENTAL_DYNAMIC_MODES) {
            assertThrows(IllegalArgumentException::class.java) { ModeCombos.compose(experimental, "spotter") }
        }
        assertThrows(IllegalArgumentException::class.java) { ModeCombos.compose("bogus", "burnout") }
        assertThrows(IllegalArgumentException::class.java) { ModeCombos.compose("chains+spotter", "burnout") }
        assertThrows(IllegalArgumentException::class.java) { ModeCombos.compose("spotter", "burnout") }
        assertThrows(IllegalArgumentException::class.java) { ModeCombos.compose("chains", "bogus") }
        assertThrows(IllegalArgumentException::class.java) { ModeCombos.compose("chains", "") }
    }

    @Test
    fun `composing a mode's parts gives the mode back`() {
        for (mode in singleModes + composites) {
            assertEquals(mode, ModeCombos.compose(ModeCombos.weightPart(mode), ModeCombos.assistPart(mode)), mode)
        }
    }

    @Test
    fun `labels name both parts of a combined mode and keep every other mode's words`() {
        assertEquals("Chains + Burnout", ModeCombos.label("chains+burnout"))
        assertEquals("Smart Flex + Spotter", ModeCombos.label("SMART_FLEX+SPOTTER"))
        assertEquals("Eccentric + Burnout", ModeCombos.label(" eccentric+burnout "))
        assertEquals("Spotter", ModeCombos.label("spotter"))
        assertEquals("Standard", ModeCombos.label("standard"))
        assertEquals("Smart Flex", ModeCombos.label("smart_flex"))
        assertEquals("Chains Eccentric", ModeCombos.label("chains_eccentric"))
        // Not one of the six: its own words, as before.
        assertEquals("Perturbation+spotter", ModeCombos.label("perturbation+spotter"))
        assertEquals("Wave Load", ModeCombos.label("WAVE_LOAD"))
        assertEquals("  ", ModeCombos.label("  "))
    }
}
