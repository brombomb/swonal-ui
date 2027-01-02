package com.swonal.kiosk.engine

import com.swonal.kiosk.db.ExerciseCatalog
import com.swonal.kiosk.db.SwonalDatabase
import com.swonal.kiosk.model.SharedSessionState
import com.swonal.kiosk.model.SwonalJson
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

class ActiveWorkoutSessionStateTest {

    @TempDir
    lateinit var tempDir: Path

    private lateinit var db: SwonalDatabase
    private lateinit var engine: LocalWorkoutEngine

    @BeforeEach
    fun setUp() {
        db = SwonalDatabase(tempDir.resolve("swonal_active_state_test.db").toFile().absolutePath)
        engine = LocalWorkoutEngine(db = db)
    }

    @AfterEach
    fun tearDown() {
        db.close()
    }

    private fun loadSeed(): String = File("src/main/assets/seed/seed_catalog.json").readText()
    private fun loadCatalog() = ExerciseCatalog.load(
        File("../../catalog/exercises.json").readText(),
        File("../../catalog/legacy-seed.json").readText()
    )

    @Test
    fun `exposes active routine, step index, and exercise id through sessionState and getAppState`() = runBlocking {
        engine.initialize(loadSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(daemonConnected = true)
        val user = initial.users.first()
        val template = initial.templates.first()
        val ex1 = initial.exercises[0]
        val ex2 = initial.exercises[1]

        val prepared = engine.prepareSession(user.id, template.id)
        engine.activatePreparedSession(
            prepared = prepared,
            exerciseId = ex1.id,
            templateId = template.id,
            templateName = template.name,
            stepIndex = 0
        )

        val afterStart = engine.getAppState(daemonConnected = true).sessionState
        assertEquals(prepared.session.id, afterStart.activeSessionId)
        assertEquals(ex1.id, afterStart.activeExerciseId)
        assertEquals(template.id, afterStart.activeTemplateId)
        assertEquals(template.name, afterStart.activeTemplateName)
        assertEquals(0, afterStart.activeStepIndex)

        engine.setActiveStep(exerciseId = ex2.id, stepIndex = 2)
        val afterStep = engine.getSessionState()
        assertEquals(prepared.session.id, afterStep.activeSessionId)
        assertEquals(ex2.id, afterStep.activeExerciseId)
        assertEquals(template.id, afterStep.activeTemplateId)
        assertEquals(template.name, afterStep.activeTemplateName)
        assertEquals(2, afterStep.activeStepIndex)

        engine.clearActiveSessionIf(prepared.session.id)
        val afterFinish = engine.getSessionState()
        assertNull(afterFinish.activeSessionId)
        assertNull(afterFinish.activeExerciseId)
        assertNull(afterFinish.activeTemplateId)
        assertNull(afterFinish.activeTemplateName)
        assertNull(afterFinish.activeStepIndex)
    }

    @Test
    fun `takeActiveSessionIf and restoreActiveSession preserve routine metadata on rollback`() = runBlocking {
        engine.initialize(loadSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(daemonConnected = true)
        val user = initial.users.first()
        val template = initial.templates.first()
        val ex = initial.exercises.first()

        val prepared = engine.prepareSession(user.id, template.id)
        engine.activatePreparedSession(
            prepared = prepared,
            exerciseId = ex.id,
            templateId = template.id,
            templateName = template.name,
            stepIndex = 3
        )

        val taken = engine.takeActiveSessionIf(prepared.session.id)
        assertNotNull(taken)
        assertNull(engine.getSessionState().activeTemplateId)
        assertNull(engine.getSessionState().activeStepIndex)

        engine.restoreActiveSession(taken!!)
        val restored = engine.getSessionState()
        assertEquals(prepared.session.id, restored.activeSessionId)
        assertEquals(ex.id, restored.activeExerciseId)
        assertEquals(template.id, restored.activeTemplateId)
        assertEquals(template.name, restored.activeTemplateName)
        assertEquals(3, restored.activeStepIndex)
    }

    @Test
    fun `setActiveWorkoutState clears routine metadata when switching to free lift`() = runBlocking {
        engine.initialize(loadSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(daemonConnected = true)
        val user = initial.users.first()
        val template = initial.templates.first()
        val ex1 = initial.exercises[0]
        val ex2 = initial.exercises[1]

        val prepared = engine.prepareSession(user.id, template.id)
        engine.activatePreparedSession(
            prepared = prepared,
            exerciseId = ex1.id,
            templateId = template.id,
            templateName = template.name,
            stepIndex = 1
        )

        engine.setActiveWorkoutState(
            exerciseId = ex2.id,
            templateId = null,
            templateName = null,
            stepIndex = null
        )
        val freeLift = engine.getSessionState()
        assertEquals(ex2.id, freeLift.activeExerciseId)
        assertNull(freeLift.activeTemplateId)
        assertNull(freeLift.activeTemplateName)
        assertNull(freeLift.activeStepIndex)
    }

    @Test
    fun `restoreActiveSession does not resurrect routine metadata after a newer free-lift switch`() = runBlocking {
        engine.initialize(loadSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(daemonConnected = true)
        val user = initial.users.first()
        val template = initial.templates.first()
        val ex1 = initial.exercises[0]
        val ex2 = initial.exercises[1]

        val prepared = engine.prepareSession(user.id, template.id)
        engine.activatePreparedSession(
            prepared = prepared,
            exerciseId = ex1.id,
            templateId = template.id,
            templateName = template.name,
            stepIndex = 2
        )

        val taken = engine.takeActiveSessionIf(prepared.session.id)
        assertNotNull(taken)

        // Lifter switches to Free Lift while the completion write is in flight.
        engine.setActiveWorkoutState(
            exerciseId = ex2.id,
            templateId = null,
            templateName = null,
            stepIndex = null
        )

        // Completion write fails and restores the session: old routine metadata must NOT come back.
        engine.restoreActiveSession(taken!!)
        val restored = engine.getSessionState()
        assertEquals(prepared.session.id, restored.activeSessionId)
        assertEquals(ex2.id, restored.activeExerciseId)
        assertNull(restored.activeTemplateId)
        assertNull(restored.activeTemplateName)
        assertNull(restored.activeStepIndex)
    }

    @Test
    fun `restoreActiveSession preserves routine identity after a step change during rollback`() = runBlocking {
        engine.initialize(loadSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(daemonConnected = true)
        val user = initial.users.first()
        val template = initial.templates.first()
        val ex1 = initial.exercises[0]
        val ex2 = initial.exercises[1]

        val prepared = engine.prepareSession(user.id, template.id)
        engine.activatePreparedSession(
            prepared = prepared,
            exerciseId = ex1.id,
            templateId = template.id,
            templateName = template.name,
            stepIndex = 1
        )

        val taken = engine.takeActiveSessionIf(prepared.session.id)
        assertNotNull(taken)

        // Lifter taps Next on the Kiosk while the completion write is in flight.
        engine.setActiveStep(
            exerciseId = ex2.id,
            stepIndex = 2,
            templateId = template.id,
            templateName = template.name
        )

        // Completion write fails and restores the session: newer step AND routine identity stay intact.
        engine.restoreActiveSession(taken!!)
        val restored = engine.getSessionState()
        assertEquals(prepared.session.id, restored.activeSessionId)
        assertEquals(ex2.id, restored.activeExerciseId)
        assertEquals(template.id, restored.activeTemplateId)
        assertEquals(template.name, restored.activeTemplateName)
        assertEquals(2, restored.activeStepIndex)
    }

    @Test
    fun `setInitialActiveExerciseIfUnset seeds default exercise without overwriting active workout`() = runBlocking {
        engine.initialize(loadSeed(), includeDemoUsersAndRoutines = true, catalog = loadCatalog())
        val initial = engine.getAppState(daemonConnected = true)
        val ex1 = initial.exercises[0]
        val ex2 = initial.exercises[1]

        assertNull(engine.getSessionState().activeExerciseId)
        engine.setInitialActiveExerciseIfUnset(ex1.id)
        assertEquals(ex1.id, engine.getSessionState().activeExerciseId)
        assertNull(engine.getSessionState().activeTemplateId)

        // Calling again with a different exercise must not overwrite the already-published exercise.
        engine.setInitialActiveExerciseIfUnset(ex2.id)
        assertEquals(ex1.id, engine.getSessionState().activeExerciseId)
    }

    @Test
    fun `SharedSessionState decodes legacy payloads without routine metadata`() {
        val legacyJson = """{"activeUserId":"u1","activeSessionId":"s1","activeExerciseId":"ex1"}"""
        val decoded = SwonalJson.decodeFromString(SharedSessionState.serializer(), legacyJson)
        assertEquals("u1", decoded.activeUserId)
        assertEquals("s1", decoded.activeSessionId)
        assertEquals("ex1", decoded.activeExerciseId)
        assertNull(decoded.activeTemplateId)
        assertNull(decoded.activeTemplateName)
        assertNull(decoded.activeStepIndex)
    }
}
