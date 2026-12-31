package com.swonal.kiosk.ui.views

import com.swonal.kiosk.history.MuscleReadiness
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.theme.SwonalThemeTokens
import com.swonal.kiosk.ui.history.BodyMapPaths
import com.swonal.kiosk.ui.views.MuscleFocusMapRules.RegionState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MuscleFocusMapRulesTest {

    private fun exercise(
        muscleGroup: String = "Chest",
        muscleGroups: List<String> = emptyList(),
        profile: MuscleReadiness.MuscleProfile? = null
    ) = Exercise(
        id = "ex-1",
        name = "Test Exercise",
        muscleGroup = muscleGroup,
        muscleGroups = muscleGroups,
        muscleProfile = profile
    )

    private fun readiness(vararg entries: Pair<String, Double>) = MuscleReadiness.Estimate(
        modelVersion = MuscleReadiness.VERSION,
        muscles = entries.map { (group, exposure) ->
            MuscleReadiness.Muscle(
                group = group,
                weightedSets = exposure,
                recentWeightedSets = exposure,
                recentExposure = exposure,
                lastTrainedMs = 1_000L,
                inferredSets = 0
            )
        },
        volumeLb = 1000.0
    )

    @Test
    fun `normalizes canonical anatomical names and broad aliases`() {
        assertEquals(listOf("Pecs"), MuscleFocusMapRules.normalizeMuscleGroup("  pecs "))
        assertEquals(listOf("Pecs"), MuscleFocusMapRules.normalizeMuscleGroup("Chest"))
        assertEquals(listOf("Front delts", "Side delts", "Rear delts"), MuscleFocusMapRules.normalizeMuscleGroup("Shoulders"))
        assertEquals(listOf("Abs", "Obliques"), MuscleFocusMapRules.normalizeMuscleGroup("Core"))
        assertEquals(listOf("Lats", "Mid back", "Upper traps"), MuscleFocusMapRules.normalizeMuscleGroup("Back"))
        assertEquals(listOf("Quads", "Glutes", "Hamstrings", "Calves"), MuscleFocusMapRules.normalizeMuscleGroup("Legs"))
        assertEquals(listOf("Glutes", "Hamstrings", "Calves"), MuscleFocusMapRules.normalizeMuscleGroup("Legs / Posterior"))
        assertEquals(emptyList<String>(), MuscleFocusMapRules.normalizeMuscleGroup(""))
        assertEquals(emptyList<String>(), MuscleFocusMapRules.normalizeMuscleGroup("   "))
        assertEquals(emptyList<String>(), MuscleFocusMapRules.normalizeMuscleGroup("Cardio Unknown"))
        assertEquals(emptyList<String>(), MuscleFocusMapRules.normalizeMuscleGroup(null))
    }

    @Test
    fun `resolves primary and secondary from muscleProfile with primary excluding secondary`() {
        val ex = exercise(
            muscleGroup = "Chest",
            profile = MuscleReadiness.MuscleProfile(
                primary = listOf("Pecs", "Front delts"),
                secondary = listOf("Triceps", "Pecs")
            )
        )
        val focus = MuscleFocusMapRules.resolveExerciseFocus(ex)
        assertEquals(setOf("Pecs", "Front delts"), focus.primary)
        assertEquals(setOf("Triceps"), focus.secondary)
    }

    @Test
    fun `falls back to muscleGroups and muscleGroup for custom exercises without muscleProfile`() {
        val ex = exercise(
            muscleGroup = "Chest",
            muscleGroups = listOf("Chest", "Arms", "Shoulders"),
            profile = null
        )
        val focus = MuscleFocusMapRules.resolveExerciseFocus(ex)
        assertEquals(setOf("Pecs"), focus.primary)
        assertEquals(setOf("Biceps", "Triceps", "Forearms", "Front delts", "Side delts", "Rear delts"), focus.secondary)

        val legacy = exercise(muscleGroup = "Core", muscleGroups = emptyList(), profile = null)
        val legacyFocus = MuscleFocusMapRules.resolveExerciseFocus(legacy)
        assertEquals(setOf("Abs", "Obliques"), legacyFocus.primary)
        assertTrue(legacyFocus.secondary.isEmpty())
    }

    @Test
    fun `primary and secondary focus take precedence over fatigue tiers`() {
        val ex = exercise(
            muscleGroup = "Chest",
            profile = MuscleReadiness.MuscleProfile(
                primary = listOf("Pecs"),
                secondary = listOf("Triceps")
            )
        )
        val est = readiness(
            "Pecs" to 4.5,       // high fatigue, overridden by PRIMARY
            "Triceps" to 3.5,    // high fatigue, overridden by SECONDARY
            "Quads" to 3.2,      // FATIGUE_HIGH
            "Lats" to 1.5,       // FATIGUE_MID
            "Calves" to 0.4,     // FATIGUE_LOW
            "Biceps" to 0.0      // NEUTRAL
        )
        val states = MuscleFocusMapRules.resolveRegionStates(ex, est)
        assertEquals(BodyMapPaths.MUSCLES.size, states.size)
        assertEquals(RegionState.PRIMARY, states["Pecs"])
        assertEquals(RegionState.SECONDARY, states["Triceps"])
        assertEquals(RegionState.FATIGUE_HIGH, states["Quads"])
        assertEquals(RegionState.FATIGUE_MID, states["Lats"])
        assertEquals(RegionState.FATIGUE_LOW, states["Calves"])
        assertEquals(RegionState.NEUTRAL, states["Biceps"])
    }

    @Test
    fun `handles null or unknown exercise safely without throwing`() {
        val nullStates = MuscleFocusMapRules.resolveRegionStates(null, null)
        assertEquals(BodyMapPaths.MUSCLES.size, nullStates.size)
        assertTrue(nullStates.values.all { it == RegionState.NEUTRAL })
        assertEquals("Muscle focus map", MuscleFocusMapRules.description(null, null))

        val unknown = exercise(muscleGroup = "Mystery Tag", muscleGroups = listOf("Mystery Tag"), profile = null)
        val unknownStates = MuscleFocusMapRules.resolveRegionStates(unknown, readiness("Glutes" to 2.0))
        assertEquals(RegionState.FATIGUE_MID, unknownStates["Glutes"])
        assertEquals(RegionState.NEUTRAL, unknownStates["Pecs"])
    }

    @Test
    fun `theme colors distinguish primary, secondary, fatigue, and neutral in both dark and light modes`() {
        for (mode in listOf("dark", "light")) {
            val palette = SwonalThemeTokens.resolve(mode, "#00F0FF")
            val colors = MuscleFocusMapRules.colors(palette)
            assertNotEquals(colors.primaryFill, colors.secondaryFill)
            assertNotEquals(colors.primaryFill, colors.neutralFill)
            assertNotEquals(colors.secondaryFill, colors.neutralFill)
            assertNotEquals(colors.fatigueHighFill, colors.primaryFill)
        }
    }
}
