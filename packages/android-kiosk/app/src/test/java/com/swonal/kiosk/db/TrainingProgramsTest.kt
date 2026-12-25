package com.swonal.kiosk.db

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.swonal.kiosk.model.Exercise
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.ExerciseSettingsPolicy
import com.swonal.kiosk.model.Units
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.Assertions.assertEquals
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
            val invalidLoad = item.copy(setTargets = listOf(com.swonal.kiosk.model.SetTarget(programLoadPct = 200.0),
                com.swonal.kiosk.model.SetTarget(reps = 6)))
            assertTrue(Units.flattenTemplateBlocks(listOf(com.swonal.kiosk.model.WorkoutBlock(items = listOf(invalidLoad)))).isEmpty())
            assertTrue(db.listTemplates(user.id).isEmpty())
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
            val edited = before.map { b -> b.copy(items = b.items.map { it.copy(targetReps = 15) }) }
            store(edited)
            db.upgradeLibrarySlots(db.listTemplates())
            assertEquals(edited, db.getTemplateById(id)!!.blocks)
            assertEquals(2, Units.flattenTemplateBlocks(edited, oneSide).size)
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
