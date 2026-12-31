package com.swonal.kiosk.ui.views

import com.swonal.kiosk.history.MuscleReadiness
import com.swonal.kiosk.model.ColorMath
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.theme.SwonalPalette
import com.swonal.kiosk.ui.history.BodyMapPaths
import com.swonal.kiosk.ui.history.BodyMapShading
import com.swonal.kiosk.ui.history.MuscleReadinessRules
import java.util.Locale

/**
 * Pure normalization, precedence, and shading rules for the workout screen's live muscle map
 * (exercise focus + recent fatigue). Mirrors `packages/server-app/src/client/src/utils/muscleFocusMap.ts`.
 */
object MuscleFocusMapRules {

    enum class RegionState {
        NEUTRAL,
        FATIGUE_LOW,
        FATIGUE_MID,
        FATIGUE_HIGH,
        SECONDARY,
        PRIMARY
    }

    data class ExerciseFocus(
        val primary: Set<String>,
        val secondary: Set<String>
    )

    data class MapColors(
        val body: Int,
        val outline: Int,
        val neutralFill: Int,
        val separator: Int,
        val primaryFill: Int,
        val primaryStroke: Int,
        val secondaryFill: Int,
        val secondaryStroke: Int,
        val fatigueLowFill: Int,
        val fatigueMidFill: Int,
        val fatigueHighFill: Int,
        val caption: Int
    )

    // Warm/amber/coral fatigue palette (distinct from accent highlight).
    const val FATIGUE_LOW_COLOR = 0xFFE2BE57.toInt()
    const val FATIGUE_MID_COLOR = 0xFFF39C3D.toInt()
    const val FATIGUE_HIGH_COLOR = 0xFFFA7899.toInt()

    private val canonicalByLower: Map<String, String> =
        BodyMapPaths.MUSCLES.associateBy { it.lowercase(Locale.US) }

    private val groupAliases: Map<String, List<String>> = mapOf(
        "chest" to listOf("Pecs"),
        "pectorals" to listOf("Pecs"),
        "pecs" to listOf("Pecs"),
        "back" to listOf("Lats", "Mid back", "Upper traps"),
        "upper back" to listOf("Mid back", "Upper traps"),
        "lower back" to listOf("Spinal erectors"),
        "shoulders" to listOf("Front delts", "Side delts", "Rear delts"),
        "delts" to listOf("Front delts", "Side delts", "Rear delts"),
        "deltoids" to listOf("Front delts", "Side delts", "Rear delts"),
        "arms" to listOf("Biceps", "Triceps", "Forearms"),
        "core" to listOf("Abs", "Obliques"),
        "abdominals" to listOf("Abs", "Obliques"),
        "legs" to listOf("Quads", "Glutes", "Hamstrings", "Calves"),
        "lower body" to listOf("Quads", "Glutes", "Hamstrings", "Calves"),
        "legs / posterior" to listOf("Glutes", "Hamstrings", "Calves"),
        "posterior chain" to listOf("Glutes", "Hamstrings", "Calves"),
        "traps" to listOf("Upper traps"),
        "trapezius" to listOf("Upper traps"),
        "quadriceps" to listOf("Quads"),
        "gluteals" to listOf("Glutes"),
        "full body" to listOf("Pecs", "Lats", "Quads", "Glutes", "Abs", "Front delts")
    )

    /**
     * Maps any canonical anatomical name or broad group label (case-insensitive) to one or more
     * canonical [BodyMapPaths.MUSCLES] names. Unknown or blank labels return an empty list.
     */
    fun normalizeMuscleGroup(raw: String?): List<String> {
        val cleaned = raw?.trim()?.lowercase(Locale.US) ?: return emptyList()
        if (cleaned.isEmpty()) return emptyList()
        canonicalByLower[cleaned]?.let { return listOf(it) }
        return groupAliases[cleaned] ?: emptyList()
    }

    /**
     * Extracts normalized primary and secondary anatomical muscles for [exercise].
     * Prefers `exercise.muscleProfile` when present; otherwise falls back to `muscleGroups` / `muscleGroup`.
     * Any muscle in `primary` is excluded from `secondary`.
     */
    fun resolveExerciseFocus(exercise: Exercise?): ExerciseFocus {
        if (exercise == null) return ExerciseFocus(emptySet(), emptySet())
        val primary = LinkedHashSet<String>()
        val secondary = LinkedHashSet<String>()
        val profile = exercise.muscleProfile
        if (profile != null && (profile.primary.isNotEmpty() || profile.secondary.isNotEmpty())) {
            for (g in profile.primary) primary.addAll(normalizeMuscleGroup(g))
            for (g in profile.secondary) secondary.addAll(normalizeMuscleGroup(g))
        } else {
            val groups = ExerciseFields.cleanMuscleGroups(
                if (exercise.muscleGroups.isNotEmpty()) exercise.muscleGroups else listOf(exercise.muscleGroup)
            )
            if (groups.isNotEmpty()) {
                primary.addAll(normalizeMuscleGroup(groups[0]))
                for (i in 1 until groups.size) {
                    secondary.addAll(normalizeMuscleGroup(groups[i]))
                }
            }
        }
        secondary.removeAll(primary)
        return ExerciseFocus(primary, secondary)
    }

    /**
     * Maps recent 72h readiness exposure into canonical anatomical muscle names, taking the highest
     * exposure when multiple broad/specific entries map to the same anatomical region.
     */
    fun normalizeFatigueExposure(muscles: List<MuscleReadiness.Muscle>?): Map<String, Double> {
        if (muscles.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Double>()
        for (m in muscles) {
            if (m.recentExposure <= 0.0) continue
            for (canonical in normalizeMuscleGroup(m.group)) {
                val prev = out[canonical]
                if (prev == null || m.recentExposure > prev) {
                    out[canonical] = m.recentExposure
                }
            }
        }
        return out
    }

    /**
     * Resolves the visual state for every canonical muscle in [BodyMapPaths.MUSCLES].
     * Precedence: PRIMARY > SECONDARY > FATIGUE_HIGH > FATIGUE_MID > FATIGUE_LOW > NEUTRAL.
     */
    fun resolveRegionStates(
        exercise: Exercise?,
        readiness: MuscleReadiness.Estimate?
    ): Map<String, RegionState> {
        val focus = resolveExerciseFocus(exercise)
        val fatigue = normalizeFatigueExposure(readiness?.muscles)
        val states = LinkedHashMap<String, RegionState>(BodyMapPaths.MUSCLES.size)
        for (muscle in BodyMapPaths.MUSCLES) {
            val exposure = fatigue[muscle] ?: 0.0
            states[muscle] = when {
                muscle in focus.primary -> RegionState.PRIMARY
                muscle in focus.secondary -> RegionState.SECONDARY
                exposure >= MuscleReadinessRules.HIGH_EXPOSURE -> RegionState.FATIGUE_HIGH
                exposure >= MuscleReadinessRules.MID_EXPOSURE -> RegionState.FATIGUE_MID
                exposure > 0.0 -> RegionState.FATIGUE_LOW
                else -> RegionState.NEUTRAL
            }
        }
        return states
    }

    fun colors(palette: SwonalPalette): MapColors {
        val base = BodyMapShading.colors(palette)
        val primaryAccent = if (palette.isDark) palette.accentPrimary else palette.accentInk
        val secondaryAlpha = if (palette.isDark) 0.42f else 0.36f
        return MapColors(
            body = base.body,
            outline = base.outline,
            neutralFill = base.muscleTone,
            separator = base.separator,
            primaryFill = primaryAccent,
            primaryStroke = if (palette.isDark) 0xE6FFFFFF.toInt() else palette.textPrimary,
            secondaryFill = ColorMath.withAlpha(primaryAccent, secondaryAlpha),
            secondaryStroke = ColorMath.withAlpha(primaryAccent, 0.72f),
            fatigueLowFill = ColorMath.withAlpha(FATIGUE_LOW_COLOR, if (palette.isDark) 0.62f else 0.72f),
            fatigueMidFill = ColorMath.withAlpha(FATIGUE_MID_COLOR, if (palette.isDark) 0.78f else 0.86f),
            fatigueHighFill = ColorMath.withAlpha(FATIGUE_HIGH_COLOR, if (palette.isDark) 0.88f else 0.92f),
            caption = palette.textMuted
        )
    }

    fun fillColorFor(state: RegionState, colors: MapColors): Int = when (state) {
        RegionState.PRIMARY -> colors.primaryFill
        RegionState.SECONDARY -> colors.secondaryFill
        RegionState.FATIGUE_HIGH -> colors.fatigueHighFill
        RegionState.FATIGUE_MID -> colors.fatigueMidFill
        RegionState.FATIGUE_LOW -> colors.fatigueLowFill
        RegionState.NEUTRAL -> colors.neutralFill
    }

    fun description(exercise: Exercise?, readiness: MuscleReadiness.Estimate?): String {
        val focus = resolveExerciseFocus(exercise)
        val fatigue = normalizeFatigueExposure(readiness?.muscles)
        val parts = ArrayList<String>(3)
        if (focus.primary.isNotEmpty()) {
            parts.add("Primary: ${focus.primary.joinToString(", ")}")
        }
        if (focus.secondary.isNotEmpty()) {
            parts.add("Secondary: ${focus.secondary.joinToString(", ")}")
        }
        val fatiguedNames = fatigue.entries
            .filter { it.value >= MuscleReadinessRules.MID_EXPOSURE }
            .sortedByDescending { it.value }
            .take(3)
            .map { it.key }
        if (fatiguedNames.isNotEmpty()) {
            parts.add("Fatigued: ${fatiguedNames.joinToString(", ")}")
        }
        return if (parts.isEmpty()) "Muscle focus map" else "Muscle focus map. ${parts.joinToString(". ")}"
    }
}
