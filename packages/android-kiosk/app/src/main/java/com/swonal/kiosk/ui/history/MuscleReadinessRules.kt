package com.swonal.kiosk.ui.history

import com.swonal.kiosk.history.MuscleReadiness

/**
 * Pure rules for the native Muscle Recovery & Readiness view, a port of the web Companion's
 * `MuscleRecoveryMap.tsx`. Kept free of Android so they can be unit-tested.
 */
internal object MuscleReadinessRules {
    const val HIGH_EXPOSURE = 3.0
    const val MID_EXPOSURE = 1.0

    /** Map and pill colors (the web map's `--map-*` variables) and the pill's text color. */
    enum class Load(val label: String, val pill: String, val color: Int, val pillText: Int) {
        EMPTY("No recent sets", "None", 0xFF758197.toInt(), 0xFFF1F5F9.toInt()),
        LOW("Lower recent load", "Lower", 0xFF60DEB0.toInt(), 0xFF073126.toInt()),
        MID("Moderate recent load", "Moderate", 0xFFF4C951.toInt(), 0xFF342900.toInt()),
        HIGH("Higher recent load", "Higher", 0xFFFA7899.toInt(), 0xFF390015.toInt())
    }

    fun load(muscle: MuscleReadiness.Muscle?): Load = when {
        muscle == null -> Load.EMPTY
        muscle.recentExposure >= HIGH_EXPOSURE -> Load.HIGH
        muscle.recentExposure >= MID_EXPOSURE -> Load.MID
        else -> Load.LOW
    }

    /** Muscles with load in the last 72 hours, heaviest first (ties by name). */
    fun ranked(muscles: List<MuscleReadiness.Muscle>): List<MuscleReadiness.Muscle> =
        muscles.filter { it.recentExposure > 0.0 }
            .sortedWith(compareByDescending<MuscleReadiness.Muscle> { it.recentExposure }.thenBy { it.group })

    /** The muscles the picker offers: every muscle the map draws, alphabetical. */
    val ANATOMICAL_GROUPS: List<String> = BodyMapPaths.MUSCLES.sorted()

    fun regionName(group: String): String = when (group) {
        "Legs" -> "Legs · Front"
        "Legs / Posterior" -> "Legs · Posterior"
        else -> group
    }

    /** Numbers as the web shows them: 12 not 12.0, 12.5 as is. */
    fun number(value: Double): String =
        if (value == Math.rint(value) && Math.abs(value) < 1e15) value.toLong().toString() else value.toString()

    data class Stat(val label: String, val value: String, val detail: String)

    fun stats(muscles: List<MuscleReadiness.Muscle>, volume: String): List<Stat> {
        val most = muscles.fold(null as MuscleReadiness.Muscle?) { best, m ->
            if (best == null || m.weightedSets > best.weightedSets) m else best
        }
        return listOf(
            Stat("Recent muscle load", "${ranked(muscles).size} groups", "With load in the last 72 hours"),
            Stat("Training load (7D)", number(muscles.sumOf { it.weightedSets }), "Weighted sets across muscle groups"),
            Stat("Volume (7D)", volume, "Total logged weight × reps"),
            Stat(
                "Most trained (7D)", most?.group ?: "—",
                if (most != null) "${number(most.weightedSets)} weighted sets" else "No qualifying sets"
            )
        )
    }

    private val LIGHT_CANDIDATES = setOf(
        "Pecs", "Lats", "Quads", "Glutes", "Hamstrings", "Calves", "Chest", "Back", "Legs", "Legs / Posterior"
    )

    data class Insight(val title: String, val body: String, val reviewGroup: String?)

    fun insight(ranked: List<MuscleReadiness.Muscle>): Insight {
        val high = ranked.firstOrNull { it.recentExposure >= HIGH_EXPOSURE }
        val lighter = ranked.lastOrNull { it.recentExposure < MID_EXPOSURE && it.group in LIGHT_CANDIDATES }
        return when {
            lighter != null -> Insight(
                "Consider ${regionName(lighter.group).lowercase()}",
                if (high != null) "${regionName(high.group)} has higher recent load. ${regionName(lighter.group)} has lower recent load in your logged sets."
                else "${regionName(lighter.group)} has lower recent load in your logged sets.",
                lighter.group
            )
            ranked.isNotEmpty() -> Insight(
                "Review recent training load",
                "Use the muscle map to compare recent load before planning your next session.", null
            )
            else -> Insight("No recent muscle load", "Muscle load appears here after a set is logged.", null)
        }
    }
}
