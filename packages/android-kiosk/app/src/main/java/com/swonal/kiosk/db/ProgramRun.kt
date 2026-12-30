package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.*
import com.swonal.kiosk.util.IsoTime
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class ProgramActivationDependency(val id: String, val revision: Long)

@Serializable
data class ProgramRun(
    val root: String, val revision: Long, val since: Long = revision,
    val status: String = "active", val windows: List<List<Long>> = emptyList(),
    val weekdays: List<Int> = emptyList(), val moves: Map<Int, Long> = emptyMap(),
    val skips: Map<Int, Long> = emptyMap(), val overrides: Map<Int, String> = emptyMap(),
    val extras: Map<Int, Long> = emptyMap(), val extraTemplates: Map<Int, String> = emptyMap(),
    val libraryId: String? = null,
    val favorite: Boolean = false, val remind: Boolean = false,
    val prior: List<List<Long>> = emptyList(),
    val priorExclusions: List<List<Long>> = emptyList(),
    val activationDependency: ProgramActivationDependency? = null
) {
    fun activeAt(ms: Long) = (status == "active" && ms >= since) || windows.any { ms >= it[0] && ms < it[1] }
    fun nextRevision(now: Long): Long {
        require(revision in 1L until 8639999999999999L)
        return maxOf(now, since, revision + 1).also { require(it < 8640000000000000L) }
    }
    fun nextExtraIndex() = (0..363).firstOrNull { it !in extras && it !in extraTemplates }
        ?: throw IllegalArgumentException("Program is full")
    fun closedWindows(at: Long, starts: Set<Long>): List<List<Long>> {
        val kept = windows.filter { it[0] < at }.map { listOf(it[0], minOf(it[1], at)) }.toMutableList()
        if (status == "active" && since < at) kept.add(listOf(since, at))
        for (start in starts) if (start >= at && activeAt(start)) kept.add(listOf(start, start + 1))
        return kept
    }
    fun validate() {
        require(status in listOf("active","paused","left") && revision in 1L until 8640000000000000L && since in 1L..revision)
        require(windows.all { it.size == 2 && it.first() <= it.last() })
        require((prior + priorExclusions).all { it.size == 3 && it[0] > 0 && it[0] < it[1] && it[1] <= 8640000000000000L && it[2] in 1..revision })
        require(activationDependency == null || (UUID.fromString(activationDependency.id).toString() == activationDependency.id && activationDependency.revision in 1..revision))
        require(weekdays.size <= 7 && weekdays.all { it in 0..6 })
        require((moves.keys + skips.keys + overrides.keys + extras.keys).all { it in 0..363 })
        require(extras.keys == extraTemplates.keys && (moves.values + extras.values).all { it in 0L..365000L })
    }
}

@Serializable
data class ProgramChange(
    val userId: String, val programId: String, val action: String,
    val revision: Long? = null, val index: Int? = null, val day: Long? = null,
    val weekdays: List<Int> = emptyList(), val templateId: String? = null,
    val exerciseId: String? = null, val replacementId: String? = null, val remaining: Boolean = false
)

internal val TrainingProgram.state get() = run ?: ProgramRun(id, createdAtMs)
// Independent peers can both open a run. Each activation supersedes the previous
// one permanently, even if the newer run has since closed. Keep raw sync data intact.
private data class Activation(val index: Int, val start: Long, val end: Long?)

internal fun resolveRunWindows(plans: List<TrainingProgram>): List<ProgramRun> {
    val events = plans.flatMapIndexed { i, plan ->
        val run = plan.state
        run.windows.filter { it[0] < it[1] }.map { Activation(i, it[0], it[1]) } +
            listOfNotNull(if (run.status == "active") Activation(i, run.since, null) else null)
    }.sortedWith(compareBy<Activation> { it.start }
        .thenBy { plans[it.index].createdAtMs }.thenByDescending { plans[it.index].id })
    val windows = plans.map { mutableListOf<List<Long>>() }
    for ((n, event) in events.withIndex()) {
        val end = minOf(event.end ?: Long.MAX_VALUE, events.getOrNull(n + 1)?.start ?: Long.MAX_VALUE)
        if (end > event.start && end != Long.MAX_VALUE) windows[event.index].add(listOf(event.start, end))
    }
    val active = events.lastOrNull()?.takeIf { it.end == null }?.index
    return plans.mapIndexed { i, plan ->
        val run = plan.state
        val status = if (run.status == "active" && i != active) "paused" else run.status
        run.copy(status = status, windows = windows[i])
    }
}

internal fun saveRun(c: SQLiteConnection, plan: TrainingProgram, run: ProgramRun, dirty: Boolean) {
    run.validate()
    val slots = plan.weeks.sumOf { it.size }
    require((run.moves.keys + run.skips.keys + run.overrides.keys).all { it in 0 until slots })
    requireProgramTemplateOwners(c, plan, run)
    c.prepare("UPDATE training_programs SET run_json=?,run_revision=?,dirty_sync=? WHERE id=? AND user_id=? AND run_revision < ?").useStmt {
        it.bindText(1, SwonalJson.encodeToString(run))
        it.bindLong(2,run.revision)
        it.bindInt(3,if (dirty) 1 else 0)
        it.bindText(4,plan.id)
        it.bindText(5,plan.userId)
        it.bindLong(6,run.revision)
        it.step()
    }
}

// Capture before the first set, when Work In participants are not yet known.
internal fun programClock(c: SQLiteConnection): String {
    val clocks = mutableMapOf<String, Long>()
    for (plans in readPrograms(c).groupBy { it.userId }.values) {
        resolveRunWindows(plans).forEachIndexed { i, run ->
            if (run.status == "active") clocks[plans[i].id] = run.revision
        }
    }
    return SwonalJson.encodeToString(clocks)
}

private fun sessionStarts(c: SQLiteConnection, userId: String, at: Long): Set<Long> {
    val starts = mutableSetOf<Long>()
    c.prepare("""
        SELECT ws.started_at FROM workout_sessions ws
        WHERE ws.started_at >= ? AND ws.template_id IS NOT NULL AND ws.deleted_at_ms IS NULL
          AND (ws.user_id = ? OR EXISTS (
            SELECT 1 FROM set_logs sl WHERE sl.session_id = ws.id AND sl.deleted_at_ms IS NULL AND sl.user_id = ?
          ))
    """.trimIndent()).useStmt { stmt ->
        stmt.bindText(1, IsoTime.formatUtc(at))
        stmt.bindText(2, userId)
        stmt.bindText(3, userId)
        while (stmt.step()) starts.add(IsoTime.parseUtcMs(stmt.getText(0)))
    }
    return starts
}

// Keep sync order independent of eligibility. Pin recorded starts from a fast
// clock and open the local run in the gaps using ordinary half-open windows.
internal fun transitionProgram(c: SQLiteConnection, original: TrainingProgram, at: Long, status: String): ProgramRun {
    val plans = readPrograms(c, original.userId)
    val effective = resolveRunWindows(plans)
    val settle = status == "active" || plans.indices.any { plans[it].id == original.id && effective[it].status == "active" }
    // A legacy resume takes effect at the selected run's next revision.
    // Sessions with a snapshot use their recorded owner immediately.
    val resume = status == "active" && plans.any { it.id == original.id }
    val boundary = if (resume) original.state.nextRevision(at) else at
    val starts = sessionStarts(c, original.userId, boundary)
    var target = original.state
    var revision = maxOf(at, target.revision)
    for (plan in plans) {
        if (status == "active" || plan.id == original.id || (settle && plan.state.status == "active"))
            revision = plan.state.nextRevision(revision)
    }
    // An already recorded standalone session must remain outside the next run.
    val reserved = starts.map { listOf(it, it + 1) }.toMutableList()
    for ((i, plan) in plans.withIndex()) {
        val run = plan.state
        val overlaps = status == "active" && run.windows.any { it[0] < boundary && boundary < it[1] }
        if ((run.status == "active" && (settle || plan.id == original.id)) || overlaps) {
            val current = effective[i]
            val prior = run.prior.toMutableList()
            for ((start, end) in current.windows) {
                if (end > boundary) prior.add(listOf(maxOf(start, boundary), end, revision))
            }
            // A higher outgoing revision must not extend ownership past the resumed start.
            val until = run.revision + 1
            if (!resume && current.status == "active" && until > maxOf(run.since, at))
                prior.add(listOf(maxOf(run.since, at), until, revision))
            // Legacy readers ignore prior. Keep the pause interval in ordinary
            // windows until a subsequent activation clips it at its own boundary.
            val stop = if (status != "active" && current.status == "active" && current.since <= at)
                run.nextRevision(at) else boundary
            val closed = run.copy(prior = prior, status = if (run.status == "active") "paused" else run.status,
                revision = revision, windows = current.closedWindows(stop, starts),
                activationDependency = if (status == "active" && plan.id != original.id) ProgramActivationDependency(original.id, revision) else null)
            if (plan.id == original.id) target = closed else saveRun(c, plan, closed, true)
            reserved.addAll(closed.windows)
        } else reserved.addAll(run.windows)
    }
    if (status != "active") return target.copy(status = status, revision = revision, activationDependency = null)
    var since = boundary
    val windows = target.windows.toMutableList()
    for ((start, end) in reserved.sortedBy { it[0] }) {
        if (start < boundary || end <= start) continue
        if (since < start) windows.add(listOf(since, start))
        since = maxOf(since, end)
    }
    return target.copy(status = status, windows = windows, since = since, revision = maxOf(revision, since), activationDependency = null)
}

internal fun Exercise.compatibleWith(other: Exercise) = id != other.id && accessory == other.accessory &&
    muscleGroup == other.muscleGroup && sides == other.sides && unilateral == other.unilateral &&
    tracking == other.tracking && place == other.place

suspend fun SwonalDatabase.changeProgram(q: ProgramChange, authorized: () -> Boolean = { true }): TrainingProgram = withTx { c ->
    requireProgramWrite(authorized)
    require(liveUserExistsUnlocked(c, q.userId)) { "Profile unavailable" }
    val plan = listProgramsUnlocked(c, q.userId).first { it.id == q.programId }
    val original = readPrograms(c,q.userId).first { it.id == plan.id }
    var run = original.state
    require(q.revision == null || q.revision == run.revision) { "Refresh this program." }
    val wall = System.currentTimeMillis()
    val now = run.nextRevision(wall)
    val days = plan.weeks.flatten()
    val at = q.index ?: plan.completed
    if (q.action == "repeat") {
        val id = UUID.randomUUID().toString()
        insertProgram(c,original.copy(id=id,createdAtMs=wall,run=ProgramRun(run.root,now,
            libraryId=run.libraryId,weekdays=run.weekdays,favorite=run.favorite,remind=run.remind)),true)
        val repeated = listProgramsUnlocked(c, q.userId).first { it.id == id }
        requireProgramWrite(authorized)
        return@withTx repeated
    }
    when(q.action) {
        "resume" -> {
            require(plan.completed < days.size && run.status != "left")
            run = transitionProgram(c, original, wall, "active")
        }
        "pause","leave" -> {
            require(run.status != "left")
            run = transitionProgram(c, original, wall, if (q.action == "pause") "paused" else "left")
        }
        "favorite" -> run = run.copy(favorite=!run.favorite)
        "remind" -> run = run.copy(remind=!run.remind)
        else -> {
            require(plan.state.status == "active" && at in plan.completed until days.size)
            when(q.action) {
                "schedule" -> run = run.copy(weekdays=q.weekdays.distinct().sorted(),moves=emptyMap())
                "move" -> run = run.copy(moves=run.moves + (at to requireNotNull(q.day)))
                "skip" -> {
                    require(at == plan.completed)
                    run = run.copy(skips=run.skips + (at to now))
                }
                "extra" -> {
                    val tpl = listTemplatesUnlocked(c,q.userId).first { it.id == q.templateId }
                    val n = run.nextExtraIndex()
                    val copyId = UUID.randomUUID().toString()
                    insertTemplateUnlocked(c,copyId,q.userId,tpl.name,tpl.description,tpl.blocksJson,
                        "[]",now,IsoTime.formatUtc(now),archived=true)
                    run = run.copy(extras=run.extras + (n to requireNotNull(q.day)),
                        extraTemplates=run.extraTemplates + (n to copyId))
                }
                "replace" -> run = run.copy(overrides = replaceProgramSlots(c, q, plan, run, at, now))
                else -> throw IllegalArgumentException("Unknown program action")
            }
        }
    }
    saveRun(c,original,run.copy(revision=maxOf(now, run.revision)),true)
    val updated = listProgramsUnlocked(c, q.userId).first { it.id == plan.id }
    requireProgramWrite(authorized)
    updated
}

private fun SwonalDatabase.replaceProgramSlots(
    c: SQLiteConnection, q: ProgramChange, plan: TrainingProgram, run: ProgramRun, at: Int, now: Long
): Map<Int, String> {
    val days = plan.weeks.flatten()
    val from = requireNotNull(liveExerciseUnlocked(c, requireNotNull(q.exerciseId)))
    val to = requireNotNull(liveExerciseUnlocked(c, requireNotNull(q.replacementId)))
    require(from.compatibleWith(to))
    val templates = listTemplatesUnlocked(c,q.userId).associateBy { it.id }
    val copies = mutableMapOf<String,String>()
    val slots = run.overrides.toMutableMap()
    for (i in at until (if (q.remaining) days.size else at+1)) {
        val tpl = requireNotNull(templates[days[i]])
        if (tpl.blocks.none { b -> b.items.any { it.exerciseId == from.id } }) continue
        slots[i] = copies.getOrPut(tpl.id) {
            val id = UUID.randomUUID().toString()
            val cable = to.accessory != Accessories.BODYWEIGHT
            val blocks = tpl.blocks.map { b -> b.copy(items=b.items.map { item ->
                if (item.exerciseId != from.id) item else item.copy(exerciseId=to.id,
                    autoWeight=cable,targetWeightLb=5.0,accessory=Accessories.normalize(to.accessory),
                    programLoadPct=if (cable) item.programLoadPct ?: 100.0 else null)
            }) }
            requireKnownExercisesUnlocked(c,blocks)
            insertTemplateUnlocked(c,id,q.userId,tpl.name,tpl.description,
                SwonalJson.encodeToString(blocks),"[]",now,IsoTime.formatUtc(now),archived=true)
            id
        }
    }
    require(copies.isNotEmpty())
    return slots
}

// Recovery and completion must agree. An empty snapshot explicitly means
// standalone. SQL NULL (migration) and JSON null (old peer) both lack evidence.
internal fun sessionProgramIndex(
    plans: List<TrainingProgram>, runs: List<ProgramRun>, started: Long, encoded: String?
): Int {
    val clocks = encoded?.let { SwonalJson.decodeFromString<Map<String, Long>?>(it) }
    if (clocks != null) return plans.indexOfFirst { it.id in clocks }
    // A separate pause can leave rollback history overlapping a resumed run.
    // As on the server, use that history only outside resolved activations.
    val active = runs.indexOfFirst { it.activeAt(started) }
    if (active >= 0) return active
    var first = Long.MAX_VALUE
    var owner = -1
    for ((i, run) in runs.withIndex()) {
        for ((start, end, closed) in run.prior) {
            if (started in start until end && closed < first &&
                run.priorExclusions.none { started in it[0] until it[1] && it[2] == closed }) {
                first = closed
                owner = i
            }
        }
    }
    return owner
}

// Only offer a resume for an unfinished, non-partner session with an intact prefix
// of this exact template. Never infer progress from wall time or exercise name.
internal suspend fun SwonalDatabase.interruptedSession(plan: TrainingProgram): String? {
    val templateId=plan.weeks.flatten().getOrNull(plan.completed) ?: return null
    return withDb { c ->
        val plans = listProgramsUnlocked(c, plan.userId)
        val runs = plans.map { it.state }
        val index = plans.indexOfFirst { it.id == plan.id }
        if (index < 0 || runs[index].status != "active" || plans[index].completed != plan.completed ||
            plans[index].nextActiveTemplateId() != templateId) return@withDb null
        // A fast peer can finish a previous run after the local restart in
        // wall time. Only a completion in this run can supersede its prefix.
        val lastCompletion = c.prepare("""
            SELECT started_at, program_clocks, completed_at FROM workout_sessions
            WHERE user_id=? AND template_id=? AND completed_at IS NOT NULL AND deleted_at_ms IS NULL
            ORDER BY completed_at DESC
        """.trimIndent()).useStmt {
            it.bindText(1, plan.userId)
            it.bindText(2, templateId)
            while (it.step()) {
                val started = IsoTime.parseUtcMs(it.getText(0))
                val clocks = if (it.isNull(1)) null else it.getText(1)
                if (sessionProgramIndex(plans, runs, started, clocks) == index)
                    return@useStmt IsoTime.parseUtcMs(it.getText(2))
            }
            0L
        }
        c.prepare("""
            SELECT w.id,w.started_at,w.program_clocks FROM workout_sessions w
            WHERE w.user_id=? AND w.template_id=? AND w.completed_at IS NULL
              AND w.deleted_at_ms IS NULL AND w.prepared=0
              AND EXISTS (SELECT 1 FROM set_logs l WHERE l.session_id=w.id AND l.deleted_at_ms IS NULL)
              AND NOT EXISTS (SELECT 1 FROM set_logs l WHERE l.session_id=w.id AND l.user_id<>w.user_id)
            ORDER BY w.started_at DESC, w.id
        """.trimIndent()).useStmt {
            it.bindText(1,plan.userId)
            it.bindText(2,templateId)
            while (it.step()) {
                val started = IsoTime.parseUtcMs(it.getText(1))
                if (started <= lastCompletion) break
                val clocks = if (it.isNull(2)) null else it.getText(2)
                if (sessionProgramIndex(plans, runs, started, clocks) == index) return@useStmt it.getText(0)
            }
            null
        }
    }
}
