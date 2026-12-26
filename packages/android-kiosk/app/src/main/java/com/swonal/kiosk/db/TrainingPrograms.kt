package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.util.IsoTime
import java.util.UUID
import kotlinx.serialization.Serializable
import androidx.sqlite.execSQL

@Serializable
data class ProgramCompletion(val completedAtMs: Long, val exercises: List<String>,
    val skipped: Boolean = false, val volumeLb: Double = 0.0, val seconds: Long = 0,
    val loads: Map<String,Double> = emptyMap(), val records: Int = 0)

@Serializable
data class TrainingProgram(
    val userId: String,
    val name: String,
    val weeks: List<List<String>>,
    val description: String = "",
    val level: String = "All levels",
    val id: String = "",
    val createdAtMs: Long = 0,
    val completed: Int = 0,
    val cadence: List<Int> = emptyList(),
    val history: List<ProgramCompletion> = emptyList(),
    val run: ProgramRun? = null, val weekdays: List<Int> = emptyList()
) {
    internal fun nextActiveTemplateId(): String? =
        if (state.status == "active") weeks.flatten().getOrNull(completed) else null

    fun validate() {
        require(userId.isNotBlank() && userId.length <= 128)
        require(name.isNotBlank() && name.length <= 100 && description.length <= 2000)
        require(level in listOf("All levels", "Beginner", "Intermediate", "Advanced"))
        require(cadence.size <= 7 && cadence.all { it in 0..6 })
        require(weeks.size in 1..52 && weeks.all { it.size in 1..7 })
        require(weeks.flatten().all { it.isNotBlank() && it == it.trim() && it.length <= 128 })
    }
}

internal fun ensureProgramTables(c: SQLiteConnection) {
    ensureProgramDeletionTable(c)
    c.execSQL("""CREATE TABLE IF NOT EXISTS program_shelves (
        user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
        data TEXT NOT NULL, updated_at_ms INTEGER NOT NULL, dirty_sync INTEGER NOT NULL DEFAULT 0)""")
    val legacy = c.prepare("SELECT 1 FROM pragma_table_info('training_programs') WHERE name = 'plan_json'").useStmt { it.step() }
    if (legacy) c.execSQL("BEGIN IMMEDIATE")
    try {
        if (legacy) c.execSQL("ALTER TABLE training_programs RENAME TO old_training_programs")
        c.execSQL("""
            CREATE TABLE IF NOT EXISTS training_programs (
                id TEXT PRIMARY KEY, user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                name TEXT NOT NULL, description TEXT NOT NULL, level TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL, dirty_sync INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
        c.execSQL("""
            CREATE TABLE IF NOT EXISTS training_program_days (
                program_id TEXT NOT NULL REFERENCES training_programs(id) ON DELETE CASCADE,
                week INTEGER NOT NULL CHECK (week BETWEEN 1 AND 52),
                day INTEGER NOT NULL CHECK (day BETWEEN 1 AND 7),
                template_id TEXT NOT NULL REFERENCES workout_templates(id) ON DELETE RESTRICT,
                PRIMARY KEY (program_id, week, day)
            )
        """.trimIndent())
        val hasCadence = c.prepare("SELECT 1 FROM pragma_table_info('training_programs') WHERE name = 'cadence'").useStmt { it.step() }
        if (!hasCadence) c.execSQL("ALTER TABLE training_programs ADD COLUMN cadence TEXT")
        for ((column,ddl) in listOf("run_json" to "TEXT", "run_revision" to "INTEGER NOT NULL DEFAULT 0")) {
            val exists = c.prepare("SELECT 1 FROM pragma_table_info('training_programs') WHERE name = ?").useStmt {
                it.bindText(1,column)
                it.step()
            }
            if (!exists) c.execSQL("ALTER TABLE training_programs ADD COLUMN $column $ddl")
        }
        if (legacy) {
            c.prepare("SELECT plan_json, dirty_sync FROM old_training_programs").useStmt { s ->
                while (s.step()) insertProgram(c, SwonalJson.decodeFromString<TrainingProgram>(s.getText(0)), s.getInt(1) == 1, activate = false)
            }
            c.execSQL("DROP TABLE old_training_programs")
            c.execSQL("COMMIT")
        }
    } catch (e: Exception) {
        if (legacy) c.execSQL("ROLLBACK")
        throw e
    }
    c.execSQL("CREATE INDEX IF NOT EXISTS idx_training_programs_user ON training_programs(user_id, created_at_ms)")
    c.execSQL("CREATE INDEX IF NOT EXISTS idx_program_days_template ON training_program_days(template_id)")
}

internal class ProgramWriteDenied : IllegalStateException("Kiosk is locked or the active lifter changed")

internal fun requireProgramWrite(authorized: () -> Boolean) {
    if (!authorized()) throw ProgramWriteDenied()
}

// Plan records and run overrides may arrive through sync or a JSON restore, bypassing the UI.
// Soft-deleted templates still belong to their original owner and can retain historical progress.
internal fun requireProgramTemplateOwners(c: SQLiteConnection, plan: TrainingProgram, run: ProgramRun = plan.state) {
    val ids = (plan.weeks.flatten() + run.overrides.values + run.extraTemplates.values).toSet()
    c.prepare("SELECT user_id FROM workout_templates WHERE id=?").useStmt { stmt ->
        for (id in ids) {
            stmt.bindText(1, id)
            require(stmt.step() && stmt.getText(0) == plan.userId) { "Program workouts must belong to its lifter." }
            stmt.reset()
        }
    }
}

internal fun insertProgram(c: SQLiteConnection, plan: TrainingProgram, dirty: Boolean, activate: Boolean = dirty) {
    plan.validate()
    if (programDeletedUnlocked(c, plan.id, plan.userId)) {
        resendProgramDeletion(c, plan.id, plan.userId)
        return
    }
    require(UUID.fromString(plan.id).toString() == plan.id && plan.createdAtMs > 0)
    var storedPrior = emptyList<List<Long>>()
    var storedExclusions = emptyList<List<Long>>()
    val storedRevision = c.prepare("SELECT user_id, run_revision, run_json FROM training_programs WHERE id=?").useStmt { stmt ->
        stmt.bindText(1, plan.id)
        if (stmt.step()) {
            require(stmt.getText(0) == plan.userId) { "Program owner does not match." }
            if (!stmt.isNull(2)) {
                val stored = SwonalJson.decodeFromString<ProgramRun>(stmt.getText(2))
                storedPrior = stored.prior
                storedExclusions = stored.priorExclusions
            }
            stmt.getLong(1)
        } else null
    }
    if (!dirty && storedRevision != null && (plan.run?.revision ?: 0L) <= storedRevision) return
    requireProgramTemplateOwners(c, plan)
    c.prepare("""
        INSERT INTO training_programs(id,user_id,name,description,level,created_at_ms,dirty_sync,cadence)
        VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING RETURNING id
    """.trimIndent()).useStmt { s ->
        s.bindText(1, plan.id)
        s.bindText(2, plan.userId)
        s.bindText(3, plan.name)
        s.bindText(4, plan.description)
        s.bindText(5, plan.level)
        s.bindLong(6, plan.createdAtMs)
        s.bindInt(7, if (dirty) 1 else 0)
        s.bindText(8, plan.cadence.joinToString(","))
        if (!s.step()) {
            if (!dirty && plan.run != null) {
                val prior = (storedPrior + plan.run.prior).distinct()
                saveRun(c, plan, plan.run.copy(prior = prior, priorExclusions = (storedExclusions + plan.run.priorExclusions).distinct()), false)
            }
            return
        }
    }
    // Until its days are inserted the new row is absent from readPrograms.
    val run = if (activate) transitionProgram(c, plan, System.currentTimeMillis(), "active") else plan.state
    if (dirty || plan.run != null) saveRun(c, plan, run, dirty)
    c.prepare("INSERT INTO training_program_days(program_id,week,day,template_id) VALUES(?,?,?,?)").useStmt { s ->
        plan.weeks.forEachIndexed { i, week ->
            week.forEachIndexed { j, id ->
                s.bindText(1, plan.id)
                s.bindInt(2, i + 1)
                s.bindInt(3, j + 1)
                s.bindText(4, id)
                s.step()
                s.reset()
            }
        }
    }
}

internal fun readPrograms(c: SQLiteConnection, userId: String? = null, dirtyOnly: Boolean = false): List<TrainingProgram> {
    val filter = when {
        userId != null -> "WHERE p.user_id = ?"
        dirtyOnly -> "WHERE p.dirty_sync = 1"
        else -> ""
    }
    val plans = mutableListOf<TrainingProgram>()
    c.prepare("""
        SELECT p.id,p.user_id,p.name,p.description,p.level,p.created_at_ms,d.week,d.template_id,p.cadence,p.run_json
        FROM training_programs p JOIN training_program_days d ON p.id = d.program_id $filter
        ORDER BY p.created_at_ms DESC,p.id,d.week,d.day
    """.trimIndent()).useStmt { s ->
        if (userId != null) s.bindText(1, userId)
        var weeks = mutableListOf<MutableList<String>>()
        while (s.step()) {
            if (plans.lastOrNull()?.id != s.getText(0)) {
                weeks = mutableListOf()
                plans.add(TrainingProgram(s.getText(1), s.getText(2), weeks, s.getText(3), s.getText(4), s.getText(0), s.getLong(5),
                    run = if (s.isNull(9)) null else SwonalJson.decodeFromString<ProgramRun>(s.getText(9)),
                    cadence = if (s.isNull(8)) emptyList() else s.getText(8).split(",").mapNotNull { it.toIntOrNull() }))
            }
            if (weeks.size < s.getInt(6)) weeks.add(mutableListOf())
            weeks.last().add(s.getText(7))
        }
    }
    return plans
}

suspend fun SwonalDatabase.createProgram(input: TrainingProgram, authorized: () -> Boolean = { true }): TrainingProgram = withTx { c ->
    requireProgramWrite(authorized)
    val id = UUID.randomUUID().toString()
    val now = System.currentTimeMillis()
    val plan = input.copy(id=id,createdAtMs=now,run=ProgramRun(id,now,weekdays=input.weekdays),
        completed = 0, cadence = emptyList(), history = emptyList(), name = input.name.trim(), description = input.description.trim())
    plan.validate()
    require(listUsersUnlocked(c).any { it.id == plan.userId })
    val ids = listTemplatesUnlocked(c, plan.userId).map { it.id }.toSet()
    require(plan.weeks.flatten().all { it in ids }) { "Choose saved workouts belonging to this lifter." }
    insertProgram(c, plan, true)
    val created = listProgramsUnlocked(c, input.userId).single { it.id == id }
    requireProgramWrite(authorized)
    created
}

suspend fun SwonalDatabase.listPrograms(userId: String): List<TrainingProgram> = withDb { c ->
    listProgramsUnlocked(c, userId)
}

/** Resolve the action shown by a program card against current progress and template ownership. */
internal suspend fun SwonalDatabase.currentProgramTemplate(
    userId: String, programId: String, expectedTemplateId: String
): com.swonal.kiosk.model.WorkoutTemplate? = withDb { c ->
    if (!liveUserExistsUnlocked(c, userId)) return@withDb null
    val plan = listProgramsUnlocked(c, userId).find { it.id == programId } ?: return@withDb null
    if (plan.nextActiveTemplateId() != expectedTemplateId) return@withDb null
    liveTemplateUnlocked(c, expectedTemplateId)?.takeIf { it.userId == userId }
}

internal fun listProgramsUnlocked(c: SQLiteConnection, userId: String): List<TrainingProgram> {
    require(userId.isNotBlank())
    val plans = readPrograms(c, userId).map { p ->
        var index = 0
        p.copy(run=p.state,weeks=p.weeks.map { week -> week.map { p.state.overrides[index++] ?: it } })
    }
    if (plans.isEmpty()) return emptyList()
    val runs = resolveRunWindows(plans)
    val days = plans.map { it.weeks.flatten() }
    val history = plans.map { mutableListOf<ProgramCompletion>() }
    fun consumeSkips(i: Int) {
        while (history[i].size < days[i].size) {
            val skipped = plans[i].state.skips[history[i].size] ?: break
            history[i].add(ProgramCompletion(skipped,emptyList(),skipped=true))
        }
    }
    plans.indices.forEach(::consumeSkips)
    c.prepare("""
        SELECT ws.template_id, ws.started_at, ws.completed_at, ws.id, e.name, CASE WHEN e.accessory='BODYWEIGHT' THEN 0 ELSE sl.volume_lb END,
            CASE WHEN e.accessory='BODYWEIGHT' THEN 0 ELSE sl.weight_lb END, ws.user_id,
            EXISTS(SELECT 1 FROM pr_events pe WHERE pe.set_log_id=sl.id AND pe.kind='pr'), ws.program_clocks
        FROM workout_sessions ws
        JOIN set_logs sl ON sl.session_id = ws.id AND sl.deleted_at_ms IS NULL

        JOIN exercises e ON e.id = sl.exercise_id
        WHERE COALESCE(sl.user_id,ws.user_id) = ? AND ws.completed_at IS NOT NULL AND ws.deleted_at_ms IS NULL
          AND ws.template_id IS NOT NULL AND (ws.started_at >= ? OR ws.program_clocks IS NOT NULL)
        ORDER BY ws.completed_at, ws.id, sl.timestamp, sl.id
    """.trimIndent()).useStmt { s ->
        s.bindText(1, userId)
        val earliest = runs.minOf { run -> minOf(run.since, run.windows.minOfOrNull { it[0] } ?: run.since,
            run.prior.minOfOrNull { it[0] } ?: run.since) }
        s.bindText(2, IsoTime.formatUtc(minOf(earliest, plans.minOf { it.createdAtMs })))
        var session = ""
        var matching = emptyList<Int>()
        val names = linkedSetOf<String>()
        var timestamp = 0L
        var records = 0
        var volume = 0.0
        var seconds = 0L
        val loads = mutableMapOf<String,Double>()
        fun finish() {
            for (i in matching) {
                history[i].add(ProgramCompletion(timestamp,names.toList(),false,volume,seconds,loads.toMap(),records))
                consumeSkips(i)
            }
            records = 0
            volume = 0.0
            loads.clear()
            names.clear()
        }
        while (s.step()) {
            if (s.getText(3) != session) {
                finish()
                session = s.getText(3)
                timestamp = IsoTime.parseUtcMs(s.getText(2))
                val started = IsoTime.parseUtcMs(s.getText(1))
                seconds = maxOf(0L,(timestamp-started)/1000)
                val index = sessionProgramIndex(plans, runs, started, if (s.isNull(9)) null else s.getText(9))
                matching = plans.indices.filter { i ->
                    val slot = history[i].size
                    val owner = s.getText(7)
                    val run = runs[i]
                    // Work In recognizes the owner's original and replacement library slot IDs.
                    index == i && if (owner == userId) days[i].getOrNull(slot) == s.getText(0)
                        else slot < days[i].size && run.libraryId != null && slot !in run.overrides &&
                            s.getText(0) in librarySlotIds(c, libraryPlanId(owner,run.libraryId), slot + 1)
                }
            }
            names.add(s.getText(4))
            records += s.getInt(8)
            volume += s.getDouble(5)
            loads[s.getText(4)] = maxOf(loads[s.getText(4)] ?: 0.0,s.getDouble(6))
        }
        finish()
    }
    return plans.mapIndexed { i, plan ->
        plan.copy(completed = history[i].size, history = history[i], run = runs[i])
    }
}
