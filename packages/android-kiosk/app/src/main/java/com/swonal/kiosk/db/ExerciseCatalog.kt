package com.swonal.kiosk.db

import com.swonal.kiosk.history.MuscleReadiness
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.CryptoCompat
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
    /** Content revision: bumped when the entry changes, so installs apply the new values. */
    val rev: Int = 1,
    val name: String,
    /** muscleGroups[0]; kept for older peers. */
    val muscleGroup: String,
    /** Every muscle group the move works, main one first. */
    val muscleGroups: List<String> = emptyList(),
    val accessory: String,
    val recommendedHeight: Int,
    val recommendedRotation: Int,
    val recommendedAngle: Int,
    val allowedHeights: List<Int>,
    val allowedRotations: List<Int>,
    val allowedAngles: List<Int>,
    /** sides != together; kept for older peers. */
    val unilateral: Boolean,
    /** together, alternating (rep by rep) or one-side (all reps per side). */
    val sides: String = "",
    /** tonal or off-tonal. */
    val place: String = "",
    /** reps or time. */
    val tracking: String = "",
    val notes: String,
    val mediaUrl: String,
    val muscleProfile: MuscleReadiness.MuscleProfile? = null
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
        allowedAngles = allowedAngles,
        catalogKey = key,
        catalogRev = rev,
        muscleGroups = muscleGroups,
        place = place,
        sides = sides,
        tracking = tracking
    )

    fun managed(): ManagedExercise = ManagedExercise(
        name = name,
        muscleGroups = muscleGroups,
        muscleGroup = muscleGroup,
        accessory = accessory,
        recommendedHeight = recommendedHeight,
        recommendedRotation = recommendedRotation,
        recommendedAngle = recommendedAngle,
        allowedHeights = allowedHeights.sorted(),
        allowedRotations = allowedRotations.sorted(),
        allowedAngles = allowedAngles.sorted(),
        unilateral = unilateral,
        sides = sides,
        place = place,
        tracking = tracking,
        notes = notes
    )

    /** This entry's current values in the legacy shape (to recognise a renamed copy of them). */
    fun asLegacyValues(): LegacyExerciseValues = LegacyExerciseValues(
        name, muscleGroup, accessory, recommendedHeight, recommendedRotation, recommendedAngle,
        allowedHeights, allowedRotations, allowedAngles, unilateral, notes, mediaUrl
    )
}

@Serializable
data class ExerciseCatalogFile(val exercises: List<CatalogExercise>)

/** The exercise columns an older swonal seed wrote (packages/catalog/legacy-seed.json). */
@Serializable
data class LegacyExerciseValues(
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
    val notes: String?,
    val mediaUrl: String?
)

@Serializable
data class LegacyEntry(
    val key: String,
    /** Ids older installs used for this move (the kiosk's old fixed ids). */
    val ids: List<String> = emptyList(),
    val values: List<LegacyExerciseValues> = emptyList()
)

@Serializable
data class LegacySeedFile(val entries: List<LegacyEntry> = emptyList())

/** The exercise columns the catalog manages (everything [managedHash] covers); effective values. */
data class ManagedExercise(
    val name: String,
    /** The effective list (a row with none means [muscleGroup]). */
    val muscleGroups: List<String>,
    val muscleGroup: String,
    val accessory: String,
    val recommendedHeight: Int,
    val recommendedRotation: Int,
    val recommendedAngle: Int,
    val allowedHeights: List<Int>,
    val allowedRotations: List<Int>,
    val allowedAngles: List<Int>,
    val unilateral: Boolean,
    val sides: String,
    val place: String,
    val tracking: String,
    val notes: String?
) {
    /**
     * SHA-256 hex of the compact JSON array of the managed fields, byte-identical with server-app
     * (synced as catalogHash: "the content the catalog last wrote to this row"). mediaUrl is not
     * managed, so a custom demo URL never blocks a catalog fix.
     */
    fun managedHash(): String = CatalogHash.sha256OfJson(
        listOf(
            name,
            muscleGroups,
            muscleGroup,
            accessory,
            recommendedHeight,
            recommendedRotation,
            recommendedAngle,
            allowedHeights.sorted(),
            allowedRotations.sorted(),
            allowedAngles.sorted(),
            unilateral,
            sides,
            place,
            tracking,
            notes ?: ""
        )
    )

    /**
     * The hash the previous version (before muscleGroups, sides, place and tracking) wrote. A row whose
     * catalogHash is this, and that has none of the newer fields yet, is still untouched.
     */
    fun part2Hash(): String = CatalogHash.sha256OfJson(
        listOf(
            name,
            muscleGroup,
            accessory,
            recommendedHeight,
            recommendedRotation,
            recommendedAngle,
            allowedHeights.sorted(),
            allowedRotations.sorted(),
            allowedAngles.sorted(),
            unilateral,
            notes ?: ""
        )
    )

    /** The old columns other than name and mediaUrl equal (allowed sets sorted, null notes = ""). */
    private fun sameContent(v: LegacyExerciseValues): Boolean =
        muscleGroup == v.muscleGroup &&
            accessory == v.accessory &&
            recommendedHeight == v.recommendedHeight &&
            recommendedRotation == v.recommendedRotation &&
            recommendedAngle == v.recommendedAngle &&
            allowedHeights.sorted() == v.allowedHeights.sorted() &&
            allowedRotations.sorted() == v.allowedRotations.sorted() &&
            allowedAngles.sorted() == v.allowedAngles.sorted() &&
            unilateral == v.unilateral &&
            (notes ?: "") == (v.notes ?: "")

    /** Still one of an older seed's values (mediaUrl not compared: a custom demo URL isn't an edit). */
    fun matchesLegacy(v: LegacyExerciseValues): Boolean = name == v.name && sameContent(v)

    /** A built-in its owner renamed: every old column but the name equal, mediaUrl included (blank = none). */
    fun matchesFingerprint(v: LegacyExerciseValues, mediaUrl: String?): Boolean =
        sameContent(v) && blankToEmpty(mediaUrl) == blankToEmpty(v.mediaUrl)

    private fun blankToEmpty(url: String?): String = url?.takeIf { it.isNotBlank() } ?: ""

    companion object {
        fun of(ex: Exercise): ManagedExercise = ManagedExercise(
            name = ex.name,
            muscleGroup = ex.muscleGroup,
            accessory = ex.accessory,
            recommendedHeight = ex.recommendedHeight,
            recommendedRotation = ex.recommendedRotation,
            recommendedAngle = ex.recommendedAngle,
            allowedHeights = ex.allowedHeights.sorted(),
            allowedRotations = ex.allowedRotations.sorted(),
            allowedAngles = ex.allowedAngles.sorted(),
            unilateral = ex.unilateral,
            sides = ex.sides,
            place = ex.place,
            tracking = ex.tracking,
            notes = ex.notes,
            muscleGroups = ExerciseFields.effectiveMuscleGroups(ex.muscleGroups, ex.muscleGroup)
        )
    }

    /** The newer fields at their defaults (an older seed never wrote anything else). */
    fun newerFieldsAtDefaults(): Boolean =
        muscleGroups == listOf(muscleGroup) &&
            place == ExerciseFields.PLACE_TONAL &&
            sides == ExerciseFields.defaultSides(unilateral) &&
            tracking == ExerciseFields.TRACKING_REPS
}

object ExerciseCatalog {
    const val ASSET_PATH = "catalog/exercises.json"
    const val LEGACY_ASSET_PATH = "catalog/legacy-seed.json"

    /** Namespace for built-in exercise ids: id = uuidv5(NAMESPACE, key). See packages/catalog/README.md. */
    const val NAMESPACE = "c0a421c4-d8b1-4b97-865f-0030209e4b18"

    val KEY_PATTERN = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
    val UUID_PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    fun parse(json: String): List<CatalogExercise> =
        SwonalJson.decodeFromString<ExerciseCatalogFile>(json).exercises

    fun parseLegacy(json: String?): List<LegacyEntry> =
        json?.takeIf { it.isNotBlank() }?.let { SwonalJson.decodeFromString<LegacySeedFile>(it).entries }.orEmpty()

    /** The bundled catalog plus the values older seeds wrote, as the startup reconcile applies them. */
    fun load(json: String, legacyJson: String? = null): BuiltInExerciseCatalog =
        BuiltInExerciseCatalog(parse(json), parseLegacy(legacyJson))
}

/** The catalog entries and the values older seeds wrote; [SwonalDatabase.seedIfEmpty] reconciles both. */
class BuiltInExerciseCatalog(
    val entries: List<CatalogExercise>,
    val legacy: List<LegacyEntry> = emptyList()
) {
    private val legacyByKey: Map<String, LegacyEntry> = legacy.associateBy { it.key }

    fun legacyOf(entry: CatalogExercise): LegacyEntry? = legacyByKey[entry.key]

    /** Which entry an id belongs to: the old kiosk ids and the catalog ids. */
    val keyOfId: Map<String, String> =
        legacy.flatMap { l -> l.ids.map { it to l.key } }.toMap() + entries.associate { it.id to it.key }

    /** Every built-in demo path (catalog media and old seed media); other URLs are the user's. */
    private val builtInMediaPaths: Set<String> =
        (entries.map { it.mediaUrl } + legacy.flatMap { l -> l.values.mapNotNull { it.mediaUrl } })
            .filter { it.isNotBlank() }
            .toSet()

    fun isBuiltInOrEmptyMedia(url: String?): Boolean = url.isNullOrBlank() || url in builtInMediaPaths

    /**
     * Problems that stop the reconcile from writing anything (empty = valid). Same checks as
     * server-app's validateCatalog: allowed sets must already be in the stored form (sorted, no
     * duplicates, holding the recommended value), so both engines store an entry exactly as written.
     */
    fun validate(): List<String> {
        val errors = mutableListOf<String>()
        val ids = mutableSetOf<String>()
        val keys = mutableSetOf<String>()
        val names = mutableSetOf<String>()
        for (e in entries) {
            val at = "exercise ${e.key}"
            if (!ids.add(e.id)) errors += "$at: duplicate id ${e.id}"
            if (!keys.add(e.key)) errors += "$at: duplicate key ${e.key}"
            if (!names.add(e.name)) errors += "$at: duplicate name ${e.name}"
            if (!ExerciseCatalog.UUID_PATTERN.matches(e.id)) errors += "$at: id ${e.id} is not a lowercase UUID"
            if (!ExerciseCatalog.KEY_PATTERN.matches(e.key)) errors += "$at: key is not a slug"
            if (e.rev < 1) errors += "$at: rev ${e.rev} is not an integer >= 1"
            if (e.name.isBlank()) errors += "$at: name is blank"
            if (e.muscleGroup.isBlank()) errors += "$at: muscleGroup is blank"
            if (e.muscleGroups.isEmpty()) errors += "$at: muscleGroups is empty"
            if (e.muscleGroups.any { it.isBlank() }) {
                errors += "$at: muscleGroups has a blank value"
            } else if (e.muscleGroups.any { it != it.trim() }) {
                // Stored trimmed (encodeMuscleGroups), so an untrimmed value would hash differently from its row.
                errors += "$at: muscleGroups has a value with spaces around it"
            }
            if (e.muscleGroups.toSet().size != e.muscleGroups.size) errors += "$at: muscleGroups has a duplicate"
            if (e.muscleGroups.isNotEmpty() && e.muscleGroups[0] != e.muscleGroup) errors += "$at: muscleGroup must be muscleGroups[0]"
            if (e.place !in ExerciseFields.PLACES) errors += "$at: place ${e.place} is not one of ${ExerciseFields.PLACES.joinToString(", ")}"
            if (e.sides !in ExerciseFields.SIDES) {
                errors += "$at: sides ${e.sides} is not one of ${ExerciseFields.SIDES.joinToString(", ")}"
            } else if (e.unilateral != (e.sides != ExerciseFields.SIDES_TOGETHER)) {
                errors += "$at: unilateral must be (sides != together)"
            }
            if (e.tracking !in ExerciseFields.TRACKINGS) {
                errors += "$at: tracking ${e.tracking} is not one of ${ExerciseFields.TRACKINGS.joinToString(", ")}"
            }
            for (axis in listOf(
                Axis("Height", e.recommendedHeight, e.allowedHeights, ArmPositionSets.HEIGHT_RANGE),
                Axis("Rotation", e.recommendedRotation, e.allowedRotations, ArmPositionSets.ROTATION_RANGE),
                Axis("Angle", e.recommendedAngle, e.allowedAngles, ArmPositionSets.ANGLE_RANGE)
            )) {
                val (field, rec, set, range) = axis
                val bounds = "${range.first}-${range.last}"
                if (rec !in range) errors += "$at: recommended$field $rec not in $bounds"
                if (set.any { it !in range }) errors += "$at: allowed${field}s out of $bounds"
                if (set.zipWithNext().any { (a, b) -> b <= a }) errors += "$at: allowed${field}s must be sorted, without duplicates"
                if (set.isNotEmpty() && rec !in set) errors += "$at: allowed${field}s must include recommended$field $rec"
            }
        }
        val legacyIds = mutableSetOf<String>()
        for (l in legacy) {
            if (l.key !in keys) errors += "legacy entry ${l.key}: key is not in the catalog"
            for (id in l.ids) {
                if (id in ids || !legacyIds.add(id)) errors += "legacy entry ${l.key}: id $id is used twice"
            }
        }
        return errors
    }

    private data class Axis(val field: String, val rec: Int, val set: List<Int>, val range: IntRange)
}

/** What one reconcile pass did (for logs and tests). */
data class CatalogReconcileReport(
    val inserted: Int = 0,
    /** Untouched rows moved to the catalog's current values (or their empty media filled). */
    val updated: Int = 0,
    /** Rows whose only change was catalog_key / catalog_rev / catalog_hash. */
    val linked: Int = 0,
    /** Rows left alone because they already hold a newer catalog rev than this file. */
    val newer: Int = 0,
    /** One message per entry that could not be applied. */
    val skipped: List<String> = emptyList(),
    /** Catalog problems; when non-empty nothing was written. */
    val errors: List<String> = emptyList()
)

/**
 * The managedHash encoding shared with server-app: SHA-256 hex of the UTF-8 bytes of the compact JSON
 * that JavaScript's JSON.stringify produces. Written out by hand so the bytes never depend on a JSON
 * library's escaping: only `"`, `\`, control characters and lone surrogates are escaped; other
 * non-ASCII text stays as is. MessageDigest only (API 23).
 */
object CatalogHash {
    fun sha256OfJson(value: Any?): String =
        CryptoCompat.sha256Hex(stringify(value).toByteArray(Charsets.UTF_8))

    /** Compact JSON for strings, ints, booleans, null and lists of those. */
    fun stringify(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> quote(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long -> sb.append(value.toString())
            is List<*> -> {
                sb.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) sb.append(',')
                    write(sb, v)
                }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("Unsupported hash value: ${value::class.simpleName}")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\b' -> sb.append("\\b")
                ch == '\u000C' -> sb.append("\\f")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch < ' ' -> sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", ch.code))
                ch.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate() -> {
                    sb.append(ch).append(s[i + 1])
                    i++
                }
                ch.isSurrogate() -> sb.append(String.format(java.util.Locale.ROOT, "\\u%04x", ch.code))
                else -> sb.append(ch)
            }
            i++
        }
        sb.append('"')
    }
}
