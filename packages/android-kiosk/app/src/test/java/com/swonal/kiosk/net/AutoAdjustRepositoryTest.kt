package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.AutoAdjust
import com.swonal.kiosk.model.Units
import com.swonal.kiosk.model.ExerciseSettingsPolicy
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.QueuedWorkoutPayload
import com.swonal.kiosk.model.SafetyEvent
import com.swonal.kiosk.model.SetLog
import com.swonal.kiosk.model.RoutineStep
import com.swonal.kiosk.model.SwonalJson
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Auto-Adjust Weights as SwonalRepository runs it: an AUTO routine step loads the lifter's adjusted weight
 * (with Auto-Adjust ON), a logged set adjusts the next one, a fixed step and Auto-Adjust OFF load the typed
 * weight, and a set with a safety cutout is never adjusted. Same harness as [RememberedSettingsRepositoryTest].
 */
class AutoAdjustRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loggedReps = CopyOnWriteArrayList<Int>()
    private val rotationWeights = CopyOnWriteArrayList<Double>()
    private val messages = CopyOnWriteArrayList<String>()
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository
    private lateinit var prefs: SwonalPreferences
    private val disableRequests = CopyOnWriteArrayList<String>()
    private var messagesJob: Job? = null

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                if (session.uri == "/api/motor/disable") disableRequests += session.uri
                return newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
            }
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        val tempDir = Files.createTempDirectory("swonal-remembered-test-").toFile()
        prefs = SwonalPreferences(testContext(tempDir))
        prefs.localDaemonUrl = "http://127.0.0.1:${mockDaemon.listeningPort}"
        repo = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = ":memory:",
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        runBlocking {
            repo.localEngine.initialize(SEED, includeDemoUsersAndRoutines = false)
            repo.refreshAppState()
        }
        messagesJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.wsBroadcastFlow.collect { text ->
                val obj = SwonalJson.parseToJsonElement(text).jsonObject
                when (obj["type"]?.jsonPrimitive?.content) {
                    "set_logged" -> loggedReps += obj["setLog"]!!.jsonObject["repsCompleted"]!!.jsonPrimitive.int
                    "partner_rotated" -> rotationWeights += obj["targetWeightLb"]!!.jsonPrimitive.double
                }
            }
        }
        val ui = repo.uiStateFlow.value
        assertEquals("u-alex", ui.activeUser?.id)
        assertEquals(BENCH, ui.activeExercise?.id)
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        // A relaunched kiosk's repository and its database ([relaunchWithSavedAutoWeight]): closed, then removed
        relaunchDir?.let { dir ->
            repo.stop()
            dir.deleteRecursively()
        }
        scope.cancel()
        mockDaemon.stop()
    }

    /** The folder [relaunchWithSavedAutoWeight]'s database is in, removed in [tearDown]. */
    private var relaunchDir: java.io.File? = null

    private fun frame(on: Boolean, reps: Int = 0, lb: Double = 50.0, mode: String = "standard", pct: Int = 0) =
        repo.handleLocalTelemetryFrame(
            TelemetryFrame(weightEnabled = on, repCount = reps, targetWeightLb = lb, profileMode = mode, modifierPct = pct)
        )

    private fun savedPref(userId: String, exerciseId: String, scope: String = ExercisePref.SCOPE_FREE_LIFT): ExercisePref? =
        runBlocking { repo.localEngine.getExercisePref(userId, exerciseId, scope) }

    private fun remember(pref: ExercisePref) = runBlocking {
        repo.localEngine.saveExercisePref(pref)
        repo.refreshAppState()
    }

    private fun exercise(id: String) = repo.uiStateFlow.value.exercises.first { it.id == id }

    private fun telemetry() = repo.latestTelemetryFrame()

    private fun autoAdjust(on: Boolean) {
        repo.setAutoAdjustWeights(on)
        awaitTrue("Auto-Adjust saved") { runBlocking { repo.localEngine.getAutoAdjustWeights("u-alex") } == on }
    }

    private fun startBench(auto: Boolean, weightLb: Double = 45.0, sets: Int = 3, perSide: Boolean? = null) {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-auto", userId = "u-alex", name = "Auto",
                blocks = listOf(
                    WorkoutBlock(
                        items = listOf(WorkoutBlockItem(BENCH, sets = sets, targetReps = 10, targetWeightLb = weightLb, autoWeight = auto, perSide = perSide))
                    )
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
    }

    /** One lift of [reps] at [lb], released, with an optional safety cutout reported during it. */
    private fun lift(reps: Int, lb: Double, cutout: Boolean = false) {
        frame(on = false, lb = lb)
        frame(on = true, lb = lb)
        frame(on = true, reps = reps, lb = lb)
        if (cutout) repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent()))
        frame(on = false, lb = lb)
    }

    @Test
    fun `an AUTO step starts at the first-time weight and a missed goal lowers the next set`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        // No history on bench: the first-time AUTO weight, not the routine's stored 45 lb
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 8, lb = 20.0)
        repo.logCompletedSet(8)
        // 2 short of 10: -10% (floored to a whole lb), loaded for set 2 and remembered at this rep goal
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 18.0 }
        awaitTrue("adjusted weight saved") { savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb == 18.0 }
        // A routine set never becomes Free Lift memory
        assertNull(savedPref("u-alex", BENCH))
    }

    @Test
    fun `a pause on Side 1 never raises the AUTO weight once Side 2 is logged`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBench(auto = true, sets = 1, perSide = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Side 1: 8, weight off, 4 more. 12 of 10, but only past the goal because of the rest
        lift(reps = 8, lb = 20.0)
        lift(reps = 4, lb = 20.0)
        repo.logCompletedSet()
        awaitTrue("on Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        // Side 2: 12 in one go
        lift(reps = 12, lb = 20.0)
        repo.logCompletedSet()
        // Side 1 already saved its own row: wait for Side 2's log, then its save
        awaitTrue("Side 2 logged") { runBlocking { repo.localEngine.listSessions("u-alex").sumOf { it.setLogs.size } } == 2 }
        Thread.sleep(500)
        drainSaves()
        assertEquals(20.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `the remembered AUTO weight loads the next time the routine starts`() {
        autoAdjust(true)
        remember(ExercisePref("u-alex", BENCH, 62.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("remembered weight") { telemetry().targetWeightLb == 62.0 }
    }

    @Test
    fun `with Auto-Adjust OFF an AUTO step loads the routine's weight and adjusts nothing`() {
        autoAdjust(false)
        remember(ExercisePref("u-alex", BENCH, 62.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = true, weightLb = 45.0)
        awaitTrue("routine weight") { telemetry().targetWeightLb == 45.0 }
        lift(reps = 6, lb = 45.0)
        repo.logCompletedSet(6)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        Thread.sleep(300)
        assertEquals(45.0, telemetry().targetWeightLb)
        assertEquals(62.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a fixed step loads its typed weight with Auto-Adjust ON, whatever is remembered`() {
        autoAdjust(true)
        remember(ExercisePref("u-alex", BENCH, 62.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = false, weightLb = 40.0)
        awaitTrue("typed weight") { telemetry().targetWeightLb == 40.0 }
        lift(reps = 6, lb = 40.0)
        repo.logCompletedSet(6)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        Thread.sleep(300)
        assertEquals(40.0, telemetry().targetWeightLb)
        assertEquals(62.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a set with a safety cutout is remembered but never adjusted`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 4, lb = 20.0, cutout = true)
        repo.logCompletedSet(4)
        awaitTrue("saved") { savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.lastReps == 4 }
        assertEquals(20.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a lifter switched to while the set saves gets their own AUTO weight on the next step`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        remember(ExercisePref("u-sam", BENCH, 33.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Alex hits the goal: Alex's next set would stay at 20 lb. Its 10 reps meet the goal with the Auto-Complete
        // timer off, so the release logs the set: the hook is in place before it (a tap as well would race that log).
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            repo.switchUser("u-sam")
            awaitTrue("Sam active", SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
            // Sam is shown before Sam's Auto-Adjust setting is read (the switch's user-scoped refresh reads it):
            // this test is about the remembered weight, so the advance waits for the setting to be known.
            awaitTrue("Sam's Auto-Adjust read", SWITCH_STEP_TIMEOUT_MS) { repo.autoAdjustKnownForTest("u-sam") == true }
        }
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = 20.0)
        awaitTrue("advanced", 2 * SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.currentStepIdx == 1 }
        assertNull(repo.beforeLogSetAdvanceForTest)
        // Sam lifts the next step: Sam's remembered AUTO weight, not Alex's
        awaitTrue("Sam's AUTO weight") { telemetry().targetWeightLb == 33.0 }
    }

    /**
     * Alex (Auto-Adjust ON) lifts Bench set 1 at the first-time 20 lb; as it is logged the kiosk switches to Sam
     * (33 lb remembered at this rep goal, Auto-Adjust [samOn]), whose setting is read only once [samRead] completes:
     * the next step starts at the lowest weight and the lifter is told. Returns the weights shown from then on.
     */
    private fun switchToSamWhoseSettingIsReadLate(samOn: Boolean, samRead: CompletableDeferred<Unit>): List<Double> {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", samOn) }
        remember(ExercisePref("u-sam", BENCH, 33.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // The release logs the set (its 10 reps meet the goal, the Auto-Complete timer off): the hook is in place
        // before it (a tap as well would race that log)
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            repo.beforeAutoAdjustReadForTest = { samRead.await() }
            repo.switchUser("u-sam")
            awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        }
        lift(reps = 10, lb = 20.0)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("told") { AUTO_WEIGHT_STILL_READING in messages }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        assertNull(repo.autoAdjustKnownForTest("u-sam"))
        val shown = java.util.Collections.synchronizedList(mutableListOf<Double>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { repo.telemetryFlow.collect { shown += it.targetWeightLb } }
        return shown
    }

    @Test
    fun `a lifter switched to whose Auto-Adjust setting is read late gets the lowest weight, then their AUTO one`() {
        val samRead = CompletableDeferred<Unit>()
        val shown = switchToSamWhoseSettingIsReadLate(samOn = true, samRead = samRead)
        samRead.complete(Unit)
        awaitTrue("Sam's AUTO weight") { telemetry().targetWeightLb == 33.0 }
        assertTrue(45.0 !in shown, "the step's typed weight was loaded: $shown")
    }

    @Test
    fun `a lifter whose Auto-Adjust setting is read late as OFF gets the step's own weight after the hold`() {
        val samRead = CompletableDeferred<Unit>()
        val shown = switchToSamWhoseSettingIsReadLate(samOn = false, samRead = samRead)
        samRead.complete(Unit)
        awaitTrue("the step's own weight") { telemetry().targetWeightLb == 45.0 }
        assertTrue(33.0 !in shown, "$shown")
    }

    @Test
    fun `a lifter's Auto-Adjust setting that only a retry reads is shown, and their AUTO weight loads`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        remember(ExercisePref("u-sam", BENCH, 33.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Sam's setting can't be read by the switch's refresh: it shows it OFF, and the next step is held. A retry's
        // read waits until the test lets it through, so however slowly the waits below run, the retries aren't used up.
        val retryField =
            SwonalRepository::class.java.getDeclaredField("rememberedReadRetry").apply { isAccessible = true }
        val retryMayRead = CompletableDeferred<Unit>()
        repo.beforeAutoAdjustReadForTest = {
            val inRetry = kotlin.coroutines.coroutineContext[Job] === retryField.get(repo)
            if (!inRetry) throw java.io.IOException("read failed")
            retryMayRead.await()
        }
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            repo.switchUser("u-sam")
            awaitTrue("Sam active", SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        }
        // Its 10 reps meet the goal with the Auto-Complete timer off: the release logs the set, with the gate and the
        // hook above already in place (a tap as well would race that log)
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = 20.0)
        awaitTrue("advanced", 2 * SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("lowest weight", SWITCH_STEP_TIMEOUT_MS) { telemetry().targetWeightLb == lowestLb() }
        awaitTrue("Sam's records", SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.prsUserId == "u-sam" }
        assertFalse(repo.uiStateFlow.value.autoAdjustWeights)
        // Only the kiosk's own retry reads it now: the setting row shows it, and the step loads Sam's AUTO weight
        retryMayRead.complete(Unit)
        awaitTrue("Sam's AUTO weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 33.0 }
        awaitTrue("setting shown") { repo.uiStateFlow.value.autoAdjustWeights }
    }

    @Test
    fun `a Work-In rotation works out no AUTO weight for the lifter who logged, and tells them nothing`() {
        autoAdjust(true)
        runBlocking {
            val engine = repo.localEngine
            val session = engine.createSession("u-sam")
            engine.logSet(session.id, "u-sam", BENCH, setNumber = 1, weightLb = 100.0, repsCompleted = 5)
            engine.completeSession(session.id)
        }
        frame(on = false, lb = 50.0)
        // Two AUTO Bench items: Alex has nothing remembered at the second's rep goal
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-auto-two", userId = "u-alex", name = "Auto two goals",
                blocks = listOf(
                    WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 1, targetReps = 10, autoWeight = true))),
                    WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 1, targetReps = 12, autoWeight = true)))
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        repo.setPartnerMode(true, "u-sam")
        awaitTrue("Work In") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        // The records shown are Sam's by the advance (the rotation publishes them once Sam is shown): not Alex's.
        // Its 10 reps meet the goal with the Auto-Complete timer off, so the release logs the set (a tap as well
        // would race that log).
        setShownRecordsOwner("u-sam")
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = 20.0)
        awaitTrue("rotated") { rotationWeights.isNotEmpty() }
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        Thread.sleep(300)
        assertTrue(AUTO_WEIGHT_STILL_READING !in messages, "$messages")
    }

    /**
     * Work-In: Alex lifts a 40 lb Row set, logged by its release, and Sam (Auto-Adjust ON, [samAutoLb] remembered for
     * the next step, null: nothing, an AUTO Bench step at 10 reps, with no Bench best) lifts next. Sam's setting can't be read while
     * [samReadFails] is set, so Sam's weight for that step, worked out as the set is logged, is held at the lowest.
     * [beforeAdvance] runs once the set is saved, before its advance. Returns once the step shows (the next one's
     * index).
     */
    private fun partnerLogsIntoAutoStep(
        samReadFails: AtomicBoolean,
        samAutoLb: Double? = 33.0,
        beforeAdvance: () -> Unit
    ) {
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        samAutoLb?.let { remember(ExercisePref("u-sam", BENCH, it, scope = ExercisePref.routineScope(10))) }
        repo.beforeAutoAdjustReadForTest = { if (samReadFails.get()) throw java.io.IOException("read failed") }
        assertNull(repo.autoAdjustKnownForTest("u-sam"))
        frame(on = false, lb = 50.0)
        startRowThenAutoBench()
        repo.setPartnerMode(true, "u-sam")
        awaitTrue("Work In") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        // Its 10 reps meet the goal with the Auto-Complete timer off, so the release logs the set: the hook is in
        // place before it (a tap as well would race that log)
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            beforeAdvance()
        }
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = 40.0)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        // The hook ran on that log
        assertNull(repo.beforeLogSetAdvanceForTest)
    }

    /**
     * [partnerLogsIntoAutoStep], with the screen showing Sam by the advance, as the kiosk's session mirror does once
     * the rotation is made (this repository isn't started, so the test mirrors it). Returns once the step shows for
     * Sam at the lowest weight.
     */
    private fun partnerAutoStepHeldAtTheLog(samReadFails: AtomicBoolean, samAutoLb: Double = 33.0) {
        partnerLogsIntoAutoStep(samReadFails, samAutoLb) { repo.mirrorSessionStateForTest() }
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        awaitTrue("told") { AUTO_WEIGHT_STILL_READING in messages }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
    }

    @Test
    fun `a Work-In partner's AUTO step held as the set is logged loads their AUTO weight once it can be read`() {
        val samReadFails = AtomicBoolean(true)
        partnerAutoStepHeldAtTheLog(samReadFails)
        samReadFails.set(false)
        // The retries wait 0.5, 1, 2 and 4 s
        awaitTrue("Sam's AUTO weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 33.0 }
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `a Work-In partner's held AUTO step worked out at the lowest weight lets a set lifted there adjust`() {
        // No retry reads in this test: the reads below decide it, and no retry gives up first however slowly it runs
        repo.rememberedReadRetryMsForTest = 60_000L
        val samReadFails = AtomicBoolean(true)
        partnerAutoStepHeldAtTheLog(samReadFails, samAutoLb = lowestLb())
        // Sam's setting is read, and the held step is worked out (as a retry's read would): his AUTO weight is the
        // lowest, the weight the step already has. What this test proves is the save below: the step's mark is gone.
        samReadFails.set(false)
        runBlocking { repo.readAutoAdjustForTest("u-sam") }
        awaitTrue("the held step was worked out", timeoutMs = 15_000L) { !repo.autoWeightHeldForTest("u-sam") }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // Sam lifts the step there, 2 over the goal, and logs it: lifted at his own AUTO weight, it adjusts as any
        val logFinished = AtomicBoolean(false)
        repo.beforeLogSetFinishForTest = { logFinished.set(true) }
        // Its reps meet the goal with the Auto-Complete timer off: the release logs the set (a tap as well would race
        // that log)
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 12, lb = lowestLb())
        awaitTrue("logged") { logFinished.get() }
        drainSaves()
        val adjusted = AutoAdjust.nextWeightLb(lowestLb(), lastReps = 12, targetReps = 10).weightLb
        assertTrue(adjusted > lowestLb())
        assertEquals(adjusted, savedPref("u-sam", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a Work-In partner's held AUTO step loads once read, though a weight was set by hand before the advance`() {
        val samReadFails = AtomicBoolean(true)
        // The log's hold must last until the advance. It does only if the log's read of Sam's records after the save
        // fails (a read or a read retry before the step shows drops a hold whose step isn't shown): here that read
        // fails, as a database error would, and no retry runs (one would drop the hold, or give up before the read
        // below)
        repo.rememberedReadRetryMsForTest = 60_000L
        repo.beforeLoggedSetPrsReadForTest = { throw java.io.IOException("read failed") }
        // Alex sets a weight by hand after the set is logged, before its advance: Sam's step, held at the log, is held
        // afresh by the advance, so that weight doesn't count against it
        val heldAtAdvance = AtomicBoolean(false)
        partnerLogsIntoAutoStep(samReadFails) {
            repo.stepWeight(5.0)
            repo.mirrorSessionStateForTest()
            heldAtAdvance.set(repo.autoWeightHeldForTest("u-sam"))
        }
        assertTrue(heldAtAdvance.get(), "the log's hold is still there at the advance")
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // Sam's setting is read, and the held step loads (by this read, as a retry's would, or the remembered reload)
        // at Sam's 33 lb
        samReadFails.set(false)
        runBlocking { repo.readAutoAdjustForTest("u-sam") }
        awaitTrue("Sam's 33 lb AUTO weight", timeoutMs = 15_000L) { telemetry().targetWeightLb == 33.0 }
    }

    @Test
    fun `a Work-In partner's held AUTO step logged by a phone never loads on the next lifter's turn`() {
        // No retry reads in this test: the read below decides it, and no retry gives up first however slowly it runs
        repo.rememberedReadRetryMsForTest = 60_000L
        val samReadFails = AtomicBoolean(true)
        partnerAutoStepHeldAtTheLog(samReadFails)
        assertTrue(repo.autoWeightHeldForTest("u-sam"))
        val ui = repo.uiStateFlow.value
        val sessionId = ui.sessionState.activeSessionId!!
        val setNumber = ui.currentStep!!.setNumber
        // After the phone's log, before its Work-In rotation's switch to Alex: Sam's hold is already gone from the log
        // (before the refresh's fallback or the read below), and Sam's setting is then read (as a retry's read or the
        // log's refresh would), with the set's reps reset and the weight off. His step held at the lowest is logged,
        // so his 33 lb AUTO weight never goes out for it, nor stays on the dial for Alex.
        val logEndedHold = AtomicBoolean(false)
        repo.afterRemoteLogResetForTest = {
            repo.afterRemoteLogResetForTest = null
            assertFalse(repo.autoWeightHeldForTest("u-sam"), "the phone log itself drops Sam's hold before refresh")
            logEndedHold.set(true)
        }
        val hookRan = AtomicBoolean(false)
        repo.beforeRemoteRotationForTest = {
            repo.beforeRemoteRotationForTest = null
            assertFalse(repo.autoWeightHeldForTest("u-sam"), "Sam's hold is already absent before releasing the setting read")
            samReadFails.set(false)
            repo.readAutoAdjustForTest("u-sam")
            hookRan.set(true)
        }
        // Sam lifted it at 25 lb; with no Bench record of Alex's, that is Alex's Work-In weight
        val rotation = runBlocking {
            repo.logRemoteSet(sessionId, BENCH, "u-sam", setNumber) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = sessionId, userId = lifterId!!, exerciseId = BENCH, setNumber = setNumber,
                    weightLb = 25.0, repsCompleted = 10, remote = true
                )
            }.getOrThrow()
        }.partnerRotation
        assertTrue(logEndedHold.get(), "the phone log reached its reset hook")
        assertTrue(hookRan.get(), "the phone's log reached its Work-In rotation")
        assertEquals("u-alex", rotation?.rotatedToUserId)
        assertEquals(25.0, rotation?.targetWeightLb)
        awaitTrue("Alex's turn") { repo.localEngine.getSessionState().activeUserId == "u-alex" }
        // The switch's load goes out once it has published Alex
        val deadline = System.currentTimeMillis() + 5_000L
        while (telemetry().targetWeightLb != 25.0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(25.0, telemetry().targetWeightLb, "Alex's Work-In weight, not Sam's 33 lb AUTO weight")
        assertFalse(repo.autoWeightHeldForTest("u-sam"))
    }

    @Test
    fun `a held AUTO step whose set another client logged through the server never loads on it`() {
        // No retry reads in this test: the read below decides it, and no retry gives up first however slowly it runs
        repo.rememberedReadRetryMsForTest = 60_000L
        val samReadFails = AtomicBoolean(true)
        partnerAutoStepHeldAtTheLog(samReadFails)
        assertTrue(repo.autoWeightHeldForTest("u-sam"))
        val sessionId = repo.uiStateFlow.value.sessionState.activeSessionId!!
        // The server says another client logged Sam's set of the step shown: its reps are used up, and so is the
        // AUTO weight held for it
        repo.handleServerMessageForTest(
            WsInboundMessage.SetLogged(
                SetLog(
                    id = "s-phone", sessionId = sessionId, userId = "u-sam", exerciseId = BENCH,
                    setNumber = repo.uiStateFlow.value.currentStep!!.setNumber, weightLb = 25.0, repsCompleted = 10
                ),
                newPr = false,
                totalVolume = 250.0
            )
        )
        assertFalse(repo.autoWeightHeldForTest("u-sam"))
        // Sam's setting is read after all: his 33 lb never goes out for the logged set
        samReadFails.set(false)
        runBlocking { repo.readAutoAdjustForTest("u-sam") }
        assertEquals(true, repo.autoAdjustKnownForTest("u-sam"))
        assertEquals(lowestLb(), telemetry().targetWeightLb)
    }

    @Test
    fun `a held AUTO step's set logged mid-lift at the lowest weight adjusts nothing`() =
        heldSetLoggedMidLiftAdjustsNothing(byHand = false)

    @Test
    fun `a held AUTO step's set logged mid-lift at a weight set by hand adjusts nothing`() =
        heldSetLoggedMidLiftAdjustsNothing(byHand = true)

    /**
     * Sam's AUTO step is held at the lowest weight for his records, his setting known (ON) and the saved weights read.
     * He lifts it (at a weight he set by hand above the lowest with [byHand]) and logs it mid-lift, the weight still
     * on: logged while held, the set adjusts nothing, so no AUTO weight is saved for him.
     */
    private fun heldSetLoggedMidLiftAdjustsNothing(byHand: Boolean) {
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        assertTrue(repo.rememberedReadForTest())
        frame(on = false, lb = 50.0)
        startRowThenAutoBench()
        // No retry reads in this test: they would wait on Sam's records with the rest
        repo.rememberedReadRetryMsForTest = 60_000L
        // Sam is switched to; the switch's refresh reads Sam's setting (ON), then waits on Sam's records
        val recordsMayLand = CompletableDeferred<Unit>()
        repo.beforePrsReadForTest = { if (repo.uiStateFlow.value.activeUser?.id == "u-sam") recordsMayLand.await() }
        try {
            repo.switchUser("u-sam")
            awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
            awaitTrue("Sam's Auto-Adjust read") { repo.autoAdjustKnownForTest("u-sam") == true }
            // Next, before Sam's records land: his AUTO step is held at the lowest weight
            repo.stepRoutine(1)
            awaitTrue("bench step") { repo.uiStateFlow.value.currentStepIdx == 1 }
            awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
            assertTrue(repo.autoWeightHeldForTest("u-sam"))
            val lb = if (byHand) {
                repo.stepWeight(10.0)
                awaitTrue("set by hand") { telemetry().targetWeightLb > lowestLb() }
                telemetry().targetWeightLb
            } else {
                lowestLb()
            }
            // Sam lifts there and logs the set mid-lift, the weight still on: lifted while held, it adjusts nothing,
            // so no AUTO weight is saved for him (one adjusted from the weight lifted would be)
            val logFinished = AtomicBoolean(false)
            repo.beforeLogSetFinishForTest = { logFinished.set(true) }
            frame(on = true, lb = lb)
            frame(on = true, reps = 8, lb = lb)
            repo.logCompletedSet(8)
            awaitTrue("logged") { logFinished.get() }
            drainSaves()
            assertFalse(repo.autoWeightHeldForTest("u-sam"))
            assertNull(savedPref("u-sam", BENCH, ExercisePref.routineScope(10)))
        } finally {
            recordsMayLand.complete(Unit)
        }
    }

    @Test
    fun `a Work-In partner's AUTO step that can't be read is told so, and its set lifted at the lowest saves nothing`() {
        val samReadFails = AtomicBoolean(true)
        partnerAutoStepHeldAtTheLog(samReadFails)
        awaitTrue("told it couldn't be read", timeoutMs = 15_000) { AUTO_WEIGHT_UNREADABLE in messages }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // Sam's setting is read after all, before the set is logged: the held step loads nothing late
        samReadFails.set(false)
        runBlocking { repo.refreshAppState() }
        awaitTrue("Sam's setting read") { repo.autoAdjustKnownForTest("u-sam") == true }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // Sam lifts the step at the lowest weight, all 10 reps, and logs it: it adjusts nothing, so the saved
        // 33 lb stays (one adjusted from the lowest would replace it)
        val logFinished = AtomicBoolean(false)
        repo.beforeLogSetFinishForTest = { logFinished.set(true) }
        // Its reps meet the goal with the Auto-Complete timer off: the release logs the set (a tap as well would race
        // that log)
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = lowestLb())
        awaitTrue("logged") { logFinished.get() }
        drainSaves()
        assertEquals(33.0, savedPref("u-sam", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a Work-In partner's AUTO step read by the advance loads for them while the screen still shows the lifter before`() {
        val samReadFails = AtomicBoolean(true)
        // Sam's setting is read after the log, before the advance; the screen's session mirror lags the rotation
        partnerLogsIntoAutoStep(samReadFails) {
            samReadFails.set(false)
            runBlocking { repo.readAutoAdjustForTest("u-sam") }
        }
        assertEquals(true, repo.autoAdjustKnownForTest("u-sam"))
        assertTrue(repo.uiStateFlow.value.activeUser?.id != "u-sam", "the screen still shows the lifter before")
        awaitTrue("Sam's AUTO weight") { telemetry().targetWeightLb == 33.0 }
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `a Work-In partner's AUTO step read after the advance loads for them while the screen still shows the lifter before`() {
        val samReadFails = AtomicBoolean(true)
        // The screen's session mirror lags the rotation: still not showing Sam as his setting is read
        partnerLogsIntoAutoStep(samReadFails) {}
        assertTrue(repo.uiStateFlow.value.activeUser?.id != "u-sam", "the screen still shows the lifter before")
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // The hold is the engine's lifter's, Sam's: kept, and it loads his AUTO weight once read
        samReadFails.set(false)
        runBlocking { repo.readAutoAdjustForTest("u-sam") }
        assertEquals(true, repo.autoAdjustKnownForTest("u-sam"))
        awaitTrue("Sam's AUTO weight") { telemetry().targetWeightLb == 33.0 }
        assertTrue(repo.uiStateFlow.value.activeUser?.id != "u-sam", "the screen still shows the lifter before")
        repo.mirrorSessionStateForTest()
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        assertEquals(33.0, telemetry().targetWeightLb)
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `a Work-In partner's AUTO step that waits on their records once the screen shows them still loads`() {
        // Sam has nothing remembered for the step, so with his setting read his weight comes from his records. The
        // retries read the records of the lifter shown only, and the screen's session mirror lags the rotation:
        // still showing Alex as Sam's setting is read
        val samReadFails = AtomicBoolean(true)
        partnerLogsIntoAutoStep(samReadFails, samAutoLb = null) {}
        assertTrue(repo.uiStateFlow.value.activeUser?.id != "u-sam", "the screen still shows the lifter before")
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        samReadFails.set(false)
        // A retry reads Sam's setting: his step then waits only on his records, which no retry reads while he isn't
        // shown, so the run ends with the step still held
        awaitTrue("Sam's setting read", timeoutMs = 10_000L) { repo.autoAdjustKnownForTest("u-sam") == true }
        val retry = SwonalRepository::class.java.getDeclaredField("rememberedReadRetry").apply { isAccessible = true }
        awaitTrue("the retry run ended", timeoutMs = 10_000L) { (retry.get(repo) as kotlinx.coroutines.Job?)?.isActive != true }
        assertTrue(repo.autoWeightHeldForTest("u-sam"), "Sam's step is still held")
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // The screen shows Sam: his records are read, and his step loads the first-time weight from them. This repository
        // isn't started, so the test runs the lifter-shown observer's body itself: its wiring to that observer isn't
        // covered here
        repo.mirrorSessionStateForTest()
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        runBlocking { repo.followActiveLifterForTest("u-sam") }
        awaitTrue("Sam's first-time weight", timeoutMs = 10_000L) {
            telemetry().targetWeightLb == AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB
        }
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `a lifter's AUTO weight read after their set rotates to a Work-In partner never loads for the partner`() =
        readAfterRotationNeverLoadsForPartner(leftoverOverlay = false)

    @Test
    fun `a server's lifter shown before the engine's lifter changed never makes the partner's lift another's AUTO weight`() =
        readAfterRotationNeverLoadsForPartner(leftoverOverlay = true)

    /**
     * Sam's AUTO step is held at the lowest weight, his setting not read yet, and Work-In with Alex is turned on. Sam
     * lifts and logs, the rotation makes Alex the engine's lifter, and Sam's setting is read before the advance while
     * the screen's session mirror still shows Sam: his 33 lb AUTO weight must never go out for Alex. With
     * [leftoverOverlay], a server state showed Sam over the engine's Alex earlier (its overlay left behind, as by a
     * link that went down since): an engine whose lifter is Alex again doesn't bring it back.
     */
    private fun readAfterRotationNeverLoadsForPartner(leftoverOverlay: Boolean) {
        // The engine's state, and its lifter revision, while its lifter is Alex
        val (engineWithAlex, alexLifterRevision) = repo.localEngine.sessionStateWithLifterRevision()
        assertEquals("u-alex", engineWithAlex.activeUserId)
        val samRead = CompletableDeferred<Unit>()
        // No retry of the reads in this test: a retry's attempt after the rotation would drop Sam's hold (Alex
        // lifts next) before his setting is read, so the read would have no held step left to load
        repo.rememberedReadRetryMsForTest = 60_000L
        val shown = switchToSamWhoseSettingIsReadLate(samOn = true, samRead = samRead)
        // The scenario this is about: Alex's set logged and the switch made, Sam the engine's lifter on step 1, the
        // workout still running
        assertEquals("u-sam", repo.localEngine.getSessionState().activeUserId)
        assertEquals(1, repo.uiStateFlow.value.currentStepIdx)
        assertNotNull(repo.localEngine.getSessionState().activeSessionId)
        fun field(name: String) = SwonalRepository::class.java.getDeclaredField(name).apply { isAccessible = true }
        val plantedOverlay = engineWithAlex.copy(activeUserId = "u-sam") to engineWithAlex
        if (leftoverOverlay) {
            field("serverLifterOverlay").set(repo, plantedOverlay)
            field("serverLifterOverlayRevision").set(repo, alexLifterRevision)
        }
        repo.setPartnerMode(true, "u-alex")
        awaitTrue("Work In") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        // Read once the set is logged and the rotation made Alex the engine's lifter, before the advance, while the
        // screen's session mirror still shows Sam (this repository isn't started, so it lags). Its 10 reps meet the
        // goal with the Auto-Complete timer off, so the release logs the set: the hook is in place before it (a tap
        // as well would race that log)
        val liftersAtRead = java.util.concurrent.atomic.AtomicReference<Pair<String, String?>>()
        val overlayAtRead = java.util.concurrent.atomic.AtomicReference<Any?>()
        val revisionsAtRead = java.util.concurrent.atomic.AtomicReference<Pair<Any?, Long>>()
        val stepAndSessionAtRead = java.util.concurrent.atomic.AtomicReference<Pair<Int, String?>>()
        val samHeldAtRead = java.util.concurrent.atomic.AtomicReference<Boolean>()
        val weightAfterRead = java.util.concurrent.atomic.AtomicReference<Double>()
        // Held loads attempted, counted as each one calls the motor send, sent or refused (heldAutoLoadSeq): taken
        // around the read
        val heldLoadsAroundRead = java.util.concurrent.atomic.AtomicReference<Pair<Long, Long>>()
        val heldLoadSeq = field("heldAutoLoadSeq").get(repo) as java.util.concurrent.atomic.AtomicLong
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            liftersAtRead.set(repo.localEngine.getSessionState().activeUserId to repo.uiStateFlow.value.activeUser?.id)
            stepAndSessionAtRead.set(
                repo.uiStateFlow.value.currentStepIdx to repo.localEngine.getSessionState().activeSessionId
            )
            // Sam's step still held for his setting as it is read: the held load this test is about has something
            // to load
            samHeldAtRead.set(repo.autoWeightHeldForTest("u-sam"))
            val heldLoadsBefore = heldLoadSeq.get()
            samRead.complete(Unit)
            awaitTrue("Sam's setting read") { repo.autoAdjustKnownForTest("u-sam") == true }
            // The read's held load has run: it ends the hold either way, by dropping a step Sam no longer lifts or by
            // loading it (his setting is published before that load, so its wait alone isn't enough)
            awaitTrue("Sam's held step worked out") { !repo.autoWeightHeldForTest("u-sam") }
            // The weight that section set, with nothing else writing it before this read, and whether it sent one to
            // the motor at all: read here, before the advance replaces the weight (a weight shown only that briefly
            // can be missed by the screen's list)
            weightAfterRead.set(telemetry().targetWeightLb)
            heldLoadsAroundRead.set(heldLoadsBefore to heldLoadSeq.get())
            // Once the read has landed (and anything it loads has gone out), still before the advance
            overlayAtRead.set(field("serverLifterOverlay").get(repo))
            revisionsAtRead.set(field("serverLifterOverlayRevision").get(repo) to repo.localEngine.sessionStateWithLifterRevision().second)
        }
        // Sam taps Reset Reps while his set saves: the log then ends no set that is current, so it leaves his hold,
        // the hold this test is about once the rotation made Alex the engine's lifter. (A log that ends his set drops
        // it: then nothing is left to load for anyone, which the drop's own tests cover.)
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.resetReps()
        }
        // Logged by its release, with the hooks above in place
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = lowestLb())
        awaitTrue("rotated") { rotationWeights.isNotEmpty() }
        // The hook waits for the read (up to its own 5 s) before the advance
        awaitTrue("advanced", 2 * SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.currentStepIdx == 2 }
        // The engine's lifter Alex, the screen's still Sam, as the read landed: on Sam's step 1, the workout running
        assertEquals("u-alex" to "u-sam", liftersAtRead.get())
        assertEquals(true, samHeldAtRead.get())
        assertTrue(weightAfterRead.get() != 33.0, "weight after the read ${weightAfterRead.get()}")
        // No held load was attempted as Sam's setting was read, whatever weight it would have set
        val (heldLoadsBefore, heldLoadsAfter) = heldLoadsAroundRead.get()
        assertEquals(heldLoadsBefore, heldLoadsAfter, "held loads sent as Sam's setting was read")
        assertEquals(1, stepAndSessionAtRead.get().first)
        assertNotNull(stepAndSessionAtRead.get().second)
        // And still running after the advance: the step Alex lifts next
        assertNotNull(repo.localEngine.getSessionState().activeSessionId)
        if (leftoverOverlay) {
            // The planted overlay was still there once the read landed: ignored, not gone
            assertSame(plantedOverlay, overlayAtRead.get())
            // Over the revision it was planted at, which the engine's two lifter changes (to Sam, and the rotation
            // back to Alex) have moved on from
            val (planted, engineNow) = revisionsAtRead.get()
            assertEquals(alexLifterRevision, planted)
            assertTrue(engineNow >= alexLifterRevision + 2, "engine lifter revision $engineNow")
        }
        Thread.sleep(300)
        // Sam's 33 lb AUTO weight never went out while Alex lifts next
        assertTrue(33.0 !in shown, "$shown")
    }

    @Test
    fun `the lifter a server shows over the engine's keeps their held AUTO step through a queued workout and an engine change`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        remember(ExercisePref("u-sam", BENCH, 33.0, scope = ExercisePref.routineScope(10)))
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Another client picked Sam: the kiosk shows him, its engine still has Alex. His setting is read late.
        val samRead = CompletableDeferred<Unit>()
        repo.beforeAutoAdjustReadForTest = { samRead.await() }
        repo.handleServerMessageForTest(
            WsInboundMessage.SessionStateUpdate(repo.uiStateFlow.value.sessionState.copy(activeUserId = "u-sam"))
        )
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        assertEquals("u-alex", repo.localEngine.getSessionState().activeUserId)
        repo.stepRoutine(1)
        awaitTrue("next step") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("told") { AUTO_WEIGHT_STILL_READING in messages }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // Another client queues a workout: the state shown is a copy, still showing Sam
        repo.handleServerMessageForTest(
            WsInboundMessage.WorkoutQueued(QueuedWorkoutPayload(userId = "u-sam", templateId = "t1", templateName = "Push"))
        )
        assertEquals("u-sam", repo.uiStateFlow.value.activeUser?.id)
        assertNotNull(repo.uiStateFlow.value.sessionState.queuedWorkout)
        // The engine's state changes with its lifter still Alex (a rest timer), not yet mirrored to the screen
        repo.localEngine.startRestTimerSeconds(30)
        assertEquals("u-alex", repo.localEngine.getSessionState().activeUserId)
        // His setting is read: the step held for him loads his AUTO weight
        samRead.complete(Unit)
        awaitTrue("Sam's AUTO weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 33.0 }
    }

    /**
     * Alex (Auto-Adjust ON, a 100 lb x 5 Bench best, nothing remembered at 12 reps) starts a routine: a fixed 40 lb
     * Bench step at 10 reps, then [autoSets] AUTO Bench sets at 12. The records shown stop being Alex's (as while a
     * read of them is out; the kiosk's own reads of them wait for [recordsMayLoad]) and Alex goes on to the AUTO step:
     * it is held at the lowest weight. Returns the first-time weight Alex's records give it.
     */
    private fun autoStepWaitsForRecords(autoSets: Int, recordsMayLoad: CompletableDeferred<Unit>): Double {
        autoAdjust(true)
        val expected = runBlocking {
            val engine = repo.localEngine
            val session = engine.createSession("u-alex")
            engine.logSet(session.id, "u-alex", BENCH, setNumber = 1, weightLb = 100.0, repsCompleted = 5)
            engine.completeSession(session.id)
            val pr = engine.getPrs("u-alex").first { it.exerciseId == BENCH }
            AutoAdjust.firstTimeWeightLb(45.0, true, true, pr.maxWeightLb, pr.oneRepMaxEst, 12)
        }
        assertTrue(expected != AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB && expected != lowestLb(), "$expected")
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-fixed-auto", userId = "u-alex", name = "Fixed then AUTO",
                blocks = listOf(
                    WorkoutBlock(
                        items = listOf(WorkoutBlockItem(BENCH, sets = 1, targetReps = 10, targetWeightLb = 40.0))
                    ),
                    WorkoutBlock(
                        items = listOf(
                            WorkoutBlockItem(
                                BENCH, sets = autoSets, targetReps = 12, targetWeightLb = 45.0, autoWeight = true
                            )
                        )
                    )
                )
            )
        )
        awaitTrue("fixed step") { telemetry().targetWeightLb == 40.0 }
        repo.beforePrsReadForTest = { recordsMayLoad.await() }
        setShownRecordsOwner(null)
        repo.stepRoutine(1)
        awaitTrue("AUTO step") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("told") { AUTO_WEIGHT_STILL_READING in messages }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        return expected
    }

    /** Marks the records shown as [userId]'s (null: nobody's), as they are while a read of them is out. */
    private fun setShownRecordsOwner(userId: String?) {
        val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repo) as MutableStateFlow<KioskUiState>).update { it.copy(prsUserId = userId) }
    }

    @Test
    fun `an AUTO step with nothing remembered waits for the lifter's records, not a first-time weight from none`() {
        val recordsMayLoad = CompletableDeferred<Unit>()
        val expected = autoStepWaitsForRecords(autoSets = 1, recordsMayLoad = recordsMayLoad)
        val shown = java.util.Collections.synchronizedList(mutableListOf<Double>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { repo.telemetryFlow.collect { shown += it.targetWeightLb } }
        Thread.sleep(300)
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // Alex's records are read again by the kiosk and published: the step loads the first-time weight from them
        repo.beforePrsReadForTest = null
        recordsMayLoad.complete(Unit)
        awaitTrue("first-time weight from the records") { telemetry().targetWeightLb == expected }
        assertTrue(AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB !in shown, "a first-time weight from no records loaded: $shown")
    }

    @Test
    fun `a set lifted while its step waits for the lifter's records adjusts nothing`() {
        val recordsMayLoad = CompletableDeferred<Unit>()
        val expected = autoStepWaitsForRecords(autoSets = 2, recordsMayLoad = recordsMayLoad)
        // Alex lifts the held step at the lowest weight, 2 short, before the records are shown
        lift(reps = 10, lb = lowestLb())
        repo.beforePrsReadForTest = null
        recordsMayLoad.complete(Unit)
        awaitTrue("told") { AUTO_WEIGHT_READ_NOT_LOADED in messages }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        repo.logCompletedSet(10)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 2 }
        // That set adjusted nothing: the next set gets the first-time weight from the records
        awaitTrue("first-time weight") { telemetry().targetWeightLb == expected }
    }

    private fun cacheAlexRowRecord() {
        runBlocking {
            val engine = repo.localEngine
            val session = engine.createSession("u-alex")
            engine.logSet(session.id, "u-alex", ROW, setNumber = 1, weightLb = 100.0, repsCompleted = 5)
            engine.completeSession(session.id)
            repo.refreshAppState()
        }
        assertEquals(100.0, repo.uiStateFlow.value.profilePrs.first { it.exerciseId == ROW }.maxWeightLb)
    }

    @Test
    fun `preview and start share the owner default remembered and explicit attachments`() {
        val owner = "u-alex"
        runBlocking { repo.localEngine.setPreferredAccessory(owner, "BAR") }
        remember(requireNotNull(ExerciseSettingsPolicy.attachmentAfterSet(owner, ROW, 30.0, "ROPE")))
        frame(on = false)
        val template = WorkoutTemplate(id = "preview", userId = owner, name = "Preview", blocks = listOf(
            WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 1), WorkoutBlockItem(ROW, sets = 1),
                WorkoutBlockItem(ROW, sets = 1, accessory = "HANDLES")))
        ))
        val attachments = repo.uiStateFlow.value.previewAccessories(Units.flattenTemplateBlocks(template.blocks), owner)
        assertEquals(listOf("BAR", "ROPE", "HANDLES"), attachments)
        assertTrue(repo.startWorkoutTemplateIfCurrent(template, repo.exerciseSelectionGeneration(), previewAccessories = attachments))
        awaitTrue("preview started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        val live = repo.uiStateFlow.value
        assertEquals(attachments, live.routineSteps.map { live.accessoryFor(exercise(it.exerciseId), it, owner) })
    }

    @Test
    fun `reloading a different attachment during preparation refuses the preview until reopened`() {
        val owner = "u-alex"
        frame(on = false)
        val template = WorkoutTemplate(id = "preview", userId = owner, name = "Preview", blocks = listOf(
            WorkoutBlock(items = listOf(WorkoutBlockItem(ROW, sets = 1)))
        ))
        val steps = Units.flattenTemplateBlocks(template.blocks)
        val shown = repo.uiStateFlow.value.previewAccessories(steps, owner)
        repo.afterWorkoutSessionCreatedForTest = { repo.localEngine.setPreferredAccessory(owner, "BAR") }
        assertTrue(repo.startWorkoutTemplateIfCurrent(template, repo.exerciseSelectionGeneration(), previewAccessories = shown))
        awaitTrue("stale preview refused") { messages.any { it.contains("attachment changed") } }
        assertTrue(repo.uiStateFlow.value.routineSteps.isEmpty())
        assertFalse(repo.startWorkoutTemplateIfCurrent(template, repo.exerciseSelectionGeneration(), previewAccessories = shown))
        repo.afterWorkoutSessionCreatedForTest = null
        val updated = repo.uiStateFlow.value.previewAccessories(steps, owner)
        assertEquals(listOf("BAR"), updated)
        assertTrue(repo.startWorkoutTemplateIfCurrent(template, repo.exerciseSelectionGeneration(), previewAccessories = updated))
        awaitTrue("fresh preview started") { repo.uiStateFlow.value.activeExerciseId == ROW }
    }

    @Test
    fun `a refused browser pick stays unapplied until the lifter retries with weight off`() {
        cacheAlexRowRecord()
        val row = exercise(ROW)
        frame(on = true, lb = 50.0)
        val parent = requireNotNull(scope.coroutineContext[Job])
        val existing = parent.children.toSet()
        assertFalse(repo.selectFreeExercise(row, expectedUserId = "u-alex"))
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        frame(on = false, lb = 50.0)
        // Wait out any fallback launched by the pick, excluding the fixture's long-lived collectors.
        runBlocking { withTimeout(5_000) { parent.children.filterNot { it in existing }.forEach { it.join() } } }
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        assertTrue(disableRequests.isEmpty())
        assertTrue(repo.selectFreeExercise(row, expectedUserId = "u-alex"))
        assertEquals(ROW, repo.uiStateFlow.value.activeExerciseId)
        assertTrue(disableRequests.isEmpty())
    }

    @Test
    fun `a Free Lift pick cannot follow a profile switch between tapping and applying the exercise`() {
        cacheAlexRowRecord()
        frame(on = false, lb = 50.0)
        val row = exercise(ROW)
        val generation = repo.exerciseSelectionGeneration()
        val picked = CompletableDeferred<Boolean>()
        // The switch owns the application lock but the UI still shows Alex. Wait until
        // the selection has registered its change, then publish Sam.
        repo.afterSwitchActivatedForTest = {
            scope.launch {
                picked.complete(repo.selectFreeExercise(row, expectedUserId = "u-alex"))
            }
            awaitTrue("pick registered") { repo.exerciseSelectionGeneration() != generation }
        }
        repo.switchUser("u-sam")
        awaitTrue("Sam published") { repo.uiStateFlow.value.prsUserId == "u-sam" && picked.isCompleted }
        awaitTrue("switch settled") { !repo.switchLoadWaitingForTest() }
        assertEquals(BENCH, repo.uiStateFlow.value.activeExerciseId)
        assertEquals(50.0, telemetry().targetWeightLb)
        val current = repo.exerciseSelectionGeneration()
        assertFalse(runBlocking { picked.await() })
        assertFalse(repo.selectFreeExercise(row, expectedUserId = "u-alex"))
        assertEquals(current, repo.exerciseSelectionGeneration())
        assertTrue(repo.selectFreeExercise(row, expectedUserId = "u-sam"))
        awaitTrue("Sam can select row") { repo.uiStateFlow.value.activeExerciseId == ROW }
        assertTrue(disableRequests.isEmpty(), "A stale selection must not disable Sam’s resistance")
        assertEquals(50.0, telemetry().targetWeightLb)
    }

    @Test
    fun `Free Lift hides another profile's records without erasing the AUTO cache during a delayed or failed read`() {
        cacheAlexRowRecord()
        val cached = repo.uiStateFlow.value.prs
        assertNull(savedPref("u-sam", ROW))
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repo.beforePrsReadForTest = {
            reading.complete(Unit)
            release.await()
            throw java.io.IOException("records unavailable")
        }
        frame(on = false, lb = 50.0)
        try {
            repo.switchUser("u-sam")
            awaitTrue("Sam's record read") { reading.isCompleted && repo.uiStateFlow.value.activeUser?.id == "u-sam" }
            assertTrue(repo.uiStateFlow.value.profilePrs.isEmpty())
            assertEquals("u-alex", repo.uiStateFlow.value.prsUserId)
            assertSame(cached, repo.uiStateFlow.value.prs)
            repo.selectFreeExercise(exercise(ROW))
            awaitTrue("row selected") { repo.uiStateFlow.value.activeExerciseId == ROW }
            assertNull(repo.uiStateFlow.value.activeExercisePr)
            assertEquals(50.0, telemetry().targetWeightLb)
            release.complete(Unit)
            awaitTrue("switch completed", SWITCH_STEP_TIMEOUT_MS) { !repo.switchLoadWaitingForTest() }
            assertTrue(repo.uiStateFlow.value.profilePrs.isEmpty())
            assertEquals("u-alex", repo.uiStateFlow.value.prsUserId)
            assertSame(cached, repo.uiStateFlow.value.prs)
            assertEquals(50.0, telemetry().targetWeightLb)
        } finally {
            release.complete(Unit)
            repo.beforePrsReadForTest = null
        }
        runBlocking { repo.refreshAppState() }
        assertEquals("u-sam", repo.uiStateFlow.value.prsUserId)
        assertNull(repo.uiStateFlow.value.activeExercisePr)
        repo.switchUser("u-alex")
        awaitTrue("Alex's own record restored") { repo.uiStateFlow.value.activeExercisePr?.maxWeightLb == 100.0 }
    }

    @Test
    fun `a lifter switched to with no records at all gets the first-time weight once their empty records publish`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        frame(on = false, lb = 50.0)
        startBench(auto = true, weightLb = 45.0)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        val prsMayLoad = CompletableDeferred<Unit>()
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            repo.beforePrsReadForTest = { prsMayLoad.await() }
            repo.switchUser("u-sam")
            awaitTrue("Sam active", SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        }
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = 20.0)
        awaitTrue("advanced", 2 * SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.currentStepIdx == 1 }
        assertNull(repo.beforeLogSetAdvanceForTest)
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // Sam has no records: the read lands empty, and that is known, so the step resolves (no wait to the end)
        repo.beforePrsReadForTest = null
        prsMayLoad.complete(Unit)
        awaitTrue("Sam's records") { repo.uiStateFlow.value.prsUserId == "u-sam" }
        assertTrue(repo.uiStateFlow.value.prs.none { it.exerciseId == BENCH })
        awaitTrue("first-time weight") { telemetry().targetWeightLb == AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB }
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `a lifter's Auto-Adjust setting read late with the weight on loads nothing, and the lifter is told`() {
        val samRead = CompletableDeferred<Unit>()
        val shown = switchToSamWhoseSettingIsReadLate(samOn = true, samRead = samRead)
        frame(on = true, lb = lowestLb())
        samRead.complete(Unit)
        awaitTrue("read") { repo.autoAdjustKnownForTest("u-sam") == true }
        awaitTrue("told") { AUTO_WEIGHT_READ_NOT_LOADED in messages }
        Thread.sleep(300)
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        assertTrue(33.0 !in shown && 45.0 !in shown, "$shown")
    }

    @Test
    fun `the adjustment toast names the lifter when another lifter took over while the set saved`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 8, lb = 20.0)
        // Sam takes over by hand (no Work-In rotation) while Alex's set saves
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.switchUser("u-sam")
            awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        }
        repo.logCompletedSet(8)
        awaitTrue("adjusted weight saved") { savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb == 18.0 }
        // Alex's change, named for Alex: Sam's next set loads Sam's own weight, not this one
        awaitTrue("toast") { messages.any { "18 lb" in it } }
        assertEquals(
            listOf("Alex: Bench Press next time: 18 lb (↓10%, missed rep goal by 2 reps)"),
            messages.filter { "18 lb" in it }
        )
    }

    @Test
    fun `a settings read that a saved Auto-Adjust toggle overtook doesn't undo it for the next step`() {
        autoAdjust(false)
        frame(on = false, lb = 50.0)
        startBench(auto = true, weightLb = 45.0)
        awaitTrue("routine weight") { telemetry().targetWeightLb == 45.0 }
        // A refresh reads OFF; before it caches that, the lifter turns Auto-Adjust ON and the save lands
        repo.afterAutoAdjustReadForTest = {
            repo.afterAutoAdjustReadForTest = null
            autoAdjust(true)
            // The save's own cache update runs right after the database write
            Thread.sleep(200)
        }
        runBlocking { repo.refreshAppState() }
        assertNull(repo.afterAutoAdjustReadForTest)
        assertTrue(repo.uiStateFlow.value.autoAdjustWeights)
        // The next AUTO step loads with Auto-Adjust ON: the first-time weight (no history), not the stored 45 lb
        repo.stepRoutine(1)
        awaitTrue("next step") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("AUTO weight") { telemetry().targetWeightLb == 20.0 }
    }

    @Test
    fun `a toggle made just before a settings read and saved during it isn't undone for the next step`() {
        autoAdjust(false)
        frame(on = false, lb = 50.0)
        startBench(auto = true, weightLb = 45.0)
        awaitTrue("routine weight") { telemetry().targetWeightLb == 45.0 }
        val saveMayRun = CompletableDeferred<Unit>()
        // A refresh finds no toggle pending; the lifter then turns Auto-Adjust ON, but its save waits
        repo.beforeAutoAdjustReadForTest = {
            repo.beforeAutoAdjustReadForTest = null
            repo.beforeAutoAdjustSaveForTest = {
                repo.beforeAutoAdjustSaveForTest = null
                saveMayRun.await()
            }
            repo.setAutoAdjustWeights(true)
        }
        // The refresh has read OFF; the save lands before the refresh caches what it read
        repo.afterAutoAdjustReadForTest = {
            repo.afterAutoAdjustReadForTest = null
            saveMayRun.complete(Unit)
            awaitTrue("Auto-Adjust saved") { runBlocking { repo.localEngine.getAutoAdjustWeights("u-alex") } }
            // The save's own cache update runs right after the database write
            Thread.sleep(200)
        }
        runBlocking { repo.refreshAppState() }
        assertNull(repo.afterAutoAdjustReadForTest)
        assertTrue(repo.uiStateFlow.value.autoAdjustWeights)
        // The next AUTO step loads with Auto-Adjust ON: the first-time weight (no history), not the stored 45 lb
        repo.stepRoutine(1)
        awaitTrue("next step") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("AUTO weight") { telemetry().targetWeightLb == 20.0 }
    }

    /**
     * The kiosk launched again on a database that has, for Alex (Auto-Adjust ON), 30 lb saved for Bench at 10 reps
     * and a 100 lb x 5 Bench best, so a first-time weight would be heavier (returned). Not refreshed yet: the test
     * sets its hooks, then refreshes. Its messages replace the first kiosk's in [messages].
     */
    private fun relaunchWithSavedAutoWeight(): Double {
        val dir = Files.createTempDirectory("swonal-auto-unread-test-").toFile().also { relaunchDir = it }
        val db = java.io.File(dir, "swonal.db").path
        fun kiosk() = SwonalRepository(
            prefs = prefs,
            scope = scope,
            localDaemonOverride = localDaemon,
            localDbPath = db,
            seedCatalogJson = SEED,
            secretCipherOverride = PlaintextTestCipher
        )
        val before = kiosk()
        val firstTime = runBlocking {
            val engine = before.localEngine
            engine.initialize(SEED, includeDemoUsersAndRoutines = false)
            before.refreshAppState()
            engine.setAutoAdjustWeights("u-alex", true)
            engine.saveExercisePref(ExercisePref("u-alex", BENCH, 30.0, scope = ExercisePref.routineScope(10)))
            val session = engine.createSession("u-alex")
            engine.logSet(session.id, "u-alex", BENCH, setNumber = 1, weightLb = 100.0, repsCompleted = 5)
            engine.completeSession(session.id)
            val pr = engine.getPrs("u-alex").first { it.exerciseId == BENCH }
            AutoAdjust.firstTimeWeightLb(45.0, true, true, pr.maxWeightLb, pr.oneRepMaxEst, 10)
        }
        assertTrue(firstTime > 30.0, "first-time weight $firstTime")
        before.stop()
        repo = kiosk()
        messagesJob?.cancel()
        messages.clear()
        messagesJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        return firstTime
    }

    /** Every remembered-settings save queued so far has run. */
    private fun drainSaves() = runBlocking { withTimeout(5_000) { repo.awaitRememberedSavesForTest() } }

    private fun lowestLb() = repo.uiStateFlow.value.weightLimits.minLb

    /** An AUTO Bench step starts before a read of the saved weights lands: the lowest weight, and the lifter told. */
    private fun startsAtTheLowestWeight() {
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("told") { AUTO_WEIGHT_STILL_READING in messages }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        assertFalse(repo.rememberedReadForTest())
    }

    @Test
    fun `an AUTO step loads no first-time weight after a failed read, and the retry loads the saved one`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        assertTrue(repo.uiStateFlow.value.autoAdjustWeights)
        startsAtTheLowestWeight()
        // The kiosk reads again by itself; once a read lands, the saved weight loads.
        readsFail.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
    }

    @Test
    fun `an AUTO step loads no first-time weight while the first read gave up waiting for queued saves`() {
        relaunchWithSavedAutoWeight()
        val savesStuck = AtomicBoolean(true)
        repo.rememberedReloadWaitMsForTest = 100L
        repo.whileRememberedSavesAwaitedForTest = { if (savesStuck.get()) delay(5_000) }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        savesStuck.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
    }

    @Test
    fun `an AUTO step started while the first read is still running waits for it, not for a first-time weight`() {
        relaunchWithSavedAutoWeight()
        val reading = CompletableDeferred<Unit>()
        val readMayFinish = CompletableDeferred<Unit>()
        repo.beforeRememberedReadForTest = {
            reading.complete(Unit)
            readMayFinish.await()
        }
        // The launch's refresh shows the lifters, then reads the saved weights; the start reads Alex's Auto-Adjust
        // setting and records itself meanwhile.
        val refresh = scope.launch { repo.refreshAppState() }
        runBlocking { withTimeout(5_000) { reading.await() } }
        startsAtTheLowestWeight()
        readMayFinish.complete(Unit)
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
        runBlocking { withTimeout(5_000) { refresh.join() } }
    }

    @Test
    fun `once the saved weights are read an AUTO step loads the saved one at once`() {
        relaunchWithSavedAutoWeight()
        runBlocking { repo.refreshAppState() }
        assertTrue(repo.rememberedReadForTest())
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
        assertTrue(AUTO_WEIGHT_STILL_READING !in messages, "$messages")
    }

    @Test
    fun `a weight the lifter set while the saved weights were read is kept`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        repo.stepWeight(5.0)
        val lifters = lowestLb() + 5.0
        awaitTrue("lifter's weight") { telemetry().targetWeightLb == lifters }
        readsFail.set(false)
        // A read lands (the held weight is let go in the same step), and the lifter's weight stays.
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        assertEquals(lifters, telemetry().targetWeightLb)
        assertTrue(AUTO_WEIGHT_READ_NOT_LOADED !in messages, "$messages")
    }

    @Test
    fun `a set lifted at the lowest weight after a tap that kept it there never replaces the saved one`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        // A -5 tap at the lowest weight: a weight set by hand that leaves it where it was
        repo.stepWeight(-5.0)
        readsFail.set(false)
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        Thread.sleep(300)
        // The tap is kept: the saved weight doesn't load over it
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // The set lifted there, 2 short, adjusts nothing: the next set loads the saved weight
        lift(reps = 8, lb = lowestLb())
        repo.logCompletedSet(8)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
        drainSaves()
        assertEquals(30.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a set lifted at a weight chosen by hand on a held step adjusts as any`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        // The lifter sets 25 lb themselves while the saved weights aren't read
        repeat(4) { repo.stepWeight(5.0) }
        awaitTrue("lifter's weight") { telemetry().targetWeightLb == 25.0 }
        readsFail.set(false)
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        Thread.sleep(300)
        assertEquals(25.0, telemetry().targetWeightLb)
        // Lifted there, 2 short: the weight they lifted is adjusted (-10%), as any AUTO set's
        lift(reps = 8, lb = 25.0)
        repo.logCompletedSet(8)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        val adjusted = AutoAdjust.nextWeightLb(25.0, 8, 10).weightLb
        assertTrue(adjusted < 25.0, "$adjusted")
        awaitTrue("adjusted weight saved") {
            savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb == adjusted
        }
    }

    /** Alex's routine: a typed 40 lb Row set, then an AUTO Bench set at 10 reps (45 lb typed). */
    private fun startRowThenAutoBench() {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-row-auto", userId = "u-alex", name = "Row then auto",
                blocks = listOf(
                    WorkoutBlock(
                        items = listOf(WorkoutBlockItem(ROW, sets = 1, targetReps = 10, targetWeightLb = 40.0))
                    ),
                    WorkoutBlock(
                        items = listOf(
                            WorkoutBlockItem(BENCH, sets = 1, targetReps = 10, targetWeightLb = 45.0, autoWeight = true)
                        )
                    )
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.isNotEmpty() }
        awaitTrue("row weight") { telemetry().targetWeightLb == 40.0 }
    }

    @Test
    fun `a lifter switch's suggested weight never goes out over the AUTO weight its records let load`() {
        runBlocking {
            repo.localEngine.setAutoAdjustWeights("u-sam", true)
            val session = repo.localEngine.createSession("u-sam")
            repo.localEngine.logSet(session.id, "u-sam", BENCH, setNumber = 1, weightLb = 100.0, repsCompleted = 5)
            repo.localEngine.completeSession(session.id)
        }
        val pr = runBlocking { repo.localEngine.getPrs("u-sam") }.first { it.exerciseId == BENCH }
        val firstTime = AutoAdjust.firstTimeWeightLb(45.0, true, true, pr.maxWeightLb, pr.oneRepMaxEst, 10)
        val suggested = kotlin.math.round(pr.maxWeightLb * 0.85 / 5.0) * 5.0
        assertTrue(firstTime != suggested && firstTime > lowestLb(), "$firstTime vs $suggested")
        assertTrue(repo.rememberedReadForTest())
        frame(on = false, lb = 50.0)
        startRowThenAutoBench()
        // Sam is switched to; the switch's refresh reads Sam's setting, then waits on Sam's records
        val recordsMayLand = CompletableDeferred<Unit>()
        repo.beforePrsReadForTest = { if (repo.uiStateFlow.value.activeUser?.id == "u-sam") recordsMayLand.await() }
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        awaitTrue("Sam's Auto-Adjust read") { repo.autoAdjustKnownForTest("u-sam") == true }
        // Next, before Sam's records land: the AUTO step is held at the lowest weight
        repo.stepRoutine(1)
        awaitTrue("bench step") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        val shown = java.util.Collections.synchronizedList(mutableListOf<Double>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { repo.telemetryFlow.collect { shown += it.targetWeightLb } }
        // Sam's records land: the held step loads Sam's first-time weight, and the switch's suggestion stays out
        recordsMayLand.complete(Unit)
        awaitTrue("Sam's first-time weight") { telemetry().targetWeightLb == firstTime }
        Thread.sleep(500)
        assertEquals(firstTime, telemetry().targetWeightLb)
        assertTrue(suggested !in shown, "the switch's suggestion went out: $shown")
    }

    @Test
    fun `a lifter switch's suggested weight never goes out while their AUTO step is held for the saved weights`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        frame(on = false, lb = 50.0)
        startRowThenAutoBench()
        // Sam takes over, then Alex again: Alex's switch reads Alex's records (a 100 lb Bench best) after Next
        repo.switchUser("u-sam")
        awaitTrue("Sam active") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        Thread.sleep(300)
        val recordsMayLand = CompletableDeferred<Unit>()
        repo.beforePrsReadForTest = { if (repo.uiStateFlow.value.activeUser?.id == "u-alex") recordsMayLand.await() }
        repo.switchUser("u-alex")
        awaitTrue("Alex active") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
        awaitTrue("Alex's Auto-Adjust read") { repo.autoAdjustKnownForTest("u-alex") == true }
        // Next, the saved weights still unread: the AUTO step is held at the lowest weight
        repo.stepRoutine(1)
        awaitTrue("bench step") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        val shown = java.util.Collections.synchronizedList(mutableListOf<Double>())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { repo.telemetryFlow.collect { shown += it.targetWeightLb } }
        // Alex's records land and the switch works out its suggestion (85 lb): not sent while the step is held
        recordsMayLand.complete(Unit)
        awaitTrue("Alex's records shown") { repo.uiStateFlow.value.prs.any { it.exerciseId == BENCH } }
        Thread.sleep(1_000)
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        assertTrue(85.0 !in shown, "the switch's suggestion went out: $shown")
        // The saved weight loads once read
        readsFail.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
    }

    @Test
    fun `a step changed before the saved weights are read keeps its own weight when they are`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        frame(on = false, lb = 50.0)
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-auto-row", userId = "u-alex", name = "Auto then row",
                blocks = listOf(
                    WorkoutBlock(items = listOf(WorkoutBlockItem(BENCH, sets = 1, targetReps = 10, autoWeight = true))),
                    WorkoutBlock(
                        items = listOf(WorkoutBlockItem(ROW, sets = 1, targetReps = 10, targetWeightLb = 40.0))
                    )
                )
            )
        )
        awaitTrue("told") { AUTO_WEIGHT_STILL_READING in messages }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // The lifter goes on to the Row step (a typed 40 lb) before any read lands.
        repo.stepRoutine(1)
        awaitTrue("row step") { repo.uiStateFlow.value.activeExerciseId == ROW }
        awaitTrue("row weight") { telemetry().targetWeightLb == 40.0 }
        readsFail.set(false)
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        Thread.sleep(300)
        assertEquals(40.0, telemetry().targetWeightLb)
        assertTrue(AUTO_WEIGHT_READ_NOT_LOADED !in messages && AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `reps counted at the lowest weight keep it when the saved weights are read, and the lifter is told`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        lift(reps = 3, lb = lowestLb())
        readsFail.set(false)
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        awaitTrue("told") { AUTO_WEIGHT_READ_NOT_LOADED in messages }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // That set, logged now the weights are read, adjusts nothing: the next set loads the saved weight.
        repo.logCompletedSet(3)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
        drainSaves()
        assertEquals(30.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a setting read on the retry's last attempt still has the lifter's records read, and their weight loads`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB }
        // Nothing held for Alex, so no retry run is going yet: Sam's reads below are all one run's
        assertTrue(repo.rememberedReadForTest())
        assertTrue(AUTO_WEIGHT_STILL_READING !in messages, "$messages")
        // Sam's setting reads all fail but the retry's last, and their records (none) can't be read until it lands:
        // nothing is remembered for Sam, so the step waits on both. Its 10 reps meet the goal with the Auto-Complete
        // timer off, so the release logs the set (a tap as well would race that log).
        val retryField =
            SwonalRepository::class.java.getDeclaredField("rememberedReadRetry").apply { isAccessible = true }
        val retryReads = java.util.concurrent.atomic.AtomicInteger(0)
        val recordsFail = AtomicBoolean(true)
        repo.beforeAutoAdjustReadForTest = {
            val inRetry = kotlin.coroutines.coroutineContext[Job] === retryField.get(repo)
            if (!inRetry || retryReads.incrementAndGet() < RememberedSettingsCache.READ_RETRIES) {
                throw java.io.IOException("read failed")
            }
            recordsFail.set(false)
        }
        repo.beforePrsReadForTest = { if (recordsFail.get()) throw java.io.IOException("read failed") }
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            repo.switchUser("u-sam")
            awaitTrue("Sam active", SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        }
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB)
        awaitTrue("advanced", 2 * SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.currentStepIdx == 1 }
        assertNull(repo.beforeLogSetAdvanceForTest)
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // The last attempt reads the setting (ON): a run then reads Sam's records, and their first-time weight loads
        awaitTrue("Sam's first-time weight", timeoutMs = 15_000) {
            telemetry().targetWeightLb == AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB
        }
        assertEquals(RememberedSettingsCache.READ_RETRIES, retryReads.get())
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `records first waited on late in a retry run still get a full run of reads`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        frame(on = false, lb = 50.0)
        startBench(auto = true)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB }
        assertTrue(repo.rememberedReadForTest())
        assertTrue(AUTO_WEIGHT_STILL_READING !in messages, "$messages")
        // Sam's setting can't be read, and neither can their records (none) until after Sam's own toggle
        val retryField =
            SwonalRepository::class.java.getDeclaredField("rememberedReadRetry").apply { isAccessible = true }
        val retryReads = java.util.concurrent.atomic.AtomicInteger(0)
        val thirdReadMayFail = CompletableDeferred<Unit>()
        val toggled = AtomicBoolean(false)
        val recordsFail = AtomicBoolean(true)
        repo.beforeAutoAdjustReadForTest = {
            if (kotlin.coroutines.coroutineContext[Job] === retryField.get(repo)) {
                // The third (of four) stays out until Sam has toggled: the last attempt can't come first
                if (retryReads.incrementAndGet() == RememberedSettingsCache.READ_RETRIES - 1) thirdReadMayFail.await()
            }
            throw java.io.IOException("read failed")
        }
        repo.beforePrsReadForTest = {
            // The first records read after the toggle fails too; later ones succeed
            if (recordsFail.get()) {
                if (toggled.get()) recordsFail.set(false)
                throw java.io.IOException("read failed")
            }
        }
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            repo.switchUser("u-sam")
            awaitTrue("Sam active", SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        }
        // Its 10 reps meet the goal with the Auto-Complete timer off: the release logs the set, with the gates and the
        // hook above already in place (a tap as well would race that log)
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB)
        awaitTrue("advanced", 2 * SWITCH_STEP_TIMEOUT_MS) { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("lowest weight", SWITCH_STEP_TIMEOUT_MS) { telemetry().targetWeightLb == lowestLb() }
        // Sam turns Auto-Adjust on while the retry's third setting read (of four) is out; it fails, and the last
        // attempt then reads only Sam's records, once, and that read fails
        awaitTrue("third retry read", timeoutMs = 10_000) {
            retryReads.get() == RememberedSettingsCache.READ_RETRIES - 1
        }
        toggled.set(true)
        repo.setAutoAdjustWeights(true)
        thirdReadMayFail.complete(Unit)
        // The records get a run of their own reads: the next succeeds, and Sam's first-time weight loads
        awaitTrue("Sam's first-time weight", timeoutMs = 15_000) {
            telemetry().targetWeightLb == AutoAdjust.AUTO_FIRST_TIME_WEIGHT_LB
        }
        assertFalse(recordsFail.get())
        assertTrue(AUTO_WEIGHT_UNREADABLE !in messages, "$messages")
    }

    @Test
    fun `the next set of a held step is held again, so a weight set by hand on the set before doesn't drop it`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        // The lifter sets a weight by hand on set 1, then goes on to set 2 (same exercise and rep goal): held too
        repo.stepWeight(5.0)
        awaitTrue("lifter's weight") { telemetry().targetWeightLb == lowestLb() + 5.0 }
        repo.stepRoutine(1)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        // Set 2's own hold: the weight set by hand on set 1 doesn't stop its saved weight loading
        readsFail.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
    }

    @Test
    fun `a rep added by hand at the lowest weight keeps it when the saved weights are read, and the lifter is told`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        // The board counted nothing; the lifter adds a rep by hand
        assertTrue(repo.adjustSetReps(1))
        readsFail.set(false)
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        awaitTrue("told") { AUTO_WEIGHT_READ_NOT_LOADED in messages }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
    }

    @Test
    fun `a set lifted at the lowest weight after a held step's saved weight went out never replaces the saved one`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        readsFail.set(false)
        awaitTrue("saved weight sent", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
        // The socket took it, but the motor never applied it (a daemon's refusal, or a link that dropped): the board
        // reads the lowest weight, and the set is lifted there, 2 short. It adjusts nothing.
        lift(reps = 8, lb = lowestLb())
        repo.logCompletedSet(8)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
        drainSaves()
        assertEquals(30.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a set lifted at the saved weight a held step loaded adjusts as any`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        readsFail.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
        // Lifted at 30 lb, 2 short: -10%
        lift(reps = 8, lb = 30.0)
        repo.logCompletedSet(8)
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 27.0 }
        awaitTrue("adjusted weight saved") {
            savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb == 27.0
        }
    }

    @Test
    fun `a set at the lowest weight whose saved one was read with the weight on never replaces the saved one`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        // The lifter engages at the lowest weight; the read lands meanwhile, so the saved weight can't load.
        frame(on = true, lb = lowestLb())
        readsFail.set(false)
        awaitTrue("read", timeoutMs = 10_000) { repo.rememberedReadForTest() }
        awaitTrue("told") { AUTO_WEIGHT_READ_NOT_LOADED in messages }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // They lift that set at the lowest weight: it adjusts nothing, and the next set gets the saved one. With the
        // Auto-Complete timer off, its release at the rep goal logs it. No tap: one made once that log has counted the
        // set is for the next set, and would log that one too, so the set below would be the routine's last.
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        frame(on = true, reps = 10, lb = lowestLb())
        frame(on = false, lb = lowestLb())
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
        drainSaves()
        assertEquals(30.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
        // That log ended it: the next set, lifted, released and logged 2 short at 30 lb, adjusts as any (-10%).
        lift(reps = 8, lb = 30.0)
        repo.logCompletedSet(8)
        awaitTrue("advanced again") { repo.uiStateFlow.value.currentStepIdx == 2 }
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 27.0 }
        awaitTrue("adjusted weight saved") {
            savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb == 27.0
        }
    }

    @Test
    fun `a set lifted at the lowest weight while the saved weights are unread never replaces the saved one`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        assertEquals(0, repo.uiStateFlow.value.autoCompleteTimerSec)
        lift(reps = 10, lb = lowestLb())
        awaitTrue("advanced") { repo.uiStateFlow.value.currentStepIdx == 1 }
        // The next set waits too; once a read lands it gets the saved weight, not one adjusted from the lowest.
        readsFail.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
        drainSaves()
        assertEquals(30.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a held AUTO step the lifter came back to while its set saved still loads once read`() {
        relaunchWithSavedAutoWeight()
        // No retry reads in this test: the read below decides it, and no retry gives up first however slowly it runs
        repo.rememberedReadRetryMsForTest = 60_000L
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        assertTrue(repo.autoWeightHeldForTest("u-alex"))
        // While set 1 saves, the lifter taps Next and Back: set 1 shows again, a new set of theirs to lift and log,
        // held afresh. The log ends no set that is current, so it leaves that hold.
        val heldAgain = AtomicBoolean(false)
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.stepRoutine(1)
            awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
            repo.stepRoutine(-1)
            awaitTrue("set 1 again") { repo.uiStateFlow.value.currentStepIdx == 0 }
            heldAgain.set(repo.autoWeightHeldForTest("u-alex"))
        }
        val logFinished = AtomicBoolean(false)
        repo.beforeLogSetFinishForTest = { logFinished.set(true) }
        // Short of the goal, so the release logs nothing: the tap below is the set's one log
        lift(reps = 8, lb = lowestLb())
        repo.logCompletedSet(8)
        awaitTrue("logged") { logFinished.get() }
        assertTrue(heldAgain.get(), "set 1 was held afresh as it showed again")
        assertEquals(0, repo.uiStateFlow.value.currentStepIdx)
        assertTrue(repo.autoWeightHeldForTest("u-alex"), "the hold of the set shown outlives the log")
        // The saved weights are read: set 1 loads Alex's saved 30 lb
        readsFail.set(false)
        runBlocking { repo.refreshAppState() }
        awaitTrue("saved weight") { telemetry().targetWeightLb == 30.0 }
    }

    @Test
    fun `when no retry can read the saved weights the AUTO step stays at the lowest weight and the lifter is told`() {
        relaunchWithSavedAutoWeight()
        repo.beforeRememberedReadForTest = { throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        startsAtTheLowestWeight()
        // The retries wait 0.5, 1, 2 and 4 s.
        awaitTrue("told", timeoutMs = 15_000) { AUTO_WEIGHT_UNREADABLE in messages }
        assertEquals(lowestLb(), telemetry().targetWeightLb)
        // A refresh's read that lands later loads nothing under the lifter: the held weight was let go.
        repo.beforeRememberedReadForTest = null
        runBlocking { repo.refreshAppState() }
        assertTrue(repo.rememberedReadForTest())
        assertEquals(lowestLb(), telemetry().targetWeightLb)
    }

    /**
     * Waits up to [timeoutMs] for [condition]. A timeout's error starts at the caller's line, not this one's (nor
     * that of a bridge or accessor the call goes through, such as one without [timeoutMs]): the CI log shows a
     * failure as its exception and the line it was thrown at, without the message, so it then names the wait that
     * timed out.
     */
    private fun awaitTrue(what: String, timeoutMs: Long = 15_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what").apply {
            stackTrace = stackTrace.dropWhile { "awaitTrue" in it.methodName }.toTypedArray()
        }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
        }
    }

    private fun testContext(dir: java.io.File): Context {
        val prefs = InMemorySharedPreferences()
        return object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): java.io.File = dir
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getApplicationContext(): Context = this
        }
    }

    private companion object {
        const val BENCH = "ex-bench"
        const val ROW = "ex-row"
        const val PRESS = "ex-press"

        /**
         * The waits of a switch to another lifter made as a set is logged, and of the advance after it: on a loaded
         * CI runner the switch's coroutine and the log's can each wait seconds to run, which 5 s didn't always cover.
         * The switch's own wait runs in the log's advance hook, off the test's thread: if it times out, the test fails
         * at its "advanced" wait, which waits twice as long (it starts first).
         */
        const val SWITCH_STEP_TIMEOUT_MS = 15_000L

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Arms", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" },
                { "id": "ex-press", "name": "Overhead Press", "muscleGroup": "Shoulders", "accessory": "HANDLES", "defaultWeight": 20, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }

    private fun startBenchPerSide(sets: Int = 2) {
        repo.startWorkoutTemplate(
            WorkoutTemplate(
                id = "t-sides", userId = "u-alex", name = "Sides",
                blocks = listOf(
                    WorkoutBlock(
                        items = listOf(
                            WorkoutBlockItem(BENCH, sets = sets, targetReps = 10, targetWeightLb = 45.0, autoWeight = true, perSide = true)
                        )
                    )
                )
            )
        )
        awaitTrue("routine started") { repo.uiStateFlow.value.routineSteps.map { it.side } == List(sets) { listOf(1, 2) }.flatten() }
    }

    @Test
    fun `an AUTO set's two sides are lifted at one weight, and the weaker side adjusts the next set`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 8, lb = 20.0)
        repo.logCompletedSet(8)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        drainSaves()
        assertEquals(20.0, telemetry().targetWeightLb, "Side 2 is lifted at Side 1's weight")
        // Side 2 beats the goal, but Side 1 was 2 short: -10% for the next set, not more
        lift(reps = 12, lb = 20.0)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 2 }
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 18.0 }
        awaitTrue("adjusted weight saved") { savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb == 18.0 }
    }

    @Test
    fun `a safety cutout on Side 1 keeps the whole set from adjusting`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 4, lb = 20.0, cutout = true)
        repo.logCompletedSet(4)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        lift(reps = 12, lb = 20.0)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 2 }
        drainSaves()
        assertEquals(20.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `Side 1 alone never adjusts, also when Side 2 is logged with nothing lifted`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 14, lb = 20.0)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        drainSaves()
        assertEquals(20.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
        repo.logCompletedSet(3)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 2 }
        drainSaves()
        assertEquals(20.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a weak Side 1 entered by hand still counts for its set`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        repo.logCompletedSet(5)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        lift(reps = 14, lb = 20.0)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 2 }
        drainSaves()
        assertTrue(savedPref("u-alex", BENCH, ExercisePref.routineScope(10))!!.weightLb < 20.0)
    }

    @Test
    fun `an AUTO weight still being read for Side 1 loads on Side 2 after Next`() {
        relaunchWithSavedAutoWeight()
        val readsFail = AtomicBoolean(true)
        repo.beforeRememberedReadForTest = { if (readsFail.get()) throw java.io.IOException("read failed") }
        runBlocking { repo.refreshAppState() }
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("lowest weight") { telemetry().targetWeightLb == lowestLb() }
        repo.stepRoutine(1)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        readsFail.set(false)
        awaitTrue("saved weight", timeoutMs = 10_000) { telemetry().targetWeightLb == 30.0 }
    }

    /** The AUTO weight saved for the per-side bench after a strong Side 2: still the first-time one, not adjusted. */
    private fun finishSetStrongAndExpectNoAdjust(expectedIdx: Int) {
        lift(reps = 12, lb = 20.0)
        awaitTrue("Side 2 logged") { repo.uiStateFlow.value.currentStepIdx == expectedIdx }
        drainSaves()
        assertEquals(20.0, savedPref("u-alex", BENCH, ExercisePref.routineScope(10))?.weightLb)
    }

    @Test
    fun `a Work-In partner's side doesn't take the place of a lifter's Side 1`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        repo.setPartnerMode(true, "u-sam")
        awaitTrue("Work In") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        lift(reps = 4, lb = 20.0, cutout = true)
        repo.logCompletedSet(4)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        // Sam takes Side 1 of the same set in between.
        repo.switchUser("u-sam")
        awaitTrue("Sam") { repo.uiStateFlow.value.activeUser?.id == "u-sam" }
        repo.stepRoutine(-1)
        awaitTrue("Sam on Side 1") { repo.uiStateFlow.value.currentStepIdx == 0 }
        frame(on = false, lb = 20.0)
        repo.logCompletedSet(10)
        awaitTrue("Sam's Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        repo.switchUser("u-alex")
        awaitTrue("Alex") { repo.uiStateFlow.value.activeUser?.id == "u-alex" }
        finishSetStrongAndExpectNoAdjust(expectedIdx = 2)
    }

    @Test
    fun `another set's Side 1 doesn't take the place of a set's own`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        lift(reps = 4, lb = 20.0, cutout = true)
        repo.logCompletedSet(4)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        // On to set 2's Side 1, logged, then back for set 1's Side 2.
        repo.stepRoutine(1)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 2 }
        frame(on = false, lb = 20.0)
        repo.logCompletedSet(10)
        awaitTrue("set 2, Side 2") { repo.uiStateFlow.value.currentStepIdx == 3 }
        repo.stepRoutine(-1)
        awaitTrue("back on set 2, Side 1") { repo.uiStateFlow.value.currentStepIdx == 2 }
        repo.stepRoutine(-1)
        awaitTrue("set 1, Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        finishSetStrongAndExpectNoAdjust(expectedIdx = 2)
    }

    @Test
    fun `the switch-sides rest label doesn't follow the lifter to another set`() {
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        repo.logCompletedSet(10)
        awaitTrue("Side 2") { repo.uiStateFlow.value.currentStepIdx == 1 }
        assertTrue(repo.uiStateFlow.value.restIsSideSwitch)
        repo.stepRoutine(1)
        awaitTrue("set 2") { repo.uiStateFlow.value.currentStepIdx == 2 }
        assertEquals(false, repo.uiStateFlow.value.restIsSideSwitch)
    }

    @Test
    fun `a Side 1 that saves after the lifter moved on to another set brings no switch-sides label`() {
        frame(on = false, lb = 50.0)
        startBenchPerSide()
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.stepRoutine(1)
            repo.stepRoutine(1)
        }
        val before = repo.setsLoggedFlow.value
        repo.logCompletedSet(10)
        awaitTrue("the set is logged") { repo.setsLoggedFlow.value > before }
        assertEquals(2, repo.uiStateFlow.value.currentStepIdx)
        Thread.sleep(200)
        assertEquals(false, repo.uiStateFlow.value.restIsSideSwitch)
    }
}
