package com.swonal.kiosk.engine

import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.ExerciseFields
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class FinishWorkoutInterstitialTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var db: SwonalDatabase
    private lateinit var engine: LocalWorkoutEngine
    private val events = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        val dbFile = tempDir.resolve("swonal_interstitial_test.db").toFile()
        db = SwonalDatabase(dbFile.absolutePath)
        events.clear()
        engine = LocalWorkoutEngine(
            db = db,
            onSessionEvent = { type, _ -> events += type }
        )
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private suspend fun seedAndCreateRoutine(): Triple<String, String, String> {
        val seedFile = File("src/main/assets/seed/seed_catalog.json")
        val catalog = com.swonal.kiosk.db.ExerciseCatalog.load(
            File("../../catalog/exercises.json").readText(),
            File("../../catalog/legacy-seed.json").readText()
        )
        engine.initialize(seedFile.readText(), includeDemoUsersAndRoutines = false, catalog = catalog)
        val user = engine.createUser("Interstitial Lifter", "#00F0FF")
        val userId = user.id
        engine.setActiveUser(userId)
        val exerciseId = db.listExercises().first().id
        val tpl = engine.createTemplate(
            userId = userId,
            name = "Push Day",
            description = null,
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(
                        WorkoutBlockItem(
                            exerciseId = exerciseId,
                            sets = 4,
                            targetReps = 10,
                            mode = "standard",
                            modifierPct = 0,
                            targetWeightLb = 40.0
                        )
                    )
                )
            )
        )
        return Triple(userId, exerciseId, tpl.id)
    }

    @Test
    fun `save workout completes session and emits workout_completed`() = runBlocking {
        val (userId, exerciseId, templateId) = seedAndCreateRoutine()
        val session = engine.createSession(userId, templateId)
        engine.logSet(
            sessionId = session.id,
            exerciseId = exerciseId,
            setNumber = 1,
            mode = "standard",
            modifierPct = 0,
            weightLb = 45.0,
            repsCompleted = 10
        )

        val completed = engine.completeSession(session.id)
        assertNotNull(completed)
        assertNotNull(completed!!.completedAt)
        assertEquals(1, completed.setLogs.size)
        assertNull(engine.getSessionState().activeSessionId)
        assertTrue("workout_completed" in events)
        assertTrue(engine.listSessions(userId).any { it.id == session.id })
    }

    @Test
    fun `resume later pauses session preserving step and logged sets then resume restores it`() = runBlocking {
        val (userId, exerciseId, templateId) = seedAndCreateRoutine()
        val session = engine.createSession(userId, templateId)
        engine.logSet(
            sessionId = session.id,
            exerciseId = exerciseId,
            setNumber = 1,
            mode = "standard",
            modifierPct = 0,
            weightLb = 50.0,
            repsCompleted = 8
        )

        val pausedPair = engine.pauseSession(session.id, stepIndex = 2, exerciseId = exerciseId)
        assertNotNull(pausedPair)
        val (pausedSession, summary) = pausedPair!!
        assertNotNull(pausedSession.pausedAt)
        assertEquals(2, pausedSession.pausedStepIndex)
        assertNull(pausedSession.completedAt)
        assertNull(engine.getSessionState().activeSessionId)
        assertNotNull(summary)
        assertEquals(session.id, summary!!.sessionId)
        assertEquals(2, summary.stepIndex)
        assertEquals(4, summary.totalSteps)
        assertEquals(1, summary.setsLogged)
        assertEquals(session.id, engine.getSessionState().pausedWorkout?.sessionId)
        assertFalse("workout_completed" in events)

        // Refreshing paused workout for the user still finds it persisted in SQLite
        engine.setPausedWorkout(null)
        engine.refreshPausedWorkout(userId)
        assertEquals(session.id, engine.getSessionState().pausedWorkout?.sessionId)
        assertEquals(2, engine.getSessionState().pausedWorkout?.stepIndex)

        // Resume restores activeSessionId, stepIndex, exerciseId, template, and clears pausedWorkout
        val resumed = engine.resumeSession(session.id)
        assertNotNull(resumed)
        assertEquals(session.id, resumed!!.session.id)
        assertNull(resumed.session.pausedAt)
        assertEquals(2, resumed.stepIndex)
        assertEquals(exerciseId, resumed.exerciseId)
        assertEquals(templateId, resumed.template?.id)
        assertEquals(1, resumed.session.setLogs.size)
        assertEquals(session.id, engine.getSessionState().activeSessionId)
        assertNull(engine.getSessionState().pausedWorkout)
    }

    @Test
    fun `discard workout soft-deletes session and sets without polluting history or PRs`() = runBlocking {
        val (userId, exerciseId, templateId) = seedAndCreateRoutine()
        val session = engine.createSession(userId, templateId)
        engine.logSet(
            sessionId = session.id,
            exerciseId = exerciseId,
            setNumber = 1,
            mode = "standard",
            modifierPct = 0,
            weightLb = 120.0,
            repsCompleted = 10
        )
        assertTrue(engine.getPrs(userId).any { it.exerciseId == exerciseId })

        val discarded = engine.discardSession(session.id)
        assertTrue(discarded)
        assertNull(engine.getSessionState().activeSessionId)
        assertNull(engine.getSessionState().pausedWorkout)
        assertFalse("workout_completed" in events)
        assertFalse(engine.listSessions(userId).any { it.id == session.id })
        // PR derived from the discarded session's set is removed
        assertFalse(engine.getPrs(userId).any { it.exerciseId == exerciseId })
    }

    @Test
    fun `native template blocks in native_blocks_json are preserved on pause summary and resume`() = runBlocking {
        val (userId, exerciseId, _) = seedAndCreateRoutine()
        val nativeTpl = engine.createTemplate(
            userId = userId,
            name = "Native Program Day",
            description = null,
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(
                        WorkoutBlockItem(
                            exerciseId = exerciseId,
                            sets = 3,
                            targetReps = 8,
                            mode = "standard",
                            modifierPct = 0,
                            targetWeightLb = 50.0,
                            autoWeight = true,
                            programLoadPct = 85.0
                        )
                    )
                )
            )
        )
        val session = engine.createSession(userId, nativeTpl.id)
        val pausedPair = engine.pauseSession(session.id, stepIndex = 1, exerciseId = exerciseId)
        assertNotNull(pausedPair)
        val (_, summary) = pausedPair!!
        assertNotNull(summary)
        assertEquals(3, summary!!.totalSteps)

        val resumed = engine.resumeSession(session.id)
        assertNotNull(resumed)
        val resumedTemplate = resumed!!.template
        assertNotNull(resumedTemplate)
        assertEquals(1, resumedTemplate!!.blocks.size)
        assertEquals(85.0, resumedTemplate.blocks.first().items.first().programLoadPct)
        assertEquals(1, resumed.stepIndex)
    }

    @Test
    fun `discard refuses already-completed session without deleting history or PRs`() = runBlocking {
        val (userId, exerciseId, templateId) = seedAndCreateRoutine()
        val session = engine.createSession(userId, templateId)
        engine.logSet(
            sessionId = session.id,
            exerciseId = exerciseId,
            setNumber = 1,
            mode = "standard",
            modifierPct = 0,
            weightLb = 135.0,
            repsCompleted = 8
        )
        val completed = engine.completeSession(session.id)
        assertNotNull(completed)

        val discarded = engine.discardSession(session.id)
        assertFalse(discarded)
        assertTrue(engine.listSessions(userId).any { it.id == session.id })
        assertTrue(engine.getPrs(userId).any { it.exerciseId == exerciseId })
    }

    @Test
    fun `one-side lookup preserves Side 1 and Side 2 step index on resume`() = runBlocking {
        val (userId, _, _) = seedAndCreateRoutine()
        val exercises = db.listExercises()
        val oneSideExercise = exercises.first { it.sides == ExerciseFields.SIDES_ONE_SIDE }
        val tpl = engine.createTemplate(
            userId = userId,
            name = "Unilateral Day",
            description = null,
            blocks = listOf(
                WorkoutBlock(
                    blockType = "STRAIGHT_SET",
                    restSeconds = 60,
                    items = listOf(
                        WorkoutBlockItem(
                            exerciseId = oneSideExercise.id,
                            sets = 2,
                            targetReps = 10,
                            mode = "standard",
                            modifierPct = 0,
                            targetWeightLb = 25.0
                        )
                    )
                )
            )
        )
        val expectedSteps = Units.flattenTemplateBlocks(tpl.blocks, Units.oneSideLookup(exercises))
        assertEquals(4, expectedSteps.size)
        assertEquals(1, expectedSteps[0].side)
        assertEquals(2, expectedSteps[1].side)
        assertEquals(1, expectedSteps[2].side)
        assertEquals(2, expectedSteps[3].side)

        val session = engine.createSession(userId, tpl.id)
        // Pause on Set 2, Side 2 (index 3, which would be clamped to 1 without oneSideLookup)
        engine.pauseSession(session.id, stepIndex = 3, exerciseId = oneSideExercise.id)
        val pausedSummary = engine.getSessionState().pausedWorkout
        assertNotNull(pausedSummary)
        assertEquals(4, pausedSummary!!.totalSteps)
        val resumed = engine.resumeSession(session.id)
        assertNotNull(resumed)
        assertEquals(3, resumed!!.stepIndex)
        val resumedSteps = Units.flattenTemplateBlocks(resumed.template!!.blocks, Units.oneSideLookup(exercises))
        val clampedIdx = (resumed.stepIndex ?: 0).coerceIn(0, resumedSteps.lastIndex)
        assertEquals(3, clampedIdx)
        assertEquals(2, resumedSteps[clampedIdx].side)
        assertEquals(oneSideExercise.id, resumedSteps[clampedIdx].exerciseId)
    }

    @Test
    fun `checkpoint mismatch rejects resume without consuming updated pause checkpoint`() = runBlocking {
        val (userId, exerciseId, templateId) = seedAndCreateRoutine()
        val session = engine.createSession(userId, templateId)
        engine.pauseSession(session.id, stepIndex = 1, exerciseId = exerciseId)

        val peekedBefore = engine.peekPausedSession(session.id)
        assertNotNull(peekedBefore)
        assertEquals(1, peekedBefore!!.stepIndex)
        assertEquals(1, peekedBefore.checkpoint.stepIndex)

        // Concurrent pause advances the stored checkpoint to step 3
        engine.pauseSession(session.id, stepIndex = 3, exerciseId = exerciseId)

        val staleResult = engine.resumeSessionChecked(
            sessionId = session.id,
            expectedCheckpoint = peekedBefore.checkpoint
        )
        assertTrue(staleResult is SwonalDatabase.ResumeSessionResult.CheckpointChanged)
        assertNull(engine.getSessionState().activeSessionId)

        // Updated checkpoint at step 3 must still be intact and not consumed
        val peekedAfter = engine.peekPausedSession(session.id)
        assertNotNull(peekedAfter)
        assertEquals(3, peekedAfter!!.stepIndex)
        assertNotNull(peekedAfter.checkpoint.pausedAt)

        // Resuming with the current checkpoint succeeds
        val freshResult = engine.resumeSessionChecked(
            sessionId = session.id,
            expectedCheckpoint = peekedAfter.checkpoint
        )
        assertTrue(freshResult is SwonalDatabase.ResumeSessionResult.Resumed)
        assertEquals(3, (freshResult as SwonalDatabase.ResumeSessionResult.Resumed).data.stepIndex)
        assertEquals(session.id, engine.getSessionState().activeSessionId)
    }

    @Test
    fun `best-effort banner refresh failure does not fail resume discard or complete commits`() = runBlocking {
        val completedHookIds = mutableListOf<String>()
        val hookEvents = mutableListOf<String>()
        val testEngine = LocalWorkoutEngine(
            db = db,
            onSessionEvent = { type, _ -> hookEvents += type },
            onSessionCompletedHook = { completed, _ -> completedHookIds += completed.id }
        )
        val (userId, exerciseId, templateId) = seedAndCreateRoutine()
        testEngine.setActiveUser(userId)

        // 1. Resume with failing banner refresh
        val s1 = testEngine.createSession(userId, templateId)
        testEngine.pauseSession(s1.id, stepIndex = 1, exerciseId = exerciseId)
        assertEquals(s1.id, testEngine.getSessionState().pausedWorkout?.sessionId)

        testEngine.latestPausedWorkoutReader = { throw IllegalStateException("simulated banner read failure") }

        val resumed = testEngine.resumeSession(s1.id)
        assertNotNull(resumed)
        assertEquals(s1.id, testEngine.getSessionState().activeSessionId)
        assertNull(testEngine.getSessionState().pausedWorkout)

        // 2. Discard with failing banner refresh
        testEngine.pauseSession(s1.id, stepIndex = 2, exerciseId = exerciseId)
        assertEquals(s1.id, testEngine.getSessionState().pausedWorkout?.sessionId)
        val discarded = testEngine.discardSession(s1.id)
        assertTrue(discarded)
        assertNull(testEngine.getSessionState().activeSessionId)
        assertNull(testEngine.getSessionState().pausedWorkout)

        // 3. Complete with failing banner refresh still cleans up and fires events & completion hook
        val s2 = testEngine.createSession(userId, templateId)
        testEngine.pauseSession(s2.id, stepIndex = 0, exerciseId = exerciseId)
        assertEquals(s2.id, testEngine.getSessionState().pausedWorkout?.sessionId)
        val completed = testEngine.completeSession(s2.id)
        assertNotNull(completed)
        assertNotNull(completed!!.completedAt)
        assertNull(testEngine.getSessionState().activeSessionId)
        assertNull(testEngine.getSessionState().pausedWorkout)
        assertTrue("workout_completed" in hookEvents)
        assertTrue(s2.id in completedHookIds)
    }
}
