package com.swonal.kiosk.db

import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.SwonalJson
import kotlinx.serialization.Serializable

/**
 * One built-in exercise from packages/catalog/exercises.json, which Gradle copies to
 * assets/catalog/exercises.json at build time (syncCatalogAssets). Same file the server seeds from.
 */
@Serializable
data class CatalogExercise(
    /** uuidv5(ExerciseCatalog.NAMESPACE, key); never changes. */
    val id: String,
    /** Stable slug, e.g. "bench-press"; never reused or changed. */
    val key: String,
    val name: String,
    val muscleGroup: String,
    val accessory: String,
    val recommendedHeight: Int,
    val recommendedRotation: Int,
    val recommendedAngle: Int,
    val allowedHeights: List<Int>,
    val allowedRotations: List<Int>,
    val allowedAngles: List<Int>,
    val unilateral: Boolean,
    val notes: String,
    val mediaUrl: String
) {
    fun toExercise(): Exercise = Exercise(
        id = id,
        name = name,
        muscleGroup = muscleGroup,
        accessory = accessory,
        recommendedHeight = recommendedHeight,
        recommendedRotation = recommendedRotation,
        recommendedAngle = recommendedAngle,
        unilateral = unilateral,
        notes = notes,
        mediaUrl = mediaUrl,
        allowedHeights = allowedHeights,
        allowedRotations = allowedRotations,
        allowedAngles = allowedAngles
    )
}

@Serializable
data class ExerciseCatalogFile(val exercises: List<CatalogExercise>)

object ExerciseCatalog {
    const val ASSET_PATH = "catalog/exercises.json"

    /** Namespace for built-in exercise ids: id = uuidv5(NAMESPACE, key). See packages/catalog/README.md. */
    const val NAMESPACE = "c0a421c4-d8b1-4b97-865f-0030209e4b18"

    fun parse(json: String): List<CatalogExercise> =
        SwonalJson.decodeFromString<ExerciseCatalogFile>(json).exercises
}
