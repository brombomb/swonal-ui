package com.swonal.kiosk.integrations

import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.Units
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.round

/**
 * Weight interpretation mode for a Hevy -> Swonal exercise mapping:
 * - [PER_ARM]: Hevy's `weight_kg` already represents per-arm / per-dumbbell / single-cable load.
 * - [TOTAL]: Hevy's `weight_kg` represents combined bilateral total (barbell, dual-arm cable, or
 *   combined dumbbells); divided by 2 when converting to Swonal's canonical per-arm storage.
 */
object HevyWeightMode {
    const val PER_ARM = "per_arm"
    const val TOTAL = "total"

    val ALL: Set<String> = setOf(PER_ARM, TOTAL)

    fun normalize(raw: String?): String =
        if (raw?.trim()?.lowercase(Locale.US) == TOTAL) TOTAL else PER_ARM

    fun isValid(raw: String?): Boolean =
        raw?.trim()?.lowercase(Locale.US) in ALL
}

/**
 * Pure LB/KG conversion helpers for Hevy Pro v1 payloads (always returned in `weight_kg`).
 * Matches Swonal's canonical 0.5 lb storage grid ([Units.KG_TO_LB]).
 */
object HevyWeightConverter {
    /**
     * Converts Hevy's `weight_kg` into Swonal's canonical stored LB value.
     * - Returns null when [weightKg] is null, non-finite, or <= 0.
     * - Applies `weightMode == "total"` halving so bilateral totals convert to Swonal's per-arm storage
     *   (Smart Bar moves multiply stored per-arm weight x 2 on display via `BarWeight`).
     * - Clamps on-Tonal loads to `[Units.MIN_WEIGHT_LB, Units.MAX_WEIGHT_LB]` (5..200 lb) and
     *   off-Tonal loads to `[0.5, Units.MAX_WEIGHT_LB]`.
     */
    fun hevyKgToSwonalLb(weightKg: Double?, weightMode: String, isOffTonal: Boolean): Double? {
        if (weightKg == null || !weightKg.isFinite() || weightKg <= 0.0) return null
        val rawLb = weightKg * Units.KG_TO_LB
        val adjusted = if (HevyWeightMode.normalize(weightMode) == HevyWeightMode.TOTAL) {
            rawLb / 2.0
        } else {
            rawLb
        }
        val halfRounded = round(adjusted * 2.0) / 2.0
        val minLb = if (isOffTonal) 0.5 else Units.MIN_WEIGHT_LB
        return halfRounded.coerceIn(minLb, Units.MAX_WEIGHT_LB)
    }

    /** Raw converted LB before per-arm halving (for UI inspection). */
    fun rawHevyLb(weightKg: Double?): Double? {
        if (weightKg == null || !weightKg.isFinite() || weightKg <= 0.0) return null
        return round((weightKg * Units.KG_TO_LB) * 10.0) / 10.0
    }
}

/**
 * Android 6.0 (API 23) safe ISO-8601 UTC/offset timestamp parser for Hevy v1 payloads.
 * Handles both `2026-12-23T20:39:44.768Z` and `2026-12-23T19:49:30+00:00` without `java.time.*`.
 */
object HevyIsoTime {
    private val FMT_UTC_MILLIS: ThreadLocal<SimpleDateFormat> = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
    }

    private val FMT_UTC_SECONDS: ThreadLocal<SimpleDateFormat> = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue(): SimpleDateFormat =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = false
            }
    }

    private val OFFSET_REGEX = Regex("""([+-])(\d{2}):?(\d{2})$""")

    fun parseEpochMs(iso: String?, fallbackMs: Long = 0L): Long {
        val trimmed = iso?.trim()?.takeIf { it.isNotEmpty() } ?: return fallbackMs
        var core = trimmed
        var offsetMs = 0L
        if (core.endsWith("Z") || core.endsWith("z")) {
            core = core.dropLast(1)
        } else {
            val match = OFFSET_REGEX.find(core)
            if (match != null) {
                val sign = if (match.groupValues[1] == "+") 1L else -1L
                val hours = match.groupValues[2].toLongOrNull() ?: return fallbackMs
                val mins = match.groupValues[3].toLongOrNull() ?: return fallbackMs
                offsetMs = sign * (hours * 3_600_000L + mins * 60_000L)
                core = core.substring(0, match.range.first)
            }
        }
        val dotIdx = core.indexOf('.')
        val parsedUtcMs = if (dotIdx >= 0) {
            val prefix = core.substring(0, dotIdx)
            val frac = core.substring(dotIdx + 1)
            val millisStr = when {
                frac.length >= 3 -> frac.substring(0, 3)
                frac.length == 2 -> frac + "0"
                frac.length == 1 -> frac + "00"
                else -> "000"
            }
            runCatching { FMT_UTC_MILLIS.get()!!.parse("$prefix.$millisStr")?.time }.getOrNull()
        } else {
            runCatching { FMT_UTC_SECONDS.get()!!.parse(core)?.time }.getOrNull()
        }
        return if (parsedUtcMs != null) parsedUtcMs - offsetMs else fallbackMs
    }
}

// --- Hevy Pro v1 Read-Only API DTOs ---

@Serializable
data class HevyRepRangeDto(
    val start: Int? = null,
    val end: Int? = null
)

@Serializable
data class HevyPinnedNoteDto(
    val id: String = "",
    val content: String = "",
    @SerialName("created_at") val createdAt: String? = null
)

@Serializable
data class HevySetDto(
    val index: Int = 0,
    val type: String = "normal",
    @SerialName("weight_kg") val weightKg: Double? = null,
    val reps: Int? = null,
    @SerialName("rep_range") val repRange: HevyRepRangeDto? = null,
    @SerialName("distance_meters") val distanceMeters: Double? = null,
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    val rpe: Double? = null,
    @SerialName("custom_metric") val customMetric: Double? = null
)

@Serializable
data class HevyRoutineExerciseDto(
    val index: Int = 0,
    val title: String = "",
    val notes: String? = null,
    @SerialName("pinned_notes") val pinnedNotes: List<HevyPinnedNoteDto> = emptyList(),
    @SerialName("exercise_template_id") val exerciseTemplateId: String = "",
    @SerialName("superset_id") val supersetId: Int? = null,
    @SerialName("rest_seconds") val restSeconds: Int? = null,
    val sets: List<HevySetDto> = emptyList()
)

@Serializable
data class HevyRoutineDto(
    val id: String = "",
    val title: String = "",
    @SerialName("folder_id") val folderId: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val exercises: List<HevyRoutineExerciseDto> = emptyList()
)

@Serializable
data class HevyRoutinesPageDto(
    val page: Int = 1,
    @SerialName("page_count") val pageCount: Int = 1,
    val routines: List<HevyRoutineDto> = emptyList()
)

@Serializable
data class HevyWorkoutExerciseDto(
    val index: Int = 0,
    val title: String = "",
    val notes: String? = null,
    @SerialName("exercise_template_id") val exerciseTemplateId: String = "",
    @SerialName("superset_id") val supersetId: Int? = null,
    val sets: List<HevySetDto> = emptyList()
)

@Serializable
data class HevyWorkoutDto(
    val id: String = "",
    val title: String = "",
    @SerialName("routine_id") val routineId: String? = null,
    val description: String? = null,
    @SerialName("start_time") val startTime: String? = null,
    @SerialName("end_time") val endTime: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    val exercises: List<HevyWorkoutExerciseDto> = emptyList()
)

@Serializable
data class HevyWorkoutsPageDto(
    val page: Int = 1,
    @SerialName("page_count") val pageCount: Int = 1,
    val workouts: List<HevyWorkoutDto> = emptyList()
)

@Serializable
data class HevyExerciseHistoryEntryDto(
    @SerialName("workout_id") val workoutId: String = "",
    @SerialName("workout_title") val workoutTitle: String? = null,
    @SerialName("workout_start_time") val workoutStartTime: String? = null,
    @SerialName("workout_end_time") val workoutEndTime: String? = null,
    @SerialName("exercise_template_id") val exerciseTemplateId: String? = null,
    @SerialName("weight_kg") val weightKg: Double? = null,
    val reps: Int? = null,
    @SerialName("distance_meters") val distanceMeters: Double? = null,
    @SerialName("duration_seconds") val durationSeconds: Int? = null,
    val rpe: Double? = null,
    @SerialName("custom_metric") val customMetric: Double? = null,
    @SerialName("set_type") val setType: String? = null,
    val type: String? = null
) {
    val effectiveSetType: String get() = setType ?: type ?: "normal"
}

@Serializable
data class HevyExerciseHistoryResponseDto(
    @SerialName("exercise_history") val exerciseHistory: List<HevyExerciseHistoryEntryDto> = emptyList()
)

@Serializable
data class HevyExerciseTemplateDto(
    val id: String = "",
    val title: String = "",
    val type: String? = null,
    @SerialName("primary_muscle_group") val primaryMuscleGroup: String? = null,
    @SerialName("secondary_muscle_groups") val secondaryMuscleGroups: List<String> = emptyList(),
    val equipment: String? = null,
    @SerialName("is_custom") val isCustom: Boolean = false
)

// --- Local Config, Mapping Records & Public API DTOs ---

@Serializable
data class StoredHevyConfig(
    val apiKeyEnc: String? = null,
    val lastSyncedAt: String? = null,
    val lastError: String? = null,
    val lastSyncSummary: HevySyncSummary? = null
)

@Serializable
data class HevySyncSummary(
    val userId: String = "",
    val routinesSynced: Int = 0,
    val routinesCreated: Int = 0,
    val routinesUpdated: Int = 0,
    val workoutsScanned: Int = 0,
    val exerciseHistoryLookups: Int = 0,
    val mappingsTotal: Int = 0,
    val exercisesCreated: Int = 0,
    val weightsApplied: Int = 0,
    val syncedAt: String = ""
)

@Serializable
data class HevyStatus(
    val configured: Boolean = false,
    val readOnly: Boolean = true,
    val apiBaseUrl: String = LocalHevyClient.DEFAULT_BASE_URL,
    val lastSyncedAt: String? = null,
    val lastError: String? = null,
    val lastSyncSummary: HevySyncSummary? = null,
    val mappingCount: Int = 0,
    val syncedRoutineCount: Int = 0
)

@Serializable
data class HevyExerciseMapping(
    val hevyTemplateId: String,
    val hevyTitle: String,
    val hevyEquipment: String? = null,
    val hevyType: String? = null,
    val isDurationOnly: Boolean = false,
    val swonalExerciseId: String? = null,
    val swonalExerciseName: String? = null,
    val swonalExercisePlace: String? = null,
    val isOffTonal: Boolean = false,
    val weightMode: String = HevyWeightMode.PER_ARM,
    val lastWeightKg: Double? = null,
    val lastWeightLb: Double? = null,
    val lastReps: Int? = null,
    val lastWorkoutAt: String? = null,
    val autoMapped: Boolean = true,
    val updatedAtMs: Long = 0L
)

@Serializable
data class HevyRoutineLink(
    val hevyRoutineId: String,
    val userId: String,
    val swonalTemplateId: String,
    val hevyTitle: String,
    val hevyUpdatedAt: String? = null,
    val lastSyncedAt: String = "",
    val itemHevyIdsJson: String? = null
)

/** Validates a Hevy API key before storage so invalid HTTP header characters cannot leak via OkHttp errors. */
object HevyApiKeyValidator {
    fun validateOrThrow(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("Hevy API key cannot be empty")
        }
        if (trimmed.length > 300) {
            throw IllegalArgumentException("Hevy API key is too long")
        }
        for (ch in trimmed) {
            val code = ch.code
            if (code < 0x21 || code > 0x7E) {
                throw IllegalArgumentException("Hevy API key must contain only visible ASCII characters")
            }
        }
        return trimmed
    }
}

/**
 * Heuristic helpers for auto-inferring defaults (`is_off_tonal`, `weight_mode`, accessory, muscle group)
 * when a Hevy `exercise_template_id` is encountered for the first time.
 */
object HevyExerciseInference {
    data class InferredDefaults(
        val isOffTonal: Boolean,
        val weightMode: String,
        val accessory: String,
        val muscleGroup: String,
        val muscleGroups: List<String>,
        val sides: String,
        val tracking: String,
        val recommendedHeight: Int = 4,
        val recommendedRotation: Int = 2,
        val recommendedAngle: Int = 1
    )

    /** Recommends sensible Tonal arm positions (height 1..9, rotation 1..5, angle 1..4) from an exercise title. */
    fun inferArmPositions(title: String): Triple<Int, Int, Int> {
        val lower = title.trim().lowercase(Locale.US)
        return when {
            lower.contains("bench") || lower.contains("incline press") || lower.contains("chest fly") ->
                Triple(1, 4, 1)
            lower.contains("decline press") || lower.contains("lat pulldown") || lower.contains("pushdown") ||
                lower.contains("straight arm") ->
                Triple(9, 2, 1)
            lower.contains("overhead tricep") || lower.contains("tricep extension") ->
                Triple(6, 2, 1)
            lower.contains("curl") || lower.contains("squat") || lower.contains("deadlift") ||
                lower.contains("calf") || lower.contains("lateral raise") || lower.contains("front raise") ||
                lower.contains("shoulder press") || lower.contains("overhead press") ->
                Triple(1, 2, 1)
            lower.contains("row") ->
                Triple(4, 2, 1)
            else -> Triple(4, 2, 1)
        }
    }

    fun infer(
        title: String,
        equipment: String? = null,
        hevyType: String? = null,
        primaryMuscleGroup: String? = null,
        secondaryMuscleGroups: List<String> = emptyList(),
        hasWeights: Boolean = true,
        hasDurationOnly: Boolean = false
    ): InferredDefaults {
        val lower = title.trim().lowercase(Locale.US)
        val eq = equipment?.trim()?.lowercase(Locale.US).orEmpty()
        val type = hevyType?.trim()?.lowercase(Locale.US).orEmpty()

        val isSingleSide = lower.contains("single arm") || lower.contains("single-arm") ||
            lower.contains("one arm") || lower.contains("one-arm") ||
            lower.contains("unilateral") || lower.contains("bulgarian split") ||
            lower.contains("single leg") || lower.contains("single-leg")

        val isDumbbell = eq == "dumbbell" || lower.contains("(dumbbell)") ||
            lower.contains("dumbbell") || lower.contains("goblet") ||
            lower.contains("pinwheel") || lower.contains("cross body hammer") ||
            lower.contains("kettlebell") || eq == "kettlebell"

        val isBodyweightOrMobility = type == "duration" || type == "reps_only" ||
            hasDurationOnly ||
            lower.contains("stretch") || lower.contains("reverse crunch") ||
            lower.contains("inverted row") ||
            ((eq == "none" || eq == "other") && !hasWeights)

        val isWeightedOffTonalFloor = !isBodyweightOrMobility &&
            (type == "bodyweight_weighted" || lower.contains("russian twist") || lower.contains("crunch (weighted)"))

        val isOffTonal = isDumbbell || isBodyweightOrMobility || isWeightedOffTonalFloor

        val accessory = when {
            isBodyweightOrMobility -> Accessories.BODYWEIGHT
            isOffTonal -> Accessories.HANDLES
            eq == "barbell" || lower.contains("(barbell)") || lower.contains("barbell") ||
                lower.contains("straight bar") || lower.contains("lat pulldown") -> Accessories.BAR
            lower.contains("rope") || lower.contains("overhead triceps") || lower.contains("tricep extension") -> Accessories.ROPE
            else -> Accessories.HANDLES
        }

        val weightMode = when {
            isSingleSide -> HevyWeightMode.PER_ARM
            isOffTonal -> HevyWeightMode.PER_ARM
            accessory == Accessories.BAR -> HevyWeightMode.TOTAL
            lower.contains("cable") && !lower.contains("rope") && !isSingleSide &&
                (lower.contains("press") || lower.contains("pulldown") || lower.contains("row") || lower.contains("fly")) -> HevyWeightMode.TOTAL
            else -> HevyWeightMode.PER_ARM
        }

        val primary = mapMuscleGroup(primaryMuscleGroup) ?: inferMuscleGroupFromTitle(lower)
        val allGroups = (listOf(primary) + secondaryMuscleGroups.mapNotNull(::mapMuscleGroup)).distinct()
        val sides = if (isSingleSide) ExerciseFields.SIDES_ONE_SIDE else ExerciseFields.SIDES_TOGETHER
        val tracking = if (hasDurationOnly || type == "duration") ExerciseFields.TRACKING_TIME else ExerciseFields.TRACKING_REPS
        val (recH, recR, recA) = inferArmPositions(title)

        return InferredDefaults(
            isOffTonal = isOffTonal,
            weightMode = weightMode,
            accessory = accessory,
            muscleGroup = primary,
            muscleGroups = allGroups,
            sides = sides,
            tracking = tracking,
            recommendedHeight = recH,
            recommendedRotation = recR,
            recommendedAngle = recA
        )
    }

    fun normalizeExerciseName(raw: String): String {
        val noParens = raw.replace(Regex("""\([^)]*\)"""), " ")
        return noParens.lowercase(Locale.US)
            .replace(Regex("""[^a-z0-9]+"""), " ")
            .trim()
    }

    /**
     * Finds a high-confidence existing Swonal exercise matching [hevyTitle] with compatible `place`
     * (never mapping an off-Tonal move to a `tonal` exercise or vice versa).
     */
    fun findBestSwonalMatch(
        hevyTitle: String,
        isOffTonal: Boolean,
        preferredAccessory: String,
        exercises: List<Exercise>
    ): Exercise? {
        val desiredPlace = if (isOffTonal) ExerciseFields.PLACE_OFF_TONAL else ExerciseFields.PLACE_TONAL
        val candidates = exercises.filter { it.place.equals(desiredPlace, ignoreCase = true) }
        if (candidates.isEmpty()) return null

        val exactTitle = hevyTitle.trim()
        candidates.firstOrNull { it.name.trim().equals(exactTitle, ignoreCase = true) }?.let { return it }

        val normHevy = normalizeExerciseName(exactTitle)
        if (normHevy.isEmpty()) return null

        val exactNormMatches = candidates.filter { normalizeExerciseName(it.name) == normHevy }
        if (exactNormMatches.isNotEmpty()) {
            exactNormMatches.firstOrNull { it.accessory.equals(preferredAccessory, ignoreCase = true) }?.let { return it }
            // Handle "Bicep Curl (Barbell)" -> prefer "Barbell Bicep Curl" [BAR] over "Bicep Curl" [HANDLES]
            if (!isOffTonal && preferredAccessory == Accessories.BAR) {
                val barPrefixed = "barbell $normHevy"
                candidates.firstOrNull { normalizeExerciseName(it.name) == barPrefixed }?.let { return it }
            }
            return exactNormMatches.first()
        }

        // Handle "Bicep Curl (Barbell)" -> "Barbell Bicep Curl" when on-Tonal and BAR
        if (!isOffTonal && preferredAccessory == Accessories.BAR) {
            val barPrefixed = "barbell $normHevy"
            candidates.firstOrNull { normalizeExerciseName(it.name) == barPrefixed }?.let { return it }
        }
        return null
    }

    private val STOP_WORDS: Set<String> = setOf(
        "the", "of", "with", "to", "on", "in", "and",
        "dumbbell", "barbell", "cable", "machine", "weighted", "band", "smith", "off", "tonal"
    )

    private val SYNONYM_MAP: Map<String, List<String>> = mapOf(
        "shoulder" to listOf("overhead", "shoulder"),
        "overhead" to listOf("overhead", "shoulder"),
        "pushdown" to listOf("extension", "triceps", "tricep"),
        "tricep" to listOf("tricep", "triceps"),
        "triceps" to listOf("tricep", "triceps"),
        "bicep" to listOf("bicep", "biceps"),
        "biceps" to listOf("bicep", "biceps"),
        "pulldown" to listOf("pulldown", "lat"),
        "pinwheel" to listOf("hammer", "curl"),
        "twist" to listOf("chop", "rotational", "woodchopper"),
        "russian" to listOf("rotational", "chop", "woodchopper"),
        "crunch" to listOf("crunch", "ab", "core"),
        "calf" to listOf("calf", "raise"),
        "rdl" to listOf("romanian", "deadlift", "rdl"),
        "romanian" to listOf("romanian", "deadlift", "rdl"),
        "chest" to listOf("chest", "bench"),
        "bench" to listOf("bench", "chest"),
        "single" to listOf("single", "one"),
        "arm" to listOf("arm"),
        "sumo" to listOf("sumo", "squat", "deadlift"),
        "incline" to listOf("incline", "row", "bench", "chest")
    )

    private fun tokenizeForSuggestion(raw: String): List<String> =
        normalizeExerciseName(raw)
            .split(' ')
            .filter { it.isNotEmpty() && it !in STOP_WORDS }

    private fun expandTokens(tokens: List<String>): Set<String> {
        val out = HashSet<String>()
        for (t in tokens) {
            out.add(t)
            SYNONYM_MAP[t]?.let { out.addAll(it) }
        }
        return out
    }

    /**
     * Ranks the most similar on-Tonal exercises in Swonal's library for [exerciseTitle]
     * (mirroring `hevySuggestions.ts`), preferring built-in Tonal catalog exercises.
     */
    fun suggestTonalAlternatives(
        exerciseTitle: String,
        exercises: List<Exercise>,
        limit: Int = 5
    ): List<Exercise> {
        val tonalExercises = exercises.filter { !it.place.equals(ExerciseFields.PLACE_OFF_TONAL, ignoreCase = true) }
        if (tonalExercises.isEmpty()) return emptyList()

        val lower = exerciseTitle.trim().lowercase(Locale.US)
        val baseNorm = normalizeExerciseName(exerciseTitle)
        val rawTokens = tokenizeForSuggestion(exerciseTitle)
        if (rawTokens.isEmpty()) return emptyList()
        val expandedHevy = expandTokens(rawTokens)

        val wantsSingle = lower.contains("single arm") || lower.contains("single-arm") ||
            lower.contains("one arm") || lower.contains("one-arm") ||
            lower.contains("unilateral") || lower.contains("single leg") ||
            lower.contains("single-leg") || lower.contains("bulgarian")
        val wantsBar = lower.contains("barbell") || lower.contains("straight bar") || lower.contains("lat pulldown")
        val wantsRope = lower.contains("rope") || lower.contains("hammer") ||
            lower.contains("pushdown") || lower.contains("overhead tricep")
        val wantsIncline = lower.contains("incline")
        val wantsDecline = lower.contains("decline")

        val scored = ArrayList<Pair<Exercise, Double>>()
        for (ex in tonalExercises) {
            if (ex.catalogKey == null && ex.notes?.startsWith("Imported from Hevy") == true) continue
            val exNorm = normalizeExerciseName(ex.name)
            val exTokens = tokenizeForSuggestion(ex.name)
            if (exTokens.isEmpty()) continue
            val expandedEx = expandTokens(exTokens)

            var score = 0.0
            if (exNorm == baseNorm) {
                score += 100.0
            } else if (exNorm.contains(baseNorm) || baseNorm.contains(exNorm)) {
                score += 45.0
            }

            var directHits = 0
            for (t in rawTokens) {
                if (t in exTokens) {
                    directHits++
                    score += 22.0
                } else if (t in expandedEx) {
                    score += 12.0
                }
            }

            var synHits = 0
            for (et in exTokens) {
                if (et !in rawTokens && et in expandedHevy) {
                    synHits++
                    score += 14.0
                }
            }
            if (directHits == 0 && synHits == 0) continue

            val denom = maxOf(rawTokens.size, exTokens.size).coerceAtLeast(1)
            score += ((directHits + synHits * 0.7) / denom.toDouble()) * 30.0

            if (ex.catalogKey != null) score += 8.0
            val exIsSingle = ex.sides == ExerciseFields.SIDES_ONE_SIDE || ex.unilateral || exNorm.contains("single")
            if (wantsSingle && exIsSingle) score += 16.0
            if (!wantsSingle && exIsSingle) score -= 12.0
            if (wantsBar && ex.accessory.equals(Accessories.BAR, ignoreCase = true)) score += 14.0
            if (wantsRope && ex.accessory.equals(Accessories.ROPE, ignoreCase = true)) score += 14.0
            if (wantsIncline && exNorm.contains("incline")) score += 18.0
            if (wantsDecline && exNorm.contains("decline")) score += 18.0
            if (wantsIncline && exNorm.contains("decline")) score -= 15.0
            if (wantsDecline && exNorm.contains("incline")) score -= 15.0

            val extraTokens = exTokens.count { it !in expandedHevy }
            score -= extraTokens * 4.0

            if (score >= 22.0) scored.add(ex to score)
        }

        scored.sortWith(compareByDescending<Pair<Exercise, Double>> { it.second }.thenBy { it.first.name })
        return scored.take(limit).map { it.first }
    }

    /**
     * Preserves the Hevy source weight interpretation (`per_arm` vs `total`) when changing the
     * target Swonal exercise, because `weightMode` describes how Hevy logged the source weight
     * rather than the destination Tonal attachment.
     */
    fun suggestedWeightModeForSwonalExercise(ex: Exercise, currentMode: String): String {
        @Suppress("UNUSED_PARAMETER")
        val unused = ex
        return HevyWeightMode.normalize(currentMode)
    }

    private fun mapMuscleGroup(raw: String?): String? {
        val v = raw?.trim()?.lowercase(Locale.US) ?: return null
        return when (v) {
            "chest" -> "Chest"
            "lats", "upper_back", "lower_back", "traps" -> "Back"
            "shoulders" -> "Shoulders"
            "biceps" -> "Biceps"
            "triceps" -> "Triceps"
            "forearms" -> "Forearms"
            "quadriceps", "hamstrings", "glutes", "calves", "adductors", "abductors" -> "Legs"
            "abdominals" -> "Core"
            "full_body", "cardio" -> "Full Body"
            else -> null
        }
    }

    private fun inferMuscleGroupFromTitle(lower: String): String = when {
        lower.contains("bench") || lower.contains("chest") || lower.contains("decline press") || lower.contains("pec") -> "Chest"
        lower.contains("pulldown") || lower.contains("row") || lower.contains("lat") || lower.contains("pull up") || lower.contains("chin up") -> "Back"
        lower.contains("shoulder") || lower.contains("lateral raise") || lower.contains("front raise") || lower.contains("delt") -> "Shoulders"
        lower.contains("tricep") || lower.contains("pushdown") || lower.contains("skull") -> "Triceps"
        lower.contains("bicep") || lower.contains("curl") -> "Biceps"
        lower.contains("squat") || lower.contains("deadlift") || lower.contains("lunge") || lower.contains("calf") || lower.contains("leg") -> "Legs"
        lower.contains("crunch") || lower.contains("twist") || lower.contains("plank") || lower.contains("ab ") -> "Core"
        else -> "Full Body"
    }
}
