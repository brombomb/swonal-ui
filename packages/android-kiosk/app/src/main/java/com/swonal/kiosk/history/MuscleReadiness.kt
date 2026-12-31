package com.swonal.kiosk.history

import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.db.ExerciseCatalog
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object MuscleReadiness {
    const val VERSION = 3
    const val WEEK_MS = 7 * 24 * 60 * 60 * 1000L
    private const val DECAY_MS = 72 * 60 * 60 * 1000L

    @Serializable
    data class MuscleProfile(val primary: List<String>, val secondary: List<String>)

    fun parseProfiles(json: String?): Map<String, MuscleProfile> =
        json?.let(ExerciseCatalog::parse).orEmpty().mapNotNull { exercise ->
            exercise.muscleProfile?.let { exercise.key to it }
        }.toMap()

    data class TrainingSet(
        val timestampMs: Long,
        val muscleGroups: List<String>,
        val inferredLifter: Boolean,
        val volumeLb: Double,
        val primaryCount: Int = 1,
        /** Side 1 or Side 2 of a one-side move's set: half a set, so both sides count as the one set they are. */
        val oneSide: Boolean = false
    )

    data class Muscle(
        val group: String,
        val weightedSets: Double,
        val recentWeightedSets: Double,
        val recentExposure: Double,
        val lastTrainedMs: Long,
        val inferredSets: Int
    )

    data class Estimate(val modelVersion: Int, val muscles: List<Muscle>, val volumeLb: Double)

    fun estimate(sets: List<TrainingSet>, nowMs: Long): Estimate {
        val muscles = mutableMapOf<String, Muscle>()
        var volumeLb = 0.0
        for (set in sets.sortedBy { it.timestampMs }) {
            val age = nowMs - set.timestampMs
            if (age !in 0L until WEEK_MS) continue
            volumeLb += set.volumeLb
            val remaining = (1.0 - age.toDouble() / DECAY_MS).coerceAtLeast(0.0)
            ExerciseFields.cleanMuscleGroups(set.muscleGroups).forEachIndexed { index, group ->
                val weight = (if (index < set.primaryCount) 1.0 else 0.5) * (if (set.oneSide) 0.5 else 1.0)
                val previous = muscles[group]
                muscles[group] = Muscle(
                    group,
                    (previous?.weightedSets ?: 0.0) + weight,
                    (previous?.recentWeightedSets ?: 0.0) + if (age < DECAY_MS) weight else 0.0,
                    (previous?.recentExposure ?: 0.0) + weight * remaining,
                    set.timestampMs,
                    (previous?.inferredSets ?: 0) + if (set.inferredLifter) 1 else 0
                )
            }
        }
        return Estimate(VERSION, muscles.values.sortedBy { it.group }, volumeLb)
    }
}

internal fun MuscleReadiness.Estimate.toJson() = buildJsonObject {
    put("modelVersion", modelVersion)
    put("volumeLb", volumeLb)
    put("muscles", buildJsonArray {
        muscles.forEach { muscle ->
            add(buildJsonObject {
                put("group", muscle.group)
                put("weightedSets", muscle.weightedSets)
                put("recentWeightedSets", muscle.recentWeightedSets)
                put("recentExposure", muscle.recentExposure)
                put("lastTrainedMs", muscle.lastTrainedMs)
                put("inferredSets", muscle.inferredSets)
            })
        }
    })
}
