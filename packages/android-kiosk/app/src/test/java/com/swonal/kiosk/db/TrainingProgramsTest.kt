package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.db.history.deleteHistoryWorkout
import com.swonal.kiosk.db.history.undoHistoryEdit
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.ExerciseSettingsPolicy
import com.swonal.kiosk.model.Units
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TrainingProgramsTest {
    @Test
    fun nativeTemplatesAreInertForLegacyDatabaseReadersAndSurviveRoundTrips() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("native-template").toFile()
        val path = File(root, "personal.db").path
        val db = SwonalDatabase(path)
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val blocks = listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(
                com.swonal.kiosk.model.WorkoutBlockItem(exercise.id, sets = 2, setTargets = listOf(
                    com.swonal.kiosk.model.SetTarget(reps = 8), com.swonal.kiosk.model.SetTarget(reps = 6)))
            )))
            val native = db.createTemplate(user.id, "Native", null, blocks)
            val ordinary = db.createTemplate(user.id, "Ordinary", null, listOf(
                com.swonal.kiosk.model.WorkoutBlock(items = listOf(com.swonal.kiosk.model.WorkoutBlockItem(exercise.id)))
            ))
            db.withDb { c ->
                c.prepare("SELECT blocks_json FROM workout_templates WHERE id=?").useStmt { stmt ->
                    stmt.bindText(1, native.id)
                    assertTrue(stmt.step())
                    assertEquals("[]", stmt.getText(0))
                    stmt.reset()
                    stmt.bindText(1, ordinary.id)
                    assertTrue(stmt.step())
                    assertTrue(stmt.getText(0) != "[]")
                }
            }
            assertEquals(blocks, db.getTemplateById(native.id)?.blocks)
            val bundle = db.exportRestoreBundle()
            val nativeBackup = bundle.templates.single { it.id == native.id }
            assertEquals("[]", nativeBackup.blocksJson)
            assertEquals(native.blocksJson, nativeBackup.nativeBlocksJson)
            val replica = SwonalDatabase(":memory:")
            try {
                replica.applyPulledSync(SyncPullResponse(users = bundle.users, exercises = bundle.exercises, templates = bundle.templates))
                assertEquals(blocks, replica.getTemplateById(native.id)?.blocks)
                assertEquals(setOf(native.id), replica.programTargetTemplateIds())
            } finally { replica.close() }
            // Simulate a database written before the compatibility column was introduced.
            db.withTx { c ->
                c.prepare("UPDATE workout_templates SET blocks_json=native_blocks_json, native_blocks_json=NULL WHERE id=?").useStmt {
                    it.bindText(1, native.id)
                    it.step()
                }
            }
            db.close()
            SwonalDatabase(path).use { reopened ->
                assertEquals(blocks, reopened.getTemplateById(native.id)?.blocks)
                reopened.withDb { c ->
                    c.prepare("SELECT blocks_json FROM workout_templates WHERE id=?").useStmt {
                        it.bindText(1, native.id)
                        assertTrue(it.step())
                        assertEquals("[]", it.getText(0))
                    }
                }
            }
        } finally { db.close(); root.deleteRecursively() }
    }

    @Test
    fun downgradedTemplateWriterReplacementSurvivesUpgrade() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("downgraded-template").toFile()
        val path = File(root, "personal.db").path
        try {
            val id = SwonalDatabase(path).use { db ->
                val user = db.createUser("Lifter")
                val exercise = db.createExercise("Press", "Chest")
                val nativeBlocks = listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(
                    com.swonal.kiosk.model.WorkoutBlockItem(exercise.id, sets = 2, setTargets = listOf(
                        com.swonal.kiosk.model.SetTarget(reps = 8), com.swonal.kiosk.model.SetTarget(reps = 6)))
                )))
                val native = db.createTemplate(user.id, "Native", null, nativeBlocks)
                val replacement = listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(
                    com.swonal.kiosk.model.WorkoutBlockItem(exercise.id, sets = 3, targetReps = 12)
                )))
                // Prior APK writes the legacy column and revision, leaving native_blocks_json untouched.
                db.withTx { c ->
                    c.prepare("UPDATE workout_templates SET blocks_json=?, updated_at_ms=updated_at_ms+1, dirty_sync=1 WHERE id=?").useStmt {
                        it.bindText(1, com.swonal.kiosk.model.SwonalJson.encodeToString(replacement))
                        it.bindText(2, native.id)
                        it.step()
                    }
                }
                native.id to replacement
            }
            repeat(2) {
                SwonalDatabase(path).use { reopened ->
                    assertEquals(id.second, reopened.getTemplateById(id.first)?.blocks)
                    val restored = reopened.exportRestoreBundle().templates.single { it.id == id.first }
                    assertEquals(null, restored.nativeBlocksJson)
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test
    fun lockedRestoreRollsBackProgramsAndShelves() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val template = db.createTemplate(user.id, "Workout", null, emptyList())
            val plan = TrainingProgram(user.id, "Plan", listOf(listOf(template.id)),
                id = java.util.UUID.randomUUID().toString(), createdAtMs = 10)
            val source = SyncPullResponse(programs = listOf(plan), programShelves = listOf(
                ProgramShelf(user.id, stars = listOf("favorite"), updatedAtMs = 10)))
            assertTrue(runCatching { db.applyPulledSync(source, authorized = { false }) }.isFailure)
            var checks = 0
            assertTrue(runCatching { db.applyPulledSync(source, authorized = { checks++ == 0 }) }.isFailure)
            assertEquals(2, checks)
            assertTrue(db.listPrograms(user.id).isEmpty())
            assertTrue(db.exportRestoreBundle().programShelves.isEmpty())
            db.applyPulledSync(source)
            assertEquals(1, db.listPrograms(user.id).size)
            assertEquals(listOf("favorite"), db.exportRestoreBundle().programShelves.single().stars)
        } finally { db.close() }
    }

    @Test
    fun staleInvalidRunDoesNotRollBackOtherRestoredRecords() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val template = db.createTemplate(user.id, "Workout", null, emptyList())
            val plan = TrainingProgram(user.id, "Plan", listOf(listOf(template.id)),
                id = java.util.UUID.randomUUID().toString(), createdAtMs = 10, run = ProgramRun("root", 30))
            db.applyPulledSync(SyncPullResponse(programs = listOf(plan)))
            val stale = plan.copy(run = ProgramRun("root", 10, since = 20))
            db.applyPulledSync(SyncPullResponse(programs = listOf(stale),
                programShelves = listOf(ProgramShelf(user.id, stars = listOf("saved"), updatedAtMs = 40))))
            val restored = db.exportRestoreBundle()
            assertEquals(30L, restored.programs.single().run?.revision)
            assertEquals(listOf("saved"), restored.programShelves.single().stars)
        } finally { db.close() }
    }

    @Test
    fun replayIncludesCleanPlanReferencedByWorkoutClock() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val template = db.createTemplate(user.id, "Workout", null, emptyList())
            val plan = db.createProgram(TrainingProgram(user.id, "Plan", listOf(listOf(template.id))))
            val session = db.createSession(user.id, template.id)
            db.markPushedClean(db.collectSyncPushRequest())
            assertTrue(db.collectSyncPushRequest().programs.isEmpty())
            assertTrue(db.queueProgramClockReplay("restored"))
            val retry = db.collectSyncPushRequest()
            assertEquals(plan.id, retry.programs.single().id)
            assertEquals(session.id, retry.sessions.single().id)
            assertTrue(retry.sessions.single().programClocks!!.containsKey(plan.id))
        } finally { db.close() }
    }

    @Test
    fun restoredServerReceivesAcknowledgedReplacementBeforePendingClosure() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val template = db.createTemplate(user.id, "Workout", null, emptyList())
            val plan = TrainingProgram(user.id, "Before", listOf(listOf(template.id)))
            val old = db.createProgram(plan)
            db.markPushedClean(db.collectSyncPushRequest())
            val next = db.createProgram(plan.copy(name = "After"))
            val switch = db.collectSyncPushRequest()
            db.markPushedClean(switch.copy(programs = switch.programs.filter { it.id == next.id }))
            assertEquals(old.id, db.collectSyncPushRequest().programs.single().id)
            assertTrue(db.queueProgramClockReplay("restored"))
            val retry = db.collectSyncPushRequest()
            assertEquals(setOf(old.id, next.id), retry.programs.map { it.id }.toSet())
            assertEquals(template.id, retry.templates.single().id)
        } finally { db.close() }
    }

    @Test
    fun automaticPullPreservesUnacknowledgedProgramUntilReconciled() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val template = db.createTemplate(user.id, "Workout", null, emptyList())
            db.createProgram(TrainingProgram(user.id, "Plan", listOf(listOf(template.id))))
            val pending = db.collectSyncPushRequest()
            val plan = pending.programs.single()
            val remote = plan.state.copy(revision = plan.state.revision + 1, moves = mapOf(0 to 42L))
            val pull = SyncPullResponse(programs = listOf(plan.copy(run = remote)))
            repeat(2) { db.applyPulledSync(pull, preservePendingPrograms = true) }
            // A rejection for an earlier snapshot cannot release a newer local edit.
            db.applyPulledSync(pull, preservePendingPrograms = true,
                conflictingRevisions = mapOf(plan.id to plan.state.revision - 1))
            val tied = plan.copy(run = remote.copy(revision = plan.state.revision))
            db.applyPulledSync(SyncPullResponse(programs = listOf(tied)), preservePendingPrograms = true,
                conflictingRevisions = mapOf(plan.id to plan.state.revision))
            assertEquals(plan, db.collectSyncPushRequest().programs.single())
            db.markPushedClean(pending)
            db.applyPulledSync(pull, preservePendingPrograms = true)
            assertEquals(remote, db.exportRestoreBundle().programs.single().run)
            assertTrue(db.collectSyncPushRequest().programs.isEmpty())
        } finally { db.close() }
    }

    @Test
    fun sparseExtrasAndFutureTimestampsCannotDestroyRunState() {
        val run = ProgramRun("p", 10, extras = mapOf(1 to 22L), extraTemplates = mapOf(1 to "workout"))
        assertEquals(0, run.nextExtraIndex())
        val future = run.copy(since = 20)
        assertTrue(runCatching { future.validate() }.isFailure)
        assertTrue(future.closedWindows(11, emptySet()).isEmpty())
        assertTrue(runCatching { run.copy(revision = Long.MAX_VALUE).nextRevision(11) }.isFailure)
    }

    @Test
    fun invalidNativeSetTargetsCannotFallBackToLegacyResistance() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val item = com.swonal.kiosk.model.WorkoutBlockItem(exercise.id, sets = 2,
                targetWeightLb = 100.0, setTargets = listOf(com.swonal.kiosk.model.SetTarget(reps = 8)))
            val blocks = listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(item)))
            assertTrue(Units.flattenTemplateBlocks(blocks).isEmpty())
            assertTrue(runCatching { db.createTemplate(user.id, "Invalid", null, blocks) }.isFailure)
            val fixed = item.copy(sets = 1, setTargets = null, autoWeight = false)
            for (unsafe in listOf(fixed.copy(programLoadPct = 50.0),
                fixed.copy(setTargets = listOf(com.swonal.kiosk.model.SetTarget(programLoadPct = 50.0))))) {
                assertTrue(Units.flattenTemplateBlocks(listOf(blocks.single().copy(items = listOf(unsafe)))).isEmpty())
            }
            val invalidLoad = item.copy(setTargets = listOf(com.swonal.kiosk.model.SetTarget(programLoadPct = 200.0),
                com.swonal.kiosk.model.SetTarget(reps = 6)))
            assertTrue(Units.flattenTemplateBlocks(listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(invalidLoad)))).isEmpty())
            assertTrue(db.listTemplates(user.id).isEmpty())
        } finally { db.close() }
    }

    @Test
    fun fixedPercentageSyncRetainsInertPrescriptionsAndUnrelatedHistory() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val fixed = com.swonal.kiosk.model.WorkoutBlockItem(exercise.id, sets = 1, targetReps = 10,
                targetWeightLb = 45.0, autoWeight = false)
            val templates = listOf(fixed.copy(programLoadPct = 60.0),
                fixed.copy(setTargets = listOf(com.swonal.kiosk.model.SetTarget(programLoadPct = 60.0))))
                .mapIndexed { index, item ->
                    val blocks = listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(item)))
                    assertTrue(runCatching { db.createTemplate(user.id, "Invalid", null, blocks) }.isFailure)
                    StoredTemplateSyncRecord("legacy-$index", user.id, "Legacy", blocksJson = SwonalJson.encodeToString(blocks),
                        updatedAtMs = 10)
                }
            val started = com.swonal.kiosk.util.IsoTime.nowIso()
            val history = StoredSessionSyncRecord("history", user.id, startedAt = started, completedAt = started)
            val pull = SyncPullResponse(templates = templates, sessions = listOf(history))
            repeat(2) { db.applyPulledSync(pull) }
            val backup = db.exportRestoreBundle()
            assertTrue(backup.sessions.any { it.id == history.id })
            for (template in templates) {
                val saved = backup.templates.single { it.id == template.id }
                assertEquals("[]", saved.blocksJson)
                assertEquals(template.blocksJson, saved.nativeBlocksJson)
                val blocks = db.getTemplateById(template.id)!!.blocks
                assertTrue(blocks.isNotEmpty())
                assertTrue(Units.flattenTemplateBlocks(blocks).isEmpty())
            }
            val corrected = templates.first().copy(blocksJson = "[]", updatedAtMs = 11)
            db.applyPulledSync(SyncPullResponse(templates = listOf(corrected)))
            db.applyPulledSync(pull)
            assertEquals("[]", db.getTemplateById(corrected.id)!!.blocksJson)
        } finally { db.close() }
    }

    @Test
    fun programWritesRecheckAuthorizationBeforeCommit() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val routine = db.createTemplate(user.id, "Workout", null, emptyList())
            val input = TrainingProgram(user.id, "Plan", listOf(listOf(routine.id)))
            var checks = 0
            assertTrue(runCatching { db.createProgram(input) { checks++ == 0 } }.exceptionOrNull() is ProgramWriteDenied)
            assertTrue(db.listPrograms(user.id).isEmpty())
            val plan = db.createProgram(input)
            checks = 0
            assertTrue(runCatching {
                db.changeProgram(ProgramChange(user.id, plan.id, "skip")) { checks++ == 0 }
            }.exceptionOrNull() is ProgramWriteDenied)
            assertEquals(0, db.listPrograms(user.id).single().completed)
            checks = 0
            assertTrue(runCatching {
                db.shelf(user.id, ShelfEdit("favorite", "program", true), authorized = { checks++ == 0 })
            }.exceptionOrNull() is ProgramWriteDenied)
            assertTrue(db.shelf(user.id).stars.isEmpty())
        } finally { db.close() }
    }

    @Test
    fun syncRejectsAnotherLiftersProgramTemplatesAndOverrides() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val first = db.createUser("First")
            val second = db.createUser("Second")
            val own = db.createTemplate(first.id, "Mine", null, emptyList())
            val foreign = db.createTemplate(second.id, "Other", null, emptyList())
            val plan = db.createProgram(TrainingProgram(first.id, "Plan", listOf(listOf(own.id))))
            val incoming = plan.copy(id = java.util.UUID.randomUUID().toString(), weeks = listOf(listOf(foreign.id)))
            assertTrue(runCatching { db.applyPulledSync(SyncPullResponse(programs = listOf(incoming))) }.isFailure)
            val maliciousRun = plan.copy(run = plan.state.copy(revision = plan.state.revision + 1,
                overrides = mapOf(0 to foreign.id)))
            assertTrue(runCatching { db.applyPulledSync(SyncPullResponse(programs = listOf(maliciousRun))) }.isFailure)
            assertEquals(listOf(listOf(own.id)), db.listPrograms(first.id).single().weeks)
            // Tombstones still support historical program references.
            db.deleteTemplate(own.id)
            db.applyPulledSync(SyncPullResponse(programs = listOf(plan)))
            assertEquals(plan.id, db.listPrograms(first.id).single().id)
        } finally { db.close() }
    }

    @Test
    fun sessionRecoveryPreservesSupportedCrossOwnerTemplateLinks() = runBlocking {
        SwonalDatabase(":memory:").use { db ->
            val owner = db.createUser("Routine owner")
            val lifter = db.createUser("Other lifter")
            val routine = db.createTemplate(owner.id, "Shared workout", null, emptyList())
            val local = db.createSession(lifter.id, null)
            val wire = db.exportRestoreBundle().sessions.single { it.id == local.id }
            db.applyPulledSync(SyncPullResponse(sessions = listOf(wire.copy(userId = owner.id, templateId = routine.id))))
            assertEquals(null, db.getSessionWithLogs(local.id)?.templateId)
            db.applyPulledSync(SyncPullResponse(sessions = listOf(wire.copy(templateId = routine.id))))
            assertEquals(routine.id, db.getSessionWithLogs(local.id)?.templateId)
            db.applyPulledSync(SyncPullResponse(sessions = listOf(wire)))
            assertEquals(routine.id, db.getSessionWithLogs(local.id)?.templateId)
        }
    }

    @Test
    fun manageRunAndRepeat() = runBlocking {
        val db=SwonalDatabase(":memory:")
        try {
            val user=db.createUser("Run owner")
            val a=db.createTemplate(user.id,"A",null,emptyList())
            val p=db.createProgram(TrainingProgram(user.id,"Plan",listOf(listOf(a.id,a.id))))
            suspend fun change(action:String)=db.changeProgram(ProgramChange(user.id,p.id,action))
            assertEquals("paused",change("pause").state.status)
            assertEquals("active",change("resume").state.status)
            assertTrue(runCatching { db.changeProgram(ProgramChange(user.id,p.id,"leave",p.state.revision)) }.isFailure)
            val skipped=change("skip")
            assertTrue(skipped.history.single().skipped)
            val fresh=change("repeat")
            assertTrue(fresh.id!=p.id)
            assertEquals(p.id,fresh.state.root)
            assertEquals(0,fresh.completed)
            assertEquals(1,db.listPrograms(user.id).count { it.state.status=="active" })
            val push=db.collectSyncPushRequest()
            db.changeProgram(ProgramChange(user.id,fresh.id,"favorite"))
            db.markPushedClean(push)
            assertTrue(db.collectSyncPushRequest().programs.single().state.favorite)
        } finally { db.close() }
    }

    @Test
    fun staleProgramStartActionCannotStartThePreviousSlot() = runBlocking {
        SwonalDatabase(":memory:").use { db ->
            val user = db.createUser("Lifter")
            val first = db.createTemplate(user.id, "First", null, emptyList())
            val second = db.createTemplate(user.id, "Second", null, emptyList())
            val plan = db.createProgram(TrainingProgram(user.id, "Plan", listOf(listOf(first.id, second.id))))
            assertEquals(first.id, db.currentProgramTemplate(user.id, plan.id, first.id)?.id)
            db.changeProgram(ProgramChange(user.id, plan.id, "skip"))
            assertEquals(null, db.currentProgramTemplate(user.id, plan.id, first.id))
            assertEquals(second.id, db.currentProgramTemplate(user.id, plan.id, second.id)?.id)
            db.changeProgram(ProgramChange(user.id, plan.id, "pause"))
            assertEquals(null, db.currentProgramTemplate(user.id, plan.id, second.id))
        }
    }

    @Test
    fun onlyTheNextRoutineCountsEvenWhenCompletedEarly() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            suspend fun routine(name: String) = db.createTemplate(user.id, name, null, emptyList()).id
            val next = routine("Upper")
            val second = routine("Lower")
            val later = routine("Core")
            val unrelated = routine("Upper")
            val plan = db.createProgram(TrainingProgram(user.id, "Build", listOf(listOf(next, second, later))))
            val today = localDay(System.currentTimeMillis())
            db.changeProgram(ProgramChange(user.id, plan.id, "move", index = 0, day = today + 7))
            val scheduled = db.changeProgram(ProgramChange(user.id, plan.id, "extra", day = today, templateId = next))
            assertEquals(today + 7, scheduled.calendarDays(today).first())

            suspend fun finish(templateId: String?): TrainingProgram {
                val session = db.createSession(user.id, templateId)
                checkNotNull(db.insertSetAndEvaluatePr(
                    session.id, user.id, exercise.id, setNumber = 1, mode = "STANDARD", modifierPct = 0,
                    weightLb = 20.0, repsCompleted = 10, volumeLb = 200.0, rpe = null, oneRepMaxEst = 26.0
                ))
                db.markSessionCompleted(session.id)
                return db.listPrograms(user.id).single()
            }
            for (id in listOf(null, unrelated, later, scheduled.state.extraTemplates.getValue(0))) {
                val unchanged = finish(id)
                assertEquals("active", unchanged.state.status)
                assertEquals(0, unchanged.completed)
            }
            val early = finish(next)
            assertEquals(1, early.completed)
            assertEquals(second, early.nextActiveTemplateId())
            assertEquals(200.0, early.history.single().volumeLb)
            assertEquals(5, db.listSessions(user.id).size)
        } finally {
            db.close()
        }
    }

    @Test
    fun offlineSwitchPreservesFastPeerCreditAndStopsAtPause() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val template = db.createTemplate(user.id, "Upper", null, emptyList())
            val input = TrainingProgram(user.id, "Plan", listOf(listOf(template.id, template.id)))
            val future = System.currentTimeMillis() + 3_600_000
            val id = java.util.UUID.randomUUID().toString()
            val peer = input.copy(id = id, createdAtMs = future, run = ProgramRun(id, future))
            db.applyPulledSync(SyncPullResponse(programs = listOf(peer)))
            suspend fun finish(start: Long) {
                val session = db.createSession(user.id, template.id)
                checkNotNull(db.insertSetAndEvaluatePr(
                    session.id, user.id, exercise.id, setNumber = 1, mode = "STANDARD", modifierPct = 0,
                    weightLb = 20.0, repsCompleted = 10, volumeLb = 200.0, rpe = null, oneRepMaxEst = 26.0
                ))
                db.markSessionCompleted(session.id)
                db.withTx { c ->
                    c.prepare("UPDATE workout_sessions SET started_at=?, completed_at=? WHERE id=?").useStmt {
                        it.bindText(1, com.swonal.kiosk.util.IsoTime.formatUtc(start))
                        it.bindText(2, com.swonal.kiosk.util.IsoTime.formatUtc(start + 100))
                        it.bindText(3, session.id)
                        it.step()
                    }
                }
            }
            finish(future + 1000)
            assertEquals(1, db.listPrograms(user.id).single().completed)
            val local = db.createProgram(input)
            assertTrue(local.state.revision > future)
            assertTrue(local.state.activeAt(System.currentTimeMillis()))
            finish(System.currentTimeMillis())
            val paused = db.changeProgram(ProgramChange(user.id, local.id, "pause", local.state.revision))
            assertEquals(1, paused.completed)
            finish(System.currentTimeMillis() + 60_000)
            assertEquals(listOf(1, 1), db.listPrograms(user.id).map { it.completed })
            db.applyPulledSync(SyncPullResponse(programs = listOf(peer)))
            assertEquals(listOf(1, 1), db.listPrograms(user.id).map { it.completed })
            val resumed = db.changeProgram(ProgramChange(user.id, id, "resume"))
            assertEquals(resumed.state.revision, db.withDb { c -> SwonalJson.decodeFromString<Map<String, Long>>(programClock(c))[id] })
            assertEquals(1, resumed.completed)
            val repeated = db.changeProgram(ProgramChange(user.id, id, "repeat"))
            assertTrue(repeated.state.activeAt(System.currentTimeMillis()))
            assertEquals(0, repeated.completed)
        } finally { db.close() }
    }

    @Test
    fun latePeerHistorySurvivesResumeAndClosingTheWinnerDoesNotReactivateAnOlderPeer() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val template = db.createTemplate(user.id, "Slot", null, emptyList())
            val at = System.currentTimeMillis()
            val id = java.util.UUID.randomUUID().toString()
            val plan = TrainingProgram(user.id, "History", listOf(listOf(template.id, template.id)),
                id = id, createdAtMs = at - 1000, run = ProgramRun(id, at + 60000, since = at - 1000))
            db.applyPulledSync(SyncPullResponse(programs = listOf(plan)))
            db.changeProgram(ProgramChange(user.id, id, "pause"))
            val started = com.swonal.kiosk.util.IsoTime.formatUtc(at + 10000)
            val session = StoredSessionSyncRecord("late", user.id, template.id, started, started,
                updatedAtMs = at + 10000, programClocks = mapOf(id to plan.state.revision))
            val log = StoredSetLogSyncRecord("log", session.id, exercise.id, timestamp = started, updatedAtMs = at + 10000)
            db.applyPulledSync(SyncPullResponse(sessions = listOf(session)))
            repeat(2) { db.applyPulledSync(SyncPullResponse(sessions = listOf(session), setLogs = listOf(log))) }
            assertEquals(1, db.listPrograms(user.id).single().completed)
            val saved = db.exportRestoreBundle().sessions.single()
            assertEquals(session.programClocks, saved.programClocks)
            val paused = plan.copy(run = plan.state.copy(revision = at + 70000, status = "paused",
                windows = listOf(listOf(at - 1000, at + 60000))))
            db.applyPulledSync(SyncPullResponse(programs = listOf(paused)))
            assertEquals(1, db.changeProgram(ProgramChange(user.id, id, "resume")).completed)
            val winner = java.util.UUID.randomUUID().toString()
            val future = plan.copy(id = winner, createdAtMs = at + 90000, run = ProgramRun(winner, at + 90000))
            db.applyPulledSync(SyncPullResponse(programs = listOf(future)))
            db.changeProgram(ProgramChange(user.id, winner, "leave"))
            assertTrue(db.listPrograms(user.id).none { it.state.status == "active" })
        } finally { db.close() }
    }

    @Test
    fun restartIgnoresInterruptedSessionFromEarlierRunAndStandaloneHistory() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val template = db.createTemplate(user.id, "Slot", null, emptyList())
            val now = System.currentTimeMillis()
            val id = java.util.UUID.randomUUID().toString()
            val plan = TrainingProgram(user.id, "Plan", listOf(listOf(template.id, template.id)),
                id = id, createdAtMs = now - 1000, run = ProgramRun(id, now + 60000, since = now - 1000))
            db.applyPulledSync(SyncPullResponse(programs = listOf(plan)))
            val restarted = db.changeProgram(ProgramChange(user.id, id, "repeat"))
            val started = com.swonal.kiosk.util.IsoTime.formatUtc(now + 120000)
            val session = StoredSessionSyncRecord("old", user.id, template.id, started,
                updatedAtMs = now + 120000, programClocks = mapOf(id to plan.state.revision))
            val log = StoredSetLogSyncRecord("log", session.id, exercise.id, timestamp = started, updatedAtMs = now + 120000)
            db.applyPulledSync(SyncPullResponse(sessions = listOf(session), setLogs = listOf(log)))
            assertEquals(null, db.interruptedSession(restarted))
            val current = db.createSession(user.id, template.id)
            db.insertSetAndEvaluatePr(current.id, user.id, exercise.id, 1, "standard", 0, 20.0, 8, 160.0, null, 25.0)
            assertEquals(current.id, db.interruptedSession(restarted))
            db.applyPulledSync(SyncPullResponse(sessions = listOf(session.copy(completedAt = started),
                session.copy(id = "free", completedAt = started, programClocks = emptyMap())),
                setLogs = listOf(log.copy(id = "free-log", sessionId = "free"))))
            val plans = db.listPrograms(user.id)
            assertEquals(1, plans.single { it.id == id }.completed)
            assertEquals(0, plans.single { it.id == restarted.id }.completed)
            assertEquals(current.id, db.interruptedSession(restarted))
        } finally { db.close() }
    }

    @Test
    fun migratedSessionRetainsCreditAfterDeletePauseUndoAndLegacyMetadataEdit() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val template = db.createTemplate(user.id, "Slot", null, emptyList())
            val now = System.currentTimeMillis()
            val id = java.util.UUID.randomUUID().toString()
            val plan = TrainingProgram(user.id, "Plan", listOf(listOf(template.id, template.id)),
                id = id, createdAtMs = now - 1000, run = ProgramRun(id, now + 60000, since = now - 1000))
            val started = com.swonal.kiosk.util.IsoTime.formatUtc(now + 10000)
            val session = StoredSessionSyncRecord("old", user.id, template.id, started, started, updatedAtMs = now + 10000)
            val log = StoredSetLogSyncRecord("log", session.id, exercise.id, timestamp = started, updatedAtMs = now + 10000)
            db.applyPulledSync(SyncPullResponse(programs = listOf(plan), sessions = listOf(session), setLogs = listOf(log)))
            db.withTx { it.execSQL("UPDATE workout_sessions SET program_clocks=NULL") }
            assertEquals(1, db.listPrograms(user.id).single().completed)
            val undo = checkNotNull(db.deleteHistoryWorkout(session.id, activeSessionId = null).undo)
            val paused = db.changeProgram(ProgramChange(user.id, id, "pause"))
            assertEquals(0, paused.completed)
            db.undoHistoryEdit(undo, activeSessionId = null)
            assertEquals(1, db.listPrograms(user.id).single().completed)
            val legacy = paused.copy(run = paused.state.copy(revision = paused.state.revision + 1, favorite = true, prior = emptyList()))
            db.applyPulledSync(SyncPullResponse(programs = listOf(legacy)))
            val updated = db.listPrograms(user.id).single()
            assertTrue(updated.state.favorite)
            assertEquals(paused.state.prior, updated.state.prior)
            assertEquals(1, updated.completed)
        } finally { db.close() }
    }

    @Test
    fun recoveredWorkoutPredatingTheOnlyPeerProgramCountsAfterCompletion() = runBlocking {
        val db = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val exercise = db.createExercise("Press", "Chest")
            val template = db.createTemplate(user.id, "Slot", null, emptyList())
            val id = java.util.UUID.randomUUID().toString()
            val future = System.currentTimeMillis() + 60000
            val plan = TrainingProgram(user.id, "Fast peer", listOf(listOf(template.id)),
                id = id, createdAtMs = future, run = ProgramRun(id, future))
            db.applyPulledSync(SyncPullResponse(programs = listOf(plan)))
            val session = db.createSession(user.id, template.id)
            db.insertSetAndEvaluatePr(session.id, user.id, exercise.id, 1, "standard", 0, 20.0, 8, 160.0, null, 25.0)
            assertEquals(session.id, db.interruptedSession(plan))
            db.markSessionCompleted(session.id)
            assertEquals(1, db.listPrograms(user.id).single().completed)
        } finally { db.close() }
    }

    @Test
    fun emptyWindowDoesNotInterruptActiveProgram() {
        val active = TrainingProgram("user", "Active", listOf(listOf("template")),
            id = "a", createdAtMs = 30, run = ProgramRun("a", 30))
        val paused = active.copy(id = "b", createdAtMs = 10, run = ProgramRun("b", 40,
            status = "paused", windows = listOf(listOf(10L, 20L), listOf(40L, 40L))))
        val runs = resolveRunWindows(listOf(active, paused))
        assertEquals("active", runs[0].status)
        assertEquals(listOf(listOf(10L, 20L)), runs[1].windows)
    }

    @Test
    fun legacyResumeKeepsEarlierOwnerOrStandaloneGap() = runBlocking {
        for ((offset, pause) in listOf(null to false, -1000L to false, 120000L to false, 120000L to true)) {
            val previous = offset != null
            val db = SwonalDatabase(":memory:")
            try {
                val user = db.createUser("Lifter")
                val exercise = db.createExercise("Press", "Chest")
                val template = db.createTemplate(user.id, "Slot", null, emptyList())
                val now = System.currentTimeMillis()
                val a = java.util.UUID.randomUUID().toString()
                val b = java.util.UUID.randomUUID().toString()
                val old = TrainingProgram(user.id, "Previous", listOf(listOf(template.id)),
                    id = a, createdAtMs = now - 1000, run = ProgramRun(a, now + (offset ?: -1000L), since = now - 1000))
                val next = old.copy(id = b, createdAtMs = now - 3000, run = ProgramRun(b, now + 60000,
                    since = now - 3000, status = "paused", windows = listOf(listOf(now - 3000, now - 2000))))
                db.applyPulledSync(SyncPullResponse(programs = if (previous) listOf(old, next) else listOf(next)))
                if (pause) db.changeProgram(ProgramChange(user.id, a, "pause"))
                db.changeProgram(ProgramChange(user.id, b, "resume"))
                val started = com.swonal.kiosk.util.IsoTime.formatUtc(now + 30000)
                val session = StoredSessionSyncRecord("late", user.id, template.id, started, started, updatedAtMs = now + 30000)
                val log = StoredSetLogSyncRecord("log", session.id, exercise.id, timestamp = started, updatedAtMs = now + 30000)
                db.applyPulledSync(SyncPullResponse(sessions = listOf(session), setLogs = listOf(log)))
                val plans = db.listPrograms(user.id)
                if (previous) assertEquals(1, plans.single { it.id == a }.completed)
                assertEquals(0, plans.single { it.id == b }.completed)

                val boundary = now + 60001
                val timestamp = com.swonal.kiosk.util.IsoTime.formatUtc(boundary)
                val delayed = SyncPullResponse(
                    sessions = listOf(session.copy(id = "new", startedAt = timestamp, completedAt = timestamp, updatedAtMs = boundary)),
                    setLogs = listOf(log.copy(id = "new-log", sessionId = "new", timestamp = timestamp, updatedAtMs = boundary))
                )
                repeat(2) { db.applyPulledSync(delayed) }
                assertEquals(1, db.listPrograms(user.id).single { it.id == b }.completed)
                if (previous) {
                    for (wire in listOf(db.collectSyncPushRequest().programs, db.exportRestoreBundle().programs)) {
                        // Model the target kiosk, which discards prior before resolving activations.
                        val legacy = wire.map { it.copy(run = it.state.copy(prior = emptyList())) }
                        val runs = resolveRunWindows(legacy)
                        fun owner(at: Long) = legacy.indices.single { runs[it].activeAt(at) }.let { legacy[it].id }
                        assertEquals(a, owner(now + 30000))
                        assertEquals(a, owner(boundary - 1))
                        assertEquals(b, owner(boundary))
                    }
                }
            } finally { db.close() }
        }
    }

    @Test
    fun selectedDaysAndOneOffMove() {
        val plan=TrainingProgram("u","Plan", listOf(listOf("a","b","c")),createdAtMs=4*DAY_MS,
            run=ProgramRun("p",4*DAY_MS,weekdays=listOf(1,3,5),moves=mapOf(1 to 9L)))
        assertEquals(listOf(6L,9L,11L),plan.calendarDays(5,java.util.TimeZone.getTimeZone("UTC")))
    }

    @Test
    fun preferredWeekdaysKeepSparseWorkoutsInTheirAuthoredWeeks() {
        val zone = java.util.TimeZone.getTimeZone("UTC")
        val monday = 4L
        val plan = TrainingProgram("u", "Plan", listOf(listOf("a"), listOf("b")),
            createdAtMs = monday * DAY_MS, run = ProgramRun("p", monday * DAY_MS, weekdays = listOf(1, 3, 5)))
        assertEquals(listOf(4L, 11L), plan.calendarDays(monday, zone))
        val delayed = plan.copy(weeks = plan.weeks + listOf(listOf("c")))
        assertEquals(listOf(18L, 25L, 32L), delayed.calendarDays(monday + 14, zone))
    }

    @Test
    fun missedDaysSlideAndCompletedDatesStayFixed() {
        val zone = java.util.TimeZone.getTimeZone("UTC")
        val plan = TrainingProgram("u", "Plan", List(2) { listOf("a","b","c") },
            createdAtMs = DAY_MS, cadence = listOf(0,1,4))
        assertEquals(listOf(1L,2L,5L,8L,9L,12L), plan.calendarDays(1, zone))
        assertEquals(listOf(3L,4L,7L,10L,11L,14L), plan.calendarDays(3, zone))
        val started = plan.copy(history = listOf(ProgramCompletion(DAY_MS, listOf("Press"))))
        assertEquals(listOf(1L,4L,7L,10L,11L,14L), started.calendarDays(4, zone))
    }

    @Test
    fun consecutiveSetsRetainTargetsAndBoundaries() {
        val ex = Exercise("x", "Press", "Chest", accessory = "BAR")
        val first = LibrarySet(1,1,"Press",12,null,null,null,60.0,0,"press","name",ex.id,ex.name)
        val rows = listOf(first, first.copy(position=2, matchMethod="rest", reps=null, seconds=40),
            first.copy(position=3, reps=8, weightPercentage=100.0, modes="eccentric", note="Pause"),
            first.copy(position=4, side="left"), first.copy(position=5, side="right"),
            first.copy(position=6, warmUp=1), first.copy(position=7, warmUp=1, sourceRound=2))
        val blocks = libraryBlocks(rows, mapOf("x" to ex))
        assertEquals(listOf(2,1,1,1,1), blocks.flatMap { it.items }.map { it.sets })
        val steps = Units.flattenTemplateBlocks(blocks)
        assertEquals(listOf(1,2,1,1,1,1), steps.map { it.setNumber })
        assertEquals(40, steps.first().restSeconds)
        assertEquals(2, steps[1].totalSetsInItem)
        assertEquals("Pause", steps[1].note)
        assertEquals("eccentric", steps[1].mode)
        assertEquals(8, steps[1].targetReps)
        assertEquals(100.0, steps[1].programLoadPct)
        assertEquals(0, steps[1].restSeconds)
    }

    /** A library row's side stays on its step, whatever its case; it never adds, splits or pairs steps. */
    @Test
    fun rowSidesStayOnTheirSteps() {
        val ex = Exercise("x", "Row", "Back", accessory = "HANDLES", sides = "one-side")
        val row = LibrarySet(1,1,"Row",10,null,"Left",null,70.0,0,"row","name",ex.id,ex.name)
        val rows = listOf(row, row.copy(position=2), row.copy(position=3, side="RIGHT"),
            row.copy(position=4, side="Both"), row.copy(position=5, side=null))
        val blocks = libraryBlocks(rows, mapOf("x" to ex))
        val steps = Units.flattenTemplateBlocks(blocks, { true })
        assertEquals(listOf("left", "left", "right", null, null), steps.map { it.programSide })
        assertTrue(steps.all { it.side == null })
        val unsided = libraryBlocks(rows.map { it.copy(side = null) }, mapOf("x" to ex))
        assertTrue(Units.flattenTemplateBlocks(unsided, { true }).all { it.programSide == null })
        // A program stored before the field existed still loads.
        val old = com.swonal.kiosk.model.SwonalJson.decodeFromString<com.swonal.kiosk.model.WorkoutBlock>(
            """{"blockType":"STRAIGHT_SET","restSeconds":0,"items":[{"exerciseId":"x","sets":1,"perSide":false}]}""")
        assertEquals(null, Units.flattenTemplateBlocks(listOf(old)).single().programSide)
    }

    @Test
    fun timedIntervalsAndRestStayInOrder() {
        val ex = Exercise("x", "Press", "Chest", accessory = "BAR")
        val step = LibrarySet(1,1,"Press",8,null,null,"chains",90.0,0,"press","name",ex.id,ex.name)
        val rows = listOf(step, step.copy(position = 2, matchMethod = "rest", seconds = 20, reps = null),
            step.copy(position = 3, seconds = 30, reps = null))
        val grouped = libraryBlocks(listOf(step, step.copy(position = 2),
            rows[1].copy(position = 3), rows[2].copy(position = 4)), mapOf("x" to ex))
        assertEquals(listOf(0, 20, 0), Units.flattenTemplateBlocks(grouped).map { it.restSeconds })
        val blocks = libraryBlocks(rows, mapOf("x" to ex))
        assertEquals(listOf(20,0), blocks.map { it.restSeconds })
        assertEquals(30, blocks.last().items.single().targetSeconds)
        val loaded = Units.flattenTemplateBlocks(blocks).first()
        assertEquals("chains", loaded.mode)
        assertEquals(25, loaded.modifierPct)
        assertTrue(loaded.autoWeight)
        assertTrue(!loaded.progressionEligible)
        val working = loaded.copy(programLoadPct = 100.0)
        assertTrue(working.progressionEligible)
        assertTrue(!working.copy(blockType = "WARMUP").progressionEligible)
        assertTrue(!working.copy(targetSeconds = 20).progressionEligible)
        assertTrue(!working.copy(targetSeconds = 20, programLoadPct = null).progressionEligible)
        assertTrue(working.copy(programLoadPct = null).progressionEligible)
        val pref = ExercisePref("u", "x", 40.0, scope = ExercisePref.routineScope(8))
        for (on in listOf(false, true)) {
            assertEquals(36.0, ExerciseSettingsPolicy.routineStepWeightLb(loaded, pref, on, 90.0))
            assertEquals(5.0, ExerciseSettingsPolicy.routineStepWeightLb(loaded, null, on, null))
            assertEquals(18.0, ExerciseSettingsPolicy.routineStepWeightLb(loaded, ExercisePref("u", "x", 20.0), on, null))
        }
        assertEquals(72.0, ExerciseSettingsPolicy.routineStepWeightLb(loaded, null, true, 100.0, 115.0))
        assertEquals("eccentric+spotter", libraryMode("spotter, eccentric"))
        assertEquals("smart_flex+burnout", libraryMode("dropSet,flex"))
        assertEquals("spotter", libraryMode("chains,eccentric,spotter"))
        assertEquals("standard", libraryMode("progressive"))
        val body = libraryBlocks(listOf(step), mapOf("x" to ex.copy(accessory = "BODYWEIGHT"))).single().items.single()
        assertEquals("standard", body.mode)
        assertTrue(!body.autoWeight)
        assertTrue(runCatching { libraryBlocks(rows, emptyMap()) }.isFailure)
    }

    @Test
    fun libraryResolvesOnlyUniqueLocalExerciseKeys() = runBlocking {
        val file = File.createTempFile("program-library", ".db")
        try {
            val c = BundledSQLiteDriver().open(file.absolutePath)
            try {
                c.execSQL("PRAGMA user_version=3")
                c.execSQL("""
                    CREATE VIEW set_details AS SELECT 'w' AS workoutId,1 AS position,1 AS block,
                      'Press' AS movement,8 AS reps,NULL AS seconds,NULL AS side,NULL AS modes,
                      NULL AS weightPercentage,0 AS warmUp,'press' AS catalogKey,'name' AS matchMethod
                """.trimIndent())
            } finally {
                c.close()
            }
            val library = ProgramLibrary(file)
            val press = Exercise("local", "Press", "Chest", catalogKey = "press")
            assertEquals("local", library.sets("w", listOf(press)).single().exerciseId)
            assertEquals(null, library.sets("w", listOf(press.copy(catalogKey = null))).single().exerciseId)
            assertEquals(null, library.sets("w", listOf(press, press.copy(id = "other"))).single().exerciseId)
        } finally {
            file.delete()
        }
    }

    @Test
    fun legacyImportUpgradesInPlaceAndLeavesAnEditedSlotAlone() = checkUpgrade(legacy = true)

    @Test
    fun previouslyEnrolledSetsRegroupWithoutChangingEditedWorkouts() = checkUpgrade(legacy = false)

    private fun checkUpgrade(legacy: Boolean) = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("program-upgrade").toFile()
        val db = SwonalDatabase(File(root, "local.db").absolutePath)
        try {
            val user = db.createUser("Lifter")
            db.createExercise("Press", "Chest")
            db.withTx { it.execSQL("UPDATE exercises SET catalog_key='press' WHERE name='Press'") }
            val catalog = BundledSQLiteDriver().open(File(root, "program-library.db").absolutePath)
            try {
                catalog.execSQL("PRAGMA user_version=3")
                catalog.execSQL("""
                    CREATE VIEW program_summary AS SELECT 'p' id,'Strength' name,'Beginner' level,'' description,
                    1 weeks,2 workoutsPerWeek,2 workouts,NULL coaches,NULL trainingType,NULL goals,NULL maxSeconds,
                    NULL equipment,NULL regions
                """.trimIndent())
                catalog.execSQL("CREATE TABLE program_cadence(program_id TEXT,weekday INTEGER)")
                catalog.execSQL("""
                    CREATE VIEW program_workouts AS SELECT 'p' program_id,1 number,1 week,1 day,'w' workout_id,
                    'Press' title,60 duration_seconds UNION ALL SELECT 'p',2,1,2,'w','Press',60
                """.trimIndent())
                catalog.execSQL("""
                    CREATE VIEW set_details AS SELECT 'w' workoutId,1 position,1 block,'Press' movement,
                    8 reps,NULL seconds,NULL side,'eccentric, spotter' modes,84 weightPercentage,
                    0 warmUp,'press' catalogKey,'name' matchMethod
                    UNION ALL SELECT 'w',2,1,'Rest',NULL,45,NULL,NULL,NULL,0,NULL,'rest'
                    UNION ALL SELECT 'w',3,1,'Press',6,NULL,NULL,'eccentric, spotter',95,0,'press','name'
                """.trimIndent())
            } finally {
                catalog.close()
            }
            val plan = db.enrollLibraryProgram(user.id, "p")
            assertEquals(plan.weeks.first().first(), plan.nextActiveTemplateId())
            val ids = plan.weeks.single()
            val original = db.getTemplateById(ids.first())!!.blocks
            val item = original.single().items.single()
            assertEquals(listOf(8, 6), item.setTargets?.map { it.reps })
            val first = item.copy(sets = 1, setTargets = null)
            val second = first.copy(targetReps = 6, programLoadPct = 95.0)
            for ((i, id) in ids.withIndex()) {
                // Before grouping, a rest placed each set in a separate block.
                val blocks = listOf(first, second).mapIndexed { n, set ->
                    val old = if (legacy) set.copy(mode = "standard", modifierPct = 0,
                        autoWeight = false, sourceSet = null, programLoadPct = null) else set
                    val saved = if (i == 1 && n == 1) old.copy(targetReps = 15) else old
                    original.single().copy(restSeconds = if (n == 0) 45 else 0, items = listOf(saved))
                }
                db.withTx { c ->
                    c.prepare("UPDATE workout_templates SET blocks_json=?, native_blocks_json=NULL WHERE id=?").useStmt { s ->
                        s.bindText(1, com.swonal.kiosk.model.SwonalJson.encodeToString(blocks))
                        s.bindText(2, id)
                        s.step()
                    }
                }
            }
            repeat(2) { db.upgradeLibrarySlots(db.listTemplates()) }
            assertEquals(original, db.getTemplateById(ids.first())!!.blocks)
            assertEquals(listOf(45, 0), Units.flattenTemplateBlocks(original).map { it.restSeconds })
            val edited = db.getTemplateById(ids.last())!!.blocks
            assertEquals(listOf(8, 15), edited.map { it.items.single().targetReps })
            assertEquals(plan, db.listPrograms(user.id).single())
            db.changeProgram(ProgramChange(user.id, plan.id, "leave"))
            val left = db.enrollLibraryProgram(user.id, "p")
            assertEquals("left", left.state.status)
            assertEquals(null, left.nextActiveTemplateId())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    /**
     * A library program writes left and right as their own sets. Its one-side moves are saved with perSide off,
     * so no app splits them again; a program enrolled before that gets it in place, an edited workout keeps its own.
     */
    @Test
    fun libraryOneSideMovesAreNeverDoubled() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("program-sides").toFile()
        val db = SwonalDatabase(File(root, "local.db").absolutePath)
        try {
            val user = db.createUser("Lifter")
            db.createExercise("Pallof", "Core")
            db.withTx { it.execSQL("UPDATE exercises SET catalog_key='pallof', unilateral=1, sides='one-side' WHERE name='Pallof'") }
            val catalog = BundledSQLiteDriver().open(File(root, "program-library.db").absolutePath)
            try {
                catalog.execSQL("PRAGMA user_version=3")
                catalog.execSQL("""
                    CREATE VIEW program_summary AS SELECT 'p' id,'Strength' name,'Beginner' level,'' description,
                    1 weeks,1 workoutsPerWeek,1 workouts,NULL coaches,NULL trainingType,NULL goals,NULL maxSeconds,
                    NULL equipment,NULL regions
                """.trimIndent())
                catalog.execSQL("CREATE TABLE program_cadence(program_id TEXT,weekday INTEGER)")
                catalog.execSQL("""
                    CREATE VIEW program_workouts AS SELECT 'p' program_id,1 number,1 week,1 day,'w' workout_id,
                    'Core' title,60 duration_seconds
                """.trimIndent())
                catalog.execSQL("""
                    CREATE VIEW set_details AS SELECT 'w' workoutId,1 position,1 block,'Pallof' movement,
                    8 reps,NULL seconds,'left' side,NULL modes,70 weightPercentage,
                    0 warmUp,'pallof' catalogKey,'name' matchMethod
                    UNION ALL SELECT 'w',2,1,'Pallof',8,NULL,'right',NULL,70,0,'pallof','name'
                """.trimIndent())
            } finally {
                catalog.close()
            }
            val id = db.enrollLibraryProgram(user.id, "p").weeks.single().single()
            val blocks = db.getTemplateById(id)!!.blocks
            assertTrue(blocks.flatMap { it.items }.all { it.perSide == false }, "$blocks")
            val oneSide = { _: String -> true }
            assertEquals(listOf(null, null), Units.flattenTemplateBlocks(blocks, oneSide).map { it.side })
            // Each step says which side its row was for (display only: still one step per row).
            assertEquals(listOf("left", "right"), Units.flattenTemplateBlocks(blocks, oneSide).map { it.programSide })

            // As enrolled before per-side existed: the same slots without the field, still not doubled, then upgraded.
            val before = blocks.map { b -> b.copy(items = b.items.map { it.copy(perSide = null) }) }
            assertEquals(2, Units.flattenTemplateBlocks(before, oneSide).size)
            suspend fun store(b: List<com.swonal.kiosk.model.WorkoutBlock>) = db.withTx { c ->
                c.prepare("UPDATE workout_templates SET blocks_json='[]', native_blocks_json=? WHERE id=?").useStmt { s ->
                    s.bindText(1, com.swonal.kiosk.model.SwonalJson.encodeToString(b))
                    s.bindText(2, id)
                    s.step()
                }
            }
            store(before)
            db.upgradeLibrarySlots(db.listTemplates())
            assertEquals(blocks, db.getTemplateById(id)!!.blocks)
            // Enrolled before the row's side was kept (with perSide, and from before it): it is filled in.
            for (old in listOf(blocks, before)) {
                store(old.map { b -> b.copy(items = b.items.map { it.copy(programSide = null) }) })
                db.upgradeLibrarySlots(db.listTemplates())
                // Only the side is added: a program's prescription keeps its stored perSide.
                assertEquals(old, db.getTemplateById(id)!!.blocks)
            }
            val edited = before.map { b -> b.copy(items = b.items.map { it.copy(targetReps = 15, programSide = null) }) }
            store(edited)
            db.upgradeLibrarySlots(db.listTemplates())
            assertEquals(edited, db.getTemplateById(id)!!.blocks)
            assertEquals(2, Units.flattenTemplateBlocks(edited, oneSide).size)
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    /**
     * Slots as a real program leaves them: sets compacted into one item with per-set targets, a left and right
     * move that isn't marked one-side, and perSide either false (enrolled here) or absent (enrolled before it
     * existed, or on the server). The upgrade adds the row sides and nothing else, and writes nothing otherwise.
     */
    @Test
    fun startedProgramsGetOnlyTheirRowSides() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("program-row-sides").toFile()
        val db = SwonalDatabase(File(root, "local.db").absolutePath)
        fun rows(sided: Boolean) = listOf("pallof left", "pallof left", "pallof right", "pallof right",
            "curl left", "curl right", "press -", "press -").mapIndexed { i, row ->
            val (key, side) = row.split(" ")
            val sideSql = if (sided && side != "-") "'$side'" else "NULL"
            "SELECT 'w' workoutId,${i + 1} position,1 block,'$key' movement,8 reps,NULL seconds,$sideSql side," +
                "NULL modes,70 weightPercentage,0 warmUp,'$key' catalogKey,'name' matchMethod"
        }.joinToString(" UNION ALL ")
        fun catalog(sided: Boolean) {
            val c = BundledSQLiteDriver().open(File(root, "program-library.db").absolutePath)
            try {
                c.execSQL("PRAGMA user_version=3")
                c.execSQL("DROP VIEW IF EXISTS set_details")
                c.execSQL("""CREATE VIEW IF NOT EXISTS program_summary AS SELECT 'p' id,'Strength' name,'Beginner' level,
                    '' description,1 weeks,1 workoutsPerWeek,1 workouts,NULL coaches,NULL trainingType,NULL goals,
                    NULL maxSeconds,NULL equipment,NULL regions""")
                c.execSQL("CREATE TABLE IF NOT EXISTS program_cadence(program_id TEXT,weekday INTEGER)")
                c.execSQL("""CREATE VIEW IF NOT EXISTS program_workouts AS SELECT 'p' program_id,1 number,1 week,1 day,
                    'w' workout_id,'Core' title,60 duration_seconds""")
                c.execSQL("CREATE VIEW set_details AS ${rows(sided)}")
            } finally {
                c.close()
            }
        }
        try {
            for ((key, sides) in listOf("pallof" to "one-side", "curl" to "together", "press" to "together")) {
                db.createExercise("Move $key", "Core")
                db.withTx { it.execSQL("UPDATE exercises SET catalog_key='$key', sides='$sides' WHERE name='Move $key'") }
            }
            val json = com.swonal.kiosk.model.SwonalJson
            // The server leaves out what is null.
            val serverJson = kotlinx.serialization.json.Json(json) { explicitNulls = false }
            fun List<com.swonal.kiosk.model.WorkoutBlock>.items(
                change: (com.swonal.kiosk.model.WorkoutBlockItem) -> com.swonal.kiosk.model.WorkoutBlockItem
            ) = map { b -> b.copy(items = b.items.map(change)) }
            suspend fun store(id: String, text: String) = db.withTx { c ->
                db.setSettingUnlocked(c, SETTING_ROW_SIDES_CHECKED, "[]") // each shape: a plan not checked yet
                c.prepare("UPDATE workout_templates SET blocks_json='[]', native_blocks_json=?, updated_at_ms=1 WHERE id=?").useStmt { s ->
                    s.bindText(1, text)
                    s.bindText(2, id)
                    s.step()
                }
            }
            suspend fun stored(id: String) = db.withDb { c ->
                c.prepare("SELECT native_blocks_json, updated_at_ms FROM workout_templates WHERE id=?").useStmt { s ->
                    s.bindText(1, id)
                    s.step()
                    s.getText(0) to s.getLong(1)
                }
            }
            suspend fun upgrade() = db.upgradeLibrarySlots(db.listTemplates())

            catalog(sided = true)
            val id = db.enrollLibraryProgram(db.createUser("Lifter").id, "p").weeks.single().single()
            val blocks = db.getTemplateById(id)!!.blocks
            val items = blocks.flatMap { it.items }
            assertEquals(listOf(2, 2, 1, 1, 2), items.map { it.sets })
            assertEquals(listOf(false, false, null, null, null), items.map { it.perSide })
            assertEquals(listOf("left", "right", "left", "right", null), items.map { it.programSide })
            val here = blocks.items { it.copy(programSide = null) }
            val older = here.items { it.copy(perSide = null) }
            for ((text, upgraded) in listOf(
                json.encodeToString(here) to blocks,
                json.encodeToString(older) to blocks.items { it.copy(perSide = null) },
                serverJson.encodeToString(older) to blocks.items { it.copy(perSide = null) }
            )) {
                store(id, text)
                upgrade()
                assertEquals(upgraded, db.getTemplateById(id)!!.blocks, text)
                val once = stored(id)
                upgrade()
                assertEquals(once, stored(id))
            }

            // Back from a server that already filled the sides in: nothing to do.
            store(id, serverJson.encodeToString(blocks))
            upgrade()
            assertEquals(serverJson.encodeToString(blocks) to 1L, stored(id))

            // Edited by the lifter: left exactly as it is.
            for (edited in listOf(
                here.items { item -> item.copy(setTargets = item.setTargets?.map { it.copy(reps = 15) }) },
                older.items { item -> item.copy(setTargets = item.setTargets?.map { it.copy(reps = 15) }) },
                here.items { it.copy(perSide = true) }
            )) {
                val text = json.encodeToString(edited)
                store(id, text)
                upgrade()
                assertEquals(text to 1L, stored(id))
            }

            // A program whose rows have no side is read, never rewritten, whichever shape it is in.
            catalog(sided = false)
            val other = db.enrollLibraryProgram(db.createUser("Other").id, "p").weeks.single().single()
            val plain = db.getTemplateById(other)!!.blocks
            assertTrue(plain.flatMap { it.items }.all { it.programSide == null })
            for (text in listOf(json.encodeToString(plain), json.encodeToString(plain.items { it.copy(perSide = null) }),
                serverJson.encodeToString(plain.items { it.copy(perSide = null) }))) {
                store(other, text)
                upgrade()
                assertEquals(text to 1L, stored(other))
            }
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    /**
     * A start reads the library for a program's row sides once. Whether it was read shows in a slot stripped of
     * its sides: a read fills them back in.
     */
    @Test
    fun aProgramIsCheckedForRowSidesOnce() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("program-sides-once").toFile()
        val db = SwonalDatabase(File(root, "local.db").absolutePath)
        // Program p runs workout w, q runs z. Reading a broken workout fails (SQLite's abs overflows).
        fun catalog(programs: List<String> = listOf("p", "q"), broken: String? = null) {
            val c = BundledSQLiteDriver().open(File(root, "program-library.db").absolutePath)
            try {
                c.execSQL("PRAGMA user_version=3")
                for (view in listOf("program_summary", "program_workouts", "set_details")) c.execSQL("DROP VIEW IF EXISTS $view")
                c.execSQL("CREATE TABLE IF NOT EXISTS program_cadence(program_id TEXT,weekday INTEGER)")
                c.execSQL("CREATE TABLE IF NOT EXISTS overflow AS SELECT -9223372036854775807 - 1 AS n")
                c.execSQL("CREATE VIEW program_summary AS " + programs.joinToString(" UNION ALL ") {
                    "SELECT '$it' id,'Program $it' name,'Beginner' level,'' description,1 weeks,1 workoutsPerWeek," +
                        "1 workouts,NULL coaches,NULL trainingType,NULL goals,NULL maxSeconds,NULL equipment,NULL regions"
                })
                val workouts = programs.map { it to if (it == "p") "w" else "z" }
                c.execSQL("CREATE VIEW program_workouts AS " + workouts.joinToString(" UNION ALL ") { (p, w) ->
                    "SELECT '$p' program_id,1 number,1 week,1 day,'$w' workout_id,'Core' title,60 duration_seconds"
                })
                c.execSQL("CREATE VIEW set_details AS " + listOf("w", "z").flatMap { w ->
                    listOf("left", "left", "right", "right").mapIndexed { i, side ->
                        "SELECT '$w' workoutId,${i + 1} position,1 block,'Pallof' movement," +
                            "${if (w == broken) "abs(n)" else "8"} reps,NULL seconds,'$side' side,NULL modes," +
                            "70 weightPercentage,0 warmUp,'pallof' catalogKey,'name' matchMethod" +
                            if (w == broken) " FROM overflow" else ""
                    }
                }.joinToString(" UNION ALL "))
            } finally {
                c.close()
            }
        }
        try {
            db.createExercise("Pallof", "Core")
            db.withTx { it.execSQL("UPDATE exercises SET catalog_key='pallof', sides='one-side' WHERE name='Pallof'") }
            catalog()
            suspend fun enroll(name: String, program: String): Pair<String, String> {
                val plan = db.enrollLibraryProgram(db.createUser(name).id, program)
                return plan.id to plan.weeks.single().single()
            }
            suspend fun strip(slot: String) {
                val blocks = db.getTemplateById(slot)!!.blocks
                    .map { b -> b.copy(items = b.items.map { it.copy(programSide = null) }) }
                db.withTx { c ->
                    c.prepare("UPDATE workout_templates SET blocks_json='[]', native_blocks_json=? WHERE id=?").useStmt { s ->
                        s.bindText(1, com.swonal.kiosk.model.SwonalJson.encodeToString(blocks))
                        s.bindText(2, slot)
                        s.step()
                    }
                }
            }
            suspend fun sides(slot: String) = db.getTemplateById(slot)!!.blocks.flatMap { it.items }.map { it.programSide }
            suspend fun checked(): Set<String> = db.getSetting(SETTING_ROW_SIDES_CHECKED)
                ?.let { com.swonal.kiosk.model.SwonalJson.decodeFromString<Set<String>>(it) }.orEmpty()
            suspend fun start() = db.upgradeLibrarySlots(db.listTemplates())
            val filled = listOf<String?>("left", "right")
            val none = listOf<String?>(null, null)

            val (p, pSlot) = enroll("A", "p")
            strip(pSlot)
            start()
            assertEquals(filled, sides(pSlot))
            assertEquals(setOf(p), checked())
            strip(pSlot)
            start()
            assertEquals(none, sides(pSlot), "a checked program is not read again")

            // One that arrives later is checked once; the first is still left alone.
            val (q, qSlot) = enroll("B", "q")
            strip(qSlot)
            start()
            assertEquals(filled, sides(qSlot))
            assertEquals(none, sides(pSlot))
            assertEquals(setOf(p, q), checked())

            // An unreadable note means check again, and ids of programs that are gone are dropped.
            db.setSetting(SETTING_ROW_SIDES_CHECKED, "not json")
            start()
            assertEquals(filled, sides(pSlot))
            db.setSetting(SETTING_ROW_SIDES_CHECKED, """["gone","$q"]""")
            strip(pSlot)
            start()
            assertEquals(setOf(p, q), checked())

            // A failure leaves that program unchecked and doesn't stop the other one.
            for ((workout, bad, good) in listOf(Triple("w", p to pSlot, q to qSlot), Triple("z", q to qSlot, p to pSlot))) {
                db.deleteSetting(SETTING_ROW_SIDES_CHECKED)
                strip(pSlot)
                strip(qSlot)
                catalog(broken = workout)
                start()
                assertEquals(none, sides(bad.second))
                assertEquals(filled, sides(good.second))
                assertEquals(setOf(good.first), checked())
                catalog()
                start()
                assertEquals(filled, sides(bad.second))
                assertEquals(setOf(p, q), checked())
            }

            // A program the library doesn't have, or a library that can't be read, marks nothing.
            db.deleteSetting(SETTING_ROW_SIDES_CHECKED)
            strip(qSlot)
            catalog(programs = listOf("p"))
            start()
            assertFalse(q in checked())
            db.deleteSetting(SETTING_ROW_SIDES_CHECKED)
            assertTrue(File(root, "program-library.db").delete())
            strip(pSlot)
            start()
            assertEquals(emptySet<String>(), checked())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    /**
     * A workout that can't be converted (its exercise was deleted) skips only its own slot, and the program still
     * counts as checked. One that can't be read skips its slot too, but leaves the program to be checked again.
     */
    @Test
    fun oneBadWorkoutDoesNotHoldBackTheOthers() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("program-bad-workout").toFile()
        val db = SwonalDatabase(File(root, "local.db").absolutePath)
        // Program p runs "early" (Curl) then "late" (Pallof); q runs "late".
        fun catalog(unreadable: Boolean = false) {
            val c = BundledSQLiteDriver().open(File(root, "program-library.db").absolutePath)
            try {
                c.execSQL("PRAGMA user_version=3")
                for (view in listOf("program_summary", "program_workouts", "set_details")) c.execSQL("DROP VIEW IF EXISTS $view")
                c.execSQL("CREATE TABLE IF NOT EXISTS program_cadence(program_id TEXT,weekday INTEGER)")
                c.execSQL("CREATE TABLE IF NOT EXISTS overflow AS SELECT -9223372036854775807 - 1 AS n")
                c.execSQL("CREATE VIEW program_summary AS " + listOf("p" to 2, "q" to 1).joinToString(" UNION ALL ") { (p, n) ->
                    "SELECT '$p' id,'Program $p' name,'Beginner' level,'' description,1 weeks,$n workoutsPerWeek," +
                        "$n workouts,NULL coaches,NULL trainingType,NULL goals,NULL maxSeconds,NULL equipment,NULL regions"
                })
                c.execSQL("CREATE VIEW program_workouts AS " + listOf(Triple("p", 1, "early"), Triple("p", 2, "late"),
                    Triple("q", 1, "late")).joinToString(" UNION ALL ") { (p, n, w) ->
                    "SELECT '$p' program_id,$n number,1 week,$n day,'$w' workout_id,'Core' title,60 duration_seconds"
                })
                c.execSQL("CREATE VIEW set_details AS " + listOf("early" to "curl", "late" to "pallof").flatMap { (w, key) ->
                    val bad = unreadable && w == "early"
                    listOf("left", "left", "right", "right").mapIndexed { i, side ->
                        "SELECT '$w' workoutId,${i + 1} position,1 block,'$key' movement,${if (bad) "abs(n)" else "8"} reps," +
                            "NULL seconds,'$side' side,NULL modes,70 weightPercentage,0 warmUp,'$key' catalogKey," +
                            "'name' matchMethod" + if (bad) " FROM overflow" else ""
                    }
                }.joinToString(" UNION ALL "))
            } finally {
                c.close()
            }
        }
        try {
            for (key in listOf("curl", "pallof")) {
                db.createExercise("Move $key", "Core")
                db.withTx { it.execSQL("UPDATE exercises SET catalog_key='$key', sides='one-side' WHERE name='Move $key'") }
            }
            catalog()
            val p = db.enrollLibraryProgram(db.createUser("A").id, "p")
            val q = db.enrollLibraryProgram(db.createUser("B").id, "q")
            val (early, late) = p.weeks.single()
            val other = q.weeks.single().single()
            suspend fun strip(slot: String) {
                val blocks = db.getTemplateById(slot)!!.blocks
                    .map { b -> b.copy(items = b.items.map { it.copy(programSide = null) }) }
                db.withTx { c ->
                    c.prepare("UPDATE workout_templates SET blocks_json='[]', native_blocks_json=? WHERE id=?").useStmt { s ->
                        s.bindText(1, com.swonal.kiosk.model.SwonalJson.encodeToString(blocks))
                        s.bindText(2, slot)
                        s.step()
                    }
                }
            }
            suspend fun sided(slot: String) = db.getTemplateById(slot)!!.blocks.flatMap { it.items }.all { it.programSide != null }
            suspend fun checked(): Set<String> = db.getSetting(SETTING_ROW_SIDES_CHECKED)
                ?.let { com.swonal.kiosk.model.SwonalJson.decodeFromString<Set<String>>(it) }.orEmpty()
            suspend fun start() = db.upgradeLibrarySlots(db.listTemplates())
            suspend fun unchecked() {
                db.deleteSetting(SETTING_ROW_SIDES_CHECKED)
                for (slot in listOf(early, late, other)) strip(slot)
            }

            // The early workout can't be read: the later one and the other program still get their sides.
            unchecked()
            catalog(unreadable = true)
            start()
            assertFalse(sided(early))
            assertTrue(sided(late))
            assertTrue(sided(other))
            assertEquals(setOf(q.id), checked())
            catalog()
            start()
            assertTrue(sided(early))
            assertEquals(setOf(p.id, q.id), checked())

            // Its exercise is deleted: it stays that way, so the program counts as checked.
            unchecked()
            db.withTx { it.execSQL("UPDATE exercises SET deleted_at_ms=1 WHERE catalog_key='curl'") }
            start()
            assertFalse(sided(early))
            assertTrue(sided(late))
            assertTrue(sided(other))
            assertEquals(setOf(p.id, q.id), checked())
            strip(late)
            start()
            assertFalse(sided(late), "not read again")
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun orderedWeeksSurviveSyncAndRestore() = runBlocking {
        val db = SwonalDatabase(":memory:")
        val replica = SwonalDatabase(":memory:")
        try {
            val user = db.createUser("Lifter")
            val routine = db.createTemplate(user.id, "Upper", null, emptyList())
            val week = listOf(routine.id)
            val input = TrainingProgram(user.id, "Build", listOf(week, week))
            val other = db.createUser("Other")
            assertTrue(runCatching { db.createProgram(input.copy(userId = other.id)) }.isFailure)
            assertTrue(runCatching { db.createProgram(input.copy(weeks = listOf(emptyList()))) }.isFailure)
            val plan = db.createProgram(input)
            val push = db.collectSyncPushRequest()
            assertEquals(listOf(plan), push.programs)
            db.markPushedClean(push)
            assertTrue(db.collectSyncPushRequest().programs.isEmpty())
            val bundle = db.exportRestoreBundle()
            val pull = SyncPullResponse(users = bundle.users, templates = bundle.templates, programs = bundle.programs)
            repeat(2) { replica.applyPulledSync(pull) }
            assertEquals(listOf(plan), replica.listPrograms(user.id))
            // A restored plan is clean but still belongs in the first push to a new server.
            assertTrue(replica.collectSyncPushRequest().programs.isEmpty())
            replica.markAllLocalDataDirtyForInitialPush()
            assertEquals(listOf(plan), replica.collectSyncPushRequest().programs)
            val remote = SyncPullResponse(users = bundle.users.filter { it.id == other.id })
            db.applyPulledSync(remote, preferRemoteOnInitialImport = true)
            assertEquals(listOf(routine.id), db.collectSyncPushRequest().templates.map { it.id })
            val session = db.createSession(user.id, routine.id)
            db.markSessionCompleted(session.id)
            assertEquals(0, db.listPrograms(user.id).single().completed)
            val exercise = db.createExercise("Press", "Chest")
            db.withTx { c ->
                c.prepare("""
                    INSERT INTO set_logs(id,session_id,exercise_id,set_number,weight_lb,reps_completed,volume_lb,timestamp,updated_at_ms)
                    VALUES('s',?,?,1,20,5,100,'2026-01-01T00:00:00.000Z',1)
                """.trimIndent()).useStmt { s ->
                    s.bindText(1, session.id)
                    s.bindText(2, exercise.id)
                    s.step()
                }
            }
            assertEquals(1, db.listPrograms(user.id).single().completed)
            assertEquals(listOf("Press"), db.listPrograms(user.id).single().history.single().exercises)

            // A second peer opened the same routine earlier without seeing the local program.
            val id = java.util.UUID.randomUUID().toString()
            val start = plan.createdAtMs - 1000
            val peer = plan.copy(id = id, createdAtMs = start, run = ProgramRun(id, start))
            db.applyPulledSync(SyncPullResponse(programs = listOf(peer)))
            val combined = db.listPrograms(user.id)
            assertEquals(listOf(1, 0), combined.map { it.completed })
            assertEquals("paused", combined.last().state.status)
            assertTrue(combined.last().state.activeAt(start))
            db.changeProgram(ProgramChange(user.id, plan.id, "pause"))
            assertTrue(db.listPrograms(user.id).none { it.state.status == "active" })
            val resumed = db.changeProgram(ProgramChange(user.id, id, "resume"))
            assertEquals("active", resumed.state.status)
            assertEquals(0, resumed.completed)
        } finally {
            db.close()
            replica.close()
        }
    }
}
