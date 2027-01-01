package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.history.historyWeeklyStreak
import com.swonal.kiosk.db.history.historyWorkouts
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.WorkoutTemplate
import java.io.File
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ProgramDeletionTest {
    @TempDir
    lateinit var dir: File

    private fun withDb(name: String = ":memory:", block: suspend (SwonalDatabase) -> Unit) = runBlocking {
        val db = SwonalDatabase(if (name == ":memory:") name else File(dir, name).absolutePath)
        try { block(db) } finally { db.close() }
    }

    private suspend fun SwonalDatabase.routine(userId: String, name: String = "Upper"): WorkoutTemplate =
        createTemplate(userId, name, null, emptyList())

    private suspend fun SwonalDatabase.program(userId: String, name: String, vararg routines: WorkoutTemplate) =
        createProgram(TrainingProgram(userId, name, listOf(routines.map { it.id })))

    private suspend fun SwonalDatabase.delete(plan: TrainingProgram) =
        deleteProgram(ProgramChange(plan.userId, plan.id, "delete"))

    private suspend fun SwonalDatabase.lift(userId: String, templateId: String, exerciseId: String): String {
        val session = createSession(userId, templateId)
        insertSetAndEvaluatePr(session.id, userId, exerciseId, 1, "standard", 0, 20.0, 8, 160.0, null, 25.0)
        markSessionCompleted(session.id)
        return session.id
    }

    private suspend fun SwonalDatabase.deletions() = exportRestoreBundle().programDeletions

    /** What a peer that never heard of the deletion sends, with a newer revision than ours. */
    private fun TrainingProgram.editedElsewhere() =
        copy(run = state.copy(revision = state.revision + 1_000_000, favorite = true))

    @Test
    fun `deleting the active program keeps history and routines and leaves no program showing`() = withDb { db ->
        val user = db.createUser("Lifter")
        val press = db.createExercise("Press", "Chest")
        val upper = db.routine(user.id)
        val plan = db.program(user.id, "Build", upper, upper)
        val sessionId = db.lift(user.id, upper.id, press.id)
        assertEquals(1, db.listPrograms(user.id).single().completed)
        val now = System.currentTimeMillis()
        suspend fun history() = db.historyWorkouts(user.id, 0, now + 60_000)
        val before = history()
        val streak = db.historyWeeklyStreak(user.id, now, TimeZone.getTimeZone("UTC"))

        assertTrue(db.delete(plan))

        assertTrue(db.listPrograms(user.id).isEmpty())
        assertEquals(null, db.currentProgramTemplate(user.id, plan.id, upper.id))
        assertEquals(listOf(sessionId), history().map { it.sessionId })
        assertEquals(before, history())
        assertEquals(upper.id, db.getSessionWithLogs(sessionId)?.templateId)
        assertEquals(streak, db.historyWeeklyStreak(user.id, now, TimeZone.getTimeZone("UTC")))
        assertEquals(listOf(upper.id), db.listTemplates(user.id).map { it.id })
        assertTrue(db.delete(plan), "repeating a delete is fine")
        assertEquals(1, db.deletions().size)
    }

    @Test
    fun `delete follows the checks of the other program writes`() = withDb { db ->
        val user = db.createUser("Lifter")
        val other = db.createUser("Other")
        val plan = db.program(user.id, "Build", db.routine(user.id))
        val change = ProgramChange(user.id, plan.id, "delete")
        assertTrue(runCatching { db.deleteProgram(change) { false } }.exceptionOrNull() is ProgramWriteDenied)
        var checks = 0
        val lockedMidWrite = runCatching { db.deleteProgram(change) { checks++ == 0 } }
        assertTrue(lockedMidWrite.exceptionOrNull() is ProgramWriteDenied)
        assertTrue(runCatching { db.deleteProgram(change.copy(revision = 1)) }.isFailure)
        assertFalse(db.deleteProgram(change.copy(userId = other.id)))
        assertFalse(db.deleteProgram(change.copy(programId = UUID.randomUUID().toString())))
        assertEquals(listOf(plan), db.listPrograms(user.id))
        assertTrue(db.deletions().isEmpty())
        assertTrue(db.deleteProgram(change.copy(revision = plan.state.revision)))
        assertFalse(db.deleteProgram(change.copy(userId = other.id)), "another lifter's deletion isn't theirs")
    }

    @Test
    fun `an older peer cannot bring a deleted program back`() = withDb { db ->
        val user = db.createUser("Lifter")
        val plan = db.program(user.id, "Build", db.routine(user.id))
        db.delete(plan)
        val push = db.collectSyncPushRequest()
        assertTrue(push.programs.isEmpty())
        assertEquals(plan.id, push.programDeletions.single().id)
        db.markPushedClean(push)
        assertTrue(db.collectSyncPushRequest().programDeletions.isEmpty())

        // The template can be missing from an older peer's copy; that must not fail the pull either.
        val stale = plan.editedElsewhere().copy(weeks = listOf(listOf("gone")))
        for (copy in listOf(plan, plan.editedElsewhere(), stale)) {
            db.applyPulledSync(SyncPullResponse(programs = listOf(copy)))
            assertTrue(db.listPrograms(user.id).isEmpty())
        }
        assertEquals(plan.id, db.collectSyncPushRequest().programDeletions.single().id, "that peer is told again")
    }

    @Test
    fun `a deletion from a peer beats a local edit and travels to a third device`() = withDb { db ->
        val user = db.createUser("Lifter")
        val plan = db.program(user.id, "Build", db.routine(user.id))
        val start = db.exportRestoreBundle()
        db.changeProgram(ProgramChange(user.id, plan.id, "favorite"))
        val deletion = ProgramDeletion(plan.id, user.id, plan.createdAtMs + 1)
        db.applyPulledSync(SyncPullResponse(programDeletions = listOf(deletion), programs = listOf(plan)))
        assertTrue(db.listPrograms(user.id).isEmpty())
        assertTrue(db.collectSyncPushRequest().programs.isEmpty())
        db.markPushedClean(db.collectSyncPushRequest())
        assertTrue(db.collectSyncPushRequest().programDeletions.isEmpty())
        db.markAllLocalDataDirtyForInitialPush()
        assertEquals(listOf(deletion), db.collectSyncPushRequest().programDeletions)

        withDb { third ->
            third.applyPulledSync(SyncPullResponse(programDeletions = listOf(deletion)))
            third.applyPulledSync(SyncPullResponse(users = start.users, templates = start.templates, programs = start.programs))
            assertTrue(third.listPrograms(user.id).isEmpty(), "the deletion can arrive first")
        }
    }

    @Test
    fun `a deletion with the wrong lifter or malformed fields is ignored`() = withDb { db ->
        val user = db.createUser("Lifter")
        val other = db.createUser("Other")
        val plan = db.program(user.id, "Build", db.routine(user.id))
        db.applyPulledSync(SyncPullResponse(programDeletions = listOf(
            ProgramDeletion(plan.id, other.id, 5), ProgramDeletion("nope", user.id, 5), ProgramDeletion(plan.id, user.id, 0))))
        assertEquals(listOf(plan), db.listPrograms(user.id))
        assertTrue(db.deletions().isEmpty())
        val bundle = db.exportRestoreBundle()
        withDb { fresh ->
            // The program isn't here yet to check the lifter against.
            fresh.applyPulledSync(SyncPullResponse(users = bundle.users, templates = bundle.templates,
                programs = bundle.programs, programDeletions = listOf(ProgramDeletion(plan.id, other.id, 5))))
            assertEquals(listOf(plan), fresh.listPrograms(user.id))
            assertTrue(fresh.delete(plan))
            assertTrue(fresh.listPrograms(user.id).isEmpty())
            assertEquals(listOf(user.id), fresh.collectSyncPushRequest().programDeletions.map { it.userId })
        }
    }

    @Test
    fun `backups carry deletions and an older backup does not undo one`() = withDb { db ->
        val user = db.createUser("Lifter")
        val plan = db.program(user.id, "Build", db.routine(user.id))
        val older = db.exportRestoreBundle()
        db.delete(plan)
        val json = SwonalJson.encodeToString(RestoreBundleDto.serializer(), db.exportRestoreBundle())
        val newer = SwonalJson.decodeFromString(RestoreBundleDto.serializer(), json)
        fun RestoreBundleDto.pull() = SyncPullResponse(users = users, templates = templates, programs = programs,
            programDeletions = programDeletions)
        db.applyPulledSync(older.pull())
        assertTrue(db.listPrograms(user.id).isEmpty())
        // Already confirmed by a server, which may have lost it since: a restore tells it again, a pull doesn't.
        db.markPushedClean(db.collectSyncPushRequest())
        db.applyPulledSync(newer.pull())
        assertTrue(db.collectSyncPushRequest().programDeletions.isEmpty())
        db.applyPulledSync(newer.pull(), fromBackup = true)
        assertEquals(newer.programDeletions, db.collectSyncPushRequest().programDeletions)
        withDb { replica ->
            replica.applyPulledSync(newer.pull())
            replica.applyPulledSync(older.pull())
            assertTrue(replica.listPrograms(user.id).isEmpty())
        }
        // Written before deletions existed: no field at all.
        val legacy = SwonalJson.encodeToString(RestoreBundleDto.serializer(), older).replace("\"programDeletions\":[],", "")
        assertFalse(legacy.contains("programDeletions"))
        withDb { fresh ->
            fresh.applyPulledSync(SwonalJson.decodeFromString(RestoreBundleDto.serializer(), legacy).pull())
            assertEquals(listOf(plan.id), fresh.listPrograms(user.id).map { it.id })
        }
    }

    @Test
    fun `a database from the previous version upgrades without losing programs`() {
        lateinit var plan: TrainingProgram
        withDb("old.db") { db ->
            val user = db.createUser("Lifter")
            plan = db.program(user.id, "Build", db.routine(user.id))
            // The previous schema is this one without the new table.
            db.withTx { it.execSQL("DROP TABLE program_deletions") }
        }
        withDb("old.db") { db ->
            assertEquals(listOf(plan), db.listPrograms(plan.userId))
            assertTrue(db.delete(plan))
        }
        withDb("old.db") { db ->
            assertTrue(db.listPrograms(plan.userId).isEmpty())
            assertEquals(plan.id, db.deletions().single().id)
        }
    }

    @Test
    fun `deleting a run does not restart one it had replaced`() = withDb { db ->
        val user = db.createUser("Lifter")
        val press = db.createExercise("Press", "Chest")
        val upper = db.routine(user.id)
        val newer = db.program(user.id, "Newer", upper)
        // Started earlier on another device, never told that the newer one began.
        val id = UUID.randomUUID().toString()
        val start = newer.createdAtMs - 1000
        val earlier = newer.copy(id = id, name = "Earlier", createdAtMs = start, run = ProgramRun(id, start))
        db.applyPulledSync(SyncPullResponse(programs = listOf(earlier)))
        db.lift(user.id, upper.id, press.id)
        val shown = db.listPrograms(user.id).single { it.id == id }
        assertEquals("paused" to 0, shown.state.status to shown.completed)

        db.delete(newer)

        val left = db.listPrograms(user.id).single()
        assertEquals("paused" to 0, left.state.status to left.completed)
        assertEquals(null, left.nextActiveTemplateId())
        assertEquals("active", db.changeProgram(ProgramChange(user.id, id, "resume")).state.status)
    }

    @Test
    fun `deleting one of two runs started in the same instant does not restart an earlier one`() = withDb { db ->
        val user = db.createUser("Lifter")
        val deleted = db.program(user.id, "Deleted", db.routine(user.id))
        val at = deleted.createdAtMs
        // Three devices each started one offline. The lowest id wins the tie.
        fun started(id: String, name: String, start: Long) =
            deleted.copy(id = id, name = name, createdAtMs = start, run = ProgramRun(id, start))
        val earlier = started(UUID.randomUUID().toString(), "Earlier", at - 1000)
        val tied = started("ffffffff-ffff-4fff-bfff-ffffffffffff", "Tied", at)
        db.applyPulledSync(SyncPullResponse(programs = listOf(earlier, tied)))
        suspend fun shown() = db.listPrograms(user.id).filter { it.id != deleted.id }
            .associate { it.name to (it.state.status to it.state.windows) }
        val before = shown()
        assertEquals(mapOf("Earlier" to "paused", "Tied" to "paused"), before.mapValues { it.value.first })

        db.delete(deleted)

        assertEquals(before, shown())
    }

    @Test
    fun `deleting a replacement releases only the switch that depends on it`() = withDb { db ->
        val user = db.createUser("Switch")
        val routine = db.routine(user.id)
        val first = db.program(user.id, "First", routine)
        val second = db.program(user.id, "Second", routine)
        val third = db.program(user.id, "Third", routine)
        val before = db.collectSyncPushRequest()
        val original = before.programs.single { it.id == first.id }
        assertEquals(second.id, original.state.activationDependency?.id)
        db.markPushedClean(before)
        db.delete(third)
        val released = db.collectSyncPushRequest().programs.single()
        assertEquals(second.id, released.id)
        assertEquals("paused", released.state.status)
        assertEquals(null, released.state.activationDependency)
        assertEquals(original.state, db.listPrograms(user.id).single { it.id == first.id }.state)
    }

    @Test
    fun `deleted activation excludes legacy ownership from surviving prior history on later replay`() = withDb { db ->
        val user = db.createUser("Legacy owner")
        val routine = db.routine(user.id)
        val a = UUID.randomUUID().toString()
        val b = UUID.randomUUID().toString()
        val active = TrainingProgram(user.id, "Deleted", listOf(listOf(routine.id)), id = a, createdAtMs = 100,
            run = ProgramRun(a, 220, since = 220))
        val survivor = TrainingProgram(user.id, "Survivor", listOf(listOf(routine.id)), id = b, createdAtMs = 100,
            run = ProgramRun(b, 301, since = 100, status = "paused", windows = listOf(listOf(100, 200)),
                prior = listOf(listOf(200, 301, 301))))
        db.applyPulledSync(SyncPullResponse(programs = listOf(active, survivor)))
        db.applyPulledSync(SyncPullResponse(programDeletions = listOf(ProgramDeletion(a, user.id, 400))))
        db.applyPulledSync(SyncPullResponse(programs = listOf(survivor.copy(run = survivor.state.copy(revision = 500)))))
        val remaining = db.listPrograms(user.id)
        assertEquals(listOf(b), remaining.map { it.id })
        val runs = resolveRunWindows(remaining)
        assertEquals(0, sessionProgramIndex(remaining, runs, 210, null))
        assertEquals(-1, sessionProgramIndex(remaining, runs, 250, null))
        assertEquals(-1, sessionProgramIndex(remaining, runs, 260, null))
    }

    @Test
    fun `a run the deletion does not touch keeps its revision`() = withDb { db ->
        val user = db.createUser("Lifter")
        val deleted = db.program(user.id, "Deleted", db.routine(user.id))
        val at = deleted.createdAtMs
        fun elsewhere(name: String, start: Long, end: Long? = null): TrainingProgram {
            val id = UUID.randomUUID().toString()
            val run = ProgramRun(id, start).let {
                if (end == null) it else it.copy(revision = end, status = "paused", windows = listOf(listOf(start, end)))
            }
            return deleted.copy(id = id, name = name, createdAtMs = start, run = run)
        }
        // Stored active, but paused by the run after it, which stays.
        val untouched = elsewhere("Untouched", at - 4000)
        val between = elsewhere("Between", at - 3000, at - 2000)
        val replaced = elsewhere("Replaced", at - 1000)
        db.applyPulledSync(SyncPullResponse(programs = listOf(untouched, between, replaced)))
        db.markPushedClean(db.collectSyncPushRequest())
        suspend fun statuses() = db.listPrograms(user.id).filter { it.id != deleted.id }.associate { it.name to it.state.status }
        val before = statuses()
        assertEquals(setOf("paused"), before.values.toSet())

        db.delete(deleted)

        assertEquals(before, statuses())
        assertEquals(listOf("Replaced"), db.collectSyncPushRequest().programs.map { it.name })
    }

    @Test
    fun `a paused run stays paused after the active one is deleted`() = withDb { db ->
        val user = db.createUser("Lifter")
        val first = db.program(user.id, "First", db.routine(user.id))
        Thread.sleep(5) // started within a millisecond of each other, the first run also keeps a sliver of the second
        val second = db.program(user.id, "Second", db.routine(user.id, "Lower"))
        suspend fun shown() = db.listPrograms(user.id).single { it.id == first.id }
        val before = shown()
        assertEquals("paused", before.state.status)
        assertEquals(second.id, before.state.activationDependency?.id)
        db.delete(second)
        val after = shown()
        assertTrue(after.state.revision > before.state.revision)
        // The part of this run's prior windows that lies in the time the deleted one was active is left out of them.
        // There is one only when both programs started in the same millisecond.
        val excluded = before.state.prior
            .map { (start, end, closed) -> listOf(maxOf(start, second.state.since), end, closed) }
            .filter { it[0] < it[1] }
        assertEquals(before.copy(run = before.state.copy(
            revision = after.state.revision, activationDependency = null, priorExclusions = excluded
        )), after)
        assertEquals(1, db.listPrograms(user.id).size)
    }

    @Test
    fun `a deleted library program can be started again and keeps its routines`() = withDb("local.db") { db ->
        writeLibrary()
        val user = db.createUser("Lifter")
        val press = db.createExercise("Press", "Chest")
        db.withTx { it.execSQL("UPDATE exercises SET catalog_key='press' WHERE name='Press'") }
        val first = db.enrollLibraryProgram(user.id, "p")
        val slots = first.weeks.single()
        db.lift(user.id, slots.first(), press.id)
        db.delete(first)
        assertEquals(slots.toSet(), db.listTemplates(user.id).filter { it.archivedAt != null }.map { it.id }.toSet())

        // One of the kept routines is deleted by the lifter: its slot is prepared afresh.
        db.deleteTemplate(slots.last())
        val again = db.enrollLibraryProgram(user.id, "p")
        assertTrue(again.id != first.id)
        assertEquals("active" to 0, again.state.status to again.completed)
        assertEquals(slots.first(), again.weeks.single().first())
        assertTrue(again.weeks.single().last() !in slots)
        assertEquals(2, db.listTemplates(user.id).size)
        assertEquals(again, db.enrollLibraryProgram(user.id, "p"), "enrolling twice is still one run")
        db.lift(user.id, slots.first(), press.id)
        assertEquals(1, db.listPrograms(user.id).single().completed)

        db.applyPulledSync(SyncPullResponse(programs = listOf(first.editedElsewhere())))
        assertEquals(listOf(again.id), db.listPrograms(user.id).map { it.id })
        db.delete(again)
        assertTrue(db.enrollLibraryProgram(user.id, "p").id !in listOf(first.id, again.id))
    }

    @Test
    fun `a Work In partner advances with a routine that was prepared afresh`() = withDb("local.db") { db ->
        writeLibrary()
        val owner = db.createUser("Owner")
        val partner = db.createUser("Partner")
        val press = db.createExercise("Press", "Chest")
        db.withTx { it.execSQL("UPDATE exercises SET catalog_key='press' WHERE name='Press'") }
        db.enrollLibraryProgram(partner.id, "p")
        val used = mutableSetOf<String>()
        // Prepared afresh twice, so the third routine replaces a replacement.
        var plan = db.enrollLibraryProgram(owner.id, "p")
        repeat(2) {
            assertTrue(used.add(plan.weeks.single().first()))
            db.deleteTemplate(plan.weeks.single().first())
            db.delete(plan)
            plan = db.enrollLibraryProgram(owner.id, "p")
        }
        val routine = plan.weeks.single().first()
        assertTrue(routine !in used)

        val session = db.createSession(owner.id, routine)
        for (lifter in listOf(owner, partner)) {
            db.insertSetAndEvaluatePr(session.id, lifter.id, press.id, 1, "standard", 0, 20.0, 8, 160.0, null, 25.0)
        }
        db.markSessionCompleted(session.id)

        assertEquals(1, db.listPrograms(owner.id).single().completed)
        assertEquals(1, db.listPrograms(partner.id).single().completed)
        // Deleting the owner's program again must not take that away from the partner.
        db.delete(plan)
        assertEquals(1, db.listPrograms(partner.id).single().completed)
    }

    private fun writeLibrary() {
        val catalog = BundledSQLiteDriver().open(File(dir, "program-library.db").absolutePath)
        try {
            catalog.execSQL("PRAGMA user_version=3")
            catalog.execSQL("""CREATE VIEW program_summary AS SELECT 'p' id,'Strength' name,'Beginner' level,'' description,
                1 weeks,2 workoutsPerWeek,2 workouts,NULL coaches,NULL trainingType,NULL goals,NULL maxSeconds,
                NULL equipment,NULL regions""")
            catalog.execSQL("CREATE TABLE program_cadence(program_id TEXT,weekday INTEGER)")
            catalog.execSQL("""CREATE VIEW program_workouts AS SELECT 'p' program_id,1 number,1 week,1 day,'w' workout_id,
                'Press' title,60 duration_seconds UNION ALL SELECT 'p',2,1,2,'w','Press',60""")
            catalog.execSQL("""CREATE VIEW set_details AS SELECT 'w' workoutId,1 position,1 block,'Press' movement,
                8 reps,NULL seconds,NULL side,NULL modes,84 weightPercentage,0 warmUp,'press' catalogKey,'name' matchMethod""")
        } finally {
            catalog.close()
        }
    }
}
