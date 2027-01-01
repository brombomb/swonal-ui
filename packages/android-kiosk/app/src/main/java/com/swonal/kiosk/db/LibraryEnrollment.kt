package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.Accessories
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.ModeCombos
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.SetTarget
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.util.IsoTime
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

// Same UUIDv3 input as the server. Repeat requests and independently paired peers agree on IDs.
internal fun libraryPlanId(userId: String, sourceId: String): String =
    UUID.nameUUIDFromBytes("swonal:program:$userId:$sourceId".toByteArray()).toString()

/**
 * The routine IDs of one library workout for a lifter: the usual one, then the replacements made after
 * the lifter deleted the one before. Fixed IDs, so a Work In partner's progress finds them too.
 */
internal fun librarySlotIds(c: SQLiteConnection, root: String, number: Int): Sequence<String> = sequence {
    var n = 0
    do {
        val key = if (n == 0) "$root:$number" else "$root:$number:$n"
        val id = UUID.nameUUIDFromBytes(key.toByteArray()).toString()
        yield(id)
        n++
    } while (templateExistsUnlocked(c, id))
}

// V1 has a single curve and a single assist. Ambiguous curves never add resistance.
internal fun libraryMode(raw: String?): String {
    val flags = raw.orEmpty().split(',').map { it.trim() }.toSet()
    val curve = listOf("chains", "eccentric", "flex").singleOrNull { it in flags }
    val assist = when {
        "spotter" in flags -> "spotter"
        "burnout" in flags || "dropSet" in flags -> "burnout"
        else -> null
    }
    return ModeCombos.compose(if (curve == "flex") "smart_flex" else curve ?: "standard", assist)
}

// Routine rest applies to every item. Only the final item precedes the imported break.
private fun List<WorkoutBlock>.splitTrailingRests() = flatMap { block ->
    if (block.restSeconds == 0 || block.items.size < 2) listOf(block)
    else listOf(block.copy(restSeconds = 0, items = block.items.dropLast(1)),
        block.copy(items = listOf(block.items.last())))
}

internal fun libraryBlocks(rows: List<LibrarySet>, exercises: Map<String, Exercise>): List<WorkoutBlock> =
    groupedLibraryBlocks(rows, exercises).splitTrailingRests()

private fun WorkoutBlockItem.target(rest: Int? = null) = SetTarget(
    targetReps, targetSeconds, programLoadPct, mode, modifierPct, rest, sourceSet, note
)

private fun groupedLibraryBlocks(rows: List<LibrarySet>, exercises: Map<String, Exercise>, compact: Boolean = true): List<WorkoutBlock> {
    require(rows.isNotEmpty()) { "Workout sets are unavailable." }
    val blocks = mutableListOf<WorkoutBlock>()
    var previous: LibrarySet? = null
    for ((i, row) in rows.withIndex()) {
        require(row.position == i + 1) { "Incomplete workout." }
        if (row.matchMethod == "rest") {
            require(blocks.isNotEmpty() && row.seconds != null && row.seconds in 1..600)
            val last = blocks.last()
            blocks[blocks.lastIndex] = last.copy(restSeconds = last.restSeconds + row.seconds)
            continue
        }
        val ex = requireNotNull(exercises[row.exerciseId]) { "Missing exercise: ${row.movement}" }
        require(row.reps != null || row.seconds != null)
        require(row.reps == null || row.reps in 1..500)
        require(row.seconds == null || row.seconds in 1..3600)
        // A duration-only step is one interval, never a prescription for N repetitions.
        val cable = ex.accessory != Accessories.BODYWEIGHT
        val mode = if (cable) libraryMode(row.modes) else "standard"
        val percent = row.weightPercentage?.also { require(it.isFinite() && it in 1.0..100.0) }
            ?: if (row.warmUp == 1) 60.0 else 100.0
        val item = WorkoutBlockItem(
            exerciseId = ex.id, sets = 1, targetReps = row.reps ?: 1, targetSeconds = row.seconds,
            mode = mode, modifierPct = Units.dynamicModeDefaultPct(mode),
            sourceSet = listOfNotNull(row.block?.let { "Block $it" },row.sourceRound?.let { "Round $it" },
                row.repetition?.let { "Set $it/${row.repetitionTotal ?: it}" },
                "Practice".takeIf { row.practice==1 },
                "Drop Set (V1 Burnout)".takeIf { row.modes?.contains("dropSet")==true }).joinToString(" · ").ifEmpty { null },
            note = row.note, autoWeight = cable, programLoadPct = percent.takeIf { cable },
            targetWeightLb = Units.MIN_WEIGHT_LB, accessory = Accessories.normalize(ex.accessory),
            // The library writes each side as its own row, so a one-side move's row is never split again.
            perSide = false.takeIf { ex.sides == ExerciseFields.SIDES_ONE_SIDE },
            programSide = row.side?.trim()?.lowercase(Locale.US)?.takeIf { it == "left" || it == "right" }
        )
        val type = if (row.warmUp == 1) "WARMUP" else "STRAIGHT_SET"
        val last = blocks.lastOrNull()
        val prior = last?.items?.lastOrNull()
        val sameBlock = previous?.block == row.block && last?.blockType == type
        // The break belongs to the preceding set, even when it separates two different loads.
        if (compact && sameBlock && prior != null && prior.exerciseId == ex.id &&
            previous?.side == row.side && previous?.sourceRound == row.sourceRound &&
            previous?.movement == row.movement && prior.sets < 100 &&
            (prior.targetSeconds == null) == (row.seconds == null)) {
            val targets = prior.setTargets.orEmpty().toMutableList()
            if (targets.isEmpty()) targets.add(prior.target(last.restSeconds))
            else targets[targets.lastIndex] = targets.last().copy(restSeconds = last.restSeconds)
            targets.add(item.target())
            val merged = prior.copy(sets = targets.size, setTargets = targets, note = null)
            blocks[blocks.lastIndex] = last.copy(restSeconds = 0, items = last.items.dropLast(1) + merged)
        } else if (last != null && last.restSeconds == 0 && sameBlock) {
            blocks[blocks.lastIndex] = last.copy(items = last.items + item)
        } else blocks.add(WorkoutBlock(type, 0, listOf(item)))
        previous = row
    }
    require(blocks.isNotEmpty())
    return blocks
}

// Blocks as generated before items said how their sides run (WorkoutBlockItem.perSide).
private fun List<WorkoutBlock>.withoutSides() = map { b -> b.copy(items = b.items.map { it.copy(perSide = null) }) }

// Blocks as generated before items kept their row's side (WorkoutBlockItem.programSide).
private fun List<WorkoutBlock>.withoutRowSides() = map { b -> b.copy(items = b.items.map { it.copy(programSide = null) }) }

internal suspend fun SwonalDatabase.enrollLibraryProgram(userId: String, sourceId: String, preferred: List<Int> = emptyList(), authorized: () -> Boolean = { true }): TrainingProgram =
    withContext(Dispatchers.IO) {
        requireProgramWrite(authorized)
        require(userId.isNotBlank() && sourceId.isNotBlank() && sourceId.length <= 128)
        val id = libraryPlanId(userId, sourceId)
        listPrograms(userId).firstOrNull { it.state.root == id }?.let {
            return@withContext if (it.state.status == "paused" && it.completed < it.weeks.flatten().size)
                changeProgram(ProgramChange(userId,it.id,"resume"), authorized) else it
        }
        val source = requireNotNull(programLibrary.list().singleOrNull { it.id == sourceId }) { "Program unavailable." }
        val days = programLibrary.days(sourceId)
        require(days.size == source.workouts && days.size == source.weeks * source.workoutsPerWeek)
        val exercises = listExercises()
        val byId = exercises.associateBy { it.id }
        val workouts = days.distinctBy { it.workoutId }.associate { day ->
            val sets = programLibrary.sets(day.workoutId, exercises)
            day.workoutId to libraryBlocks(sets, byId)
        }
        val now = System.currentTimeMillis()
        val weekdays = days.first().cadence?.split(",")?.map { it.toInt() }?.sorted().orEmpty()
        val iso = IsoTime.formatUtc(now)
        withTx { c ->
            requireProgramWrite(authorized)
            val started = readPrograms(c, userId).firstOrNull { it.state.root == id }
            val planId = started?.id ?: if (programDeletedUnlocked(c, id, userId)) UUID.randomUUID().toString() else id
            if (started == null) {
                require(listUsersUnlocked(c).any { it.id == userId })
                val templateIds = mutableMapOf<Int, String>()
                for (day in days) {
                    // Deleting a program keeps its routines, so starting it again uses them. A slot the
                    // lifter deleted since is made anew under the next ID.
                    val templateId = librarySlotIds(c, id, day.number)
                        .first { !templateExistsUnlocked(c, it) || liveTemplateUnlocked(c, it)?.userId == userId }
                    templateIds[day.number] = templateId
                    if (templateExistsUnlocked(c, templateId)) continue
                    val blocks = workouts.getValue(day.workoutId)
                    requireKnownExercisesUnlocked(c, blocks)
                    val name = "W${day.week} D${day.day} · ${day.title}".take(120)
                    insertTemplateUnlocked(c, templateId, userId, name, source.name,
                        SwonalJson.encodeToString(blocks), "[]", now, iso, archived = true)
                }
                val weeks = (1..source.weeks).map { week ->
                    days.filter { it.week == week }.map { templateIds.getValue(it.number) }
                }
                insertProgram(c, TrainingProgram(userId, source.name, weeks, source.description, source.level, planId, now,
                    run = ProgramRun(id, now, weekdays = preferred, libraryId = sourceId),
                    cadence = weekdays.map { it - weekdays.first() }), true)
            }
            val enrolled = listProgramsUnlocked(c, userId).single { it.id == planId }
            requireProgramWrite(authorized)
            enrolled
        }
    }

private fun templateExistsUnlocked(c: SQLiteConnection, id: String): Boolean =
    c.prepare("SELECT 1 FROM workout_templates WHERE id = ?").useStmt { s ->
        s.bindText(1, id)
        s.step()
    }

// Plans whose slots were compared with the library for missing row sides, so a start doesn't read them again.
// This kiosk's own note: settings are neither synced nor restored.
internal const val SETTING_ROW_SIDES_CHECKED = "program_row_sides_checked"

/**
 * [stored] with the row sides of [generated] added, or null when the two differ by more than that (edited).
 * Nothing else changes, except the perSide = false a one-side move's non-prescription item needs to not split.
 */
private fun withRowSides(stored: List<WorkoutBlock>, generated: List<WorkoutBlock>): List<WorkoutBlock>? {
    if (stored.withoutSides().withoutRowSides() != generated.withoutSides().withoutRowSides()) return null
    return stored.zip(generated) { old, new ->
        old.copy(items = old.items.zip(new.items) { item, next ->
            // A perSide the generator wouldn't write is the lifter's own pick
            if (item.perSide != null && item.perSide != next.perSide) return null
            item.copy(programSide = item.programSide ?: next.programSide,
                perSide = item.perSide ?: next.perSide.takeIf { !Units.isProgramPrescription(item) })
        })
    }
}

// Upgrade only archived, deterministic library slots whose entire prescription still matches
// the old generator. Never overwrite an edit, a copied routine, or a slot replaced during I/O.
internal suspend fun SwonalDatabase.upgradeLibrarySlots(templates: List<com.swonal.kiosk.model.WorkoutTemplate>) {
    // Written by an older generator, so the whole prescription may be replaced
    fun outdated(t: com.swonal.kiosk.model.WorkoutTemplate) =
        t.blocks.any { it.restSeconds > 0 && it.items.size > 1 } ||
            t.blocks.all { b -> b.items.all { it.setTargets == null && it.targetWeightLb == 5.0 } } ||
            // Written before items said how their sides run, with nothing else to show it is the library's
            t.blocks.any { b -> b.items.any { it.perSide == null && !Units.isProgramPrescription(it) } }
    // Any item without a side may be missing its row's: only the library can tell, once per plan
    // ([SETTING_ROW_SIDES_CHECKED]). A slot whose rows have none is left alone, never written.
    val candidates = templates.filter { t ->
        t.archivedAt != null && t.name.startsWith("W") && t.blocks.isNotEmpty() &&
            (outdated(t) || t.blocks.any { b -> b.items.any { it.programSide == null } })
    }.associateBy { it.id }
    if (candidates.isEmpty()) return
    try {
        val programs = withDb { readPrograms(it) }
        val note = getSetting(SETTING_ROW_SIDES_CHECKED)
        val checked = note?.let { runCatching { SwonalJson.decodeFromString<Set<String>>(it) }.getOrNull() }.orEmpty()
        // A checked plan is read only for its outdated slots, as before row sides.
        val plans = programs.mapNotNull { p ->
            val due = p.weeks.flatten().filter { id -> candidates[id]?.let { p.id !in checked || outdated(it) } == true }
            if (due.isEmpty()) null else p to due.toSet()
        }
        if (plans.isEmpty()) return
        val done = checked.filterTo(mutableSetOf()) { id -> programs.any { it.id == id } }
        val catalog = programLibrary.list()
        val exercises = listExercises()
        val byId = exercises.associateBy { it.id }
        for ((plan, slots) in plans) {
            val source = catalog.find { libraryPlanId(plan.userId, it.id) == plan.state.root } ?: continue
            val workouts = mutableMapOf<String, List<LibrarySet>>() // weeks repeat workouts
            try {
                val days = programLibrary.days(source.id)
                require(days.isNotEmpty()) // an unreadable library reads as empty
                var complete = true
                for (day in days) {
                    val id = UUID.nameUUIDFromBytes("${plan.state.root}:${day.number}".toByteArray()).toString()
                    val old = candidates[id] ?: continue
                    if (id !in slots || old.userId != plan.userId) continue
                    try {
                        val rows = workouts.getOrPut(day.workoutId) { programLibrary.sets(day.workoutId, exercises) }
                        // A workout that can't be converted (a deleted exercise, say) stays that way: it is skipped
                        // and the plan still counts as checked, so it isn't read at every start for good.
                        val (blocks, plain) = try {
                            libraryBlocks(rows, byId) to groupedLibraryBlocks(rows, byId, compact = false)
                        } catch (_: IllegalArgumentException) {
                            continue
                        }
                        if (old.blocks == blocks) continue
                        val grouped = plain.withoutSides().withoutRowSides()
                        val legacy = grouped.map { b -> b.copy(items = b.items.map {
                            it.copy(sourceSet=null,autoWeight = false, programLoadPct = null, mode = "standard", modifierPct = 0)
                        }) }
                        val replace = outdated(old) && (old.blocks == blocks.withoutSides() || old.blocks == grouped.splitTrailingRests() || old.blocks == grouped || old.blocks == legacy || old.blocks == grouped.map { b -> b.copy(items=b.items.map { it.copy(sourceSet=null) }) })
                        // Row sides to add come first; an older generator's slot without any is replaced as before
                        val next = withRowSides(old.blocks, blocks)?.takeIf { it != old.blocks } ?: if (replace) blocks else continue
                        withTx { c ->
                            c.prepare("""
                                UPDATE workout_templates SET blocks_json=?, native_blocks_json=?, updated_at=?, updated_at_ms=?, dirty_sync=1
                                WHERE id=? AND user_id=? AND COALESCE(native_blocks_json, blocks_json)=? AND archived_at_ms IS NOT NULL AND deleted_at_ms IS NULL
                            """.trimIndent()).useStmt { s ->
                                val now = System.currentTimeMillis()
                                bindTemplateBlocks(s, 1, 2, SwonalJson.encodeToString(next))
                                s.bindText(3, IsoTime.formatUtc(now))
                                s.bindLong(4, now)
                                s.bindText(5, id)
                                s.bindText(6, plan.userId)
                                s.bindText(7, old.blocksJson)
                                s.step()
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        complete = false // couldn't be read or saved: try this plan again next start
                    }
                }
                if (complete && (done.add(plan.id) || done.size != checked.size)) {
                    setSetting(SETTING_ROW_SIDES_CHECKED, SwonalJson.encodeToString<Set<String>>(done))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Left unchecked for the next start; the other programs still go ahead
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        // A missing or unreadable optional library must not prevent standalone lifting.
    }
}
