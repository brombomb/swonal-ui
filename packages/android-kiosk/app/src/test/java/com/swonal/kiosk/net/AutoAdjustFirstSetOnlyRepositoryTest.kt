package com.swonal.kiosk.net

import android.content.Context
import android.content.SharedPreferences
import com.swonal.kiosk.model.ExercisePref
import com.swonal.kiosk.model.SafetyEvent
import com.swonal.kiosk.model.TelemetryFrame
import com.swonal.kiosk.model.WorkoutBlock
import com.swonal.kiosk.model.WorkoutBlockItem
import com.swonal.kiosk.model.WorkoutTemplate
import com.swonal.kiosk.model.WsInboundMessage
import com.swonal.kiosk.util.IdleActivityTracker
import com.swonal.kiosk.util.PlaintextTestCipher
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Auto-Adjust "First Set Only" as SwonalRepository runs it: in a routine, only an exercise's first logged
 * AUTO set of the workout changes the lifter's remembered AUTO weight; later sets (any rep goal) leave it
 * and say nothing. Per lifter in Work-In, again in a new workout, unchanged with the setting off and in
 * Free Lift. Same harness as [AutoAdjustRepositoryTest].
 */
class AutoAdjustFirstSetOnlyRepositoryTest {

    init {
        IdleActivityTracker.clock = { System.nanoTime() / 1_000_000L }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messages = CopyOnWriteArrayList<String>()
    /** Every remembered-settings row the save queue wrote, in order. */
    private val saved = CopyOnWriteArrayList<ExercisePref>()
    private lateinit var mockDaemon: NanoHTTPD
    private lateinit var localDaemon: LocalDaemonFailSafeClient
    private lateinit var repo: SwonalRepository

    @BeforeEach
    fun setUp() {
        mockDaemon = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response =
                newFixedLengthResponse(Response.Status.OK, "application/json", """{"ok":true}""")
        }
        mockDaemon.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
        localDaemon = LocalDaemonFailSafeClient(
            daemonBaseUrlProvider = { "http://127.0.0.1:${mockDaemon.listeningPort}" },
            scope = scope,
            uiAliveCheck = { true }
        )
        val tempDir = Files.createTempDirectory("swonal-first-set-test-").toFile()
        val prefs = SwonalPreferences(testContext(tempDir))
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
        repo.beforeRememberedSaveForTest = { saved += it }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            repo.effectsFlow.collect { if (it is KioskEffect.ShowMessage) messages += it.message }
        }
        val ui = repo.uiStateFlow.value
        assertEquals("u-alex", ui.activeUser?.id)
        assertEquals(BENCH, ui.activeExercise?.id)
    }

    @AfterEach
    fun tearDown() {
        localDaemon.stop()
        scope.cancel()
        mockDaemon.stop()
    }

    private fun frame(on: Boolean, reps: Int = 0, lb: Double = 50.0) =
        repo.handleLocalTelemetryFrame(TelemetryFrame(weightEnabled = on, repCount = reps, targetWeightLb = lb))

    private fun savedPref(userId: String, exerciseId: String, scope: String = ExercisePref.SCOPE_FREE_LIFT): ExercisePref? =
        runBlocking { repo.localEngine.getExercisePref(userId, exerciseId, scope) }

    /** The remembered AUTO row of [userId] on bench at rep goal [reps]. */
    private fun autoRow(userId: String = "u-alex", reps: Int = 10) = savedPref(userId, BENCH, ExercisePref.routineScope(reps))

    private fun telemetry() = repo.latestTelemetryFrame()

    private fun step() = repo.uiStateFlow.value.currentStepIdx

    /** "Next set" / "next time" messages: the ones that tell of an Auto-Adjust change. */
    private fun changeMessages() = messages.filter { "↑" in it || "↓" in it }

    /**
     * Waits until [n] attachment rows were saved in all. Every remembered lift (each release with reps and
     * each logged set) saves one, after its AUTO row, and the queue saves in order: so once the [n]th is
     * there, every AUTO row of the lifts before it was written or skipped.
     */
    private fun awaitLiftsSaved(@Suppress("UNUSED_PARAMETER") n: Int) =
        runBlocking { repo.awaitRememberedSavesForTest() }

    private fun autoAdjust(on: Boolean, userId: String = "u-alex") {
        repo.setAutoAdjustWeights(on)
        awaitTrue("Auto-Adjust saved") { runBlocking { repo.localEngine.getAutoAdjustWeights(userId) } == on }
    }

    private fun firstSetOnly(on: Boolean) {
        assertTrue(repo.setAutoAdjustFirstSetOnly(on, "u-alex"))
        assertEquals(on, repo.isAutoAdjustFirstSetOnly("u-alex"))
    }

    private fun startRoutine(items: List<WorkoutBlockItem>) {
        val before = repo.uiStateFlow.value.sessionState.activeSessionId
        repo.startWorkoutTemplate(
            WorkoutTemplate(id = "t-first-set", userId = "u-alex", name = "First Set", blocks = items.map { WorkoutBlock(items = listOf(it)) })
        )
        awaitTrue("routine started") {
            val ui = repo.uiStateFlow.value
            ui.routineSteps.isNotEmpty() && ui.currentStepIdx == 0 &&
                ui.sessionState.activeSessionId != null && ui.sessionState.activeSessionId != before
        }
    }

    private fun startBench(sets: Int = 3, targetReps: Int = 10) =
        startRoutine(listOf(WorkoutBlockItem(BENCH, sets = sets, targetReps = targetReps, targetWeightLb = 45.0, autoWeight = true)))

    /** One lift of [reps] at [lb], released, with an optional safety cutout reported during it. */
    private fun lift(reps: Int, lb: Double, cutout: Boolean = false) {
        frame(on = false, lb = lb)
        frame(on = true, lb = lb)
        frame(on = true, reps = reps, lb = lb)
        if (cutout) repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent()))
        frame(on = false, lb = lb)
    }

    /**
     * [lift], then the set is logged as a lifter's would be. With the Auto-Complete timer off, a release at
     * the rep goal of the routine step shown or above auto-logs the set, so there is no tap then: one would
     * race that log, and once the log has counted the set, the tap is for the next step (see
     * [SwonalRepository.logCompletedSet]) and would log these reps there too. Below the goal, with the timer
     * on, or with no routine step (Free Lift), nothing logs the set on its release: "Complete & Log Set" is
     * tapped. [reps] is the set's whole count (one lift per set). A release while a workout is still
     * finishing isn't auto-logged: callers wait for the finish first (see T4).
     */
    private fun liftAndTap(reps: Int, lb: Double, cutout: Boolean = false) {
        val ui = repo.uiStateFlow.value
        val autoLogs = ui.autoCompleteTimerSec == 0 && ui.currentStep?.let { reps >= it.targetReps } == true
        lift(reps, lb, cutout)
        if (!autoLogs) repo.logCompletedSet(reps)
    }

    /**
     * [liftAndTap]s [reps] at [lb] and waits for step [nextIdx]. The motor reads [markLb] just before the
     * step advances, so a wait for the next step's weight sees the weight that step loads, not one left on
     * from before.
     */
    private fun liftAndLog(reps: Int, lb: Double, nextIdx: Int, markLb: Double = 99.0) {
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            frame(on = false, lb = markLb)
        }
        liftAndTap(reps, lb)
        awaitTrue("step $nextIdx") { step() == nextIdx }
        assertNull(repo.beforeLogSetAdvanceForTest)
    }

    /** The AUTO rows (rep goal [reps]) the save queue wrote, in order. */
    private fun autoSaves(reps: Int = 10) = saved.filter { it.scope == ExercisePref.routineScope(reps) }

    @Test
    fun `set 1 adjusts from its log, never from its release, and tells the lifter (T1)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        // Beat the goal by 2: +10%, loaded for set 2 and remembered
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 22.0 }
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        awaitLiftsSaved(2)
        // Written once, from the log: the release (raw save, first in the queue) saved its attachment only
        assertEquals(ExercisePref.SCOPE_ATTACHMENT, saved.first().scope)
        assertEquals(listOf(12), autoSaves().map { it.lastReps })
        awaitTrue("change told") { changeMessages().size == 1 }
        assertTrue("22 lb" in changeMessages().single())
    }

    @Test
    fun `set 1 logged by its tap adjusts once too (T1, Auto-Complete on)`() {
        autoAdjust(true)
        firstSetOnly(true)
        // With an Auto-Complete timer set, a release at the rep goal doesn't log the set (on the Tonal its
        // countdown would), so "Complete & Log Set" logs it. No countdown runs here: the harness shows no
        // hardware link
        repo.setAutoCompleteTimerSec(60)
        awaitTrue("Auto-Complete saved") { runBlocking { repo.localEngine.getAutoCompleteTimerSec("u-alex") } == 60 }
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // The screen's timer is what liftAndTap reads: with it set, both sets below are tapped
        assertEquals(60, repo.uiStateFlow.value.autoCompleteTimerSec)
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 22.0 }
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        assertEquals(60, repo.uiStateFlow.value.autoCompleteTimerSec)
        // Set 2 beats the goal by 4, also tapped: plain Auto-Adjust would load 24 lb for set 3
        liftAndLog(reps = 14, lb = 22.0, nextIdx = 2)
        awaitTrue("set 3 loads set 1's weight") { telemetry().targetWeightLb == 22.0 }
        awaitLiftsSaved(4)
        assertEquals(22.0, autoRow()?.weightLb)
        assertEquals(12, autoRow()?.lastReps)
        awaitTrue("change told") { changeMessages().isNotEmpty() }
        assertEquals(1, changeMessages().size)
        assertTrue("22 lb" in changeMessages().single())
    }

    @Test
    fun `set 1 lifted twice adjusts once, from the logged reps (T2)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // A partial lift: 5 reps released, then the lifter goes again in the same set
        lift(reps = 5, lb = 20.0)
        awaitLiftsSaved(1)
        assertNull(autoRow())
        // Its release at the rep goal auto-logs the set: no tap (see liftAndTap)
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            frame(on = false, lb = 99.0)
        }
        frame(on = true, reps = 5, lb = 20.0)
        frame(on = true, reps = 12, lb = 20.0)
        frame(on = false, lb = 20.0)
        awaitTrue("step 1") { step() == 1 }
        awaitTrue("adjusted weight loaded") { telemetry().targetWeightLb == 22.0 }
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        awaitLiftsSaved(3)
        // Neither release saved an AUTO row: only the log did, with its reps
        assertEquals(listOf(12), autoSaves().map { it.lastReps })
    }

    @Test
    fun `later sets keep set 1's weight, say nothing, and the next workout starts there (T4)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("set 2 loads 22 lb") { telemetry().targetWeightLb == 22.0 }
        // Set 2 misses the goal by 4: plain Auto-Adjust would lower set 3 to 19 lb
        liftAndLog(reps = 6, lb = 22.0, nextIdx = 2)
        awaitTrue("set 3 loads set 1's weight") { telemetry().targetWeightLb == 22.0 }
        // Set 3 beats it by 4: plain Auto-Adjust would remember 24 lb. Its log finishes the workout
        val finished = CountDownLatch(1)
        repo.beforeLogSetFinishForTest = {
            if (repo.localEngine.getSessionState().activeSessionId == null) finished.countDown()
        }
        liftAndTap(reps = 14, lb = 22.0)
        awaitLiftsSaved(6)
        assertEquals(22.0, autoRow()?.weightLb)
        assertEquals(12, autoRow()?.lastReps)
        assertTrue(saved.none { it.scope == ExercisePref.routineScope(10) && it.weightLb != 22.0 })

        // The next workout starts at set 1's weight, and its first set adjusts again. It starts once the
        // last log has finished the workout: until then a release isn't auto-logged (see liftAndTap)
        awaitTrue("workout finished") { finished.count == 0L }
        repo.beforeLogSetFinishForTest = null
        frame(on = false, lb = 99.0)
        startBench(sets = 3)
        awaitTrue("next workout loads 22 lb") { telemetry().targetWeightLb == 22.0 }
        liftAndLog(reps = 12, lb = 22.0, nextIdx = 1)
        awaitTrue("adjusted again") { autoRow()?.weightLb == 24.0 }
        // Only the two first sets told of a change: sets 2 and 3 said nothing
        awaitTrue("second change told") { changeMessages().size >= 2 }
        assertEquals(2, changeMessages().size)
        assertTrue("22 lb" in changeMessages()[0])
        assertTrue("24 lb" in changeMessages()[1])
    }

    @Test
    fun `a first set ended by a safety cutout uses up the adjustment (T5)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndTap(reps = 4, lb = 20.0, cutout = true)
        awaitTrue("advanced") { step() == 1 }
        // Remembered as lifted, never adjusted
        awaitTrue("cutout set saved") { autoRow()?.lastReps == 4 }
        assertEquals(20.0, autoRow()?.weightLb)
        // Set 2 beats the goal: no adjustment, the cutout set was the first
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 2)
        awaitTrue("set 3 loads 20 lb") { telemetry().targetWeightLb == 20.0 }
        awaitLiftsSaved(4)
        assertEquals(20.0, autoRow()?.weightLb)
        assertEquals(4, autoRow()?.lastReps)
    }

    @Test
    fun `a safety cutout reported just after set 1's log still makes it unadjusted (T6)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench()
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        // The cutout counts for the lift just logged: noted again, as lifted (the same lift, so still the first)
        repo.handleServerMessageForTest(WsInboundMessage.Safety(SafetyEvent()))
        awaitTrue("re-noted unadjusted") { autoRow()?.weightLb == 20.0 }
        assertEquals(12, autoRow()?.lastReps)
    }

    @Test
    fun `First Set Only turned on mid-workout holds an exercise already logged (T11)`() {
        autoAdjust(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("set 2 loads 22 lb") { telemetry().targetWeightLb == 22.0 }
        // Still off: set 2 adjusts as plain Auto-Adjust does
        liftAndLog(reps = 6, lb = 22.0, nextIdx = 2)
        awaitTrue("set 3 loads 19 lb") { telemetry().targetWeightLb == 19.0 }
        firstSetOnly(true)
        liftAndTap(reps = 14, lb = 19.0)
        awaitLiftsSaved(6)
        assertEquals(19.0, autoRow()?.weightLb)
        assertEquals(6, autoRow()?.lastReps)
    }

    @Test
    fun `the screen showing another session id mid-workout (server sync) doesn't start a new first set`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        val local = repo.uiStateFlow.value.sessionState.activeSessionId
        // While set 2 saves, a server session_state puts the server's id for this workout on screen, and
        // the session mirror doesn't put the engine's back before the set is noted
        repo.beforeSetSaveForTest = {
            repo.beforeSetSaveForTest = null
            repo.sessionMirrorForTest = { }
            showSessionId("server-session")
        }
        liftAndLog(reps = 6, lb = 22.0, nextIdx = 2)
        awaitLiftsSaved(4)
        // Still the server's id on screen: the set was noted under it (it is noted before the step advances)
        assertEquals("server-session", repo.uiStateFlow.value.sessionState.activeSessionId)
        repo.sessionMirrorForTest = null
        showSessionId(local)
        assertEquals(22.0, autoRow()?.weightLb)
        assertEquals(12, autoRow()?.lastReps)
    }

    @Test
    fun `a set lifted but never logged doesn't count, the first logged one adjusts (T7)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Set 1 lifted (a miss) and skipped without logging
        lift(reps = 5, lb = 20.0)
        awaitLiftsSaved(1)
        assertNull(autoRow())
        repo.stepRoutine(1)
        awaitTrue("set 2") { step() == 1 }
        awaitTrue("set 2 loads the unadjusted weight") { telemetry().targetWeightLb == 20.0 }
        // Set 2 is the first logged set: it adjusts
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 2)
        awaitTrue("set 3 loads 22 lb") { telemetry().targetWeightLb == 22.0 }
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        // Set 3 misses: nothing changes
        liftAndTap(reps = 6, lb = 22.0)
        awaitLiftsSaved(5)
        assertEquals(22.0, autoRow()?.weightLb)
        assertEquals(12, autoRow()?.lastReps)
    }

    @Test
    fun `a first set logged with reps entered and nothing counted uses up the adjustment`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Set 1: no lift seen, 8 reps entered by hand. Nothing is remembered for it, but it is logged
        repo.beforeLogSetAdvanceForTest = {
            repo.beforeLogSetAdvanceForTest = null
            frame(on = false, lb = 99.0)
        }
        repo.logCompletedSet(8)
        awaitTrue("set 2") { step() == 1 }
        awaitTrue("set 2 loaded") { telemetry().targetWeightLb != 99.0 }
        // Set 2 beats the goal: it isn't the first logged set, so nothing adjusts
        val lb = telemetry().targetWeightLb
        liftAndTap(reps = 12, lb = lb)
        awaitTrue("set 3") { step() == 2 }
        awaitLiftsSaved(2)
        assertNull(autoRow())
        assertTrue(changeMessages().isEmpty())
    }

    @Test
    fun `a first set a phone logged with no lift on the kiosk uses up the adjustment`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        val session = repo.uiStateFlow.value.sessionState.activeSessionId!!
        // The Companion logs set 1 (the set shown) with nothing lifted on the kiosk
        runBlocking {
            repo.logRemoteSet(session, BENCH, "u-alex", setNumber = 1) { lifterId ->
                repo.localEngine.logSet(
                    sessionId = session, userId = lifterId!!, exerciseId = BENCH, setNumber = 1,
                    weightLb = 20.0, repsCompleted = 8, remote = true
                )
            }.getOrThrow()
        }
        frame(on = false, lb = 99.0)
        repo.stepRoutine(1)
        awaitTrue("set 2") { step() == 1 }
        awaitTrue("set 2 loaded") { telemetry().targetWeightLb != 99.0 }
        // Set 2 beats the goal on the kiosk: not the first logged set, so nothing adjusts
        val lb = telemetry().targetWeightLb
        liftAndTap(reps = 12, lb = lb)
        awaitTrue("set 3") { step() == 2 }
        awaitLiftsSaved(2)
        assertNull(autoRow())
        assertTrue(changeMessages().isEmpty())
    }

    @Test
    fun `the same exercise later at another rep goal doesn't adjust (T8)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startRoutine(
            listOf(
                WorkoutBlockItem(BENCH, sets = 1, targetReps = 10, targetWeightLb = 45.0, autoWeight = true),
                WorkoutBlockItem(BENCH, sets = 1, targetReps = 6, targetWeightLb = 45.0, autoWeight = true)
            )
        )
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        // The 6-rep block: whatever it loads, beating its goal adjusts nothing
        awaitTrue("block 2 loaded") { telemetry().targetWeightLb != 99.0 }
        val loaded = telemetry().targetWeightLb
        liftAndTap(reps = 10, lb = loaded)
        awaitLiftsSaved(4)
        assertNull(autoRow(reps = 6))
        assertEquals(22.0, autoRow()?.weightLb)
    }

    @Test
    fun `in Work-In each lifter's first set adjusts, and a later one doesn't (T9)`() {
        autoAdjust(true)
        runBlocking { repo.localEngine.setAutoAdjustWeights("u-sam", true) }
        firstSetOnly(true)
        repo.prefs.setAutoAdjustFirstSetOnly("u-sam", true)
        repo.setPartnerMode(true)
        awaitTrue("Work-In on") { repo.uiStateFlow.value.sessionState.partnerModeEnabled }
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        // Alex's set 1 beats the goal
        liftAndTap(reps = 12, lb = 20.0)
        awaitTurn("u-sam", stepIdx = 1)
        awaitTrue("Alex adjusted") { autoRow("u-alex")?.weightLb == 22.0 }
        // Sam's first set also adjusts (Sam's own first set)
        val samLb = telemetry().targetWeightLb
        liftAndTap(reps = 12, lb = samLb)
        awaitTurn("u-alex", stepIdx = 2)
        awaitTrue("Sam adjusted") { autoRow("u-sam")?.lastReps == 12 }
        assertTrue(autoRow("u-sam")!!.weightLb > samLb)
        // Alex's next set misses the goal: Alex's weight stays
        liftAndTap(reps = 6, lb = telemetry().targetWeightLb)
        awaitLiftsSaved(6)
        assertEquals(22.0, autoRow("u-alex")?.weightLb)
        assertEquals(12, autoRow("u-alex")?.lastReps)
    }

    /**
     * A Work-In log rotates the engine to [userId]; the screen follows on the next refresh. Their turn is
     * step [stepIdx]: the engine rotates as the set is saved, before the log has advanced the step, and a
     * lift while the logged step is still shown is not for any set (that step was logged, and its advance
     * ends the count).
     */
    private fun awaitTurn(userId: String, stepIdx: Int) {
        awaitTrue("step $stepIdx") { step() == stepIdx }
        awaitTrue("$userId's turn") { repo.localEngine.getSessionState().activeUserId == userId }
        runBlocking { repo.refreshAppState() }
        awaitTrue("$userId shown") { repo.uiStateFlow.value.activeUser?.id == userId }
        // Their own Auto-Adjust setting is read in for them before they lift
        awaitTrue("$userId's Auto-Adjust read") { repo.uiStateFlow.value.autoAdjustWeights }
    }

    @Test
    fun `a new workout's first set adjusts again (T10)`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startBench(sets = 2)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("adjusted weight saved") { autoRow()?.weightLb == 22.0 }
        // Draining remembered saves alone can race the last set's session teardown.
        val finished = CountDownLatch(1)
        repo.beforeLogSetFinishForTest = {
            if (repo.localEngine.getSessionState().activeSessionId == null) finished.countDown()
        }
        try {
            liftAndTap(reps = 6, lb = 22.0)
            awaitTrue("first workout finished") { finished.count == 0L }
        } finally {
            repo.beforeLogSetFinishForTest = null
        }
        awaitLiftsSaved(4)
        assertEquals(22.0, autoRow()?.weightLb)
        // A new workout: its first set (a miss) adjusts
        frame(on = false, lb = 99.0)
        startBench(sets = 2)
        awaitTrue("starts at 22 lb") { telemetry().targetWeightLb == 22.0 }
        liftAndLog(reps = 6, lb = 22.0, nextIdx = 1)
        awaitTrue("lowered") { autoRow()?.weightLb == 19.0 }
        awaitTrue("set 2 loads 19 lb") { telemetry().targetWeightLb == 19.0 }
    }

    @Test
    fun `with First Set Only off every set adjusts, as before (I1)`() {
        autoAdjust(true)
        assertFalse(repo.isAutoAdjustFirstSetOnly("u-alex"))
        frame(on = false, lb = 50.0)
        startBench(sets = 3)
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndLog(reps = 12, lb = 20.0, nextIdx = 1)
        awaitTrue("set 2 loads 22 lb") { telemetry().targetWeightLb == 22.0 }
        liftAndLog(reps = 6, lb = 22.0, nextIdx = 2)
        // -10% of 22 lb, floored
        awaitTrue("set 3 loads 19 lb") { telemetry().targetWeightLb == 19.0 }
        awaitTrue("lowered weight saved") { autoRow()?.weightLb == 19.0 }
        awaitTrue("both changes told") { changeMessages().size == 2 }
    }

    @Test
    fun `Free Lift remembers each set as lifted with First Set Only on (I3)`() {
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        liftAndTap(reps = 8, lb = 50.0)
        awaitTrue("first set remembered") { savedPref("u-alex", BENCH)?.weightLb == 50.0 }
        liftAndTap(reps = 8, lb = 55.0)
        awaitTrue("second set remembered") { savedPref("u-alex", BENCH)?.weightLb == 55.0 }
        assertTrue(saved.none { it.scope.startsWith("routine") })
    }

    @Test
    fun `First Set Only is saved only for the active lifter, never while locked, and kept with Auto-Adjust off`() {
        assertFalse(repo.isAutoAdjustFirstSetOnly("u-alex"))
        assertFalse(repo.isAutoAdjustFirstSetOnly(null))
        // A card drawn for another lifter (or none) is refused
        assertFalse(repo.setAutoAdjustFirstSetOnly(true, "u-sam"))
        assertFalse(repo.setAutoAdjustFirstSetOnly(true, null))
        assertFalse(repo.isAutoAdjustFirstSetOnly("u-sam"))
        assertFalse(repo.isAutoAdjustFirstSetOnly("u-alex"))
        // The active lifter's own
        autoAdjust(true)
        assertTrue(repo.setAutoAdjustFirstSetOnly(true, "u-alex"))
        assertTrue(repo.isAutoAdjustFirstSetOnly("u-alex"))
        assertFalse(repo.isAutoAdjustFirstSetOnly("u-sam"))
        // Turning Auto-Adjust off keeps it
        autoAdjust(false)
        assertTrue(repo.isAutoAdjustFirstSetOnly("u-alex"))
        // Locked: refused, nothing written
        setLocked(true)
        assertFalse(repo.setAutoAdjustFirstSetOnly(false, "u-alex"))
        assertTrue(repo.isAutoAdjustFirstSetOnly("u-alex"))
        setLocked(false)
        assertTrue(repo.setAutoAdjustFirstSetOnly(false, "u-alex"))
        assertFalse(repo.isAutoAdjustFirstSetOnly("u-alex"))
    }

    /** The kiosk's copy of the session state names [sessionId], as a server session_state can in server sync. */
    private fun showSessionId(sessionId: String?) {
        val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repo) as MutableStateFlow<KioskUiState>).update {
            it.copy(sessionState = it.sessionState.copy(activeSessionId = sessionId))
        }
    }

    /** Locks the kiosk (passcode required), as the startup lock check does. */
    private fun setLocked(locked: Boolean) {
        val field = SwonalRepository::class.java.getDeclaredField("_uiStateFlow").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(repo) as MutableStateFlow<KioskUiState>).update { it.copy(authRequired = locked) }
    }

    /**
     * Waits up to 15 s for [condition]. A timeout's error starts at the caller's line, not this one's (a
     * helper's line, for a wait inside a helper such as [awaitTurn]): the CI log shows a failure as its
     * exception and the line it was thrown at, without the message, so it then names the wait that timed out.
     */
    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000L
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

        val SEED = """
            {
              "users": [
                { "id": "u-alex", "name": "Alex", "avatarColor": "#3B82F6", "weightUnit": "LB" },
                { "id": "u-sam", "name": "Sam", "avatarColor": "#F97316", "weightUnit": "LB" }
              ],
              "exercises": [
                { "id": "ex-bench", "name": "Bench Press", "muscleGroup": "Arms", "accessory": "HANDLES", "defaultWeight": 45, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "BENCH" },
                { "id": "ex-row", "name": "Seated Row", "muscleGroup": "Back", "accessory": "HANDLES", "defaultWeight": 40, "unilateral": false, "armAngle": "LOW", "armRotation": "OUT", "railHeight": "LOW" }
              ]
            }
        """.trimIndent()
    }

    @Test
    fun `First Set Only judges set 1 by both of its sides, and set 2 changes nothing`() {
        autoAdjust(true)
        firstSetOnly(true)
        frame(on = false, lb = 50.0)
        startRoutine(listOf(WorkoutBlockItem(BENCH, sets = 2, targetReps = 10, targetWeightLb = 45.0, autoWeight = true, perSide = true)))
        awaitTrue("first-time weight") { telemetry().targetWeightLb == 20.0 }
        liftAndTap(12, 20.0)
        awaitTrue("Side 2") { step() == 1 }
        awaitLiftsSaved(1)
        assertTrue(autoRow().let { it == null || it.weightLb == 20.0 }, "Side 1 alone adjusts nothing: ${autoRow()}")
        // Side 2 is 2 short: the set goes down, though Side 1 beat the goal
        liftAndTap(8, 20.0)
        awaitTrue("set 2") { step() == 2 }
        awaitTrue("adjusted by set 1") { autoRow()?.weightLb == 18.0 }
        liftAndTap(12, 18.0)
        awaitTrue("set 2, Side 2") { step() == 3 }
        liftAndTap(12, 18.0)
        awaitLiftsSaved(4)
        Thread.sleep(300)
        assertEquals(18.0, autoRow()?.weightLb)
    }
}
