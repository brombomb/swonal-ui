package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.execSQL
import com.swonal.kiosk.integrations.HevyExerciseMapping
import com.swonal.kiosk.integrations.HevyRoutineLink
import com.swonal.kiosk.integrations.HevyWeightMode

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
    c.execSQL(
        """
        CREATE TABLE IF NOT EXISTS hevy_routine_links (
            hevy_routine_id TEXT NOT NULL,
            user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            swonal_template_id TEXT NOT NULL REFERENCES workout_templates(id) ON DELETE CASCADE,
            hevy_title TEXT NOT NULL,
            hevy_updated_at TEXT,
            last_synced_at TEXT NOT NULL,
            PRIMARY KEY(hevy_routine_id, user_id)
        );
        """.trimIndent()
    )
    c.execSQL("CREATE INDEX IF NOT EXISTS idx_hevy_routine_links_user ON hevy_routine_links(user_id);")
}

private fun SwonalDatabase.readHevyMappingRow(s: SQLiteStatement): HevyExerciseMapping =
    HevyExerciseMapping(
        hevyTemplateId = s.getText(0),
        hevyTitle = s.getText(1),
        hevyEquipment = getNullableText(s, 2),
        swonalExerciseId = getNullableText(s, 3),
        swonalExerciseName = getNullableText(s, 4),
        swonalExercisePlace = getNullableText(s, 5),
        isOffTonal = s.getInt(6) != 0,
        weightMode = HevyWeightMode.normalize(s.getText(7)),
        lastWeightKg = getNullableDouble(s, 8),
        lastWeightLb = getNullableDouble(s, 9),
        lastReps = getNullableInt(s, 10),
        lastWorkoutAt = getNullableText(s, 11),
        autoMapped = s.getInt(12) != 0,
        updatedAtMs = s.getLong(13)
    )

private const val HEVY_MAPPING_SELECT = """
    SELECT m.hevy_template_id, m.hevy_title, m.hevy_equipment, m.swonal_exercise_id,
           e.name, e.place, m.is_off_tonal, m.weight_mode,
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
            hevy_template_id, hevy_title, hevy_equipment, swonal_exercise_id,
            is_off_tonal, weight_mode, last_weight_kg, last_weight_lb,
            last_reps, last_workout_at, auto_mapped, updated_at_ms
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(hevy_template_id) DO UPDATE SET
            hevy_title = excluded.hevy_title,
            hevy_equipment = COALESCE(excluded.hevy_equipment, hevy_exercise_mappings.hevy_equipment),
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
        bindNullableText(s, 4, mapping.swonalExerciseId)
        s.bindInt(5, if (mapping.isOffTonal) 1 else 0)
        s.bindText(6, normMode)
        if (mapping.lastWeightKg != null) s.bindDouble(7, mapping.lastWeightKg) else s.bindNull(7)
        if (mapping.lastWeightLb != null) s.bindDouble(8, mapping.lastWeightLb) else s.bindNull(8)
        if (mapping.lastReps != null) s.bindInt(9, mapping.lastReps) else s.bindNull(9)
        bindNullableText(s, 10, mapping.lastWorkoutAt)
        s.bindInt(11, if (mapping.autoMapped) 1 else 0)
        s.bindLong(12, nowMs)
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
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at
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
                lastSyncedAt = s.getText(5)
            )
        } else null
    }
}

suspend fun SwonalDatabase.listHevyRoutineLinks(userId: String? = null): List<HevyRoutineLink> = withDb { c ->
    val out = ArrayList<HevyRoutineLink>()
    val sql = if (userId != null) {
        """
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at
        FROM hevy_routine_links l
        JOIN workout_templates t ON t.id = l.swonal_template_id AND t.deleted_at_ms IS NULL
        WHERE l.user_id = ?
        ORDER BY l.hevy_title COLLATE NOCASE ASC
        """.trimIndent()
    } else {
        """
        SELECT l.hevy_routine_id, l.user_id, l.swonal_template_id, l.hevy_title, l.hevy_updated_at, l.last_synced_at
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
                    lastSyncedAt = s.getText(5)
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
            hevy_routine_id, user_id, swonal_template_id, hevy_title, hevy_updated_at, last_synced_at
        ) VALUES (?, ?, ?, ?, ?, ?)
        ON CONFLICT(hevy_routine_id, user_id) DO UPDATE SET
            swonal_template_id = excluded.swonal_template_id,
            hevy_title = excluded.hevy_title,
            hevy_updated_at = excluded.hevy_updated_at,
            last_synced_at = excluded.last_synced_at
        """.trimIndent()
    ).useStmt { s ->
        s.bindText(1, link.hevyRoutineId)
        s.bindText(2, link.userId)
        s.bindText(3, link.swonalTemplateId)
        s.bindText(4, link.hevyTitle)
        bindNullableText(s, 5, link.hevyUpdatedAt)
        s.bindText(6, link.lastSyncedAt)
        s.step()
    }
}
