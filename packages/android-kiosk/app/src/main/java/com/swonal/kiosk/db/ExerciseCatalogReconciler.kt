package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.ArmPositionSets
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields

/** One exercises row as the reconcile reads it. */
private class CatalogRowState(
    val id: String,
    var exercise: Exercise,
    var catalogHash: String?,
    var updatedAtMs: Long,
    val deletedAtMs: Long?,
    /** The catalog part 3 columns as stored (null = no value yet: an older writer left them out). */
    var stored: StoredExerciseFields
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
    insertOnly: Boolean = false,
    animation: (String, String?) -> String? = { _, _ -> null }
): CatalogReconcileReport {
    val errors = catalog.validate()
    if (errors.isNotEmpty()) return CatalogReconcileReport(errors = errors)

    var inserted = 0
    var updated = 0
    var linked = 0
    var newer = 0
    val skipped = mutableListOf<String>()

    val rows = mutableListOf<CatalogRowState>()
    c.prepare(
        "SELECT ${SwonalDatabase.EXERCISE_COLUMNS}, catalog_hash, updated_at_ms, deleted_at_ms FROM exercises"
    ).useStmt { s ->
        while (s.step()) {
            val ex = readExerciseFromRow(s)
            val n = SwonalDatabase.EXERCISE_COLUMN_COUNT
            rows += CatalogRowState(
                id = ex.id,
                exercise = ex,
                catalogHash = getNullableText(s, n),
                updatedAtMs = s.getLong(n + 1),
                deletedAtMs = getNullableLong(s, n + 2),
                stored = readStoredExerciseFields(s, 15)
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
        "muscle_groups" to ExerciseFields.encodeMuscleGroups(e.muscleGroups),
        "place" to e.place,
        "sides" to e.sides,
        "tracking" to e.tracking,
        "notes" to e.notes
    )

    fun storedOf(e: CatalogExercise) = StoredExerciseFields(e.muscleGroups, e.place, e.sides, e.tracking)

    /**
     * True when a row still holds what the catalog last wrote to it: its catalog_hash, or, for a row
     * with none of the newer fields set yet, the previous version's hash of its values (same rule as
     * server-app's holdsCatalogContent).
     */
    fun holdsCatalogContent(row: CatalogRowState, rowFields: ManagedExercise): Boolean {
        val hash = row.catalogHash ?: return false
        if (rowFields.managedHash() == hash) return true
        return row.stored.allUnset && rowFields.part2Hash() == hash
    }

    /**
     * For a row whose newer fields are partly or wholly unset: the row with the values those fields held,
     * when its catalog_hash proves them (an older peer synced the catalog's content and hash but dropped
     * the fields it doesn't know). Null otherwise. Each unset field is tried with the entry's value first,
     * then every other value it can take (the muscle group list: the entry's, or [muscleGroup]), so a
     * revision that changes a field away from the value the hash was made with is still recognised. Only
     * used to judge the row: these values are never stored (see [keepDroppedFieldsUnset]; same rule as
     * server-app's droppedFieldsFill).
     */
    fun droppedFieldsFill(row: CatalogRowState, rowFields: ManagedExercise, target: ManagedExercise): ManagedExercise? {
        val hash = row.catalogHash ?: return null
        if (rowFields.managedHash() == hash) return null
        val st = row.stored
        if (!st.anyUnset) return null
        fun <T> options(unset: Boolean, current: T, preferred: T, all: List<T>): List<T> =
            if (unset) (listOf(preferred) + all).distinct() else listOf(current)
        val groupOptions = if (st.muscleGroups == null) listOf(target.muscleGroups, listOf(rowFields.muscleGroup)) else listOf(rowFields.muscleGroups)
        for (muscleGroups in groupOptions) {
            for (place in options(st.place == null, rowFields.place, target.place, ExerciseFields.PLACES)) {
                for (sides in options(st.sides == null, rowFields.sides, target.sides, ExerciseFields.SIDES)) {
                    for (tracking in options(st.tracking == null, rowFields.tracking, target.tracking, ExerciseFields.TRACKINGS)) {
                        val filled = rowFields.copy(muscleGroups = muscleGroups, place = place, sides = sides, tracking = tracking)
                        if (filled.managedHash() == hash) return filled
                    }
                }
            }
        }
        return null
    }

    /**
     * The newer-field columns an untouched row's content write leaves out: the ones an older peer
     * dropped that the catalog isn't changing (same rule as server-app's keepDroppedFieldsUnset). A row
     * the current hash vouches for, with one of these fields unset, lost it on the way through an older
     * peer; the value it was judged with is a guess, and a stamped write would send it to every engine,
     * including a newer one that still holds an owner's change to it. Left unset, sync sends null and the
     * receiver keeps its own value. A field the catalog does change is written.
     */
    fun keepDroppedFieldsUnset(row: CatalogRowState, rowFields: ManagedExercise, target: ManagedExercise): Set<String> {
        if (row.catalogHash == null || rowFields.managedHash() != row.catalogHash) return emptySet()
        val st = row.stored
        return buildSet {
            if (st.muscleGroups == null && rowFields.muscleGroups == target.muscleGroups) add("muscle_groups")
            if (st.place == null && rowFields.place == target.place) add("place")
            if (st.sides == null && rowFields.sides == target.sides) add("sides")
            if (st.tracking == null && rowFields.tracking == target.tracking) add("tracking")
        }
    }

    /** An insert or rename whose name another row holds; [row] = the row being renamed (null: insert). */
    class Blocked(
        val key: String,
        val row: CatalogRowState?,
        val name: String,
        val apply: () -> Unit,
        /** The skip message when the name is still held at the end (default: a collision). */
        val heldBy: ((String) -> String)? = null
    )
    val blocked = mutableListOf<Blocked>()
    // Rows whose (key-linking) rename is set aside: already that entry's for the lookups below.
    val pendingKey = mutableMapOf<String, String>()

    for (entry in catalog.entries) {
        // Only the exact bundled category diagram is a placeholder. Preserve custom SVGs too.
        fun canUseDemo(url: String?) = url.isNullOrBlank() ||
            (url == entry.mediaUrl && url.startsWith("/media/") && url.endsWith(".svg"))
        val target = entry.managed()
        val targetHash = target.managedHash()
        val old = catalog.legacyOf(entry)
        val legacyValues = old?.values.orEmpty()
        val bookkeeping = listOf("catalog_key" to entry.key, "catalog_rev" to entry.rev, "catalog_hash" to targetHash)
        fun skip(msg: String) {
            skipped += "${entry.key}: $msg"
        }
        val insert: () -> Unit = {
            c.prepare(
                """
                INSERT INTO exercises(
                    id, name, muscle_group, accessory, recommended_height, recommended_rotation,
                    recommended_angle, unilateral, notes, media_url, updated_at_ms, dirty_sync,
                    allowed_heights, allowed_rotations, allowed_angles, catalog_key, catalog_rev, catalog_hash,
                    muscle_groups, place, sides, tracking
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
                val demo = if (insertOnly && canUseDemo(entry.mediaUrl)) animation(entry.key, null) else null
                s.bindText(10, demo ?: entry.mediaUrl)
                s.bindLong(11, CATALOG_INSERT_UPDATED_AT_MS)
                s.bindInt(12, dirty)
                s.bindText(13, ArmPositionSets.toCsv(entry.allowedHeights.sorted()))
                s.bindText(14, ArmPositionSets.toCsv(entry.allowedRotations.sorted()))
                s.bindText(15, ArmPositionSets.toCsv(entry.allowedAngles.sorted()))
                s.bindText(16, entry.key)
                s.bindInt(17, entry.rev)
                s.bindText(18, targetHash)
                s.bindText(19, ExerciseFields.encodeMuscleGroups(entry.muscleGroups))
                s.bindText(20, entry.place)
                s.bindText(21, entry.sides)
                s.bindText(22, entry.tracking)
                s.step()
            }
            val created = CatalogRowState(
                entry.id, entry.toExercise(), targetHash, CATALOG_INSERT_UPDATED_AT_MS, null, storedOf(entry)
            )
            rows += created
            byId[created.id] = created
            byName[created.name] = created
            inserted++
        }

        if (insertOnly) {
            val existing = byKey(entry.key)
            if (existing == null) {
                if (entry.id !in byId && rows.none { it.name.equals(entry.name, true) }) insert()
            } else if (existing.deletedAtMs == null) {
                val protectedUrl = existing.exercise.mediaUrl.takeUnless { canUseDemo(it) }
                animation(entry.key, protectedUrl)?.let { write(existing, listOf("media_url" to it), stamped = true) }
            }
            continue
        }

        // 1. Find the row: id -> old kiosk id -> catalog key -> name -> legacy names -> fingerprint.
        var row: CatalogRowState? = byId[entry.id]
            ?: old?.ids.orEmpty().firstNotNullOfOrNull { byId[it] }
            ?: byKey(entry.key)
        var renamed = false
        if (row == null) {
            // A row keyed to another entry, or sitting under another entry's id, is that entry's (the
            // owner renamed it to this name): skip it here, so this entry's own row is still looked for.
            // Old seed names first: a key-less row with only the current name may be another move's (a
            // catalog rename onto its old name) or the user's own.
            val named = (legacyValues.map { it.name } + entry.name).firstNotNullOfOrNull { n ->
                byName[n]?.takeIf {
                    (it.catalogKey ?: pendingKey[it.id] ?: catalog.keyOfId[it.id] ?: entry.key) == entry.key
                }
            }
            if (named != null && named.catalogKey == null && old == null) {
                // Only the original seed adopts rows by name: for a newer move, a key-less row with its
                // name is the user's own exercise, never adopted. It may still be an original move's row
                // that a later entry renames away, so the insert waits for the other entries.
                val held = named.name
                blocked += Blocked(entry.key, null, held, insert) { id -> "the name \"$held\" belongs to a user exercise ($id)" }
                continue
            }
            row = named
        }
        if (row == null && old != null) {
            // Only the original seed adopts a renamed row by its values, as with names: a newer move has
            // no old values, and a key-less row that happens to hold its values is the user's own.
            val prints = legacyValues + entry.asLegacyValues()
            val matches = rows.filter { r ->
                r.catalogKey == null &&
                    r.id !in pendingKey &&
                    (catalog.keyOfId[r.id] ?: entry.key) == entry.key && // not another entry's row
                    prints.any { ManagedExercise.of(r.exercise).matchesFingerprint(it, r.exercise.mediaUrl) }
            }
            // A live copy first; a deleted one (renamed, then deleted) is linked and stays deleted.
            val candidates = matches.filter { it.deletedAtMs == null }.ifEmpty { matches }
            if (candidates.size > 1) {
                skip("${candidates.size} renamed rows match its values (${candidates.joinToString(", ") { it.id }})")
                continue
            }
            row = candidates.firstOrNull()
            renamed = row != null
        }
        if (row != null && row.catalogKey != null && row.catalogKey != entry.key) {
            skip("matched row ${row.id} already belongs to ${row.catalogKey}")
            continue
        }

        // 2. Missing -> insert.
        if (row == null) {
            if (byId.containsKey(entry.id)) {
                skip("id already taken")
                continue
            }
            if (byName.containsKey(entry.name)) {
                // Maybe another built-in that a later entry renames away: retried after the loop.
                blocked += Blocked(entry.key, null, entry.name, insert)
                continue
            }
            insert()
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

        // Newer fields an older peer dropped: the row is judged with the entry's values in them, but they
        // stay unset (see droppedFieldsFill and keepDroppedFieldsUnset).
        val rowFields = ManagedExercise.of(row.exercise).let { if (renamed) it else droppedFieldsFill(row, it, target) ?: it }
        val rowHash = rowFields.managedHash()
        val fillMedia = row.exercise.mediaUrl != entry.mediaUrl && catalog.isBuiltInOrEmptyMedia(row.exercise.mediaUrl)
        val mediaCols = if (fillMedia) listOf("media_url" to entry.mediaUrl) else emptyList()
        if (renamed) {
            // 4. Found by fingerprint = renamed by its owner: link the key, keep the content.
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
        } else if (holdsCatalogContent(row, rowFields) ||
            (row.catalogHash == null && legacyValues.any { rowFields.matchesLegacy(it) } && rowFields.newerFieldsAtDefaults())
        ) {
            // 6. Untouched -> the catalog's current values. Untouched = what the catalog last wrote
            //    (allowing for fields an older writer couldn't store), or, for a row the catalog never
            //    wrote, an old seed's values. Once the catalog has written a row, a user edit that
            //    happens to equal an old seed's values is still an edit.
            val r = row
            val keep = keepDroppedFieldsUnset(row, rowFields, target)
            val update: () -> Unit = {
                write(r, contentCols(entry).filter { it.first !in keep } + mediaCols + bookkeeping, stamped = true)
                byName.remove(r.name)
                val stored = storedOf(entry).let { st ->
                    StoredExerciseFields(
                        muscleGroups = st.muscleGroups.takeUnless { "muscle_groups" in keep },
                        place = st.place.takeUnless { "place" in keep },
                        sides = st.sides.takeUnless { "sides" in keep },
                        tracking = st.tracking.takeUnless { "tracking" in keep }
                    )
                }
                r.exercise = entry.toExercise().copy(
                    id = r.id,
                    mediaUrl = if (fillMedia) entry.mediaUrl else r.exercise.mediaUrl,
                    // What the row reads as with the kept fields unset.
                    muscleGroups = ExerciseFields.effectiveMuscleGroups(stored.muscleGroups, entry.muscleGroup),
                    place = ExerciseFields.placeOrNull(stored.place) ?: ExerciseFields.PLACE_TONAL,
                    sides = ExerciseFields.effectiveSides(stored.sides, entry.unilateral),
                    tracking = ExerciseFields.trackingOrNull(stored.tracking) ?: ExerciseFields.TRACKING_REPS
                )
                byName[r.name] = r
                r.catalogHash = targetHash
                r.stored = stored
                updated++
            }
            val holder = byName[entry.name]
            if (holder != null && holder.id != row.id) {
                // Maybe another built-in that a later entry renames away: retried after the loop.
                blocked += Blocked(entry.key, row, entry.name, update)
                pendingKey[row.id] = entry.key
                continue
            }
            update()
        } else {
            // 7. Edited by the user -> content left alone, key linked.
            if (row.catalogKey == null) {
                write(row, listOf("catalog_key" to entry.key), stamped = false)
                row.exercise = row.exercise.copy(catalogKey = entry.key)
                linked++
            }
        }
    }

    // A name that another entry's rename freed in this run is taken now, so a second run still
    // writes nothing. A name still held (e.g. by the user's own exercise) is skipped.
    var progress = true
    while (progress) {
        progress = false
        for (b in blocked.toList()) {
            val holder = byName[b.name]
            if (holder != null && holder.id != b.row?.id) continue
            b.apply()
            blocked.remove(b)
            progress = true
        }
    }
    for (b in blocked) {
        val holder = byName.getValue(b.name).id
        skipped += if (b.heldBy != null) {
            "${b.key}: ${b.heldBy.invoke(holder)}"
        } else if (b.row != null) {
            "${b.key}: renaming ${b.row.id} to \"${b.name}\" collides with $holder"
        } else {
            "${b.key}: name already taken by $holder"
        }
    }

    return CatalogReconcileReport(inserted, updated, linked, newer, skipped)
}
