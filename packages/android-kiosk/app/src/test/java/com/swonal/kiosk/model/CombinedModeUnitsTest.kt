package com.swonal.kiosk.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** The [Units] mode helpers read a combined mode's weight part, and give every existing mode what they gave before. */
class CombinedModeUnitsTest {

    /** Mode -> (takes a modifier, default %, max %), as the helpers answered before combined modes existed. */
    private val existing: Map<String, Triple<Boolean, Int, Int>> =
        mapOf(
            "standard" to Triple(false, 0, 0),
            "spotter" to Triple(false, 0, 0),
            "burnout" to Triple(false, 0, 0),
            "eccentric" to Triple(true, 25, 60),
            "chains" to Triple(true, 25, 100),
            "smart_flex" to Triple(true, 25, 60),
            "CHAINS" to Triple(true, 25, 100),
            "Spotter" to Triple(false, 0, 0),
            "bogus" to Triple(false, 0, 0),
            "" to Triple(false, 0, 0)
        ) + Units.EXPERIMENTAL_DYNAMIC_MODES.associateWith { Triple(true, 25, 60) }

    /** Each combined mode, and strings that are not one (they get nothing, like any unknown mode). */
    private val combined: Map<String, Triple<Boolean, Int, Int>> = mapOf(
        "eccentric+spotter" to Triple(true, 25, 60),
        "eccentric+burnout" to Triple(true, 25, 60),
        "chains+spotter" to Triple(true, 25, 100),
        "chains+burnout" to Triple(true, 25, 100),
        "smart_flex+spotter" to Triple(true, 25, 60),
        "smart_flex+burnout" to Triple(true, 25, 60),
        "CHAINS+BURNOUT" to Triple(true, 25, 100),
        "perturbation+spotter" to Triple(false, 0, 0),
        "standard+spotter" to Triple(false, 0, 0),
        "chains+burnout+spotter" to Triple(false, 0, 0)
    )

    private fun assertHelpers(expected: Map<String, Triple<Boolean, Int, Int>>) {
        for ((mode, want) in expected) {
            val (supports, defaultPct, maxPct) = want
            assertEquals(supports, Units.modeSupportsModifier(mode), mode)
            assertEquals(defaultPct, Units.dynamicModeDefaultPct(mode), mode)
            assertEquals(maxPct, Units.maxModifierPctForMode(mode), mode)
            assertEquals(maxPct, Units.effectiveModifierPct(mode, 150), mode)
            assertEquals(if (maxPct == 0) 0 else 5, Units.clampModifierPctForMode(mode, 1), mode)
            assertEquals(maxPct, Units.clampModifierPctForMode(mode, 150), mode)
            assertEquals(if (supports) 80 else 0, Units.routineItemModifierPct(mode, 80), mode)
            assertEquals(if (supports) defaultPct else 0, Units.routineModifierPctForModeChange(mode, 0), mode)
            assertEquals(minOf(80, maxPct), Units.routineModifierPctForModeChange(mode, 80), mode)
        }
    }

    @Test
    fun `every existing mode keeps its modifier rules`() = assertHelpers(existing)

    @Test
    fun `a combined mode has its weight mode's modifier rules`() = assertHelpers(combined)

    @Test
    fun `a combined mode's added load and weight ceiling are its weight mode's`() {
        assertEquals(25.0, Units.calculateDynamicAddedWeightLb(100.0, "chains+burnout", 25), 0.001)
        assertEquals(Units.calculateDynamicAddedWeightLb(100.0, "chains", 90), Units.calculateDynamicAddedWeightLb(100.0, "chains+spotter", 90), 0.001)
        assertEquals(30.0, Units.calculateDynamicAddedWeightLb(50.0, "eccentric+spotter", 90), 0.001)
        assertEquals(0.0, Units.calculateDynamicAddedWeightLb(100.0, "burnout", 25), 0.001)
        // 200 lb max: the base stays 180 and the weight mode's extra is trimmed to 11% (Tonal's own rule).
        assertEquals(180.0, Units.clampWeightForDynamicMode(180.0, "smart_flex+burnout", 60), 0.001)
        assertEquals(11, Units.capModifierPct(180.0, "smart_flex+burnout", 60))
        assertEquals(11, Units.capModifierPct(180.0, "eccentric+spotter", 90))
        assertEquals(11, Units.capModifierPct(180.0, "chains+burnout", 100))
        assertEquals(Units.capModifierPct(150.0, "chains", 100), Units.capModifierPct(150.0, "chains+burnout", 100))
        assertEquals(180.0, Units.clampWeightForDynamicMode(180.0, "spotter", 60), 0.001)
        // Not a combined mode: no modifier, so nothing to trim (the daemon refuses the mode itself).
        assertEquals(180.0, Units.clampWeightForDynamicMode(180.0, "perturbation+spotter", 60), 0.001)
    }

    @Test
    fun `a combined mode offers its weight mode's percent steps`() {
        for (mode in ModeCombos.COMPOSITE_MODES) {
            val weight = ModeCombos.weightPart(mode)
            assertEquals(Units.routineModifierPctSteps(weight), Units.routineModifierPctSteps(mode), mode)
            assertEquals(Units.nextRoutineModifierPct(weight, 60), Units.nextRoutineModifierPct(mode, 60), mode)
        }
        assertEquals(70, Units.nextRoutineModifierPct("chains+burnout", 60))
        assertEquals(5, Units.nextRoutineModifierPct("eccentric+burnout", 60))
    }

    @Test
    fun `a combined mode is never experimental`() {
        for (mode in ModeCombos.COMPOSITE_MODES) assertFalse(Units.isExperimentalMode(mode), mode)
    }

    @Test
    fun `routine modes list the combined modes after every existing one`() {
        assertEquals(
            listOf(
                "standard", "chains", "eccentric", "spotter", "burnout", "smart_flex",
                "bell_eccentric", "reverse_chains_eccentric", "chains_eccentric", "quadratic_eccentric",
                "perturbation", "reverse_chains", "eccentric_reduction",
                "eccentric+spotter", "eccentric+burnout", "chains+spotter", "chains+burnout",
                "smart_flex+spotter", "smart_flex+burnout"
            ),
            Units.ROUTINE_MODES
        )
        assertEquals(listOf("standard", "chains", "eccentric", "spotter", "burnout", "smart_flex"), Units.BASE_DYNAMIC_MODES)
    }
}
