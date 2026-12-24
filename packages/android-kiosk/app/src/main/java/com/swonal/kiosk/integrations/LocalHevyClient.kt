package com.swonal.kiosk.integrations

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.db.countHevyMappings
import com.swonal.kiosk.db.getHevyExerciseMapping
import com.swonal.kiosk.db.getHevyRoutineLink
import com.swonal.kiosk.db.getHevyRoutineLinkByTemplateId
import com.swonal.kiosk.db.listHevyExerciseMappings
import com.swonal.kiosk.db.listHevyRoutineLinks
import com.swonal.kiosk.db.upsertExercisePrefIfNewer
import com.swonal.kiosk.db.upsertHevyExerciseMapping
import com.swonal.kiosk.db.upsertHevyRoutineTemplateAndLink
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.net.SwonalTlsConfig
import com.swonal.kiosk.util.BugReportSanitizer
import com.swonal.kiosk.util.IsoTime
import com.swonal.kiosk.util.SecretCipher
import com.swonal.kiosk.util.UrlSecurity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Strictly read-only Hevy Pro v1 API client & sync engine for Standalone Swonal Kiosk (API 23+).
 *
 * Outbound requests are limited exclusively to HTTP `GET` against `https://api.hevyapp.com/v1/...`
 * authenticated with the user's locally encrypted `api-key` header. No `POST`/`PUT`/`PATCH`/`DELETE`
 * writes to Hevy are implemented.
 */
class LocalHevyClient(
    private val db: SwonalDatabase,
    private val cipher: SecretCipher,
    tlsConfig: SwonalTlsConfig? = null,
    private val baseUrl: String = DEFAULT_BASE_URL,
    httpClientOverride: OkHttpClient? = null
) {
    private val syncMutex = Mutex()
    private val stateMutex = Mutex()
    private val configVersion = AtomicLong(0L)
    private val normalizedBaseUrl: String = baseUrl.trim().removeSuffix("/")

    private val client: OkHttpClient = httpClientOverride ?: OkHttpClient.Builder().apply {
        connectTimeout(10, TimeUnit.SECONDS)
        readTimeout(20, TimeUnit.SECONDS)
        writeTimeout(10, TimeUnit.SECONDS)
        dns(UrlSecurity.createSafeDns(allowLoopback = false))
        followRedirects(false)
        followSslRedirects(false)
        if (tlsConfig != null) {
            sslSocketFactory(tlsConfig.sslSocketFactory, tlsConfig.trustManager)
        }
    }.build()

    suspend fun loadConfig(): StoredHevyConfig {
        val raw = db.getSetting(SETTING_HEVY_CONFIG) ?: return StoredHevyConfig()
        return runCatching { SwonalJson.decodeFromString<StoredHevyConfig>(raw) }
            .getOrDefault(StoredHevyConfig())
    }

    private suspend fun saveConfig(cfg: StoredHevyConfig) {
        db.setSetting(SETTING_HEVY_CONFIG, SwonalJson.encodeToString(cfg))
    }

    suspend fun updateConfig(apiKey: String? = null, clearApiKey: Boolean = false): HevyStatus {
        val validatedKey = when {
            clearApiKey -> null
            apiKey == null -> null
            apiKey.isBlank() -> ""
            else -> HevyApiKeyValidator.validateOrThrow(apiKey)
        }
        stateMutex.withLock {
            val cur = loadConfig()
            val nextKeyEnc = when {
                clearApiKey -> null
                apiKey == null -> cur.apiKeyEnc
                validatedKey.isNullOrEmpty() -> null
                else -> cipher.encrypt(validatedKey)
            }
            val updated = cur.copy(
                apiKeyEnc = nextKeyEnc,
                lastError = if (clearApiKey || !validatedKey.isNullOrEmpty()) null else cur.lastError
            )
            saveConfig(updated)
            configVersion.incrementAndGet()
        }
        return getStatus()
    }

    suspend fun getStatus(): HevyStatus {
        val cfg = loadConfig()
        val hasKey = !cfg.apiKeyEnc.isNullOrBlank() && !decryptApiKey(cfg).isNullOrBlank()
        val mappingCount = db.countHevyMappings()
        val syncedRoutineCount = db.listHevyRoutineLinks().size
        return HevyStatus(
            configured = hasKey,
            readOnly = true,
            apiBaseUrl = normalizedBaseUrl,
            lastSyncedAt = cfg.lastSyncedAt,
            lastError = cfg.lastError,
            lastSyncSummary = cfg.lastSyncSummary,
            mappingCount = mappingCount,
            syncedRoutineCount = syncedRoutineCount
        )
    }

    suspend fun listMappings(): List<HevyExerciseMapping> = db.listHevyExerciseMappings()

    suspend fun getMapping(hevyTemplateId: String): HevyExerciseMapping? =
        db.getHevyExerciseMapping(hevyTemplateId)

    /** Finds the Hevy mapping currently linked to [swonalExerciseId], if any. */
    suspend fun findMappingBySwonalExerciseId(swonalExerciseId: String): HevyExerciseMapping? =
        db.listHevyExerciseMappings().firstOrNull { it.swonalExerciseId == swonalExerciseId }

    /**
     * Fallback lookup for legacy Hevy routines synced before per-item `hevyTemplateId` was stored
     * directly on `WorkoutBlockItem` / `RoutineStep`. Returns null for non-Hevy routines, for
     * modern Hevy routines carrying per-item `hevyTemplateId`, and when multiple Hevy mappings
     * ambiguously share [swonalExerciseId].
     */
    suspend fun findLegacyMappingForHevyTemplate(
        swonalTemplateId: String,
        swonalExerciseId: String
    ): HevyExerciseMapping? {
        val tplId = swonalTemplateId.trim().takeIf { it.isNotEmpty() } ?: return null
        val link = db.getHevyRoutineLinkByTemplateId(tplId) ?: return null
        val tpl = db.getTemplateById(link.swonalTemplateId) ?: return null
        val hasPerItemProvenance = tpl.blocks.any { b -> b.items.any { !it.hevyTemplateId.isNullOrBlank() } }
        if (hasPerItemProvenance) return null
        val matches = db.listHevyExerciseMappings().filter { it.swonalExerciseId == swonalExerciseId }
        return matches.singleOrNull()
    }

    /**
     * Updates a user's Hevy -> Swonal mapping (`swonalExerciseId`, `isOffTonal`, `weightMode`),
     * marks it as manually customized (`autoMapped = false`), recomputes `lastWeightLb` from
     * `lastWeightKg`, optionally updates a custom exercise's `place` if appropriate, and refreshes
     * `targetWeightLb` on any synced Hevy routines referencing this exercise.
     */
    suspend fun updateMapping(
        hevyTemplateId: String,
        swonalExerciseId: String? = null,
        updateSwonalExerciseId: Boolean = false,
        isOffTonal: Boolean? = null,
        weightMode: String? = null,
        tonalAccessory: String? = null
    ): HevyExerciseMapping = stateMutex.withLock {
        val existing = db.getHevyExerciseMapping(hevyTemplateId)
            ?: throw IllegalArgumentException("Hevy exercise mapping not found: $hevyTemplateId")
        if (weightMode != null && !HevyWeightMode.isValid(weightMode)) {
            throw IllegalArgumentException("weightMode must be 'per_arm' or 'total'")
        }
        val cleanAccessory = tonalAccessory?.let { Accessories.normalize(it) }
        if (tonalAccessory != null && cleanAccessory == null) {
            throw IllegalArgumentException("tonalAccessory must be HANDLES, BAR, or ROPE")
        }

        val nextOffTonal = if (cleanAccessory != null) false else (isOffTonal ?: existing.isOffTonal)
        var nextWeightMode = weightMode?.let { HevyWeightMode.normalize(it) } ?: existing.weightMode
        var nextSwonalId = if (updateSwonalExerciseId) {
            swonalExerciseId?.trim()?.takeIf { it.isNotEmpty() }?.also { id ->
                requireNotNull(db.getExerciseById(id)) { "Swonal exercise not found: $id" }
            }
        } else {
            existing.swonalExerciseId
        }

        // Direct "Do THIS move on Tonal with HANDLES / ROPE / BAR":
        // - If already linked to a custom exercise, update its place="tonal", accessory, and smart arm positions.
        // - If linked to a built-in catalog exercise (e.g. BAR-only Incline Bench Press), reuse or create a
        //   dedicated custom On-Tonal exercise with the requested attachment so the built-in catalog stays intact.
        if (cleanAccessory != null && !updateSwonalExerciseId) {
            val linked = nextSwonalId?.let { db.getExerciseById(it) }
            val inferred = HevyExerciseInference.infer(
                title = existing.hevyTitle,
                equipment = existing.hevyEquipment,
                hasWeights = (existing.lastWeightKg ?: 0.0) > 0.0
            )
            val targetEx = if (linked != null && linked.catalogKey == null) {
                db.updateExercise(
                    exerciseId = linked.id,
                    accessory = cleanAccessory,
                    recommendedHeight = if (linked.recommendedHeight == 4 && linked.recommendedRotation == 2 && linked.recommendedAngle == 1) inferred.recommendedHeight else null,
                    recommendedRotation = if (linked.recommendedHeight == 4 && linked.recommendedRotation == 2 && linked.recommendedAngle == 1) inferred.recommendedRotation else null,
                    recommendedAngle = if (linked.recommendedHeight == 4 && linked.recommendedRotation == 2 && linked.recommendedAngle == 1) inferred.recommendedAngle else null,
                    place = ExerciseFields.PLACE_TONAL
                ) ?: linked
            } else {
                val allExercises = db.listExercises()
                val existingCustom = allExercises.firstOrNull {
                    it.catalogKey == null && it.notes?.contains("(${existing.hevyTemplateId})") == true
                }
                if (existingCustom != null) {
                    db.updateExercise(
                        exerciseId = existingCustom.id,
                        accessory = cleanAccessory,
                        place = ExerciseFields.PLACE_TONAL
                    ) ?: existingCustom
                } else {
                    val label = cleanAccessory.lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }
                    val baseName = "${existing.hevyTitle.trim().ifEmpty { existing.hevyTemplateId }} ($label)"
                    db.createExercise(
                        name = allocateUniqueExerciseName(baseName, isOffTonal = false, existingExercises = allExercises),
                        muscleGroup = inferred.muscleGroup,
                        accessory = cleanAccessory,
                        recommendedHeight = inferred.recommendedHeight,
                        recommendedRotation = inferred.recommendedRotation,
                        recommendedAngle = inferred.recommendedAngle,
                        unilateral = inferred.sides != ExerciseFields.SIDES_TOGETHER,
                        notes = "Imported from Hevy (${existing.hevyTemplateId})",
                        muscleGroups = inferred.muscleGroups,
                        place = ExerciseFields.PLACE_TONAL,
                        sides = inferred.sides,
                        tracking = inferred.tracking
                    )
                }
            }
            nextSwonalId = targetEx.id
            if (weightMode == null && existing.isOffTonal) {
                nextWeightMode = HevyExerciseInference.suggestedWeightModeForSwonalExercise(targetEx, existing.weightMode)
            }
        } else if (isOffTonal != null) {
            val linked = nextSwonalId?.let { db.getExerciseById(it) }
            val desiredPlace = if (nextOffTonal) ExerciseFields.PLACE_OFF_TONAL else ExerciseFields.PLACE_TONAL
            if (linked != null && linked.catalogKey == null) {
                if (!linked.place.equals(desiredPlace, ignoreCase = true)) {
                    db.updateExercise(exerciseId = linked.id, place = desiredPlace)
                }
            } else if (nextOffTonal && !updateSwonalExerciseId && (linked == null || !linked.place.equals(ExerciseFields.PLACE_OFF_TONAL, ignoreCase = true))) {
                val allExercises = db.listExercises()
                val inferred = HevyExerciseInference.infer(
                    title = existing.hevyTitle,
                    equipment = existing.hevyEquipment,
                    hasWeights = (existing.lastWeightKg ?: 0.0) > 0.0
                )
                val existingOffTonal = HevyExerciseInference.findBestSwonalMatch(
                    hevyTitle = existing.hevyTitle,
                    isOffTonal = true,
                    preferredAccessory = inferred.accessory,
                    exercises = allExercises
                ) ?: allExercises.firstOrNull {
                    it.place.equals(ExerciseFields.PLACE_OFF_TONAL, ignoreCase = true) &&
                        it.notes?.contains("(${existing.hevyTemplateId})") == true
                }
                val offTonalEx = existingOffTonal ?: db.createExercise(
                    name = allocateUniqueExerciseName(existing.hevyTitle, isOffTonal = true, existingExercises = allExercises),
                    muscleGroup = inferred.muscleGroup,
                    accessory = if ((existing.lastWeightKg ?: 0.0) > 0.0) Accessories.HANDLES else Accessories.BODYWEIGHT,
                    unilateral = inferred.sides != ExerciseFields.SIDES_TOGETHER,
                    notes = "Imported from Hevy (${existing.hevyTemplateId})",
                    muscleGroups = inferred.muscleGroups,
                    place = ExerciseFields.PLACE_OFF_TONAL,
                    sides = inferred.sides,
                    tracking = inferred.tracking
                )
                nextSwonalId = offTonalEx.id
            }
        }

        val recomputedLb = HevyWeightConverter.hevyKgToSwonalLb(
            weightKg = existing.lastWeightKg,
            weightMode = nextWeightMode,
            isOffTonal = nextOffTonal
        )
        val saved = db.upsertHevyExerciseMapping(
            existing.copy(
                swonalExerciseId = nextSwonalId,
                isOffTonal = nextOffTonal,
                weightMode = nextWeightMode,
                lastWeightLb = recomputedLb,
                autoMapped = false
            )
        )

        // Propagate updated exercise ID / weight to already-synced Hevy routines immediately.
        propagateMappingChangeToSyncedTemplates(
            previousExerciseId = existing.swonalExerciseId,
            updatedMapping = saved
        )
        saved
    }

    /**
     * Resets a manually overridden Hevy mapping back to locally auto-inferred defaults (`autoMapped = true`)
     * without making any outbound network calls to Hevy, recalculates `lastWeightLb`, and updates synced
     * routines immediately.
     */
    suspend fun resetMappingToAuto(hevyTemplateId: String): HevyExerciseMapping = stateMutex.withLock {
        val existing = db.getHevyExerciseMapping(hevyTemplateId)
            ?: throw IllegalArgumentException("Hevy exercise mapping not found: $hevyTemplateId")
        val allExercises = db.listExercises().toMutableList()
        val hasWeights = (existing.lastWeightKg ?: 0.0) > 0.0
        val inferred = HevyExerciseInference.infer(
            title = existing.hevyTitle,
            equipment = existing.hevyEquipment,
            hevyType = existing.hevyType,
            hasWeights = hasWeights,
            hasDurationOnly = existing.isDurationOnly
        )
        val desiredPlace = if (inferred.isOffTonal) ExerciseFields.PLACE_OFF_TONAL else ExerciseFields.PLACE_TONAL
        val candidate = HevyExerciseInference.findBestSwonalMatch(
            hevyTitle = existing.hevyTitle,
            isOffTonal = inferred.isOffTonal,
            preferredAccessory = inferred.accessory,
            exercises = allExercises
        ) ?: allExercises.firstOrNull {
            it.catalogKey == null &&
                it.notes?.contains("(${existing.hevyTemplateId})") == true &&
                it.place.equals(desiredPlace, ignoreCase = true)
        } ?: allExercises.firstOrNull {
            it.catalogKey == null && it.notes?.contains("(${existing.hevyTemplateId})") == true
        }
        val matched = when {
            candidate != null && candidate.catalogKey == null &&
                candidate.notes?.contains("(${existing.hevyTemplateId})") == true -> {
                // Restore inferred attachment, arm positions, and place on import-owned custom exercises.
                db.updateExercise(
                    exerciseId = candidate.id,
                    accessory = inferred.accessory,
                    recommendedHeight = inferred.recommendedHeight,
                    recommendedRotation = inferred.recommendedRotation,
                    recommendedAngle = inferred.recommendedAngle,
                    place = desiredPlace
                ) ?: candidate
            }
            candidate != null -> candidate
            else -> db.createExercise(
                name = allocateUniqueExerciseName(
                    baseName = existing.hevyTitle.trim().ifEmpty { "Hevy Exercise ${existing.hevyTemplateId}" },
                    isOffTonal = inferred.isOffTonal,
                    existingExercises = allExercises
                ),
                muscleGroup = inferred.muscleGroup,
                accessory = inferred.accessory,
                recommendedHeight = inferred.recommendedHeight,
                recommendedRotation = inferred.recommendedRotation,
                recommendedAngle = inferred.recommendedAngle,
                unilateral = inferred.sides != ExerciseFields.SIDES_TOGETHER,
                notes = "Imported from Hevy (${existing.hevyTemplateId})",
                muscleGroups = inferred.muscleGroups,
                place = desiredPlace,
                sides = inferred.sides,
                tracking = inferred.tracking
            )
        }

        val recomputedLb = HevyWeightConverter.hevyKgToSwonalLb(
            weightKg = existing.lastWeightKg,
            weightMode = inferred.weightMode,
            isOffTonal = inferred.isOffTonal
        )
        val saved = db.upsertHevyExerciseMapping(
            existing.copy(
                swonalExerciseId = matched.id,
                isOffTonal = inferred.isOffTonal,
                weightMode = inferred.weightMode,
                lastWeightLb = recomputedLb,
                autoMapped = true
            )
        )
        propagateMappingChangeToSyncedTemplates(
            previousExerciseId = existing.swonalExerciseId,
            updatedMapping = saved
        )
        saved
    }

    /**
     * Executes a strictly read-only "Sync from Hevy":
     * 1. `GET /v1/routines` (all pages)
     * 2. `GET /v1/workouts` (recent pages, newest first) to extract latest working set weights
     * 3. `GET /v1/exercise_history/{exerciseTemplateId}` for any routine exercise missing from recent workouts
     * 4. Optional `GET /v1/exercise_templates/{exerciseTemplateId}` for newly discovered unmapped exercises
     * 5. Upserts `hevy_exercise_mappings`, Swonal `workout_templates` (with default starting weights set
     *    to the last weight logged in Hevy), `hevy_routine_links`, and `exercise_settings` defaults.
     */
    suspend fun syncFromHevy(
        userId: String,
        maxWorkoutPages: Int = DEFAULT_WORKOUT_PAGES
    ): HevySyncSummary = syncMutex.withLock {
        val (apiKey, startConfigVersion) = stateMutex.withLock {
            val cfg = loadConfig()
            val key = decryptApiKey(cfg)?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Hevy API key is not configured")
            HevyApiKeyValidator.validateOrThrow(key) to configVersion.get()
        }
        requireNotNull(db.getUserById(userId)) { "Target lifter not found: $userId" }

        try {
            val routines = fetchAllRoutines(apiKey)
            val workouts = fetchRecentWorkouts(apiKey, maxPages = maxWorkoutPages.coerceIn(1, 20))
            val latestByTemplate = HashMap<String, LatestHevyLog>()

            // Scan workouts newest-first so the first weighted working log wins for each template ID.
            val sortedWorkouts = workouts.sortedByDescending { workoutSortEpochMs(it) }
            for (workout in sortedWorkouts) {
                val workoutTs = workout.startTime ?: workout.endTime ?: workout.updatedAt ?: workout.createdAt
                val workoutMs = HevyIsoTime.parseEpochMs(workoutTs)
                for (ex in workout.exercises) {
                    val tid = ex.exerciseTemplateId.trim()
                    if (tid.isEmpty()) continue
                    val best = pickWorkingSet(ex.sets) ?: continue
                    val current = latestByTemplate[tid]
                    if (current == null || workoutMs > current.epochMs) {
                        latestByTemplate[tid] = LatestHevyLog(
                            weightKg = best.weightKg,
                            reps = best.reps,
                            workoutAt = workoutTs,
                            epochMs = workoutMs
                        )
                    }
                }
            }

            // Collect every unique template ID referenced by saved routines.
            val routineExerciseMeta = LinkedHashMap<String, HevyRoutineExerciseDto>()
            for (routine in routines) {
                for (ex in routine.exercises) {
                    val tid = ex.exerciseTemplateId.trim()
                    if (tid.isNotEmpty() && !routineExerciseMeta.containsKey(tid)) {
                        routineExerciseMeta[tid] = ex
                    }
                }
            }

            // Fallback to GET /v1/exercise_history/{exerciseTemplateId} for routine exercises not seen
            // in the recent workouts window (or seen without a weighted working set).
            var historyLookups = 0
            for (tid in routineExerciseMeta.keys) {
                val existingLog = latestByTemplate[tid]
                if (existingLog?.weightKg != null) continue
                historyLookups++
                val historyEntries = runCatching { fetchExerciseHistory(apiKey, tid) }.getOrDefault(emptyList())
                val bestHistory = pickLatestHistoryEntry(historyEntries)
                if (bestHistory != null) {
                    latestByTemplate[tid] = bestHistory
                }
            }

            // Prefetch exercise template metadata for newly discovered templates outside stateMutex
            // so concurrent mapping edits aren't blocked on HTTP calls.
            val preExistingMappings = db.listHevyExerciseMappings().associateBy { it.hevyTemplateId }
            val prefetchedTemplates = HashMap<String, HevyExerciseTemplateDto?>()
            for (tid in routineExerciseMeta.keys) {
                val existingMap = preExistingMappings[tid]
                if (existingMap == null || existingMap.swonalExerciseId == null) {
                    prefetchedTemplates[tid] = fetchExerciseTemplate(apiKey, tid)
                }
            }

            // Commit mappings, routines, links, and status under stateMutex so concurrent manual
            // edits or API-key changes made during the network fetches are never overwritten.
            stateMutex.withLock {
                val existingExercises = db.listExercises().toMutableList()
                val existingMappings = db.listHevyExerciseMappings().associateBy { it.hevyTemplateId }
                val resolvedMappings = HashMap<String, HevyExerciseMapping>()
                var exercisesCreated = 0

                for ((tid, routineEx) in routineExerciseMeta) {
                    val existingMap = existingMappings[tid]
                    val latest = latestByTemplate[tid]
                    val routineFallbackKg = pickWorkingSet(routineEx.sets)?.weightKg
                    val effectiveKg = latest?.weightKg ?: routineFallbackKg
                    val hasDurationOnly = routineEx.sets.isNotEmpty() &&
                        routineEx.sets.all { (it.durationSeconds ?: 0) > 0 && it.reps == null && it.repRange == null }
                    val hasWeights = effectiveKg != null && effectiveKg > 0.0

                    val (swonalExercise, isOffTonal, weightMode, equipment, autoMapped) =
                        if (existingMap != null && !existingMap.autoMapped && existingMap.swonalExerciseId != null) {
                            val linked = existingExercises.firstOrNull { it.id == existingMap.swonalExerciseId }
                            if (linked != null) {
                                MappingResolution(
                                    exercise = linked,
                                    isOffTonal = existingMap.isOffTonal,
                                    weightMode = existingMap.weightMode,
                                    equipment = existingMap.hevyEquipment,
                                    autoMapped = false
                                )
                            } else {
                                autoResolveExercise(
                                    tplMeta = prefetchedTemplates[tid],
                                    templateId = tid,
                                    title = routineEx.title,
                                    hasWeights = hasWeights,
                                    hasDurationOnly = hasDurationOnly,
                                    existingExercises = existingExercises,
                                    preserveOffTonal = existingMap.isOffTonal,
                                    preserveWeightMode = existingMap.weightMode
                                ).also { if (it.created) exercisesCreated++ }
                            }
                        } else if (existingMap != null && existingMap.swonalExerciseId != null) {
                            val linked = existingExercises.firstOrNull { it.id == existingMap.swonalExerciseId }
                            if (linked != null) {
                                MappingResolution(
                                    exercise = linked,
                                    isOffTonal = existingMap.isOffTonal,
                                    weightMode = existingMap.weightMode,
                                    equipment = existingMap.hevyEquipment,
                                    autoMapped = existingMap.autoMapped
                                )
                            } else {
                                autoResolveExercise(
                                    tplMeta = prefetchedTemplates[tid],
                                    templateId = tid,
                                    title = routineEx.title,
                                    hasWeights = hasWeights,
                                    hasDurationOnly = hasDurationOnly,
                                    existingExercises = existingExercises,
                                    preserveOffTonal = existingMap.isOffTonal,
                                    preserveWeightMode = existingMap.weightMode
                                ).also { if (it.created) exercisesCreated++ }
                            }
                        } else {
                            autoResolveExercise(
                                tplMeta = prefetchedTemplates[tid],
                                templateId = tid,
                                title = routineEx.title,
                                hasWeights = hasWeights,
                                hasDurationOnly = hasDurationOnly,
                                existingExercises = existingExercises
                            ).also { if (it.created) exercisesCreated++ }
                        }

                    val computedLb = HevyWeightConverter.hevyKgToSwonalLb(
                        weightKg = effectiveKg,
                        weightMode = weightMode,
                        isOffTonal = isOffTonal
                    )
                    val savedMapping = db.upsertHevyExerciseMapping(
                        HevyExerciseMapping(
                            hevyTemplateId = tid,
                            hevyTitle = routineEx.title.trim().ifEmpty { tid },
                            hevyEquipment = equipment,
                            hevyType = prefetchedTemplates[tid]?.type ?: existingMap?.hevyType,
                            isDurationOnly = hasDurationOnly,
                            swonalExerciseId = swonalExercise.id,
                            swonalExerciseName = swonalExercise.name,
                            swonalExercisePlace = swonalExercise.place,
                            isOffTonal = isOffTonal,
                            weightMode = weightMode,
                            lastWeightKg = effectiveKg,
                            lastWeightLb = computedLb,
                            lastReps = latest?.reps ?: pickDefaultReps(routineEx.sets),
                            lastWorkoutAt = latest?.workoutAt,
                            autoMapped = autoMapped
                        )
                    )
                    resolvedMappings[tid] = savedMapping
                }

                // Upsert Swonal WorkoutTemplates + Hevy routine links atomically and seed exercise_settings.
                val nowIso = IsoTime.nowIso()
                var routinesCreated = 0
                var routinesUpdated = 0
                var weightsApplied = 0

                for (routine in routines) {
                    val routineId = routine.id.trim()
                    if (routineId.isEmpty() || routine.exercises.isEmpty()) continue

                    val built = buildBlocksForRoutine(routine, resolvedMappings, existingExercises)
                    if (built.blocks.isEmpty()) continue
                    weightsApplied += built.weightsAppliedCount

                    val title = routine.title.trim().ifEmpty { "Hevy Routine" }
                    val description = "Synced from Hevy ($nowIso)"
                    val (_, wasUpdated) = db.upsertHevyRoutineTemplateAndLink(
                        hevyRoutineId = routineId,
                        userId = userId,
                        title = title,
                        description = description,
                        blocks = built.blocks,
                        hevyUpdatedAt = routine.updatedAt,
                        syncedAtIso = nowIso,
                        itemHevyIdsJson = null
                    )
                    if (wasUpdated) routinesUpdated++ else routinesCreated++

                    // Atomically seed remembered default weights in exercise_settings when Hevy history
                    // is newer than any local Swonal entry.
                    for (seed in built.prefSeeds) {
                        seedExercisePrefIfNewer(userId, seed)
                    }
                }

                val summary = HevySyncSummary(
                    userId = userId,
                    routinesSynced = routinesCreated + routinesUpdated,
                    routinesCreated = routinesCreated,
                    routinesUpdated = routinesUpdated,
                    workoutsScanned = workouts.size,
                    exerciseHistoryLookups = historyLookups,
                    mappingsTotal = db.countHevyMappings(),
                    exercisesCreated = exercisesCreated,
                    weightsApplied = weightsApplied,
                    syncedAt = nowIso
                )
                if (configVersion.get() == startConfigVersion) {
                    val latestCfg = loadConfig()
                    saveConfig(latestCfg.copy(lastSyncedAt = nowIso, lastError = null, lastSyncSummary = summary))
                }
                summary
            }
        } catch (t: Throwable) {
            val safeMessage = sanitizeSyncError(t, apiKey)
            runCatching {
                stateMutex.withLock {
                    if (configVersion.get() == startConfigVersion) {
                        val latestCfg = loadConfig()
                        saveConfig(latestCfg.copy(lastError = safeMessage))
                    }
                }
            }
            if (t is IOException) throw IOException(safeMessage)
            throw IllegalStateException(safeMessage)
        }
    }

    // --- Read-Only Hevy HTTP GET Methods (NEVER POST/PUT/PATCH/DELETE) ---

    private suspend fun fetchAllRoutines(apiKey: String): List<HevyRoutineDto> {
        val out = ArrayList<HevyRoutineDto>()
        var page = 1
        var pageCount = 1
        while (page <= pageCount && page <= MAX_ROUTINE_PAGES) {
            val body = httpGetJson("/v1/routines?page=$page&pageSize=$ROUTINES_PAGE_SIZE", apiKey)
            val parsed = SwonalJson.decodeFromString<HevyRoutinesPageDto>(body)
            out.addAll(parsed.routines)
            pageCount = parsed.pageCount.coerceAtLeast(1)
            page++
        }
        return out
    }

    private suspend fun fetchRecentWorkouts(apiKey: String, maxPages: Int): List<HevyWorkoutDto> {
        val out = ArrayList<HevyWorkoutDto>()
        var page = 1
        var pageCount = 1
        while (page <= pageCount && page <= maxPages) {
            val body = httpGetJson("/v1/workouts?page=$page&pageSize=$WORKOUTS_PAGE_SIZE", apiKey)
            val parsed = SwonalJson.decodeFromString<HevyWorkoutsPageDto>(body)
            out.addAll(parsed.workouts)
            pageCount = parsed.pageCount.coerceAtLeast(1)
            page++
        }
        return out
    }

    private suspend fun fetchExerciseHistory(apiKey: String, exerciseTemplateId: String): List<HevyExerciseHistoryEntryDto> {
        val encoded = URLEncoder.encode(exerciseTemplateId, "UTF-8")
        val body = httpGetJson("/v1/exercise_history/$encoded", apiKey)
        return SwonalJson.decodeFromString<HevyExerciseHistoryResponseDto>(body).exerciseHistory
    }

    private class HevyHttpStatusException(val statusCode: Int, message: String) : IOException(message)

    private suspend fun fetchExerciseTemplate(apiKey: String, exerciseTemplateId: String): HevyExerciseTemplateDto? {
        val encoded = URLEncoder.encode(exerciseTemplateId, "UTF-8")
        return try {
            val body = httpGetJson("/v1/exercise_templates/$encoded", apiKey)
            SwonalJson.decodeFromString<HevyExerciseTemplateDto>(body)
        } catch (e: HevyHttpStatusException) {
            if (e.statusCode == 404) null else throw e
        }
    }

    private suspend fun httpGetJson(pathAndQuery: String, apiKey: String): String = withContext(Dispatchers.IO) {
        val url = "$normalizedBaseUrl$pathAndQuery"
        val req = Request.Builder()
            .url(url)
            .header("api-key", apiKey)
            .header("Accept", "application/json")
            .get()
            .build()
        client.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val hint = when (resp.code) {
                    401, 403 -> "Hevy rejected the API key (HTTP ${resp.code})"
                    404 -> "Hevy endpoint not found (HTTP 404)"
                    429 -> "Hevy API rate limit reached (HTTP 429)"
                    else -> "Hevy API request failed (HTTP ${resp.code})"
                }
                throw HevyHttpStatusException(resp.code, hint)
            }
            raw
        }
    }

    // --- Exercise Matching, Creation & Routine Block Construction ---

    private data class LatestHevyLog(
        val weightKg: Double?,
        val reps: Int?,
        val workoutAt: String?,
        val epochMs: Long
    )

    private data class MappingResolution(
        val exercise: Exercise,
        val isOffTonal: Boolean,
        val weightMode: String,
        val equipment: String?,
        val autoMapped: Boolean,
        val created: Boolean = false
    )

    private data class PrefSeed(
        val exerciseId: String,
        val weightLb: Double,
        val targetReps: Int,
        val lastReps: Int?,
        val accessory: String,
        val workoutEpochMs: Long
    )

    private data class BuiltRoutine(
        val blocks: List<WorkoutBlock>,
        val itemHevyIds: List<List<String>>,
        val weightsAppliedCount: Int,
        val prefSeeds: List<PrefSeed>
    )

    private suspend fun autoResolveExercise(
        tplMeta: HevyExerciseTemplateDto?,
        templateId: String,
        title: String,
        hasWeights: Boolean,
        hasDurationOnly: Boolean,
        existingExercises: MutableList<Exercise>,
        preserveOffTonal: Boolean? = null,
        preserveWeightMode: String? = null
    ): MappingResolution {
        val inferred = HevyExerciseInference.infer(
            title = title,
            equipment = tplMeta?.equipment,
            hevyType = tplMeta?.type,
            primaryMuscleGroup = tplMeta?.primaryMuscleGroup,
            secondaryMuscleGroups = tplMeta?.secondaryMuscleGroups.orEmpty(),
            hasWeights = hasWeights,
            hasDurationOnly = hasDurationOnly
        )
        val isOffTonal = preserveOffTonal ?: inferred.isOffTonal
        val weightMode = preserveWeightMode ?: inferred.weightMode

        val matched = HevyExerciseInference.findBestSwonalMatch(
            hevyTitle = title,
            isOffTonal = isOffTonal,
            preferredAccessory = inferred.accessory,
            exercises = existingExercises
        )
        if (matched != null) {
            return MappingResolution(
                exercise = matched,
                isOffTonal = isOffTonal,
                weightMode = weightMode,
                equipment = tplMeta?.equipment,
                autoMapped = true,
                created = false
            )
        }

        // Create a unique Swonal exercise so the routine is immediately runnable with the right place.
        val uniqueName = allocateUniqueExerciseName(
            baseName = title.trim().ifEmpty { "Hevy Exercise $templateId" },
            isOffTonal = isOffTonal,
            existingExercises = existingExercises
        )
        val created = db.createExercise(
            name = uniqueName,
            muscleGroup = inferred.muscleGroup,
            accessory = inferred.accessory,
            recommendedHeight = inferred.recommendedHeight,
            recommendedRotation = inferred.recommendedRotation,
            recommendedAngle = inferred.recommendedAngle,
            unilateral = inferred.sides != ExerciseFields.SIDES_TOGETHER,
            notes = "Imported from Hevy ($templateId)",
            muscleGroups = inferred.muscleGroups,
            place = if (isOffTonal) ExerciseFields.PLACE_OFF_TONAL else ExerciseFields.PLACE_TONAL,
            sides = inferred.sides,
            tracking = inferred.tracking
        )
        existingExercises.add(created)
        return MappingResolution(
            exercise = created,
            isOffTonal = isOffTonal,
            weightMode = weightMode,
            equipment = tplMeta?.equipment,
            autoMapped = true,
            created = true
        )
    }

    private fun allocateUniqueExerciseName(
        baseName: String,
        isOffTonal: Boolean,
        existingExercises: List<Exercise>
    ): String {
        val existingNames = existingExercises.map { it.name.trim().lowercase(Locale.US) }.toSet()
        if (baseName.lowercase(Locale.US) !in existingNames) return baseName
        val suffix = if (isOffTonal) " (Off-Tonal)" else " (Hevy)"
        val candidate = "$baseName$suffix"
        if (candidate.lowercase(Locale.US) !in existingNames) return candidate
        var n = 2
        while ("$candidate $n".lowercase(Locale.US) in existingNames) n++
        return "$candidate $n"
    }

    private fun buildBlocksForRoutine(
        routine: HevyRoutineDto,
        mappings: Map<String, HevyExerciseMapping>,
        exercises: List<Exercise>
    ): BuiltRoutine {
        val exerciseById = exercises.associateBy { it.id }
        val sortedExercises = routine.exercises.sortedBy { it.index }
        val blocks = ArrayList<WorkoutBlock>()
        val itemHevyIds = ArrayList<List<String>>()
        val prefSeeds = ArrayList<PrefSeed>()
        var weightsApplied = 0

        var idx = 0
        while (idx < sortedExercises.size) {
            val first = sortedExercises[idx]
            val group = ArrayList<HevyRoutineExerciseDto>()
            group.add(first)
            val supersetId = first.supersetId
            if (supersetId != null) {
                var nextIdx = idx + 1
                while (nextIdx < sortedExercises.size && sortedExercises[nextIdx].supersetId == supersetId) {
                    group.add(sortedExercises[nextIdx])
                    nextIdx++
                }
                idx = nextIdx
            } else {
                idx++
            }

            val items = ArrayList<WorkoutBlockItem>()
            val blockHevyIds = ArrayList<String>()
            var blockRest = 0
            for (ex in group) {
                val tid = ex.exerciseTemplateId.trim()
                val mapping = mappings[tid] ?: continue
                val swonalId = mapping.swonalExerciseId ?: continue
                val swonalEx = exerciseById[swonalId]
                val workingSets = ex.sets.filter { !it.type.equals("warmup", ignoreCase = true) }
                    .ifEmpty { ex.sets }
                val setCount = workingSets.size.coerceIn(1, 20)
                val durationOnly = workingSets.isNotEmpty() &&
                    workingSets.all { (it.durationSeconds ?: 0) > 0 && it.reps == null && it.repRange == null }
                val targetSeconds = if (durationOnly) {
                    workingSets.firstOrNull { (it.durationSeconds ?: 0) > 0 }?.durationSeconds?.coerceIn(1, 3600)
                } else null
                val targetReps = if (durationOnly) {
                    1
                } else {
                    (pickDefaultReps(workingSets) ?: 10).coerceIn(1, 500)
                }

                val routineFallbackLb = HevyWeightConverter.hevyKgToSwonalLb(
                    weightKg = pickWorkingSet(workingSets)?.weightKg,
                    weightMode = mapping.weightMode,
                    isOffTonal = mapping.isOffTonal
                )
                val resolvedWeightLb = mapping.lastWeightLb ?: routineFallbackLb
                val isBodyweight = swonalEx?.accessory.equals(Accessories.BODYWEIGHT, ignoreCase = true)
                val targetWeightLb = when {
                    resolvedWeightLb != null && resolvedWeightLb > 0.0 -> {
                        weightsApplied++
                        resolvedWeightLb
                    }
                    mapping.isOffTonal && isBodyweight -> 0.0
                    durationOnly && mapping.isOffTonal -> 0.0
                    else -> Units.MIN_WEIGHT_LB
                }

                val noteText = buildExerciseNote(ex)
                val rest = (ex.restSeconds ?: 0).coerceIn(0, 600)
                if (rest > blockRest) blockRest = rest

                items.add(
                    WorkoutBlockItem(
                        exerciseId = swonalId,
                        sets = setCount,
                        targetReps = targetReps,
                        mode = "standard",
                        modifierPct = 0,
                        targetWeightLb = targetWeightLb,
                        accessory = null,
                        autoWeight = false,
                        targetSeconds = targetSeconds,
                        note = noteText,
                        hevyTemplateId = tid
                    )
                )
                blockHevyIds.add(tid)

                val workoutMs = HevyIsoTime.parseEpochMs(mapping.lastWorkoutAt)
                if (resolvedWeightLb != null && resolvedWeightLb > 0.0 && workoutMs > 0L) {
                    prefSeeds.add(
                        PrefSeed(
                            exerciseId = swonalId,
                            weightLb = resolvedWeightLb,
                            targetReps = targetReps,
                            lastReps = mapping.lastReps,
                            accessory = swonalEx?.accessory ?: Accessories.HANDLES,
                            workoutEpochMs = workoutMs
                        )
                    )
                }
            }

            if (items.isNotEmpty()) {
                blocks.add(
                    WorkoutBlock(
                        blockType = if (items.size > 1 && supersetId != null) "SUPERSET" else "STRAIGHT_SET",
                        restSeconds = blockRest,
                        items = items
                    )
                )
                itemHevyIds.add(blockHevyIds)
            }
        }
        return BuiltRoutine(blocks, itemHevyIds, weightsApplied, prefSeeds)
    }

    private suspend fun seedExercisePrefIfNewer(userId: String, seed: PrefSeed) {
        val scopes = listOf(ExercisePref.SCOPE_FREE_LIFT, ExercisePref.routineScope(seed.targetReps))
        for (scope in scopes) {
            db.upsertExercisePrefIfNewer(
                userId = userId,
                exerciseId = seed.exerciseId,
                scope = scope,
                weightLb = seed.weightLb,
                defaultAccessory = seed.accessory,
                lastReps = seed.lastReps,
                lastTargetReps = if (scope == ExercisePref.SCOPE_FREE_LIFT) null else seed.targetReps,
                sourceEpochMs = seed.workoutEpochMs
            )
        }
    }

    private suspend fun propagateMappingChangeToSyncedTemplates(
        previousExerciseId: String?,
        updatedMapping: HevyExerciseMapping
    ) {
        val targetExId = updatedMapping.swonalExerciseId ?: return
        val matchExId = previousExerciseId ?: targetExId
        val links = db.listHevyRoutineLinks()
        val hasAmbiguousOtherMapping = db.listHevyExerciseMappings().any {
            it.hevyTemplateId != updatedMapping.hevyTemplateId && it.swonalExerciseId == matchExId
        }
        for (link in links) {
            val tpl = db.getTemplateById(link.swonalTemplateId) ?: continue
            val hasPerItemIds = tpl.blocks.any { b -> b.items.any { !it.hevyTemplateId.isNullOrBlank() } }
            // Never fall back to exerciseId matching on legacy routines when another Hevy mapping
            // shares the same Swonal exercise — wait for the next sync to stamp inline provenance.
            if (!hasPerItemIds && hasAmbiguousOtherMapping) continue
            var changed = false
            val updatedBlocks = tpl.blocks.map { block ->
                block.copy(
                    items = block.items.map { item ->
                        val matches = if (hasPerItemIds) {
                            item.hevyTemplateId == updatedMapping.hevyTemplateId
                        } else {
                            item.exerciseId == matchExId
                        }
                        if (matches) {
                            val nextWeight = updatedMapping.lastWeightLb ?: item.targetWeightLb
                            if (item.exerciseId != targetExId || item.targetWeightLb != nextWeight) {
                                changed = true
                                item.copy(exerciseId = targetExId, targetWeightLb = nextWeight)
                            } else item
                        } else item
                    }
                )
            }
            if (changed) {
                db.updateTemplate(templateId = tpl.id, blocks = updatedBlocks, requireKnownExercises = true)
            }
        }
    }

    private fun sanitizeSyncError(t: Throwable, apiKey: String): String {
        val raw = (t.message ?: t.javaClass.simpleName)
        val withoutKey = if (apiKey.isNotBlank()) raw.replace(apiKey, "[REDACTED]") else raw
        return BugReportSanitizer.sanitize(withoutKey, maxChars = 240).replace('\r', ' ').replace('\n', ' ')
    }

    private fun pickWorkingSet(sets: List<HevySetDto>): HevySetDto? {
        val weighted = sets.filter { (it.weightKg ?: 0.0) > 0.0 }
        if (weighted.isEmpty()) return null
        val nonWarmup = weighted.filter { !it.type.equals("warmup", ignoreCase = true) }
        val pool = if (nonWarmup.isNotEmpty()) nonWarmup else weighted
        // Use the last logged working set in the exercise (reflects top/final working weight).
        return pool.maxByOrNull { it.index } ?: pool.last()
    }

    private fun pickLatestHistoryEntry(entries: List<HevyExerciseHistoryEntryDto>): LatestHevyLog? {
        val weighted = entries.filter { (it.weightKg ?: 0.0) > 0.0 }
        if (weighted.isEmpty()) return null
        val nonWarmup = weighted.filter { !it.effectiveSetType.equals("warmup", ignoreCase = true) }
        val pool = if (nonWarmup.isNotEmpty()) nonWarmup else weighted
        var best: LatestHevyLog? = null
        for (entry in pool) {
            val ts = entry.workoutStartTime ?: entry.workoutEndTime
            val ms = HevyIsoTime.parseEpochMs(ts)
            if (best == null || ms >= best.epochMs) {
                best = LatestHevyLog(
                    weightKg = entry.weightKg,
                    reps = entry.reps,
                    workoutAt = ts,
                    epochMs = ms
                )
            }
        }
        return best
    }

    private fun pickDefaultReps(sets: List<HevySetDto>): Int? {
        for (s in sets) {
            if (s.reps != null && s.reps > 0) return s.reps
            val start = s.repRange?.start
            if (start != null && start > 0) return start
            val end = s.repRange?.end
            if (end != null && end > 0) return end
        }
        return null
    }

    private fun buildExerciseNote(ex: HevyRoutineExerciseDto): String? {
        val parts = ArrayList<String>()
        ex.notes?.trim()?.takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        for (pinned in ex.pinnedNotes) {
            val c = pinned.content.trim()
            if (c.isNotEmpty() && parts.none { it.equals(c, ignoreCase = true) }) {
                parts.add(c)
            }
        }
        return parts.joinToString(" • ").take(240).takeIf { it.isNotEmpty() }
    }

    private fun workoutSortEpochMs(w: HevyWorkoutDto): Long =
        HevyIsoTime.parseEpochMs(w.startTime ?: w.endTime ?: w.updatedAt ?: w.createdAt)

    private fun decryptApiKey(cfg: StoredHevyConfig): String? =
        cfg.apiKeyEnc?.takeIf { it.isNotBlank() }?.let { cipher.decrypt(it) }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.hevyapp.com"
        const val SETTING_HEVY_CONFIG = "hevy_config_json"
        private const val ROUTINES_PAGE_SIZE = 10
        private const val WORKOUTS_PAGE_SIZE = 10
        private const val MAX_ROUTINE_PAGES = 20
        private const val DEFAULT_WORKOUT_PAGES = 5
    }
}
