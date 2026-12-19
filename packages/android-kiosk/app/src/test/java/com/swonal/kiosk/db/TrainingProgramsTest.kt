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
    fun legacyImportUpgradesInPlaceAndLeavesAnEditedSlotAlone() = runBlocking {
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
                """.trimIndent())
            } finally {
                catalog.close()
            }
            val plan = db.enrollLibraryProgram(user.id, "p")
            assertEquals(plan.weeks.first().first(), plan.nextActiveTemplateId())
            val ids = plan.weeks.single()
            val original = db.getTemplateById(ids.first())!!.blocks
            val old = original.single().items.single().copy(mode = "standard", modifierPct = 0,
                autoWeight = false, sourceSet = null, programLoadPct = null)
            for ((i, id) in ids.withIndex()) {
                val blocks = listOf(original.single().copy(items = listOf(old.copy(targetWeightLb = if (i == 0) 5.0 else 15.0))))
                db.withTx { c ->
                    c.prepare("UPDATE workout_templates SET blocks_json=? WHERE id=?").useStmt { s ->
                        s.bindText(1, com.swonal.kiosk.model.SwonalJson.encodeToString(blocks))
                        s.bindText(2, id)
                        s.step()
                    }
                }
            }
            repeat(2) { db.upgradeLibrarySlots(db.listTemplates()) }
            assertEquals(original, db.getTemplateById(ids.first())!!.blocks)
            assertEquals(15.0, db.getTemplateById(ids.last())!!.blocks.single().items.single().targetWeightLb)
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
