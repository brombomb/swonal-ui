package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import com.swonal.kiosk.integrations.HevyExerciseMapping
import com.swonal.kiosk.integrations.HevyRoutineLink
import com.swonal.kiosk.integrations.HevyWeightMode
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.util.IsoTime
import kotlinx.serialization.encodeToString
import java.util.UUID

/**
 * Idempotent schema migration for read-only Hevy Pro v1 integration tables:
 * - `hevy_exercise_mappings`: links Hevy `exercise_template_id` -> Swonal `exercises.id` with
 *   `is_off_tonal` and `weight_mode` (`per_arm` | `total`) plus last-logged Hevy weight cache.
 * - `hevy_routine_links`: links `(hevy_routine_id, user_id)` -> `workout_templates.id` so repeated
 *   syncs update synced routines in-place instead of creating duplicates.
 */
internal fun ensureHevyTablesUnlocked(c: SQLiteConnection) {
    c.execSQL(
        """
        CREATE TABLE IF NOT EXISTS hevy_exercise_mappings (
            hevy_template_id TEXT PRIMARY KEY,
            hevy_title TEXT NOT NULL,
            hevy_equipment TEXT,
            hevy_type TEXT,
            is_duration_only INTEGER NOT NULL DEFAULT 0,
            swonal_exercise_id TEXT REFERENCES exercises(id) ON DELETE SET NULL,
            is_off_tonal INTEGER NOT NULL DEFAULT 0,
            weight_mode TEXT NOT NULL DEFAULT 'per_arm',
            last_weight_kg REAL,
            last_weight_lb REAL,
            last_reps INTEGER,
            last_workout_at TEXT,
            auto_mapped INTEGER NOT NULL DEFAULT 1,
            updated_at_ms INTEGER NOT NULL
        );
        """.trimIndent()
    )
    c.execSQL("CREATE INDEX IF NOT EXISTS idx_hevy_mappings_swonal ON hevy_exercise_mappings(swonal_exercise_id);")
    val mappingCols = HashSet<String>()
    c.prepare("PRAGMA table_info(hevy_exercise_mappings)").useStmt { s ->
        while (s.step()) mappingCols.add(s.getText(1))
    }
    if ("hevy_type" !in mappingCols) {
        c.execSQL("ALTER TABLE hevy_exercise_mappings ADD COLUMN hevy_type TEXT;")
    }
    if ("is_duration_only" !in mappingCols) {
        c.execSQL("ALTER TABLE hevy_exercise_mappings ADD COLUMN is_duration_only INTEGER NOT NULL DEFAULT 0;")
    }
    c.execSQL(
        """
        CREATE TABLE IF NOT EXISTS hevy_routine_links (
            hevy_routine_id TEXT NOT NULL,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            swonal_template_id TEXT NOT NULL REFERENCES workout_templates(id) ON DELETE CASCADE,
            hevy_title TEXT NOT NULL,
            hevy_updated_at TEXT,
            last_synced_at TEXT NOT NULL,
            item_hevy_ids_json TEXT,
            PRIMARY KEY(hevy_routine_id, user_id)
        );
        """.trimIndent()
    )
    c.execSQL("CREATE INDEX IF NOT EXISTS idx_hevy_routine_links_user ON hevy_routine_links(user_id);")
    c.execSQL("CREATE INDEX IF NOT EXISTS idx_hevy_routine_links_template ON hevy_routine_links(swonal_template_id);")
    // Backfill item_hevy_ids_json on existing databases upgraded from earlier Phase 1 builds.
    val hasItemHevyIdsCol = c.prepare("PRAGMA table_info(hevy_routine_links)").useStmt { s ->
        var found = false
        while (s.step()) {
            if (s.getText(1) == "item_hevy_ids_json") {
                found = true
                break
            }
        }
        found
    }
    if (!hasItemHevyIdsCol) {
        c.execSQL("ALTER TABLE hevy_routine_links ADD COLUMN item_hevy_ids_json TEXT;")
    }
}

private fun SwonalDatabase.readHevyMappingRow(s: SQLiteStatement): HevyExerciseMapping =
    HevyExerciseMapping(
        hevyTemplateId = s.getText(0),
        hevyTitle = s.getText(1),
        hevyEquipment = getNullableText(s, 2),
        hevyType = getNullableText(s, 3),
        isDurationOnly = s.getInt(4) != 0,
        swonalExerciseId = getNullableText(s, 5),
        swonalExerciseName = getNullableText(s, 6),
        swonalExercisePlace = getNullableText(s, 7),
        isOffTonal = s.getInt(8) != 0,
        weightMode = HevyWeightMode.normalize(s.getText(9)),
        lastWeightKg = getNullableDouble(s, 10),
        lastWeightLb = getNullableDouble(s, 11),
        lastReps = getNullableInt(s, 12),
        lastWorkoutAt = getNullableText(s, 13),
        autoMapped = s.getInt(14) != 0,
        updatedAtMs = s.getLong(15)
    )

private const val HEVY_MAPPING_SELECT = """
    SELECT m.hevy_template_id, m.hevy_title, m.hevy_equipment, m.hevy_type, m.is_duration_only,
           m.swonal_exercise_id, e.name, e.place, m.is_off_tonal, m.weight_mode,
           m.last_weight_kg, m.last_weight_lb, m.last_reps, m.last_workout_at,
           m.auto_mapped, m.updated_at_ms
    FROM hevy_exercise_mappings m
    LEFT JOIN exercises e ON e.id = m.swonal_exercise_id AND e.deleted_at_ms IS NULL
"""

suspend fun SwonalDatabase.listHevyExerciseMappings(): List<HevyExerciseMapping> = withDb { c ->
    val out = ArrayList<HevyExerciseMapping>()
    c.prepare("$HEVY_MAPPING_SELECT ORDER BY m.hevy_title COLLATE NOCASE ASC").useStmt { s ->
        while (s.step()) out.add(readHevyMappingRow(s))
    }
    out
}

suspend fun SwonalDatabase.getHevyExerciseMapping(hevyTemplateId: String): HevyExerciseMapping? = withDb { c ->
    c.prepare("$HEVY_MAPPING_SELECT WHERE m.hevy_template_id = ?").useStmt { s ->
        s.bindText(1, hevyTemplateId)
        if (s.step()) readHevyMappingRow(s) else null
    }
}

suspend fun SwonalDatabase.upsertHevyExerciseMapping(mapping: HevyExerciseMapping): HevyExerciseMapping = withTx { c ->
    val nowMs = System.currentTimeMillis()
    val normMode = HevyWeightMode.normalize(mapping.weightMode)
    c.prepare(
        """
        INSERT INTO hevy_exercise_mappings(
            hevy_template_id, hevy_title, hevy_equipment, hevy_type, is_duration_only,
            swonal_exercise_id, is_off_tonal, weight_mode, last_weight_kg, last_weight_lb,
            last_reps, last_workout_at, auto_mapped, updated_at_ms
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(hevy_template_id) DO UPDATE SET
            hevy_title = excluded.hevy_title,
            hevy_equipment = COALESCE(excluded.hevy_equipment, hevy_exercise_mappings.hevy_equipment),
            hevy_type = COALESCE(excluded.hevy_type, hevy_exercise_mappings.hevy_type),
            is_duration_only = excluded.is_duration_only,
            swonal_exercise_id = excluded.swonal_exercise_id,
            is_off_tonal = excluded.is_off_tonal,
            weight_mode = excluded.weight_mode,
            last_weight_kg = excluded.last_weight_kg,
            last_weight_lb = excluded.last_weight_lb,
            last_reps = excluded.last_reps,
            last_workout_at = excluded.last_workout_at,
            auto_mapped = excluded.auto_mapped,
            updated_at_ms = excluded.updated_at_ms
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, mapping.hevyTemplateId)
        s.bindText(2, mapping.hevyTitle)
        bindNullableText(s, 3, mapping.hevyEquipment)
        bindNullableText(s, 4, mapping.hevyType)
        s.bindInt(5, if (mapping.isDurationOnly) 1 else 0)
        bindNullableText(s, 6, mapping.swonalExerciseId)
        s.bindInt(7, if (mapping.isOffTonal) 1 else 0)
        s.bindText(8, normMode)
        if (mapping.lastWeightKg != null) s.bindDouble(9, mapping.lastWeightKg) else s.bindNull(9)
        if (mapping.lastWeightLb != null) s.bindDouble(10, mapping.lastWeightLb) else s.bindNull(10)
        if (mapping.lastReps != null) s.bindInt(11, mapping.lastReps) else s.bindNull(11)
        bindNullableText(s, 12, mapping.lastWorkoutAt)
        s.bindInt(13, if (mapping.autoMapped) 1 else 0)
        s.bindLong(14, nowMs)
        s.step()
    }
    c.prepare("$HEVY_MAPPING_SELECT WHERE m.hevy_template_id = ?").useStmt { s ->
        s.bindText(1, mapping.hevyTemplateId)
        if (s.step()) readHevyMappingRow(s) else mapping.copy(weightMode = normMode, updatedAtMs = nowMs)
    }
}

suspend fun SwonalDatabase.countHevyMappings(): Int = withDb { c ->
    c.prepare("SELECT COUNT(*) FROM hevy_exercise_mappings").useStmt { s ->
        if (s.step()) s.getInt(0) else 0
    }
}

suspend fun SwonalDatabase.getHevyRoutineLink(hevyRoutineId: String, userId: String): HevyRoutineLink? = withDb { c ->
    c.prepare(
        """
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at, l.item_hevy_ids_json
        FROM hevy_routine_links l
        JOIN workout_templates t ON t.id = l.swonal_template_id AND t.deleted_at_ms IS NULL
        WHERE l.hevy_routine_id = ? AND l.user_id = ?
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, hevyRoutineId)
        s.bindText(2, userId)
        if (s.step()) {
            HevyRoutineLink(
                hevyRoutineId = s.getText(0),
                userId = s.getText(1),
                swonalTemplateId = s.getText(2),
                hevyTitle = s.getText(3),
                hevyUpdatedAt = getNullableText(s, 4),
                lastSyncedAt = s.getText(5),
                itemHevyIdsJson = getNullableText(s, 6)
            )
        } else null
    }
}

suspend fun SwonalDatabase.getHevyRoutineLinkByTemplateId(swonalTemplateId: String): HevyRoutineLink? = withDb { c ->
    c.prepare(
        """
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at, l.item_hevy_ids_json
        FROM hevy_routine_links l
        JOIN workout_templates t ON t.id = l.swonal_template_id AND t.deleted_at_ms IS NULL
        WHERE l.swonal_template_id = ?
        LIMIT 1
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, swonalTemplateId)
        if (s.step()) {
            HevyRoutineLink(
                hevyRoutineId = s.getText(0),
                userId = s.getText(1),
                swonalTemplateId = s.getText(2),
                hevyTitle = s.getText(3),
                hevyUpdatedAt = getNullableText(s, 4),
                lastSyncedAt = s.getText(5),
                itemHevyIdsJson = getNullableText(s, 6)
            )
        } else null
    }
}

suspend fun SwonalDatabase.listHevyRoutineLinks(userId: String? = null): List<HevyRoutineLink> = withDb { c ->
    val out = ArrayList<HevyRoutineLink>()
    val sql = if (userId != null) {
        """
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at, l.item_hevy_ids_json
        FROM hevy_routine_links l
        JOIN workout_templates t ON t.id = l.swonal_template_id AND t.deleted_at_ms IS NULL
        WHERE l.user_id = ?
        ORDER BY l.hevy_title COLLATE NOCASE ASC
        """.trimIndent()
    } else {
        """
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at, l.item_hevy_ids_json
        FROM hevy_routine_links l
        JOIN workout_templates t ON t.id = l.swonal_template_id AND t.deleted_at_ms IS NULL
        ORDER BY l.hevy_title COLLATE NOCASE ASC
        """.trimIndent()
    }
    c.prepare(sql).useStmt { s ->
        if (userId != null) s.bindText(1, userId)
        while (s.step()) {
            out.add(
                HevyRoutineLink(
                    hevyRoutineId = s.getText(0),
                    userId = s.getText(1),
                    swonalTemplateId = s.getText(2),
                    hevyTitle = s.getText(3),
                    hevyUpdatedAt = getNullableText(s, 4),
                    lastSyncedAt = s.getText(5),
                    itemHevyIdsJson = getNullableText(s, 6)
                )
            )
        }
    }
    out
}

suspend fun SwonalDatabase.upsertHevyRoutineLink(link: HevyRoutineLink): Unit = withTx { c ->
    c.prepare(
        """
        INSERT INTO hevy_routine_links(
            hevy_routine_id, user_id, swonal_template_id, hevy_title, hevy_updated_at, last_synced_at, item_hevy_ids_json
        ) VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(hevy_routine_id, user_id) DO UPDATE SET
            swonal_template_id = excluded.swonal_template_id,
            hevy_title = excluded.hevy_title,
            hevy_updated_at = excluded.hevy_updated_at,
            last_synced_at = excluded.last_synced_at,
            item_hevy_ids_json = excluded.item_hevy_ids_json
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, link.hevyRoutineId)
        s.bindText(2, link.userId)
        s.bindText(3, link.swonalTemplateId)
        s.bindText(4, link.hevyTitle)
        bindNullableText(s, 5, link.hevyUpdatedAt)
        s.bindText(6, link.lastSyncedAt)
        bindNullableText(s, 7, link.itemHevyIdsJson)
        s.step()
    }
}

/**
 * Atomically creates or updates a Hevy-synced `workout_templates` row AND its `hevy_routine_links`
 * record in a single SQLite write transaction so a cancelled or interrupted sync can never leave
 * an unlinked duplicate routine behind. Returns `(savedTemplate, wasUpdated)`.
 */
suspend fun SwonalDatabase.upsertHevyRoutineTemplateAndLink(
    hevyRoutineId: String,
    userId: String,
    title: String,
    description: String,
    blocks: List<WorkoutBlock>,
    hevyUpdatedAt: String?,
    syncedAtIso: String,
    itemHevyIdsJson: String?
): Pair<WorkoutTemplate, Boolean> = withTx { c ->
    requireKnownExercisesUnlocked(c, blocks)
    val existingTemplateId = c.prepare(
        """
        SELECT l.swonal_template_id
        FROM hevy_routine_links l
        JOIN workout_templates t ON t.id = l.swonal_template_id AND t.deleted_at_ms IS NULL
        WHERE l.hevy_routine_id = ? AND l.user_id = ?
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, hevyRoutineId)
        s.bindText(2, userId)
        if (s.step()) s.getText(0) else null
    }

    val blocksJson = SwonalJson.encodeToString(blocks)
    val nowMs = System.currentTimeMillis()
    val nowIso = IsoTime.formatUtc(nowMs)
    val existingTpl = existingTemplateId?.let { liveTemplateUnlocked(c, it) }

    val savedTemplate: WorkoutTemplate
    val wasUpdated: Boolean
    if (existingTpl != null) {
        val nextDaysJson = SwonalJson.encodeToString(existingTpl.scheduleDays)
        c.prepare(
            """
            UPDATE workout_templates SET
                name = ?, description = ?, blocks_json = ?, schedule_days_json = ?, updated_at = ?, updated_at_ms = ?, dirty_sync = 1, native_blocks_json = ?
            WHERE id = ?
            """.trimIndent()
        ).useStmt { s ->
            s.bindText(1, title)
            bindNullableText(s, 2, description)
            bindTemplateBlocks(s, 3, 7, blocksJson)
            s.bindText(4, nextDaysJson)
            s.bindText(5, nowIso)
            s.bindLong(6, nowMs)
            s.bindText(8, existingTpl.id)
            s.step()
        }
        savedTemplate = existingTpl.copy(
            name = title,
            description = description,
            blocksJson = blocksJson,
            blocks = blocks,
            updatedAt = nowIso
        )
        wasUpdated = true
    } else {
        val id = UUID.randomUUID().toString()
        val daysJson = SwonalJson.encodeToString(emptyList<Int>())
        insertTemplateUnlocked(c, id, userId, title, description, blocksJson, daysJson, nowMs, nowIso)
        savedTemplate = WorkoutTemplate(
            id = id,
            userId = userId,
            name = title,
            description = description,
            blocksJson = blocksJson,
            blocks = blocks,
            scheduleDays = emptyList(),
            createdAt = nowIso,
            updatedAt = nowIso
        )
        wasUpdated = false
    }

    c.prepare(
        """
        INSERT INTO hevy_routine_links(
            hevy_routine_id, user_id, swonal_template_id, hevy_title, hevy_updated_at, last_synced_at, item_hevy_ids_json
        ) VALUES (?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(hevy_routine_id, user_id) DO UPDATE SET
            swonal_template_id = excluded.swonal_template_id,
            hevy_title = excluded.hevy_title,
            hevy_updated_at = excluded.hevy_updated_at,
            last_synced_at = excluded.last_synced_at,
            item_hevy_ids_json = excluded.item_hevy_ids_json
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, hevyRoutineId)
        s.bindText(2, userId)
        s.bindText(3, savedTemplate.id)
        s.bindText(4, title)
        bindNullableText(s, 5, hevyUpdatedAt)
        s.bindText(6, syncedAtIso)
        bindNullableText(s, 7, itemHevyIdsJson)
        s.step()
    }
    savedTemplate to wasUpdated
}

/**
 * Atomically checks `exercise_settings.updated_at_ms` inside a write transaction and upserts the
 * Hevy-seeded weight only if no local preference exists or Hevy's workout timestamp is strictly newer.
 */
suspend fun SwonalDatabase.upsertExercisePrefIfNewer(
    userId: String,
    exerciseId: String,
    scope: String,
    weightLb: Double,
    defaultAccessory: String,
    lastReps: Int?,
    lastTargetReps: Int?,
    sourceEpochMs: Long
): Boolean = withTx { c ->
    var existingMs: Long? = null
    var existingMode = "standard"
    var existingModifier = 0
    var existingAccessory: String? = null
    c.prepare(
        """
        SELECT mode, modifier_pct, accessory, updated_at_ms
        FROM exercise_settings
        WHERE user_id = ? AND exercise_id = ? AND scope = ?
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        s.bindText(3, scope)
        if (s.step()) {
            existingMode = s.getText(0)
            existingModifier = s.getLong(1).toInt()
            existingAccessory = getNullableText(s, 2)
            existingMs = s.getLong(3)
        }
    }
    if (existingMs != null && sourceEpochMs <= existingMs!!) {
        return@withTx false
    }
    val nowMs = System.currentTimeMillis()
    val nowIso = IsoTime.formatUtc(nowMs)
    val accessory = existingAccessory?.takeIf { it.isNotBlank() } ?: defaultAccessory
    c.prepare(
        """
        INSERT INTO exercise_settings(
            user_id, exercise_id, scope, weight_lb, mode, modifier_pct, accessory,
            last_reps, last_target_reps, updated_at, updated_at_ms
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(user_id, exercise_id, scope) DO UPDATE SET
            weight_lb = excluded.weight_lb,
            mode = excluded.mode,
            modifier_pct = excluded.modifier_pct,
            accessory = excluded.accessory,
            last_reps = excluded.last_reps,
            last_target_reps = excluded.last_target_reps,
            updated_at = excluded.updated_at,
            updated_at_ms = excluded.updated_at_ms
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, userId)
        s.bindText(2, exerciseId)
        s.bindText(3, scope)
        s.bindDouble(4, weightLb)
        s.bindText(5, existingMode)
        s.bindLong(6, existingModifier.toLong())
        s.bindText(7, accessory)
        if (lastReps != null) s.bindLong(8, lastReps.toLong()) else s.bindNull(8)
        if (lastTargetReps != null) s.bindLong(9, lastTargetReps.toLong()) else s.bindNull(9)
        s.bindText(10, nowIso)
        s.bindLong(11, nowMs)
        s.step()
    }
    true
}
