package com.swonal.kiosk.ui

import com.swonal.kiosk.model.Units
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The mode panel's wording: what each mode does to the load, and nothing the kiosk doesn't know. */
class ModeWordingTest {

    @Test
    fun `Eccentric Reduction's modifier row says it takes load away`() {
        assertEquals("ECCENTRIC REDUCTION LESS LOAD", ModeWording.modifierLabel("eccentric_reduction"))
        assertEquals("-25% (-10 lb)", ModeWording.modifierValue("eccentric_reduction", 25, "10", "lb"))
        assertEquals(
            "Experimental: Eccentric Reduction — Reduces resistance during the lowering phase (-25%)",
            ModeWording.description("eccentric_reduction", 25)
        )
    }

    @Test
    fun `every other modifier mode's row says it adds load`() {
        val labels = mapOf(
            "eccentric" to "ECCENTRIC EXTRA LOAD",
            "chains" to "CHAINS EXTRA LOAD",
            "smart_flex" to "SMART FLEX EXTRA LOAD",
            "bell_eccentric" to "BELL ECCENTRIC EXTRA LOAD",
            "reverse_chains_eccentric" to "REVERSE CHAINS ECCENTRIC EXTRA LOAD",
            "chains_eccentric" to "CHAINS ECCENTRIC EXTRA LOAD",
            "quadratic_eccentric" to "QUADRATIC ECCENTRIC EXTRA LOAD",
            "perturbation" to "PERTURBATION EXTRA LOAD",
            "reverse_chains" to "REVERSE CHAINS EXTRA LOAD"
        )
        // Every mode with a modifier row but the one that reduces.
        assertEquals(
            (setOf("eccentric", "chains", "smart_flex") + Units.EXPERIMENTAL_DYNAMIC_MODES) - "eccentric_reduction",
            labels.keys
        )
        labels.forEach { (mode, label) ->
            assertTrue(Units.modeSupportsModifier(mode), mode)
            assertEquals(label, ModeWording.modifierLabel(mode))
            assertEquals("+30% (+12 kg)", ModeWording.modifierValue(mode, 30, "12", "kg"))
        }
    }

    @Test
    fun `a 0% modifier shows no sign`() {
        assertEquals("0% (0 lb)", ModeWording.modifierValue("eccentric_reduction", 0, "0", "lb"))
        assertEquals("0% (0 lb)", ModeWording.modifierValue("chains", 0, "0", "lb"))
        assertEquals(
            "Experimental: Eccentric Reduction — Reduces resistance during the lowering phase (0%)",
            ModeWording.description("eccentric_reduction", 0)
        )
    }

    @Test
    fun `Smart Flex says how much it adds, not where in the rep`() {
        val text = ModeWording.description("smart_flex", 40)
        assertEquals("Smart Flex — Adds up to +40% extra load through the rep", text)
        assertFalse("strongest" in text.lowercase())
    }

    @Test
    fun `the other modes keep their descriptions`() {
        assertEquals("Eccentric — Adds +25% extra load during the lowering phase", ModeWording.description("eccentric", 25))
        assertEquals("Chains — Progressively adds up to +80% as you extend the cables", ModeWording.description("chains", 80))
        assertEquals("Standard — Constant resistance through the full range of motion", ModeWording.description("standard", 0))
        assertEquals("Standard — Constant resistance through the full range of motion", ModeWording.description("unknown", 0))
    }

    @Test
    fun `a combined mode says what its weight mode adds, never the Standard text, then what its assist does`() {
        val eccentric = "Eccentric — Adds +25% extra load during the lowering phase"
        val chains = "Chains — Progressively adds up to +80% as you extend the cables"
        val smartFlex = "Smart Flex — Adds up to +40% extra load through the rep"
        assertEquals("$eccentric • Spotter: may lighten if you stall", ModeWording.description("eccentric+spotter", 25))
        assertEquals("$eccentric • Burnout: may lighten as you fatigue", ModeWording.description("eccentric+burnout", 25))
        assertEquals("$chains • Spotter: may lighten if you stall", ModeWording.description("chains+spotter", 80))
        assertEquals("$chains • Burnout: may lighten as you fatigue", ModeWording.description("chains+burnout", 80))
        assertEquals("$smartFlex • Spotter: may lighten if you stall", ModeWording.description("smart_flex+spotter", 40))
        assertEquals("$smartFlex • Burnout: may lighten as you fatigue", ModeWording.description("smart_flex+burnout", 40))
        assertEquals("CHAINS EXTRA LOAD", ModeWording.modifierLabel("chains+spotter"))
        assertEquals("SMART FLEX EXTRA LOAD", ModeWording.modifierLabel("smart_flex+burnout"))
        // Single Spotter / Burnout and strings that are not a combined mode keep their own text.
        assertEquals("Spotter — Automatically reduces weight if you slow down or stall mid-rep", ModeWording.description("spotter", 0))
        assertEquals("Standard — Constant resistance through the full range of motion", ModeWording.description("perturbation+spotter", 25))
    }

    @Test
    fun `dialBadge produces compact single-line strings with proper signs for all modifier modes`() {
        val modes = listOf(
            "eccentric" to "+25% ECC",
            "chains" to "+25% CHAINS",
            "smart_flex" to "+25% FLEX",
            "bell_eccentric" to "+25% BELL+ECC",
            "reverse_chains_eccentric" to "+25% REV CH+",
            "chains_eccentric" to "+25% CH+ECC",
            "quadratic_eccentric" to "+25% QUAD+ECC",
            "perturbation" to "+25% PERTURB",
            "reverse_chains" to "+25% REV CH",
            "eccentric_reduction" to "-25% ECC RED",
            "chains+spotter" to "+25% CHAINS",
            "eccentric+burnout" to "+25% ECC"
        )
        for ((mode, expected) in modes) {
            val badge = ModeWording.dialBadge(mode, 25)
            assertEquals(expected, badge, mode)
            assertTrue(badge.length <= 14, "Badge too long for 112dp weight dial slot: $badge")
            assertFalse('_' in badge, "Raw underscore in user-facing dial badge: $badge")
        }
    }
}
