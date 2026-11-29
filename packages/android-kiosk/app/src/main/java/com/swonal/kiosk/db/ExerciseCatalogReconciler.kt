package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.Exercise

/** One exercises row as the reconcile reads it. */
private class CatalogRowState(
    val id: String,
    var exercise: Exercise,
    var catalogHash: String?,
    var retiredAtMs: Long?,
    var updatedAtMs: Long,
    val deletedAtMs: Long?
) {
    val catalogKey: String? get() = exercise.catalogKey
    val catalogRev: Int? get() = exercise.catalogRev
    val name: String get() = exercise.name
}

/** Stamp for an inserted built-in: the old seed's epoch + 1 ms, so any real edit wins sync. */
internal const val CATALOG_INSERT_UPDATED_AT_MS = 1L

/**
 * Applies [catalog] to the exercises table; runs at every start inside [SwonalDatabase.seedIfEmpty]'s
 * transaction. Same rules as server-app's reconcileExerciseCatalog (packages/catalog/README.md):
 * idempotent; never deletes, undeletes or changes the id of a row; leaves rows the owner edited,
 * renamed or deleted alone; never downgrades; a broken catalog writes nothing.
 *
 * Content writes keep last-writer-wins stamps (inserts epoch + 1 ms, updates the row's
 * updated_at_ms + 1 ms) and are queued for the server push only when [insertsDirty] (server sync
 * configured); bookkeeping-only links never touch the stamp or the queue.
 */
internal fun SwonalDatabase.reconcileExerciseCatalogUnlocked(
    c: SQLiteConnection,
    catalog: BuiltInExerciseCatalog,
    insertsDirty: Boolean,
    nowMs: Long = System.currentTimeMillis()
): CatalogReconcileReport {
    val errors = catalog.validate()
    if (errors.isNotEmpty()) return CatalogReconcileReport(errors = errors)

    var inserted = 0
    var updated = 0
    var linked = 0
    var retired = 0
    var newer = 0
    val skipped = mutableListOf<String>()

    val rows = mutableListOf<CatalogRowState>()
    c.prepare(
        "SELECT ${SwonalDatabase.EXERCISE_COLUMNS}, catalog_hash, updated_at_ms, deleted_at_ms FROM exercises"
    ).useStmt { s ->
        while (s.step()) {
            val ex = readExerciseFromRow(s)
            rows += CatalogRowState(
                id = ex.id,
                exercise = ex,
                catalogHash = getNullableText(s, 16),
                retiredAtMs = getNullableLong(s, 15),
                updatedAtMs = s.getLong(17),
                deletedAtMs = getNullableLong(s, 18)
            )
        }
    }
    val byId = rows.associateBy { it.id }.toMutableMap()
    val byName = rows.associateBy { it.name }.toMutableMap()
    fun byKey(key: String): CatalogRowState? = rows
        .filter { it.catalogKey == key }
        .sortedWith(compareBy<CatalogRowState> { it.deletedAtMs != null }.thenByDescending { it.updatedAtMs })
        .firstOrNull()

    val dirty = if (insertsDirty) 1 else 0

    /** UPDATE exercises SET <cols> WHERE id; [stamped] = content write (new stamp, queued for push). */
    fun write(row: CatalogRowState, cols: List<Pair<String, Any?>>, stamped: Boolean) {
        val all = if (stamped) cols + ("updated_at_ms" to row.updatedAtMs + 1) else cols
        val sql = buildString {
            append("UPDATE exercises SET ")
            append(all.joinToString(", ") { "${it.first} = ?" })
            if (stamped) append(", dirty_sync = CASE WHEN ? = 1 THEN 1 ELSE dirty_sync END")
            append(" WHERE id = ?")
        }
        c.prepare(sql).useStmt { s ->
            var i = 1
            for ((_, v) in all) {
                when (v) {
                    null -> s.bindNull(i)
                    is Int -> s.bindInt(i, v)
                    is Long -> s.bindLong(i, v)
                    is Boolean -> s.bindInt(i, if (v) 1 else 0)
                    else -> s.bindText(i, v.toString())
                }
                i++
            }
            if (stamped) s.bindInt(i++, dirty)
            s.bindText(i, row.id)
            s.step()
        }
        if (stamped) row.updatedAtMs += 1
    }

    fun contentCols(e: CatalogExercise): List<Pair<String, Any?>> = listOf(
        "name" to e.name,
        "muscle_group" to e.muscleGroup,
        "accessory" to e.accessory,
        "recommended_height" to e.recommendedHeight,
        "recommended_rotation" to e.recommendedRotation,
        "recommended_angle" to e.recommendedAngle,
        "allowed_heights" to ArmPositionSets.toCsv(e.allowedHeights.sorted()),
        "allowed_rotations" to ArmPositionSets.toCsv(e.allowedRotations.sorted()),
        "allowed_angles" to ArmPositionSets.toCsv(e.allowedAngles.sorted()),
        "unilateral" to e.unilateral,
        "notes" to e.notes
    )

    for (entry in catalog.entries) {
        val target = entry.managed()
        val targetHash = target.managedHash()
        val old = catalog.legacyOf(entry)
        val legacyValues = old?.values.orEmpty()
        val bookkeeping = listOf("catalog_key" to entry.key, "catalog_rev" to entry.rev, "catalog_hash" to targetHash)
        fun skip(msg: String) {
            skipped += "${entry.key}: $msg"
        }

        // 1. Find the row: id -> old kiosk id -> catalog key -> name -> legacy names -> fingerprint.
        var row: CatalogRowState? = byId[entry.id]
            ?: old?.ids.orEmpty().firstNotNullOfOrNull { byId[it] }
            ?: byKey(entry.key)
        var renamed = false
        if (row == null) {
            val named = (listOf(entry.name) + legacyValues.map { it.name }).firstNotNullOfOrNull { byName[it] }
            if (named != null && named.catalogKey == null && old == null) {
                // Only the original seed adopts rows by name: for a newer move, a key-less row with its
                // name is the user's own exercise (and the unique name blocks an insert).
                skip("the name \"${named.name}\" belongs to a user exercise (${named.id})")
                continue
            }
            row = named
        }
        if (row == null) {
            val prints = legacyValues + entry.asLegacyValues()
            val matches = rows.filter { r ->
                r.deletedAtMs == null &&
                    r.catalogKey == null &&
                    (catalog.keyOfId[r.id] ?: entry.key) == entry.key && // not another entry's row
                    prints.any { ManagedExercise.of(r.exercise).matchesFingerprint(it, r.exercise.mediaUrl) }
            }
            if (matches.size > 1) {
                skip("${matches.size} renamed rows match its values (${matches.joinToString(", ") { it.id }})")
                continue
            }
            row = matches.firstOrNull()
            renamed = row != null
        }
        if (row != null && row.catalogKey != null && row.catalogKey != entry.key) {
            skip("matched row ${row.id} already belongs to ${row.catalogKey}")
            continue
        }

        // 2. Missing -> insert (a retired entry is never inserted).
        if (row == null) {
            if (entry.retired) continue
            if (byId.containsKey(entry.id) || byName.containsKey(entry.name)) {
                skip("id or name already taken")
                continue
            }
            c.prepare(
                """
                INSERT INTO exercises(
                    id, name, muscle_group, accessory, recommended_height, recommended_rotation,
                    recommended_angle, unilateral, notes, media_url, updated_at_ms, dirty_sync,
                    allowed_heights, allowed_rotations, allowed_angles, catalog_key, catalog_rev, catalog_hash
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent()
            ).useStmt { s ->
                s.bindText(1, entry.id)
                s.bindText(2, entry.name)
                s.bindText(3, entry.muscleGroup)
                s.bindText(4, entry.accessory)
                s.bindInt(5, entry.recommendedHeight)
                s.bindInt(6, entry.recommendedRotation)
                s.bindInt(7, entry.recommendedAngle)
                s.bindInt(8, if (entry.unilateral) 1 else 0)
                s.bindText(9, entry.notes)
                s.bindText(10, entry.mediaUrl)
                s.bindLong(11, CATALOG_INSERT_UPDATED_AT_MS)
                s.bindInt(12, dirty)
                s.bindText(13, ArmPositionSets.toCsv(entry.allowedHeights.sorted()))
                s.bindText(14, ArmPositionSets.toCsv(entry.allowedRotations.sorted()))
                s.bindText(15, ArmPositionSets.toCsv(entry.allowedAngles.sorted()))
                s.bindText(16, entry.key)
                s.bindInt(17, entry.rev)
                s.bindText(18, targetHash)
                s.step()
            }
            val created = CatalogRowState(entry.id, entry.toExercise(), targetHash, null, CATALOG_INSERT_UPDATED_AT_MS, null)
            rows += created
            byId[created.id] = created
            byName[created.name] = created
            inserted++
            continue
        }

        // Never downgrade: the row already follows a newer catalog than this file.
        val rowRev = row.catalogRev
        if (rowRev != null && rowRev > entry.rev) {
            newer++
            continue
        }

        // 3. Soft-deleted by the user -> stays deleted, content untouched.
        if (row.deletedAtMs != null) {
            if (row.catalogKey == null) {
                write(row, listOf("catalog_key" to entry.key), stamped = false)
                row.exercise = row.exercise.copy(catalogKey = entry.key)
                linked++
            }
            continue
        }

        val rowHash = ManagedExercise.of(row.exercise).managedHash()
        val fillMedia = row.exercise.mediaUrl != entry.mediaUrl && catalog.isBuiltInOrEmptyMedia(row.exercise.mediaUrl)
        val mediaCols = if (fillMedia) listOf("media_url" to entry.mediaUrl) else emptyList()
        // The user changed this row (renamed or edited it): the catalog leaves its content alone.
        var edited = false
        if (renamed) {
            // 4. Found by fingerprint = renamed by its owner: link the key, keep the content.
            edited = true
            write(row, listOf("catalog_key" to entry.key), stamped = false)
            row.exercise = row.exercise.copy(catalogKey = entry.key)
            linked++
        } else if (rowHash == targetHash) {
            // 5. Already current -> bookkeeping without a stamp (an empty/demo media fill is stamped).
            if (fillMedia) {
                write(row, bookkeeping + mediaCols, stamped = true)
                updated++
            } else if (row.catalogKey != entry.key || row.catalogRev != entry.rev || row.catalogHash != targetHash) {
                write(row, bookkeeping, stamped = false)
                linked++
            }
            row.exercise = row.exercise.copy(catalogKey = entry.key, catalogRev = entry.rev, mediaUrl = if (fillMedia) entry.mediaUrl else row.exercise.mediaUrl)
            row.catalogHash = targetHash
        } else if (rowHash == row.catalogHash || legacyValues.any { ManagedExercise.of(row.exercise).matchesLegacy(it) }) {
            // 6. Untouched (what the catalog or an old seed wrote) -> the catalog's current values.
            val holder = byName[entry.name]
            if (holder != null && holder.id != row.id) {
                skip("renaming ${row.id} to \"${entry.name}\" collides with ${holder.id}")
                continue
            }
            write(row, contentCols(entry) + mediaCols + bookkeeping, stamped = true)
            byName.remove(row.name)
            row.exercise = entry.toExercise().copy(
                id = row.id,
                mediaUrl = if (fillMedia) entry.mediaUrl else row.exercise.mediaUrl,
                retiredAt = row.exercise.retiredAt
            )
            byName[row.name] = row
            row.catalogHash = targetHash
            updated++
        } else {
            // 7. Edited by the user -> content left alone, key linked.
            edited = true
            if (row.catalogKey == null) {
                write(row, listOf("catalog_key" to entry.key), stamped = false)
                row.exercise = row.exercise.copy(catalogKey = entry.key)
                linked++
            }
        }

        // 8. Retired entry -> hide the row (never delete it). A row the user edited stays visible:
        //    it may be the user's own exercise that sync merged by name into this move.
        if (entry.retired && row.retiredAtMs == null && !edited) {
            write(row, listOf("retired_at_ms" to nowMs), stamped = true)
            row.retiredAtMs = nowMs
            retired++
        }
    }

    return CatalogReconcileReport(inserted, updated, linked, retired, newer, skipped)
}
