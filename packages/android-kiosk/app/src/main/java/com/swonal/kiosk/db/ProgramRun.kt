package com.swonal.kiosk.db

import androidx.sqlite.SQLiteConnection
import com.swonal.kiosk.model.*
import com.swonal.kiosk.util.IsoTime
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
data class ProgramRun(
    val root: String, val revision: Long, val since: Long = revision,
    val status: String = "active", val windows: List<List<Long>> = emptyList(),
    val weekdays: List<Int> = emptyList(), val moves: Map<Int, Long> = emptyMap(),
    val skips: Map<Int, Long> = emptyMap(), val overrides: Map<Int, String> = emptyMap(),
    val extras: Map<Int, Long> = emptyMap(), val extraTemplates: Map<Int, String> = emptyMap(),
    val libraryId: String? = null,
    val favorite: Boolean = false, val remind: Boolean = false
) {
    fun activeAt(ms: Long) = (status == "active" && ms >= since) || windows.any { ms >= it[0] && ms < it[1] }
    fun close(now: Long, state: String) = copy(revision = now, status = state,
        windows = if (status == "active") windows + listOf(listOf(since, now)) else windows)
    fun validate() {
        require(status in listOf("active","paused","left") && revision > 0 && since > 0)
        require(windows.all { it.size == 2 && it.first() <= it.last() })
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
        run.windows.map { Activation(i, it[0], it[1]) } +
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

internal fun pauseOthers(c: SQLiteConnection, userId: String, now: Long, except: String? = null) {
    for (plan in readPrograms(c,userId)) {
        val run = plan.state
        if (plan.id != except && run.status == "active")
            saveRun(c,plan,run.close(maxOf(now,run.revision+1),"paused"),true)
    }
}

internal fun Exercise.compatibleWith(other: Exercise) = id != other.id && accessory == other.accessory &&
    muscleGroup == other.muscleGroup && sides == other.sides && unilateral == other.unilateral &&
    tracking == other.tracking && place == other.place

suspend fun SwonalDatabase.changeProgram(q: ProgramChange): TrainingProgram {
    val plan = listPrograms(q.userId).first { it.id == q.programId }
    val exercises = if (q.action == "replace") listExercises().associateBy { it.id } else emptyMap()
    val id = withTx { c ->
        val original = readPrograms(c,q.userId).first { it.id == plan.id }
        var run = original.state
        require(run.revision == plan.state.revision && (q.revision == null || q.revision == run.revision)) { "Refresh this program." }
        val now = maxOf(System.currentTimeMillis(),run.revision+1)
        val days = plan.weeks.flatten()
        val at = q.index ?: plan.completed
        if (q.action == "repeat") {
            val id = UUID.randomUUID().toString()
            insertProgram(c,original.copy(id=id,createdAtMs=now,run=ProgramRun(run.root,now,
                libraryId=run.libraryId,weekdays=run.weekdays,favorite=run.favorite,remind=run.remind)),true)
            return@withTx id
        }
        when(q.action) {
            "resume" -> {
                require(plan.completed < days.size && run.status != "left")
                pauseOthers(c,q.userId,now,plan.id)
                if (plan.state.status != "active") {
                    // Preserve the original activation before opening another window.
                    if (run.status == "active") run = run.close(now, "paused")
                    run = run.copy(status = "active", since = now)
                }
            }
            "pause","leave" -> {
                require(run.status != "left")
                run = run.close(now,if (q.action=="pause") "paused" else "left")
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
                        val n = run.extras.size
                        val copyId = UUID.randomUUID().toString()
                        insertTemplateUnlocked(c,copyId,q.userId,tpl.name,tpl.description,tpl.blocksJson,
                            "[]",now,IsoTime.formatUtc(now),archived=true)
                        run = run.copy(extras=run.extras + (n to requireNotNull(q.day)),
                            extraTemplates=run.extraTemplates + (n to copyId))
                    }
                    "replace" -> {
                        val from = requireNotNull(exercises[q.exerciseId])
                        val to = requireNotNull(exercises[q.replacementId])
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
                        run = run.copy(overrides=slots)
                    }
                    else -> throw IllegalArgumentException("Unknown program action")
                }
            }
        }
        saveRun(c,original,run.copy(revision=now),true)
        plan.id
    }
    return listPrograms(q.userId).first { it.id == id }
}

// Only offer a resume for an unfinished, non-partner session with an intact prefix
// of this exact template. Never infer progress from wall time or exercise name.
internal suspend fun SwonalDatabase.interruptedSession(plan: TrainingProgram): String? {
    val templateId=plan.weeks.flatten().getOrNull(plan.completed) ?: return null
    return withDb { c ->
        c.prepare("""
            SELECT w.id,w.started_at FROM workout_sessions w
            WHERE w.user_id=? AND w.template_id=? AND w.completed_at IS NULL
              AND w.deleted_at_ms IS NULL AND w.prepared=0
              AND EXISTS (SELECT 1 FROM set_logs l WHERE l.session_id=w.id AND l.deleted_at_ms IS NULL)
              AND NOT EXISTS (SELECT 1 FROM set_logs l WHERE l.session_id=w.id AND l.user_id<>w.user_id)
              AND NOT EXISTS (SELECT 1 FROM workout_sessions later WHERE later.user_id=w.user_id
                AND later.template_id=w.template_id AND later.completed_at>=w.started_at AND later.deleted_at_ms IS NULL)
            ORDER BY w.started_at DESC LIMIT 1
        """.trimIndent()).useStmt {
            it.bindText(1,plan.userId)
            it.bindText(2,templateId)
            if(it.step() && plan.state.activeAt(IsoTime.parseUtcMs(it.getText(1)))) it.getText(0) else null
        }
    }
}
